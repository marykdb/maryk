package maryk.datastore.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.key
import maryk.core.exceptions.StorageException
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.ValueIn
import maryk.core.query.pairs.with
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.updates.UpdateListenerForGet
import maryk.core.values.Values
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.FlowUpdate
import maryk.datastore.shared.updates.RemovePendingUpdateListenerAction
import maryk.datastore.shared.updates.RemoveAllUpdateListenersAction
import maryk.datastore.shared.updates.RemoveUpdateListenerAction
import maryk.datastore.shared.updates.UPDATE_LISTENER_MAILBOX_CAPACITY
import maryk.datastore.shared.updates.UpdateListenerOverflowException
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RequestExecutionTest {
    @Test
    fun cancelledMaintenanceReleasesTheStoreBeforeItsCallersJobFinishes() = runTest {
        withContext(Dispatchers.Default) {
            for (history in listOf(false, true)) {
                val store = SnapshotBarrierTestStore()
                try {
                    val released = CompletableDeferred<Boolean>()
                    val caller = launch {
                        try {
                            if (history) store.verifyHistoryBackupCoverage(SimpleMarykModel, 1uL)
                            else store.checkIndex()
                        } finally {
                            withContext(NonCancellable) {
                                released.complete(withTimeoutOrNull(2.seconds) { store.checkStopped.await() } != null)
                            }
                        }
                    }
                    withTimeout(5.seconds) { store.checkStarted.await() }
                    caller.cancelAndJoin()
                    assertTrue(released.await(), "A cancelled check must not wait for its caller's cleanup")
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun departureTrackingFallsBackToSnapshotReadsAtCapacity() {
        val model = SimpleMarykModel
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also {
            it[0] = id.toByte()
            it[1] = (id ushr 8).toByte()
        })
        val requested = key(2_000)
        val listener = UpdateListenerForGet(model.get(requested), ValuesResponse(model, emptyList()))
        assertEquals(false, listener.needsAdditionSnapshot(requested))
        listener.rememberDeparture(requested)
        assertTrue(listener.needsAdditionSnapshot(requested))
        listener.rememberCreation(requested, 20uL)
        assertEquals(false, listener.needsAdditionSnapshot(requested))
        repeat(1_024) { listener.rememberDeparture(key(it)) }
        assertTrue(listener.needsAdditionSnapshot(requested))
        listener.rememberCreation(requested, 21uL)
        assertTrue(listener.needsAdditionSnapshot(requested))
    }

    @Test
    fun getUpdateHistoryIsARead() {
        val key = SimpleMarykModel.key(SimpleMarykModel.create { value with "haha" })
        assertEquals(RequestExecutionKind.Read, SimpleMarykModel.getUpdateHistory(key).requestExecutionKind)
    }

    @Test
    fun submittedFiniteReadOwnsItsFilterBeforeTheWorkerUsesIt() = runTest { withContext(Dispatchers.Default) {
        val store = BoundedReadTestStore()
        try {
            val original = mutableSetOf("haha-original")
            val field = SimpleMarykModel.value.ref()
            val read = async {
                store.execute(SimpleMarykModel.scan(where = ValueIn(field with original), allowTableScan = true))
            }
            withTimeout(2.seconds) { store.readStarted.receive() }
            original.clear()
            original += "haha-replacement"
            store.releaseReads.complete(Unit)
            assertEquals(ValueIn(field with setOf("haha-original")), withTimeout(2.seconds) { store.readFilters.receive() })
            read.await()
        } finally {
            store.releaseReads.complete(Unit)
            store.close()
        }
    } }

    @Test
    fun fastReadCanCompleteWhileEarlierReadIsSuspended() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = ConcurrentReadTestStore()
                try {
                    val slow = async { store.execute(SimpleMarykModel.scan()) }
                    store.slowReadStarted.await()

                    val fast = async { store.execute(SimpleMarykModel.get()) }
                    withTimeout(2.seconds) { fast.await() }

                    assertTrue(fast.isCompleted)
                    assertFalse(slow.isCompleted)
                    slow.await()
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun cancelledReadsWaitingForAPermitNeverRun() = runTest {
        withContext(Dispatchers.Default) {
            val store = BoundedReadTestStore()
            try {
                val busy = List(2) { async { store.execute(SimpleMarykModel.scan()) } }
                repeat(2) { withTimeout(2.seconds) { store.readStarted.receive() } }
                val queued = List(8) {
                    launch(start = CoroutineStart.UNDISPATCHED) { store.execute(SimpleMarykModel.get()) }
                }
                queued.forEach { it.cancelAndJoin() }
                store.releaseReads.complete(Unit)
                busy.forEach { it.await() }
                withTimeout(2.seconds) { store.drainActorReads() }
                assertTrue(store.readStarted.tryReceive().isFailure)
            } finally {
                store.releaseReads.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun readsDoNotExceedConfiguredConcurrency() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = BoundedReadTestStore()
                try {
                    val first = async { store.execute(SimpleMarykModel.scan()) }
                    val second = async { store.execute(SimpleMarykModel.get()) }
                    val third = async { store.execute(SimpleMarykModel.scan()) }

                    withTimeout(2.seconds) {
                        store.readStarted.receive()
                        store.readStarted.receive()
                    }
                    assertNull(withTimeoutOrNull(100.milliseconds) { store.readStarted.receive() })

                    store.releaseReads.complete(Unit)
                    first.await()
                    second.await()
                    third.await()
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun preparedReadContextAllowsMutationAfterSnapshotAcquisition() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = SnapshotReadTestStore()
                try {
                    val read = async { store.execute(SimpleMarykModel.scan()) }
                    store.readStarted.await()

                    val mutation = async {
                        store.execute(
                            SimpleMarykModel.add(
                                SimpleMarykModel.create {
                                    value with "haha"
                                }
                            )
                        )
                    }
                    withTimeout(2.seconds) { store.mutationStarted.await() }

                    assertFalse(read.isCompleted)
                    assertFalse(store.readContextClosed.isCompleted)
                    store.releaseRead.complete(Unit)
                    read.await()
                    mutation.await()
                    store.readContextClosed.await()
                    assertEquals(1, store.createdReadContexts)
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun boundaryCallbackFailureClosesPreparedReadContext() = runTest {
        withContext(Dispatchers.Default) {
            val store = BoundaryFailureReadTestStore()
            try {
                assertFailsWith<IllegalStateException> {
                    store.executeWithFailingBoundaryCallback()
                }
                withTimeout(2.seconds) { store.readContextClosed.await() }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun deferredSnapshotCaptureFailureClosesPreparedReadContext() = runTest {
        withContext(Dispatchers.Default) {
            val store = BoundaryFailureReadTestStore(failSnapshot = true)
            try {
                val failure = assertFailsWith<IllegalStateException> {
                    store.executeWithFailingBoundaryCallback()
                }
                assertEquals("snapshot capture failed", failure.message)
                withTimeout(2.seconds) { store.readContextClosed.await() }
            } finally { store.close() }
        }
    }

    @Test
    fun snapshotBoundaryPreparationFailureClosesPreparedReadContext() = runTest {
        withContext(Dispatchers.Default) {
            val store = SnapshotBoundaryPreparationFailureReadTestStore()
            try {
                assertFailsWith<IllegalStateException> {
                    store.execute(SimpleMarykModel.scan())
                }
                withTimeout(2.seconds) { store.readContextClosed.await() }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun cancellationAfterReadWorkerHandoffClosesPreparedReadContext() = runTest {
        val dispatcher = QueuedReadWorkerDispatcher()
        val store = CancellationBeforeReadWorkerTestStore(dispatcher)
        try {
            store.queueRead()
            dispatcher.dispatched.await()

            val close = async(start = CoroutineStart.UNDISPATCHED) { store.close() }
            dispatcher.runNext()

            close.await()
            store.readContextClosed.await()
            assertFalse(store.readWorkerStarted)
        } finally {
            store.close()
        }
    }

    @Test
    fun blockingBoundedReadWorkerDoesNotBlockMutationDispatch() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = WorkerIsolationTestStore()
                try {
                    val read = async { store.execute(SimpleMarykModel.scan()) }
                    store.readStarted.await()

                    val mutation = async {
                        store.execute(
                            SimpleMarykModel.add(
                                SimpleMarykModel.create { value with "next" }
                            )
                        )
                    }
                    withTimeout(2.seconds) { store.mutationStarted.await() }

                    store.releaseRead.complete(Unit)
                    read.await()
                    mutation.await()
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun snapshotCaptureWaitsForInFlightMutation() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = SnapshotBarrierTestStore()
                try {
                    store.mutationVersion = store.captureSnapshotVersion() + 10uL
                    val mutation = async {
                        store.execute(
                            SimpleMarykModel.add(
                                SimpleMarykModel.create { value with "pending" }
                            )
                        )
                    }
                    store.mutationStarted.await()

                    val snapshot = async { store.captureSnapshotVersion() }
                    assertNull(withTimeoutOrNull(100.milliseconds) { snapshot.await() })

                    store.releaseMutation.complete(Unit)
                    mutation.await()
                    assertTrue(snapshot.await() > store.mutationVersion)
                } finally {
                    if (!store.releaseMutation.isCompleted) {
                        store.releaseMutation.complete(Unit)
                    }
                    store.close()
                }
            }
        }
    }

    @Test
    fun flowBuffersMutationPublishedDuringSnapshot() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = FlowRegistrationTestStore()
                try {
                    val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                    val responses = async {
                        flow.take(2).toList()
                    }
                    store.initialReadStarted.await()

                    val mutation = store.enqueueConcurrentMutation()
                    store.mutationPublished.await()

                    store.releaseInitialRead.complete(Unit)
                    val updates = withTimeout(2.seconds) { responses.await() }
                    mutation.await()

                    assertIs<InitialValuesUpdate<SimpleMarykModel>>(updates[0]).also {
                        assertTrue(it.values.isEmpty())
                    }
                    assertIs<AdditionUpdate<SimpleMarykModel>>(updates[1]).also {
                        assertEquals("added during registration", it.values { value })
                    }
                } finally {
                    store.releaseInitialRead.complete(Unit)
                    store.close()
                }
            }
        }
    }

    @Test
    fun flowDropsDelayedUpdateAlreadyIncludedInSnapshot() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = FlowRegistrationTestStore().apply {
                    setOpeningValueWithDelayedChange("haha in snapshot")
                }
                try {
                    val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                    val responses = async {
                        flow.take(2).toList()
                    }
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)
                    store.listenerAdded.await()

                    store.changeValue("haha after snapshot")
                    val updates = withTimeout(2.seconds) { responses.await() }

                    val opening = assertIs<InitialValuesUpdate<SimpleMarykModel>>(updates[0]).values.single()
                    assertEquals("haha in snapshot", opening.values { value })
                    assertEquals(1uL, opening.firstVersion)
                    assertEquals(2uL, opening.lastVersion)
                    val change = assertIs<ChangeUpdate<SimpleMarykModel>>(updates[1])
                    assertEquals(opening.key, change.key)
                    assertEquals(3uL, change.version)

                    val row = processUpdateResponse(change, listOf(opening)).single()
                    assertEquals("haha after snapshot", row.values { value })
                    assertEquals(1uL, row.firstVersion)
                    assertEquals(3uL, row.lastVersion)
                } finally {
                    store.releaseInitialRead.complete(Unit)
                    store.close()
                }
            }
        }
    }

    @Test
    fun prequeuedMutationIsIncludedInFlowSnapshotAndListenerIsRemoved() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = FlowRegistrationTestStore()
                try {
                    val queuedMutation = store.enqueueMutation("before snapshot")
                    val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                    val initial = async(start = CoroutineStart.UNDISPATCHED) {
                        flow.take(1).single()
                    }
                    queuedMutation.await()
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)

                    assertIs<InitialValuesUpdate<SimpleMarykModel>>(withTimeout(2.seconds) { initial.await() }).also {
                        assertEquals("before snapshot", it.values.single().values { value })
                    }
                    store.listenerRemoved.await()
                } finally {
                    store.releaseInitialRead.complete(Unit)
                    store.close()
                }
            }
        }
    }

    @Test
    fun queuedAheadMutationsDoNotOverflowTheFlowRegistrationBuffer() = runTest {
        withContext(Dispatchers.Default) {
            val store = FlowRegistrationTestStore()
            try {
                val mutations = List(UPDATE_LISTENER_MAILBOX_CAPACITY) { index ->
                    store.enqueueMutation("queued mutation $index")
                }
                val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                val initial = async {
                    flow.take(1).single()
                }
                mutations.forEach { it.await() }
                store.initialReadStarted.await()
                store.releaseInitialRead.complete(Unit)

                assertIs<InitialValuesUpdate<SimpleMarykModel>>(withTimeout(2.seconds) { initial.await() }).also {
                    assertEquals("queued mutation ${UPDATE_LISTENER_MAILBOX_CAPACITY - 1}", it.values.single().values { value })
                }
                store.listenerRemoved.await()
            } finally {
                store.releaseInitialRead.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun cancellationDuringActivationRemovesTheActivatedListener() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = FlowRegistrationTestStore().apply { pauseActivation = true }
                try {
                    supervisorScope {
                        val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                        val collector = launch {
                            flow.collect()
                        }
                        store.initialReadStarted.await()
                        store.releaseInitialRead.complete(Unit)
                        store.activationStarted.await()

                        collector.cancel()
                        // Keep activation suspended until cancellation has requested pending-listener cleanup.
                        withTimeout(2.seconds) { store.cleanupAfterActivation.await() }
                        store.releaseActivation.complete(Unit)
                        withTimeout(2.seconds) { collector.join() }
                    }
                } finally {
                    store.releaseInitialRead.complete(Unit)
                    store.releaseActivation.complete(Unit)
                    store.close()
                }
            }
        }
    }

    @Test
    fun closingDuringActivationCleanupPreservesCancellation() = runTest {
        withContext(Dispatchers.Default) {
            val store = FlowRegistrationTestStore().apply { pauseActivation = true }
            try {
                supervisorScope {
                    val collector = async {
                        store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).collect()
                    }
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)
                    store.activationStarted.await()

                    collector.cancel()
                    withTimeout(2.seconds) { store.cleanupAfterActivation.await() }
                    store.close()

                    assertFailsWith<CancellationException> {
                        withTimeout(2.seconds) { collector.await() }
                    }
                }
            } finally {
                store.releaseInitialRead.complete(Unit)
                store.releaseActivation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun closingDuringActiveListenerCleanupPreservesCancellation() = runTest {
        withContext(Dispatchers.Default) {
            val store = FlowRegistrationTestStore()
            try {
                supervisorScope {
                    val initial = CompletableDeferred<Unit>()
                    val active = async {
                        store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).collect {
                            assertIs<InitialValuesUpdate<SimpleMarykModel>>(it)
                            initial.complete(Unit)
                        }
                    }
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)
                    withTimeout(2.seconds) { initial.await() }

                    // A second registration holds the update actor while the first
                    // listener's cancellation queues its removal acknowledgement.
                    store.pauseActivation = true
                    val registering = async {
                        store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).collect()
                    }
                    store.activationStarted.await()
                    active.cancel()
                    withTimeout(2.seconds) { store.activeListenerCleanup.await() }
                    store.close()

                    assertFailsWith<CancellationException> {
                        withTimeout(2.seconds) { active.await() }
                    }
                    // Closing a still-active request must retain its storage failure.
                    assertFailsWith<StorageException> {
                        withTimeout(2.seconds) { registering.await() }
                    }
                }
            } finally {
                store.releaseInitialRead.complete(Unit)
                store.releaseActivation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun closingDuringCloseAllListenersInitializationCompletesNormally() = runTest {
        val store = object : AbstractDataStore(
            dataModelsById = mapOf(1u to SimpleMarykModel),
            coroutineContext = Dispatchers.Default,
        ) {
            override val keepAllVersions = false
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = true
            override val supportsSubReferenceFiltering = true
        }
        try {
            val closingListeners = async(start = CoroutineStart.UNDISPATCHED) { store.closeAllListeners() }
            assertFalse(closingListeners.isCompleted)
            store.close()
            withTimeout(2.seconds) { closingListeners.await() }
        } finally {
            store.close()
        }
    }

    @Test
    fun closingDuringCloseAllListenersCompletesNormally() = runTest {
        withContext(Dispatchers.Default) {
            val store = FlowRegistrationTestStore().apply { pauseActivation = true }
            try {
                supervisorScope {
                    val registering = async {
                        store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).collect()
                    }
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)
                    store.activationStarted.await()
                    val closingListeners = async { store.closeAllListeners() }
                    withTimeout(2.seconds) { store.allListenerCleanup.await() }
                    store.close()

                    withTimeout(2.seconds) { closingListeners.await() }
                    assertFailsWith<StorageException> {
                        withTimeout(2.seconds) { registering.await() }
                    }
                    store.closeAllListeners()
                }
            } finally {
                store.releaseInitialRead.complete(Unit)
                store.releaseActivation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun closeAllListenersRemainsCancellableWhileStoreIsOpen() = runTest {
        withContext(Dispatchers.Default) {
            val store = FlowRegistrationTestStore().apply { pauseActivation = true }
            try {
                supervisorScope {
                    val registering = async {
                        store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).collect()
                    }
                    store.initialReadStarted.await()
                    store.releaseInitialRead.complete(Unit)
                    store.activationStarted.await()
                    val closingListeners = async { store.closeAllListeners() }
                    withTimeout(2.seconds) { store.allListenerCleanup.await() }
                    closingListeners.cancel()
                    assertFailsWith<CancellationException> {
                        withTimeout(2.seconds) { closingListeners.await() }
                    }
                    // Cancellation of listener removal must leave the store usable.
                    store.execute(SimpleMarykModel.scan(allowTableScan = true))
                    store.close()
                    assertFailsWith<StorageException> {
                        withTimeout(2.seconds) { registering.await() }
                    }
                }
            } finally {
                store.releaseInitialRead.complete(Unit)
                store.releaseActivation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun unrelatedListenerCleanupFailureRemainsVisible() = runTest {
        withContext(Dispatchers.Default) {
            val failure = StorageException("DataStore is closed")
            val store = FlowRegistrationTestStore().apply { listenerRemovalFailure = failure }
            try {
                store.releaseInitialRead.complete(Unit)
                val observed = assertFailsWith<StorageException> {
                    store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).take(1).single()
                }
                assertTrue(observed === failure || observed.cause === failure)
                // A matching exception message does not mean the store was closed.
                store.execute(SimpleMarykModel.scan(allowTableScan = true))
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun pendingFlowListenerOverflowFailsWhenItsSnapshotCompletes() {
        runTest {
            withContext(Dispatchers.Default) {
                val store = FlowRegistrationTestStore()
                try {
                    supervisorScope {
                        val flow = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true))
                        val collector = async {
                            flow.collect()
                        }
                        store.initialReadStarted.await()

                        repeat(65) { index ->
                            store.enqueueMutation("pending update $index").await()
                        }
                        store.releaseInitialRead.complete(Unit)

                        assertFailsWith<UpdateListenerOverflowException> {
                            withTimeout(2.seconds) { collector.await() }
                        }
                    }
                    assertFalse(store.listenerRemoved.isCompleted)
                } finally {
                    store.releaseInitialRead.complete(Unit)
                    store.close()
                }
            }
        }
    }
}

private class FlowRegistrationTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val initialReadStarted = CompletableDeferred<Unit>()
    val releaseInitialRead = CompletableDeferred<Unit>()
    val mutationPublished = CompletableDeferred<Unit>()
    val listenerAdded = CompletableDeferred<Unit>()
    val listenerRemoved = CompletableDeferred<Unit>()
    val activationStarted = CompletableDeferred<Unit>()
    val releaseActivation = CompletableDeferred<Unit>()
    val cleanupAfterActivation = CompletableDeferred<Unit>()
    val activeListenerCleanup = CompletableDeferred<Unit>()
    val allListenerCleanup = CompletableDeferred<Unit>()
    private val key = SimpleMarykModel.key(ByteArray(16))
    private var values: Values<SimpleMarykModel>? = null
    private var firstVersion = 0uL
    private var version = 0uL
    private var delayedSnapshotUpdate: FlowUpdate? = null
    var pauseActivation = false
    var listenerRemovalFailure: Throwable? = null

    fun enqueueConcurrentMutation(): CompletableDeferred<AddResponse<SimpleMarykModel>> {
        return enqueueMutation("added during registration")
    }

    fun enqueueMutation(value: String): CompletableDeferred<AddResponse<SimpleMarykModel>> {
        val response = CompletableDeferred<AddResponse<SimpleMarykModel>>()
        check(
            storeChannel.trySend(
                StoreAction(
                    SimpleMarykModel.add(
                        SimpleMarykModel.create { this.value with value }
                    ),
                    response,
                )
            ).isSuccess
        )
        return response
    }

    fun setOpeningValueWithDelayedChange(value: String) {
        firstVersion = 1uL
        version = 2uL
        val changes = listOf(Change(SimpleMarykModel.value.ref() with value))
        values = SimpleMarykModel.create { this.value with "haha" }.change(changes)
        delayedSnapshotUpdate = prepareFlowUpdate(Update.Change(SimpleMarykModel, key, version, changes))
    }

    suspend fun changeValue(value: String) {
        execute(SimpleMarykModel.change(key.change(Change(SimpleMarykModel.value.ref() with value))))
    }

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        // Subscribe before requests can emit the cleanup action; SharedFlow does not replay it.
        launch(start = CoroutineStart.UNDISPATCHED) {
            updateSharedFlow.collect { action ->
                if (action is RemovePendingUpdateListenerAction && action.listener.activatedListener.value != null) {
                    cleanupAfterActivation.complete(Unit)
                }
                if (action is RemoveUpdateListenerAction) {
                    activeListenerCleanup.complete(Unit)
                }
                if (action is RemoveAllUpdateListenersAction) {
                    allListenerCleanup.complete(Unit)
                }
            }
        }
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = { Unit },
                closeReadContext = {},
            ) { action, readContext ->
                when (action.request) {
                    is ScanRequest<*> -> {
                        check(readContext != null)
                        val snapshot = values?.let {
                            ValuesWithMetaData(key, it, firstVersion, version, isDeleted = false)
                        }
                        initialReadStarted.complete(Unit)
                        releaseInitialRead.await()
                        delayedSnapshotUpdate?.let { emitFlowUpdate(it) }
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            ValuesResponse(SimpleMarykModel, listOfNotNull(snapshot))
                        )
                    }
                    is AddRequest<*> -> {
                        check(readContext == null)
                        @Suppress("UNCHECKED_CAST")
                        val nextValues = (action.request as AddRequest<SimpleMarykModel>).objects.single()
                        values = nextValues
                        version++
                        firstVersion = version
                        emitFlowUpdate(
                            Update.Addition(
                                SimpleMarykModel,
                                key,
                                version,
                                nextValues,
                            )
                        )
                        mutationPublished.complete(Unit)
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            AddResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    is ChangeRequest<*> -> {
                        check(readContext == null)
                        val changes = action.request.objects.single().changes
                        values = checkNotNull(values).change(changes)
                        version++
                        emitFlowUpdate(Update.Change(SimpleMarykModel, key, version, changes))
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            ChangeResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    else -> error("Unexpected request ${action.request}")
                }
            }
        }
    }

    override fun onUpdateListenerRemoved(dataModelId: UInt) {
        listenerRemoved.complete(Unit)
        listenerRemovalFailure?.let { throw it }
    }

    override fun onUpdateListenerAdded(dataModelId: UInt) {
        listenerAdded.complete(Unit)
    }

    override suspend fun onUpdateListenerActivatedBeforeCompletion(dataModelId: UInt) {
        if (pauseActivation) {
            activationStarted.complete(Unit)
            releaseActivation.await()
        }
    }
}

private class SnapshotBarrierTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
), SnapshotVersionProvider, HistoryBackupCoverage {
    override val keepAllVersions = true
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    override suspend fun captureSnapshotVersion(): ULong = captureLocalSnapshotVersion()

    var mutationVersion = 0uL
    val mutationStarted = CompletableDeferred<Unit>()
    val releaseMutation = CompletableDeferred<Unit>()
    val checkStarted = CompletableDeferred<Unit>()
    val checkStopped = CompletableDeferred<Unit>()

    suspend fun checkIndex() = executeIndexMaintenance(1u, repair = false) { waitForCancellation() }

    private suspend fun waitForCancellation() {
        checkStarted.complete(Unit)
        try {
            awaitCancellation()
        } finally {
            checkStopped.complete(Unit)
        }
    }

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions { action ->
                val request = action.request
                if (request is HistoryBackupCoverageRequest) {
                    request.checkCoverage { waitForCancellation() }
                    return@processStoreActions
                }
                check(request is AddRequest<*>)
                observeCommittedVersion(mutationVersion)
                mutationStarted.complete(Unit)
                releaseMutation.await()
                @Suppress("UNCHECKED_CAST")
                (action.response as CompletableDeferred<IsResponse>).complete(
                    AddResponse(SimpleMarykModel, emptyList())
                )
            }
        }
    }
}

private class ConcurrentReadTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
    maxConcurrentReads = 2,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val slowReadStarted = CompletableDeferred<Unit>()

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions { action ->
                if (action.request is ScanRequest<*>) {
                    slowReadStarted.complete(Unit)
                    delay(250)
                } else {
                    check(action.request is GetRequest<*>)
                }
                @Suppress("UNCHECKED_CAST")
                (action.response as CompletableDeferred<IsResponse>).complete(
                    ValuesResponse(SimpleMarykModel, emptyList())
                )
            }
        }
    }
}

private class BoundedReadTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
    maxConcurrentReads = 2,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val readStarted = Channel<Unit>(Channel.UNLIMITED)
    val readFilters = Channel<IsFilter?>(Channel.UNLIMITED)
    val releaseReads = CompletableDeferred<Unit>()

    suspend fun drainActorReads() = executeIndexMaintenance(1u, repair = false) { Unit }

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions { action ->
                readStarted.send(Unit)
                releaseReads.await()
                readFilters.send((action.request as? ScanRequest<*>)?.where)
                @Suppress("UNCHECKED_CAST")
                (action.response as CompletableDeferred<IsResponse>).complete(
                    ValuesResponse(SimpleMarykModel, emptyList())
                )
            }
        }
    }
}

private class SnapshotReadTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
    maxConcurrentReads = 2,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    var createdReadContexts = 0
    val readStarted = CompletableDeferred<Unit>()
    val mutationStarted = CompletableDeferred<Unit>()
    val releaseRead = CompletableDeferred<Unit>()
    val readContextClosed = CompletableDeferred<Unit>()

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = {
                    createdReadContexts++
                    Unit
                },
                closeReadContext = {
                    readContextClosed.complete(Unit)
                },
            ) { action, readContext ->
                when (action.request) {
                    is ScanRequest<*> -> {
                        check(readContext != null)
                        readStarted.complete(Unit)
                        releaseRead.await()
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            ValuesResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    is AddRequest<*> -> {
                        check(readContext == null)
                        mutationStarted.complete(Unit)
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            AddResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    else -> error("Unexpected request ${action.request}")
                }
            }
        }
    }
}

private class BoundaryFailureReadTestStore(private val failSnapshot: Boolean = false) : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val readContextClosed = CompletableDeferred<Unit>()

    init {
        startFlows()
    }

    suspend fun executeWithFailingBoundaryCallback() {
        val response = CompletableDeferred<ValuesResponse<SimpleMarykModel>>()
        storeChannel.send(
            StoreAction(SimpleMarykModel.scan(), response) {
                throw IllegalStateException("boundary callback failed")
            }
        )
        response.await()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = {
                    object : DeferredReadSnapshot {
                        override fun captureSnapshot() {
                            if (failSnapshot) error("snapshot capture failed")
                        }
                    }
                },
                closeReadContext = { readContextClosed.complete(Unit) },
            ) { _, _ ->
                error("Read worker must not start after a boundary callback failure")
            }
        }
    }
}

private class SnapshotBoundaryPreparationFailureReadTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val readContextClosed = CompletableDeferred<Unit>()

    init {
        startFlows()
    }

    override suspend fun onBeforeFlowSnapshotBoundary() {
        throw IllegalStateException("snapshot boundary preparation failed")
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = { Unit },
                closeReadContext = { readContextClosed.complete(Unit) },
            ) { _, _ ->
                error("Read worker must not start after snapshot boundary preparation failure")
            }
        }
    }
}

private class CancellationBeforeReadWorkerTestStore(
    dispatcher: CoroutineDispatcher,
) : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
    readWorkerCoroutineContext = dispatcher,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val readContextClosed = CompletableDeferred<Unit>()
    var readWorkerStarted = false

    init {
        startFlows()
    }

    fun queueRead() {
        check(storeChannel.trySend(StoreAction(SimpleMarykModel.scan(), CompletableDeferred())).isSuccess)
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = { Unit },
                closeReadContext = { readContextClosed.complete(Unit) },
            ) { _, _ ->
                readWorkerStarted = true
            }
        }
    }
}

private class QueuedReadWorkerDispatcher : CoroutineDispatcher() {
    private val blocks = Channel<Runnable>(Channel.UNLIMITED)
    val dispatched = CompletableDeferred<Unit>()

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        check(blocks.trySend(block).isSuccess)
        dispatched.complete(Unit)
    }

    fun runNext() {
        val block = blocks.tryReceive().getOrThrow()
        block.run()
    }
}

private class WorkerIsolationTestStore : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = DISPATCHER,
    maxConcurrentReads = 1,
    readWorkerCoroutineContext = DISPATCHER.limitedParallelism(1),
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = true
    override val supportsSubReferenceFiltering = true

    val readStarted = CompletableDeferred<Unit>()
    val mutationStarted = CompletableDeferred<Unit>()
    val releaseRead = CompletableDeferred<Unit>()

    init {
        startFlows()
    }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            processStoreActions(
                createReadContext = { Unit },
                closeReadContext = {},
            ) { action, readContext ->
                when (action.request) {
                    is ScanRequest<*> -> {
                        check(readContext != null)
                        readStarted.complete(Unit)
                        releaseRead.await()
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            ValuesResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    is AddRequest<*> -> {
                        check(readContext == null)
                        mutationStarted.complete(Unit)
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(
                            AddResponse(SimpleMarykModel, emptyList())
                        )
                    }
                    else -> error("Unexpected request ${action.request}")
                }
            }
        }
    }
}
