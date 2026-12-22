package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.WriteStreamOptions
import maryk.datastore.shared.WriteStreamResult
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.receiptStorageStatistics
import maryk.datastore.shared.transactionCapabilities
import maryk.datastore.shared.writeStream
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel

suspend fun runWriteStreamContract(store: IsDataStore) {
    val model = SimpleMarykModel
    val options = WriteStreamOptions(maxItems = 2, maxBufferDuration = Duration.INFINITE)
    fun row(n: Int) = model.create { value with "ha-stream-$n" }
    suspend fun count() = store.execute(model.scan(allowTableScan = true)).values.size
    val progress = mutableListOf<Long>()
    val before = store.receiptStorageStatistics()
    val result = store.writeStream((1..5).map { model.add(row(it)) }.asFlow(), options) {
        assertEquals(null, currentTransaction(store))
        assertEquals(it.committedItems.toInt(), count())
        progress += it.committedItems
    }
    assertIs<WriteStreamResult.Completed>(result)
    assertEquals(listOf(2L, 4L, 5L), progress)
    assertTrue(result.progress.committedBytes > 0)
    if (before != null) {
        val totals = requireNotNull(store.receiptStorageStatistics())
        assertEquals(3L, totals.receiptCount - before.receiptCount)
        assertEquals(3L, totals.compactCount - before.compactCount)
        assertTrue(totals.keyBytes > before.keyBytes && totals.valueBytes > before.valueBytes)
    }

    val key = model.key(row(6))
    val ref = model.ref { value }
    val mixed = store.writeStream(flowOf(
        model.add(key to row(6)), model.change(key.change(Change(ref with "ha-updated"))), model.delete(key)
    ), options)
    assertIs<WriteStreamResult.Completed>(mixed)
    assertTrue(store.execute(model.get(key)).values.isEmpty())

    val duplicate = model.add(model.key(row(7)) to row(7))
    val failed = store.writeStream(flowOf(model.add(row(8)), duplicate, model.add(row(9)), duplicate), options)
    assertIs<WriteStreamResult.Failed>(failed)
    assertEquals(2L, failed.batchStart)
    assertEquals(3L, failed.failedItem)
    assertEquals(7, count())

    val small = store.writeStream(flowOf(model.add(row(10), row(11)), model.add(row(12))),
        WriteStreamOptions(targetBytes = 1))
    assertIs<WriteStreamResult.Completed>(small)
    assertEquals(2L, small.progress.committedBatches)
    assertEquals(10, count())

    // Lose the original acknowledgement and the first resolution. A later replay
    // must return the old receipt even after the underlying row has been removed.
    val submitted = mutableListOf<TransactionRequest>()
    val intercept = object : IsDataStore by store, AtomicDataStore by (store as AtomicDataStore), TransactionalDataStore {
        override val transactionCapabilities = store.transactionCapabilities
        override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
            submitted += request
            val reply = store.executeTransaction(request)
            assertEquals(TransactionStatus.Committed, reply.status)
            return if (submitted.size <= 2) TransactionResponse(TransactionStatus.OutcomeUnknown) else reply
        }
    }
    val recoveredKey = model.key(row(13))
    val unknown = intercept.writeStream(flowOf(model.add(recoveredKey to row(13))), options)
    assertIs<WriteStreamResult.OutcomeUnknown>(unknown)
    assertEquals(2, submitted.size)
    assertEquals(0L, unknown.progress.committedItems)
    assertEquals(11, count())
    val retained = store.receiptStorageStatistics()
    if (retained != null) {
        // Nine publications cross the IndexedDB page boundary. Neither the rejected
        // duplicate nor the first replay may increment the retained count.
        assertEquals(9L, retained.receiptCount - requireNotNull(before).receiptCount)
        assertEquals(9L, retained.compactCount - before.compactCount)
    }
    store.execute(model.delete(recoveredKey, hardDelete = true))
    assertEquals(10, count())
    assertEquals(TransactionStatus.Committed, unknown.transaction.resolveCommit().status)
    assertEquals(retained, store.receiptStorageStatistics())
    assertEquals(3, submitted.size)
    assertTrue(submitted.all { it.initialStateChecks && it === submitted.first() })
    assertEquals(10, count())
    verifyMixedReceiptRecovery(store)
}

private suspend fun verifyMixedReceiptRecovery(store: IsDataStore) {
    val model = SimpleMarykModel
    val ref = model.ref { value }
    val row = model.create { value with "ha-original" }
    val keys = List(2) { model.key(row) }
    val before = store.receiptStorageStatistics()
    val mixed = TransactionRequest("mixed-reads", listOf(
        model.get(keys.first()),
        model.add(*keys.map { it to row }.toTypedArray()),
        model.scan(allowTableScan = true),
        model.change(*keys.map { it.change(Check(ref with "ha-original"), Change(ref with "ha-edited")) }.toTypedArray()),
        model.get(keys.last()),
        model.delete(*keys.toTypedArray(), hardDelete = true),
        model.get(keys.first())
    ), commit = true)
    val committed = store.executeTransaction(mixed)
    assertEquals(TransactionStatus.Committed, committed.status, committed.toString())
    assertEquals(3, committed.responses.size)
    val after = store.receiptStorageStatistics()
    if (before != null) assertEquals(before.compactCount + 1, requireNotNull(after).compactCount)
    store.execute(model.add(keys.first() to row))
    assertEquals(committed, store.executeTransaction(mixed))
    assertEquals(keys.first(), store.execute(model.get(keys.first())).values.single().key)
    assertEquals(after, store.receiptStorageStatistics())

    // One old clock forces the whole transaction to keep its original statuses.
    val noop = TransactionRequest("mixed-noop", listOf(
        model.change(keys.first().change(Change(ref with "ha-original"))),
        model.change(keys.first().change(Change(ref with "ha-again")))
    ), commit = true)
    val unchanged = store.executeTransaction(noop)
    assertEquals(TransactionStatus.Committed, unchanged.status)
    assertEquals(unchanged, store.executeTransaction(noop))

    val person = Person.create { firstName with "Test"; surname with "Original" }
    val key = Person.key(person)
    store.execute(Person.add(key to person))
    val surname = Person.ref { surname }
    val indexed = TransactionRequest("indexed", listOf(
        Person.change(key.change(Change(surname with "Revised")))
    ), commit = true, initialStateChecks = true)
    val changed = store.executeTransaction(indexed)
    val reply = assertIs<ChangeResponse<*>>(changed.responses.single())
    val status = assertIs<ChangeSuccess<*>>(reply.statuses.single())
    assertIs<IndexChange>(requireNotNull(status.changes).single())
    assertEquals(key, store.execute(Person.scan(where = Equals(surname with "Revised"), allowTableScan = true)).values.single().key)
    assertTrue(store.execute(Person.scan(where = Equals(surname with "Original"), allowTableScan = true)).values.isEmpty())
    store.execute(Person.delete(key, hardDelete = true))
    assertEquals(changed, store.executeTransaction(indexed))
    if (after != null) {
        val totals = requireNotNull(store.receiptStorageStatistics())
        assertEquals(after.receiptCount + 2, totals.receiptCount)
        assertEquals(after.compactCount, totals.compactCount)
    }
}
