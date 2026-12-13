package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.protobuf.WriteCache
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.createRequestContext
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.encodedRequestSize
import maryk.test.models.SimpleMarykModel

class EncodedRequestSizeTest {
    private val model = SimpleMarykModel

    @Test
    fun measuresBothEnvelopesAndRejectsWithoutPublishing() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val added = store.execute(model.add(model.create { value with "ha-before" })).statuses.single() as AddSuccess<SimpleMarykModel>
            fun guarded(length: Int, id: String) = AtomicRequest(
                id, listOf(model.change(added.key.change(Change(model.ref { value } with "ha" + "x".repeat(length))))),
                listOf(model.change(added.key.change(lastVersion = added.version))),
            )
            val limit = store.encodedRequestSize(guarded(1, "test")).maxRequestBytes
            val wide = store.encodedRequestSize(guarded(limit, "test"))
            val over = guarded(2 * limit - wide.transactionBytes + 1, "over")
            val size = store.encodedRequestSize(over)
            assertFalse(size.fits)
            assertTrue(size.requestBytes <= limit)
            assertEquals(limit + 1, size.transactionBytes)
            val rejected = store.executeAtomic(over)
            assertEquals(AtomicStatus.Rejected, rejected.status)
            assertEquals("requestBytes", rejected.failure?.limit)
            assertEquals(size.transactionBytes.toULong(), rejected.failure?.actual)
            assertEquals(added.version, store.execute(model.get(added.key)).values.single().lastVersion)
            val exact = guarded(2 * limit - wide.transactionBytes, "fits")
            assertTrue(store.encodedRequestSize(exact).fits)
            assertEquals(AtomicStatus.Committed, store.executeAtomic(exact).status)
        } finally {
            store.close()
        }
    }

    @Test
    fun stagedSizeMatchesTheSubmittedJournalAcrossRollbacksAndLengthBoundaries() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val sent = mutableListOf<TransactionRequest>()
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    sent.add(request)
                    return store.executeTransaction(request)
                }
            }
            val tx = backend.beginTransaction()
            for (size in listOf(1, 120, 127, 128, 16383, 16384)) {
                val next = model.add(model.create { value with "ha" + "é".repeat(size) })
                val proposed = tx.encodedRequestSize(listOf(next))
                tx.stage(next)
                assertEquals(proposed, tx.encodedRequestSize())
                val saved = tx.savepoint()
                tx.stage(model.add(model.create { value with "ha-discard" }))
                assertTrue(tx.encodedRequestSize().requestBytes > proposed.requestBytes)
                tx.rollbackTo(saved)
                assertEquals(proposed, tx.encodedRequestSize())
            }
            assertEquals(1, sent.size)
            val measured = tx.encodedRequestSize()
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(2, sent.size)
            assertEquals(backend.encodedRequestSize(sent.last()), measured)
        } finally {
            store.close()
        }
    }

    @Test
    fun sizingDoesNotSubmitOrStageAndTracksPreviewCommitAndSavepoints() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val sent = mutableListOf<TransactionRequest>()
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    sent.add(request)
                    return store.executeTransaction(request)
                }
            }
            val tx = backend.beginTransaction()
            val empty = tx.encodedRequestSize()
            val mark = tx.savepoint()
            val first = model.add(model.create { value with "ha-é" })
            val proposed = tx.encodedRequestSize(listOf(first))
            assertEquals(0, tx.operationCount)
            assertEquals(1, sent.size)
            tx.stage(first)
            assertEquals(proposed, tx.encodedRequestSize())
            val read = model.scan(allowTableScan = true)
            val preview = tx.encodedRequestSize(listOf(read), commit = false)
            tx.execute(read)
            assertEquals(preview, backend.encodedRequestSize(sent.last()))
            tx.rollbackTo(mark)
            assertEquals(empty, tx.encodedRequestSize())
            val value = model.create { this.value with "ha-second" }
            val key = model.key(value)
            tx.stage(model.add(key to value))
            val atomic = AtomicRequest("inner", model.change(key.change(
                Change(model.ref { this.value } with "ha-final"), lastVersion = tx.stagingVersion + 1uL,
            )))
            val projected = tx.encodedRequestSize(atomic)
            assertEquals(1, tx.operationCount)
            tx.executeAtomic(atomic)
            assertEquals(projected, tx.encodedRequestSize())
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            val commit = sent.last()
            val context = model.createRequestContext()
            val cache = WriteCache()
            TransactionRequest.Serializer.calculateObjectProtoBufLength(commit, cache, context)
            var bytes = 0
            TransactionRequest.Serializer.writeObjectProtoBuf(commit, cache, { bytes++ }, context)
            assertEquals(bytes, projected.requestBytes)
            assertEquals("ha-final", store.execute(model.get(key)).values.single().values { this.value })
        } finally {
            store.close()
        }
    }
}
