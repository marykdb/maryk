package maryk.datastore.shared.updates

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.get
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ProcessUpdateActorTest {
    @Test
    fun actorIsSubscribedWhenItSignalsReadinessWithAnExistingObserver() = runTest {
        val actions = MutableSharedFlow<IsUpdateAction>(extraBufferCapacity = 1)
        val observer = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            actions.collect {}
        }
        val started = CompletableDeferred<Unit>()
        val subscribersAtStart = CompletableDeferred<Int>()
        started.invokeOnCompletion { subscribersAtStart.complete(actions.subscriptionCount.value) }
        val actor = launch { TestDataStore.startProcessUpdateFlow(actions, started) }

        try {
            assertEquals(2, subscribersAtStart.await())
            val removed = CompletableDeferred<Unit>()
            actions.emit(RemoveAllUpdateListenersAction(removed))
            removed.await()
        } finally {
            actor.cancelAndJoin()
            observer.cancelAndJoin()
        }
    }

    @Test
    fun removingBeforeRegistrationWinsEvenWithAnotherListenerOnTheModel() = runTest {
        val survivor = PendingUpdateListener()
        val cancelled = PendingUpdateListener(setOf(2u))
        val late = CompletableDeferred<Unit>()
        TestDataStore.startProcessUpdateFlow(flow {
            emit(AddPendingUpdateListenerAction(1u, survivor))
            emit(RemovePendingUpdateListenerAction(1u, cancelled))
            emit(AddPendingUpdateListenerAction(1u, cancelled, late))
            assertFalse(survivor.isCancelled())
            assertTrue(cancelled.isCancelled())
            assertFailsWith<IllegalStateException> { late.await() }
        }, CompletableDeferred())
    }

    @Test
    fun cancelledListenerLeavesOtherCollectorsAndFutureRegistrationsRunning() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        val cancelled = ThrowingUpdateListener(CancellationException("read cancelled"), key, values)
        var delivered = 0
        val healthy = CountingUpdateListener(key, values) { delivered++ }
        var lateDelivered = 0
        val late = CountingUpdateListener(key, values) { lateDelivered++ }
        TestDataStore.startProcessUpdateFlow(flow {
            emit(AddUpdateListenerAction(1u, healthy))
            emit(AddUpdateListenerAction(1u, cancelled))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            yield()
            emit(AddUpdateListenerAction(1u, late))
            emit(Update.Addition(SimpleMarykModel, key, 2uL, values))
            yield()
        }, CompletableDeferred())
        assertEquals(2, delivered)
        assertEquals(1, lateDelivered)
        val cause = assertFailsWith<CancellationException> { cancelled.getFlow().collect() }
        assertEquals("read cancelled", cause.message)
    }

    @Test
    fun fatalWorkerFailureReachesTheStoresFailureHandler() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        val listener = ThrowingUpdateListener(Error("failed worker"), key, values)
        val reported = mutableListOf<Throwable>()
        assertFailsWith<Error> {
            TestDataStore.startProcessUpdateFlow(flow {
                emit(AddUpdateListenerAction(1u, listener))
                emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
                awaitCancellation()
            }, CompletableDeferred()) { reported.add(it) }
        }
        assertEquals("failed worker", reported.single().message)
    }

    @Test
    fun pendingActivationReportsTheBackendGap() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        val listener = CountingUpdateListener(key, values)
        val pending = PendingUpdateListener()
        val activation = CompletableDeferred<Unit>()
        val gap = StorageException("Journal gap. Resubscribe for a fresh snapshot.")

        TestDataStore.startProcessUpdateFlow(flow {
            emit(AddPendingUpdateListenerAction(1u, pending))
            emit(FailAllUpdateListenersAction(gap))
            emit(ActivatePendingUpdateListenerAction(1u, pending, listener, completion = activation))
        }, CompletableDeferred())

        assertEquals(gap.message, assertFailsWith<StorageException> { activation.await() }.message)
    }

    @Test
    fun reportsUnexpectedProcessorFailure() = runTest {
        val failure = Error("processor failed")
        val reportedFailure = CompletableDeferred<Throwable>()

        val error = assertFailsWith<Error> {
            TestDataStore.startProcessUpdateFlow(
                flow { throw failure },
                CompletableDeferred(),
            ) { reportedFailure.complete(it) }
        }

        assertEquals(failure.message, error.message)
        assertEquals(failure.message, reportedFailure.await().message)
    }

    @Test
    fun removeMissingListenerCompletes() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val listener = CountingUpdateListener(key, values)
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerRemoved.await())
    }

    @Test
    fun removedListenerDoesNotReceiveLaterUpdates() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        var processCount = 0
        val listener = CountingUpdateListener(key, values) {
            processCount++
        }
        val listenerAdded = CompletableDeferred<Unit>()
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddUpdateListenerAction(1u, listener, listenerAdded))
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerAdded.await())
        assertEquals(Unit, listenerRemoved.await())
        assertEquals(0, processCount)
    }

    @Test
    fun listenerCancellationIsNotWrapped() = runTest {
        val cancellation = CancellationException("cancel")
        val error = assertFailsWith<CancellationException> {
            processSingleUpdateWithListenerFailure(cancellation)
        }

        assertEquals(cancellation.message, error.message)
    }

    @Test
    fun listenerErrorIsNotWrapped() = runTest {
        val fatal = Error("fatal")
        val error = assertFailsWith<Error> {
            processSingleUpdateWithListenerFailure(fatal)
        }

        assertEquals(fatal.message, error.message)
    }

    @Test
    fun listenerExceptionDoesNotStopOtherListeners() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val throwingListener = ThrowingUpdateListener(IllegalStateException("failed"), key, values)
        var processCount = 0
        val healthyListener = CountingUpdateListener(key, values) {
            processCount++
        }
        val throwingAdded = CompletableDeferred<Unit>()
        val healthyAdded = CompletableDeferred<Unit>()
        val healthyRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddUpdateListenerAction(1u, throwingListener, throwingAdded))
            emit(AddUpdateListenerAction(1u, healthyListener, healthyAdded))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            yield()
            emit(Update.Addition(SimpleMarykModel, key, 2uL, values))
            yield()
            emit(RemoveUpdateListenerAction(1u, healthyListener, healthyRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, throwingAdded.await())
        assertEquals(Unit, healthyAdded.await())
        assertEquals(Unit, healthyRemoved.await())
        assertEquals(2, processCount)
        val listenerError = withTimeout(1.seconds) {
            assertFailsWith<UpdateListenerProcessingException> {
                throwingListener.getFlow().collect()
            }
        }
        assertIs<IllegalStateException>(listenerError.cause)
    }

    @Test
    fun listenerCanBeRegisteredAfterAnotherListenerFails() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val throwingListener = ThrowingUpdateListener(IllegalStateException("failed"), key, values)
        var processCount = 0
        val laterListener = CountingUpdateListener(key, values) {
            processCount++
        }
        val throwingAdded = CompletableDeferred<Unit>()
        val laterAdded = CompletableDeferred<Unit>()
        val laterRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddUpdateListenerAction(1u, throwingListener, throwingAdded))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            yield()
            emit(AddUpdateListenerAction(1u, laterListener, laterAdded))
            emit(Update.Addition(SimpleMarykModel, key, 2uL, values))
            yield()
            emit(RemoveUpdateListenerAction(1u, laterListener, laterRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, laterAdded.await())
        assertEquals(Unit, laterRemoved.await())
        assertEquals(1, processCount)
    }

    @Test
    fun updatesCoveredByTheInitialSnapshotAreSkippedBeforeAndAfterActivation() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        var processCount = 0
        val initialUpdate = AdditionUpdate(
            key = key,
            version = 10uL,
            firstVersion = 10uL,
            insertionIndex = 0,
            isDeleted = false,
            values = values,
        )
        val listener = CountingUpdateListener(
            key = key,
            values = values,
            response = UpdatesResponse(
                dataModel = SimpleMarykModel,
                updates = listOf(initialUpdate),
                dataFetchType = FetchByUpdateHistoryIndex(),
            ),
        ) {
            processCount++
        }
        assertEquals(10uL, listener.responseVersion)

        val pendingListener = PendingUpdateListener()
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddPendingUpdateListenerAction(1u, pendingListener))
            emit(FlowUpdate(Update.Addition(SimpleMarykModel, key, 10uL, values), 10L))
            emit(
                ActivatePendingUpdateListenerAction(
                    1u,
                    pendingListener,
                    listener,
                    FlowSnapshotBoundary(localEmissionSequence = 10L),
                )
            )
            emit(FlowUpdate(Update.Addition(SimpleMarykModel, key, 10uL, values), 10L))
            emit(FlowUpdate(Update.Addition(SimpleMarykModel, key, 11uL, values), 11L))
            yield()
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerRemoved.await())
        assertEquals(1, processCount)
    }

    @Test
    fun pendingFoundationDbUpdateVisibleAtSnapshotCursorIsNotReplayed() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        var processCount = 0
        val listener = CountingUpdateListener(key, values) { processCount++ }
        val pendingListener = PendingUpdateListener()
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddPendingUpdateListenerAction(1u, pendingListener))
            emit(
                FlowUpdate(
                    Update.Deletion(SimpleMarykModel, key, 3uL, isHardDelete = false),
                    localEmissionSequence = 2L,
                    foundationDbCommitVersion = 42L,
                )
            )
            emit(
                ActivatePendingUpdateListenerAction(
                    1u,
                    pendingListener,
                    listener,
                    FlowSnapshotBoundary(localEmissionSequence = 1L, foundationDbReadVersion = 42L),
                )
            )
            emit(
                FlowUpdate(
                    Update.Deletion(SimpleMarykModel, key, 4uL, isHardDelete = false),
                    localEmissionSequence = 0L,
                    foundationDbCommitVersion = 43L,
                )
            )
            yield()
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerRemoved.await())
        assertEquals(1, processCount)
    }

    @Test
    fun pendingBoundaryDiscardsVisibleUpdatesBeforeTheyOverflow() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        var processCount = 0
        val listener = CountingUpdateListener(key, values) { processCount++ }
        val pendingListener = PendingUpdateListener()
        val listenerActivated = CompletableDeferred<Unit>()
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddPendingUpdateListenerAction(1u, pendingListener))
            emit(
                SetPendingListenerBoundaryAction(
                    1u,
                    pendingListener,
                    FlowSnapshotBoundary(localEmissionSequence = 10L),
                )
            )
            repeat(UPDATE_LISTENER_MAILBOX_CAPACITY + 1) {
                emit(FlowUpdate(Update.Addition(SimpleMarykModel, key, 1uL, values), 10L))
            }
            emit(
                ActivatePendingUpdateListenerAction(
                    1u,
                    pendingListener,
                    listener,
                    FlowSnapshotBoundary(localEmissionSequence = 10L),
                    listenerActivated,
                )
            )
            emit(FlowUpdate(Update.Addition(SimpleMarykModel, key, 2uL, values), 11L))
            yield()
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerActivated.await())
        assertEquals(Unit, listenerRemoved.await())
        assertEquals(1, processCount)
    }

    @Test
    fun pendingListenerOverflowIsReportedWhenActivationIsAttempted() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        val listener = CountingUpdateListener(key, values)
        val pendingListener = PendingUpdateListener()
        val activation = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddPendingUpdateListenerAction(1u, pendingListener))
            repeat(UPDATE_LISTENER_MAILBOX_CAPACITY + 1) { index ->
                emit(
                    FlowUpdate(
                        Update.Addition(SimpleMarykModel, key, (index + 1).toULong(), values),
                        index.toLong(),
                    )
                )
            }
            emit(ActivatePendingUpdateListenerAction(1u, pendingListener, listener, completion = activation))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertIs<UpdateListenerOverflowException>(assertFailsWith { activation.await() })
    }

    @Test
    fun activeListenerProcessesOutOfOrderLowerVersionForAnotherKey() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val unrelatedKey = SimpleMarykModel.key(ByteArray(16) { 1 })
        val values = SimpleMarykModel.create { value with "value" }
        var processCount = 0
        val listener = CountingUpdateListener(
            key = key,
            values = values,
            response = UpdatesResponse(
                dataModel = SimpleMarykModel,
                updates = listOf(
                    AdditionUpdate(key, 10uL, 10uL, 0, isDeleted = false, values = values)
                ),
                dataFetchType = FetchByUpdateHistoryIndex(),
            ),
        ) {
            processCount++
        }
        val listenerRemoved = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddUpdateListenerAction(1u, listener))
            emit(Update.Addition(SimpleMarykModel, unrelatedKey, 5uL, values))
            yield()
            emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())

        assertEquals(Unit, listenerRemoved.await())
        assertEquals(1, processCount)
    }

    @Test
    fun pendingRemovalAlsoRemovesItsActivatedListener() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        var processCount = 0
        val listener = CountingUpdateListener(key, values) { processCount++ }
        val pendingListener = PendingUpdateListener(setOf(2u))
        val listenerRemoved = CompletableDeferred<Unit>()
        val registrationChanges = mutableListOf<Pair<Set<UInt>, Boolean>>()
        val flow = flow {
            emit(AddPendingUpdateListenerAction(1u, pendingListener))
            assertTrue(registrationChanges.isEmpty())
            emit(ActivatePendingUpdateListenerAction(1u, pendingListener, listener))
            emit(RemovePendingUpdateListenerAction(1u, pendingListener, listenerRemoved))
            emit(RemoveUpdateListenerAction(1u, listener))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            yield()
        }

        TestDataStore.startProcessUpdateFlow(
            flow, CompletableDeferred(),
            onActiveRegistrationChanged = { models, added -> registrationChanges += models to added },
        )

        assertEquals(Unit, listenerRemoved.await())
        assertEquals(0, processCount)
        assertEquals(listOf(setOf(1u, 2u) to true, setOf(1u, 2u) to false), registrationChanges)
    }

    @Test
    fun blockedListenerOverflowsWithoutBlockingHealthyListener() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val blockedListener = BlockingUpdateListener(key, values)
        var processCount = 0
        val healthyListener = CountingUpdateListener(key, values) {
            processCount++
        }
        val blockedAdded = CompletableDeferred<Unit>()
        val healthyAdded = CompletableDeferred<Unit>()
        val healthyRemoved = CompletableDeferred<Unit>()
        var activeRegistrations = 0
        val flow = flow {
            emit(AddUpdateListenerAction(1u, blockedListener, blockedAdded))
            emit(AddUpdateListenerAction(1u, healthyListener, healthyAdded))
            assertEquals(2, activeRegistrations)
            repeat(70) { index ->
                emit(Update.Addition(SimpleMarykModel, key, (index + 1).toULong(), values))
                yield()
            }
            assertEquals(1, activeRegistrations)
            emit(RemoveUpdateListenerAction(1u, healthyListener, healthyRemoved))
        }

        withTimeout(1.seconds) {
            TestDataStore.startProcessUpdateFlow(
                flow, CompletableDeferred(),
                onActiveRegistrationChanged = { _, added -> if (added) activeRegistrations++ else activeRegistrations-- },
            )
        }

        assertEquals(Unit, blockedAdded.await())
        assertEquals(Unit, healthyAdded.await())
        assertEquals(Unit, healthyRemoved.await())
        assertEquals(70, processCount)
        assertEquals(0, activeRegistrations)
        val error = assertFailsWith<UpdateListenerOverflowException> {
            blockedListener.getFlow().collect()
        }
        assertTrue(error.message.orEmpty().contains("could not keep up"))
    }

    @Test
    fun queuedNeutralCommitsShareOneReferencedRead() = runTest {
        val model = SimpleMarykModel
        val key = model.key(ByteArray(16))
        val values = model.create { value with "existing" }
        val listener = CountingUpdateListener(key, values)
        val pending = PendingUpdateListener()
        val readComplete = CompletableDeferred<Unit>()
        val rows = (listener.response as ValuesResponse).values
        var reads = 0
        val view = ReferencedView(listener, {
            reads++
            ReferencedViewSnapshot(rows, FlowSnapshotBoundary(32))
        }, { _, _ -> error("Identical view needs no owner read") }, { error("Identical view needs no checkpoint lookup") })
        val actions = flow {
            emit(AddPendingUpdateListenerAction(1u, pending))
            for (index in 1..32) {
                emit(FlowUpdate(Update.Change(model, key, index.toULong(), emptyList()), index.toLong()))
            }
            emit(ActivatePendingUpdateListenerAction(1u, pending, listener, refreshReferencedView = { batch, _ ->
                assertEquals(32, batch.size)
                view.refresh(batch) { error("Identical view needs no mailbox fence") }.also { readComplete.complete(Unit) }
            }))
            readComplete.await()
        }
        TestDataStore.startProcessUpdateFlow(actions, CompletableDeferred())
        assertEquals(1, reads)
    }

    @Test
    fun closingAReferencedListenerCancelsItsPendingMailboxFence() = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create { value with "value" }
        val listener = CountingUpdateListener(key, values)
        val pending = PendingUpdateListener()
        val slowListener = CountingUpdateListener(key, values)
        val slowPending = PendingUpdateListener()
        val outputFull = CompletableDeferred<Unit>()
        val slowStopped = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val fence = ReferencedViewFence(CompletableDeferred())
        val actorAcknowledged = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val actions = flow {
            emit(AddPendingUpdateListenerAction(1u, pending))
            emit(ActivatePendingUpdateListenerAction(1u, pending, listener, refreshReferencedView = { _, _ ->
                try {
                    waiting.complete(Unit)
                    fence.completion.await()
                    emptyList()
                } finally {
                    released.complete(Unit)
                }
            }))
            emit(AddPendingUpdateListenerAction(1u, slowPending))
            emit(ActivatePendingUpdateListenerAction(1u, slowPending, slowListener, refreshReferencedView = { _, _ ->
                val event = AdditionUpdate(key, 1uL, 1uL, 0, false, values)
                try {
                    repeat(64) { slowListener.publish(event) }
                    outputFull.complete(Unit)
                    slowListener.publish(event)
                    emptyList()
                } finally {
                    slowStopped.complete(Unit)
                }
            }))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            waiting.await()
            outputFull.await()
            emit(ReferencedViewFence(actorAcknowledged))
            assertTrue(actorAcknowledged.isCompleted)
            emit(RemoveAllUpdateListenersAction(closed))
            assertTrue(released.isCompleted)
            assertTrue(slowStopped.isCompleted)
            emit(fence)
        }
        withTimeout(1.seconds) { TestDataStore.startProcessUpdateFlow(actions, CompletableDeferred()) }
        assertTrue(closed.isCompleted)
        assertTrue(fence.completion.isCompleted)
    }

    @Test
    fun removalCompletesAfterListenerWorkerStops() = verifyWorkerStops()

    @Test
    fun backendGapCancelsInFlightListenerWorkBeforeAcknowledging() =
        verifyWorkerStops(UpdateStreamGapException())

    private fun verifyWorkerStops(gap: UpdateStreamGapException? = null) = runTest {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val listener = ShutdownTrackingUpdateListener(key, values)
        val listenerRemoved = CompletableDeferred<Unit>()
        var activeRegistrations = 0
        val flow = flow {
            emit(AddUpdateListenerAction(1u, listener, CompletableDeferred()))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            listener.started.await()
            if (gap == null) emit(RemoveUpdateListenerAction(1u, listener, listenerRemoved))
            else emit(FailAllUpdateListenersAction(gap, listenerRemoved))
        }

        val processor = async {
            TestDataStore.startProcessUpdateFlow(
                flow, CompletableDeferred(),
                onActiveRegistrationChanged = { _, added -> if (added) activeRegistrations++ else activeRegistrations-- },
            )
        }
        try {
            withTimeout(1.seconds) { listener.shutdownStarted.await() }
            assertFalse(listenerRemoved.isCompleted)
        } finally {
            listener.allowShutdown.complete(Unit)
        }
        processor.await()
        assertEquals(Unit, listenerRemoved.await())
        assertEquals(Unit, listener.stopped.await())
        assertEquals(0, activeRegistrations)
        if (gap != null) {
            val reported = assertFailsWith<UpdateStreamGapException> { listener.getFlow().collect() }
            assertEquals(gap.message, reported.message)
        }
    }

    private suspend fun processSingleUpdateWithListenerFailure(error: Throwable) {
        val key = SimpleMarykModel.key(ByteArray(16))
        val values = SimpleMarykModel.create {
            value with "value"
        }
        val listener = ThrowingUpdateListener(error, key, values)
        val listenerAdded = CompletableDeferred<Unit>()
        val flow = flow {
            emit(AddUpdateListenerAction(1u, listener, listenerAdded))
            emit(Update.Addition(SimpleMarykModel, key, 1uL, values))
            yield()
        }

        TestDataStore.startProcessUpdateFlow(flow, CompletableDeferred())
        // A listener-local cancellation is delivered to its collector.
        listener.getFlow().collect()
    }

    private class ThrowingUpdateListener(
        private val error: Throwable,
        key: Key<SimpleMarykModel>,
        values: Values<SimpleMarykModel>
    ) : UpdateListener<SimpleMarykModel, IsFlowRequest<SimpleMarykModel, *>>(
        request = SimpleMarykModel.get(key),
        response = ValuesResponse(
            dataModel = SimpleMarykModel,
            values = listOf(
                ValuesWithMetaData(
                    key = key,
                    values = values,
                    firstVersion = 0uL,
                    lastVersion = 0uL,
                    isDeleted = false
                )
            )
        )
    ) {
        override suspend fun process(
            update: Update<SimpleMarykModel>,
            dataStore: IsDataStore
        ) {
            throw error
        }

        override fun addValues(key: Key<SimpleMarykModel>, values: Values<SimpleMarykModel>) = null

        override suspend fun changeOrder(
            change: Update.Change<SimpleMarykModel>,
            changedHandler: suspend (Int?, Boolean) -> Unit
        ) = Unit
    }

    private class CountingUpdateListener(
        key: Key<SimpleMarykModel>,
        values: Values<SimpleMarykModel>,
        response: IsDataResponse<SimpleMarykModel> = ValuesResponse(
            dataModel = SimpleMarykModel,
            values = listOf(
                ValuesWithMetaData(
                    key = key,
                    values = values,
                    firstVersion = 0uL,
                    lastVersion = 0uL,
                    isDeleted = false
                )
            )
        ),
        private val onProcess: () -> Unit = {},
    ) : UpdateListener<SimpleMarykModel, IsFlowRequest<SimpleMarykModel, *>>(
        request = SimpleMarykModel.get(key),
        response = response,
    ) {
        override suspend fun process(
            update: Update<SimpleMarykModel>,
            dataStore: IsDataStore
        ) {
            onProcess()
        }

        override fun addValues(key: Key<SimpleMarykModel>, values: Values<SimpleMarykModel>) = null

        override suspend fun changeOrder(
            change: Update.Change<SimpleMarykModel>,
            changedHandler: suspend (Int?, Boolean) -> Unit
        ) = Unit
    }

    private class BlockingUpdateListener(
        key: Key<SimpleMarykModel>,
        values: Values<SimpleMarykModel>
    ) : UpdateListener<SimpleMarykModel, IsFlowRequest<SimpleMarykModel, *>>(
        request = SimpleMarykModel.get(key),
        response = ValuesResponse(
            dataModel = SimpleMarykModel,
            values = listOf(
                ValuesWithMetaData(
                    key = key,
                    values = values,
                    firstVersion = 0uL,
                    lastVersion = 0uL,
                    isDeleted = false
                )
            )
        )
    ) {
        private val neverComplete = CompletableDeferred<Unit>()

        override suspend fun process(
            update: Update<SimpleMarykModel>,
            dataStore: IsDataStore
        ) {
            neverComplete.await()
        }

        override fun addValues(key: Key<SimpleMarykModel>, values: Values<SimpleMarykModel>) = null

        override suspend fun changeOrder(
            change: Update.Change<SimpleMarykModel>,
            changedHandler: suspend (Int?, Boolean) -> Unit
        ) = Unit
    }

    private class ShutdownTrackingUpdateListener(
        key: Key<SimpleMarykModel>,
        values: Values<SimpleMarykModel>
    ) : UpdateListener<SimpleMarykModel, IsFlowRequest<SimpleMarykModel, *>>(
        request = SimpleMarykModel.get(key),
        response = ValuesResponse(
            dataModel = SimpleMarykModel,
            values = listOf(
                ValuesWithMetaData(
                    key = key,
                    values = values,
                    firstVersion = 0uL,
                    lastVersion = 0uL,
                    isDeleted = false
                )
            )
        )
    ) {
        val started = CompletableDeferred<Unit>()
        val shutdownStarted = CompletableDeferred<Unit>()
        val allowShutdown = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()

        override suspend fun process(
            update: Update<SimpleMarykModel>,
            dataStore: IsDataStore
        ) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                shutdownStarted.complete(Unit)
                withContext(NonCancellable) {
                    allowShutdown.await()
                }
                stopped.complete(Unit)
            }
        }

        override fun addValues(key: Key<SimpleMarykModel>, values: Values<SimpleMarykModel>) = null

        override suspend fun changeOrder(
            change: Update.Change<SimpleMarykModel>,
            changedHandler: suspend (Int?, Boolean) -> Unit
        ) = Unit
    }

    internal object TestDataStore : IsDataStore {
        override val dataModelsById = mapOf(1u to SimpleMarykModel)
        override val dataModelIdsByString = mapOf(SimpleMarykModel.Meta.name to 1u)
        override val keepAllVersions = false
        override val keepUpdateHistoryIndex = false
        override val supportsFuzzyQualifierFiltering = false
        override val supportsSubReferenceFiltering = false

        override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
            request: RQ
        ): RP = error("Unexpected execute")

        override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
            request: RQ
        ): Flow<IsUpdateResponse<DM>> = error("Unexpected executeFlow")

        override suspend fun <DM : IsRootDataModel> processUpdate(
            updateResponse: UpdateResponse<DM>
        ): ProcessResponse<DM> = error("Unexpected processUpdate")

        override suspend fun close() = Unit

        override suspend fun closeAllListeners() = Unit
    }
}
