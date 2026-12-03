package maryk.datastore.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.test.models.SimpleMarykModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DirectReadAdmissionTest {
    @Test
    fun ordinaryReadsInvokeBoundaryHookWithTheSnapshotHeld() = runTest {
        val store = DirectReadTestStore()
        try {
            store.execute(pointRead)
            assertTrue(store.boundaryKind.isCompleted)
            assertEquals(false to false, store.boundaryKind.await())
            assertTrue(store.directSnapshotClosed.isCompleted)
        } finally {
            store.close()
        }
    }

    @Test
    fun earlierQueuedWritesStayAheadOfReadsAfterWriterCancellation() = runTest {
        withContext(Dispatchers.Default) {
            val store = DirectReadTestStore(independentReadSnapshotsReady = false)
            try {
                store.execute(SimpleMarykModel.scan())
                val first = async { store.execute(addRequest) }
                withTimeout(2.seconds) { store.firstMutationStarted.await() }
                val queued = async(start = CoroutineStart.UNDISPATCHED) { store.execute(addRequest) }
                queued.cancelAndJoin()
                val read = async(start = CoroutineStart.UNDISPATCHED) { store.execute(pointRead) }
                assertFalse(read.isCompleted)
                store.releaseFirstMutation.complete(Unit)
                assertEquals(2uL, withTimeout(2.seconds) { read.await() }.values.single().lastVersion)
                first.await()
            } finally {
                store.releaseFirstMutation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun queuedReadsDoNotBlockWriterWhenOnlyReadPermitIsHeld() = runTest {
        withContext(Dispatchers.Default) {
            val release = CountDownLatch(1)
            val store = DirectReadTestStore(release)
            try {
                val held = async { store.execute(pointRead) }
                withTimeout(2.seconds) { store.directReadStarted.await() }
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { store.execute(pointRead) }
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { store.execute(pointRead) }
                cancelled.cancelAndJoin()
                val write = async { store.execute(addRequest) }
                withTimeout(2.seconds) { store.firstMutationStarted.await() }
                store.releaseFirstMutation.complete(Unit)
                withTimeout(2.seconds) { write.await() }
                release.countDown()
                assertEquals(0uL, held.await().values.single().lastVersion)
                assertEquals(1uL, waiter.await().values.single().lastVersion)
            } finally {
                release.countDown()
                store.releaseFirstMutation.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun readWaitsUntilIndexRepairPublishesItsFinalState() = runTest {
        withContext(Dispatchers.Default) {
            val store = DirectReadTestStore()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                val repair = async { store.repair(entered, release) }
                withTimeout(2.seconds) { entered.await() }
                val read = async(start = CoroutineStart.UNDISPATCHED) { store.execute(pointRead) }
                assertNull(withTimeoutOrNull(100.milliseconds) { read.await() })
                release.complete(Unit)
                repair.await()
                assertEquals(2uL, read.await().values.single().lastVersion)
            } finally {
                release.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun verificationLeavesCommittedRowsReadable() = runTest {
        withContext(Dispatchers.Default) {
            val store = DirectReadTestStore()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                val verification = async {
                    store.checkIndex {
                        entered.complete(Unit)
                        release.await()
                    }
                }
                withTimeout(2.seconds) {
                    entered.await()
                    assertEquals(0uL, store.execute(pointRead).values.single().lastVersion)
                }
                release.complete(Unit)
                verification.await()
            } finally {
                release.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun closeWaitsForSnapshotReleaseAfterDirectReadCallerCancels() = runTest {
        withContext(Dispatchers.Default) {
            val releaseRead = CountDownLatch(1)
            val externalJob = Job()
            val store = DirectReadTestStore(releaseRead, workerContext = Dispatchers.IO + externalJob)
            try {
                val read = async { store.execute(pointRead) }
                withTimeout(2.seconds) { store.directReadStarted.await() }
                read.cancel()
                val close = async(start = CoroutineStart.UNDISPATCHED) { store.close() }
                withTimeout(2.seconds) { store.actorStopped.await() }
                assertNull(withTimeoutOrNull(100.milliseconds) { close.await() })
                assertFalse(store.directSnapshotClosed.isCompleted)
                assertFailsWith<StorageException> { store.execute(pointRead) }
                releaseRead.countDown()
                withTimeout(2.seconds) { close.await() }
                assertTrue(store.directSnapshotClosed.isCompleted)
                read.join()
            } finally {
                releaseRead.countDown()
                store.close()
                externalJob.cancel()
            }
        }
    }
}

private val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize))
private val pointRead = SimpleMarykModel.get(key)
private val values = SimpleMarykModel.create { value with "haha" }
private val addRequest = SimpleMarykModel.add(values)

private class DirectReadTestStore(
    private val releaseDirectRead: CountDownLatch? = null,
    override val independentReadSnapshotsReady: Boolean = true,
    workerContext: CoroutineContext = Dispatchers.IO,
) : AbstractDataStore(
    dataModelsById = mapOf(1u to SimpleMarykModel),
    coroutineContext = Dispatchers.Default,
    readWorkerCoroutineContext = workerContext,
) {
    override val keepAllVersions = false
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = false
    override val supportsSubReferenceFiltering = false

    val firstMutationStarted = CompletableDeferred<Unit>()
    val releaseFirstMutation = CompletableDeferred<Unit>()
    val directReadStarted = CompletableDeferred<Unit>()
    val directSnapshotClosed = CompletableDeferred<Unit>()
    val boundaryKind = CompletableDeferred<Pair<Boolean, Boolean>>()
    val actorStopped = CompletableDeferred<Unit>()
    @Volatile private var revision = 0uL

    private class Snapshot(val revision: ULong, val release: () -> Unit = {}) : AutoCloseable {
        override fun close() = release()
    }

    init {
        startFlows()
    }

    suspend fun checkIndex(block: suspend () -> Unit) = executeIndexMaintenance(1u, repair = false) { block() }

    override suspend fun onBeforeReadBoundary(isFlowSnapshot: Boolean) {
        boundaryKind.complete(isFlowSnapshot to directSnapshotClosed.isCompleted)
    }

    suspend fun repair(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) =
        executeIndexMaintenance(1u) {
            revision = 1uL
            entered.complete(Unit)
            release.await()
            revision = 2uL
        }

    override fun startFlows() {
        super.startFlows()
        launch {
            storeActorHasStarted.complete(Unit)
            try {
                processStoreActions(
                    createReadContext = { Snapshot(revision) { directSnapshotClosed.complete(Unit) } },
                    closeReadContext = Snapshot::close,
                ) { action, context ->
                    if (action.request is AddRequest<*>) {
                        if (revision == 0uL) {
                            firstMutationStarted.complete(Unit)
                            releaseFirstMutation.await()
                        }
                        revision++
                        @Suppress("UNCHECKED_CAST")
                        (action.response as CompletableDeferred<IsResponse>).complete(AddResponse(SimpleMarykModel, emptyList()))
                    } else {
                        if (action.request is GetRequest<*>) {
                            directReadStarted.complete(Unit)
                            releaseDirectRead?.let { check(it.await(5, TimeUnit.SECONDS)) }
                        }
                        respondToRead(action, requireNotNull(context))
                    }
                }
            } finally {
                actorStopped.complete(Unit)
            }
        }
    }

    private fun respondToRead(action: StoreAction<*, *, *>, context: Snapshot) {
        @Suppress("UNCHECKED_CAST")
        (action.response as CompletableDeferred<IsResponse>).complete(
            ValuesResponse(
                SimpleMarykModel,
                listOf(ValuesWithMetaData(key, values, isDeleted = false, firstVersion = 0uL, lastVersion = context.revision)),
            )
        )
    }
}
