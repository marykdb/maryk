package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionCancellationException
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.WriteStreamOptions
import maryk.datastore.shared.WriteStreamResult
import maryk.datastore.shared.encodedRequestSize
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.transaction
import maryk.datastore.shared.transactionCapabilities
import maryk.datastore.shared.writeStream
import maryk.test.models.SimpleMarykModel

class WriteStreamFailureTest {
    private val options = WriteStreamOptions(maxItems = 4, maxBufferDuration = Duration.INFINITE)
    private fun add(value: String = "ha-stream") = SimpleMarykModel.add(SimpleMarykModel.create {
        this.value with value
    })

    private fun withStore(block: suspend (IsDataStore) -> Unit) = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        try { block(store) } finally { store.close() }
    }

    private fun IsDataStore.intercept(commit: suspend (TransactionRequest) -> TransactionResponse): IsDataStore {
        val delegate = this
        return object : IsDataStore by delegate, AtomicDataStore by (delegate as AtomicDataStore), TransactionalDataStore {
            override val transactionCapabilities = delegate.transactionCapabilities
            override suspend fun executeTransaction(request: TransactionRequest) =
                if (request.commit) commit(request) else delegate.executeTransaction(request)
        }
    }

    @Test
    fun onlyIndependentWritesSkipTheOpening() = withStore { store ->
        val calls = mutableListOf<TransactionRequest>()
        val writer = object : IsDataStore by store, AtomicDataStore by (store as AtomicDataStore), TransactionalDataStore {
            override val transactionCapabilities = store.transactionCapabilities
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                calls += request
                return store.executeTransaction(request)
            }
        }
        val model = SimpleMarykModel
        val row = add().objects.single()
        val key = model.key(row)
        val first = writer.writeStream(flowOf(model.add(key to row), add()), options)
        assertIs<WriteStreamResult.Completed>(first)
        val direct = calls.single()
        assertTrue(direct.commit && direct.initialStateChecks)
        assertEquals(null, direct.expectedRevision)
        assertEquals(store.encodedRequestSize(direct).requestBytes.toLong(), first.progress.committedBytes)
        calls.clear()
        val ref = model.ref { value }
        val guarded = model.change(key.change(Check(ref with "ha-stream"), Change(ref with "ha-guarded")))
        assertIs<WriteStreamResult.Completed>(writer.writeStream(flowOf(guarded, add()), options))
        assertEquals(listOf(false, true), calls.map { it.commit })
        assertTrue(calls.none { it.initialStateChecks })
        calls.clear()
        val second = model.key(row)
        val repeated = writer.writeStream(flowOf(model.add(second to row), model.delete(second)), options)
        assertIs<WriteStreamResult.Completed>(repeated)
        assertEquals(listOf(false, true), calls.map { it.commit })
        assertTrue(calls.none { it.initialStateChecks })
        calls.clear()
        assertIs<WriteStreamResult.Completed>(writer.writeStream(flowOf(model.add(row, row)), options))
        assertIs<WriteStreamResult.Completed>(writer.writeStream(flowOf(model.delete(key, hardDelete = true)), options))
        assertEquals(listOf(false, true, false, true), calls.map { it.commit })
        assertTrue(calls.none { it.initialStateChecks })
    }

    @Test
    fun retryReusesGeneratedKeyAndCollectsOnce() = withStore { store ->
        var collections = 0
        val attempts = mutableListOf<TransactionRequest>()
        val writer = store.intercept {
            attempts += it
            if (attempts.size == 1) TransactionResponse(TransactionStatus.Aborted,
                failure = AtomicFailure(AtomicFailureCode.Conflict))
            else store.executeTransaction(it)
        }
        val result = writer.writeStream(flow { collections++; emit(add()) }, options)
        assertIs<WriteStreamResult.Completed>(result)
        assertEquals(1, collections)
        assertEquals(1L, result.progress.retries)
        assertEquals(2, attempts.size)
        assertTrue(attempts.all { it.initialStateChecks })
        assertEquals(2, attempts.map { it.transactionId }.distinct().size)
        assertEquals(1, attempts.map { (it.requests.single() as AddRequest<*>).keysForObjects!!.single() }.distinct().size)
    }

    @Test
    fun splitOnlyRejectedGroupsAndStopAtOversizedSingle() = withStore { store ->
        val sizes = mutableListOf<Int>()
        val writer = store.intercept {
            sizes += it.requests.size
            if (it.requests.size > 2 || sizes.size >= 3) TransactionResponse(TransactionStatus.Aborted,
                failure = AtomicFailure(AtomicFailureCode.LimitExceeded, "responseBytes"))
            else store.executeTransaction(it)
        }
        val result = writer.writeStream(List(8) { add() }.asFlow(), options)
        assertIs<WriteStreamResult.Failed>(result)
        assertEquals(listOf(4, 2, 2, 1), sizes)
        assertEquals(2L, result.failedItem)
        assertEquals(2L, result.progress.committedItems)
        assertEquals(2, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
    }

    @Test
    fun lostReceiptOnlyReplaysOriginalCommit() = withStore { store ->
        val ids = mutableListOf<String>()
        val writer = store.intercept {
            ids += it.transactionId
            val response = store.executeTransaction(it)
            if (ids.size <= 2) TransactionResponse(TransactionStatus.OutcomeUnknown) else response
        }
        val result = writer.writeStream(List(6) { add() }.asFlow(), options)
        assertIs<WriteStreamResult.OutcomeUnknown>(result)
        assertEquals(0L, result.progress.committedItems)
        assertEquals(4, result.batchSize)
        assertEquals(2, ids.size)
        assertEquals(TransactionStatus.Committed, result.transaction.resolveCommit().status)
        assertEquals(1, ids.distinct().size)
        assertEquals(4, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
    }

    @Test
    fun idleSourceFlushesBeforeCompletion() = withStore { store ->
        val first = CompletableDeferred<Unit>()
        val result = store.writeStream(flow {
            emit(add())
            first.await()
            emit(add())
        }, options.copy(maxBufferDuration = 10.milliseconds)) { first.complete(Unit) }
        assertIs<WriteStreamResult.Completed>(result)
        assertEquals(2L, result.progress.committedBatches)
    }

    @Test
    fun observerAndSourceFailuresPreserveConfirmedPrefix() = withStore { store ->
        val observer = store.writeStream(List(9) { add() }.asFlow(), options) { error("observer") }
        assertIs<WriteStreamResult.Failed>(observer)
        assertEquals("observer", observer.cause?.message)
        assertEquals(4L, observer.progress.committedItems)
        val source = store.writeStream(flow { repeat(5) { emit(add()) }; error("source") }, options)
        assertIs<WriteStreamResult.Failed>(source)
        assertEquals("source", source.cause?.message)
        assertEquals(null, source.failedItem)
        assertEquals(4L, source.progress.committedItems)
        assertEquals(8, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
    }

    @Test
    fun cancellationKeepsCommitHandle() = withStore { store ->
        var first = true
        val writer = store.intercept {
            val reply = store.executeTransaction(it)
            if (first) {
                first = false
                throw CancellationException("after commit")
            }
            reply
        }
        val error = assertFailsWith<TransactionCancellationException> { writer.writeStream(flowOf(add())) }
        assertEquals(TransactionStatus.Committed, error.transaction.resolveCommit().status)
        assertFailsWith<CancellationException> { store.writeStream(flow { emit(add()); throw CancellationException() }, options) }
    }

    @Test
    fun automaticResolutionPublishesOnceAndUsesExactBytes() = withStore { store ->
        var first = true
        var bytes = 0
        val writer = store.intercept {
            bytes = store.encodedRequestSize(it).requestBytes
            val reply = store.executeTransaction(it)
            if (first) {
                first = false
                TransactionResponse(TransactionStatus.OutcomeUnknown)
            } else reply
        }
        var callbacks = 0
        val result = writer.writeStream(flowOf(add(), add()), options) { callbacks++ }
        assertIs<WriteStreamResult.Completed>(result)
        assertEquals(1, callbacks)
        assertEquals(bytes.toLong(), result.progress.committedBytes)
        assertEquals(2, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
    }

    @Test
    fun rejectedConflictStopsAfterThreeAttemptsWithBoundedDemand() = withStore { store ->
        var calls = 0
        var emitted = 0
        val writer = store.intercept {
            calls++
            TransactionResponse(TransactionStatus.Aborted, failure = AtomicFailure(AtomicFailureCode.Conflict))
        }
        val result = writer.writeStream(flow { while (true) { emitted++; emit(add()) } }, options)
        assertIs<WriteStreamResult.Failed>(result)
        assertEquals(3, calls)
        assertEquals(2L, result.progress.retries)
        assertTrue(emitted in 4..5)
        assertEquals(0L, result.progress.committedItems)
    }

    @Test
    fun byteTargetAndOperationLimitBoundGroups() = withStore { store ->
        val sizes = mutableListOf<Int>()
        val delegate = store.intercept {
            sizes += it.requests.size
            store.executeTransaction(it)
        }
        val writer = object : IsDataStore by delegate, AtomicDataStore by (delegate as AtomicDataStore), TransactionalDataStore {
            override val transactionCapabilities = requireNotNull(delegate.transactionCapabilities).copy(maxOperations = 2u)
            override suspend fun executeTransaction(request: TransactionRequest) = delegate.executeTransaction(request)
        }
        val large = add("ha" + "x".repeat(400_000))
        val result = writer.writeStream(flowOf(large, large, add(), add(), add()), options)
        assertIs<WriteStreamResult.Completed>(result)
        assertEquals(listOf(1, 2, 2), sizes)
    }

    @Test
    fun emptyUnsupportedNestedAndLargeInputs() = withStore { store ->
        assertEquals(0L, store.writeStream(emptyFlow()).progress.committedItems)
        val legacy = object : IsDataStore by store {}
        assertIs<WriteStreamResult.Failed>(legacy.writeStream(flow { error("do not collect") }))
        store.transaction {
            assertFailsWith<IllegalStateException> { store.writeStream(flowOf(add())) }
        }
        assertIs<WriteStreamResult.Failed>(store.writeStream(flowOf(SimpleMarykModel.scan(allowTableScan = true))))
        val tooBig = store.writeStream(flowOf(add("ha" + "x".repeat(1_048_576))))
        assertIs<WriteStreamResult.Failed>(tooBig)
        assertEquals(0L, tooBig.failedItem)
        assertEquals("requestBytes", tooBig.failure?.limit)
        assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
    }
}
