package maryk.datastore.rocksdb

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.models.key
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.datastore.test.runAtomicDataStoreTests
import maryk.datastore.test.createAtomicReceiptForReopen
import maryk.datastore.test.createTransactionReceiptForReopen
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.executeAtomic
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertIs
import maryk.datastore.shared.supportsAtomicRequests
import kotlin.test.assertTrue
import kotlin.test.Test
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.test.models.TestMarykModel
import maryk.test.models.SimpleMarykModel

class AtomicRequestTest {
    @Test
    fun incompleteGeneratedReceiptAfterReopenCannotReapplyTheWrite() = runTest {
        val model = TestMarykModel
        val models = mapOf(1u to model)
        val folder = createTestDBFolder("damaged-generated-receipt")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = models)
        var store = open()
        try {
            val values = model.create {
                string with "ha generated receipt"
                int with 1
                uint with 2u
                double with 1.0
                dateTime with LocalDateTime(2026, 10, 11, 0, 0)
                bool with false
                incMap with mapOf(1u to "original")
            }
            val key = model.key(values)
            assertIs<AddSuccess<TestMarykModel>>(store.execute(model.add(key to values)).statuses.single())
            val map = model.ref { incMap }
            val request = TransactionRequest("damaged-generated-receipt", listOf(model.change(key.change(
                IncMapChange(map.change(addValues = listOf("committed"))),
            ))), commit = true)
            val result = store.executeTransaction(request)
            assertEquals(TransactionStatus.Committed, result.status)
            val recorded = store.execute(model.get(key)).values.single()
            assertEquals(mapOf(1u to "original", 2u to "committed"), recorded.values[map])
            val receiptKey = TransactionReceiptPrefix + request.transactionId.encodeToByteArray()
            val valid = requireNotNull(store.db.get(store.transactionMetadataHandle, receiptKey))
            val codec = AtomicReceiptCodec(models)
            val incomplete = result.copy(responses = listOf(ChangeResponse(model,
                listOf(ChangeSuccess(requireNotNull(result.version), null)),
            )))
            val damaged = codec.transactionReceipt(codec.transactionFingerprint(request), incomplete)
            store.db.put(store.transactionMetadataHandle, receiptKey, damaged)
            store.close()
            store = open()

            val unresolved = store.executeTransaction(request)
            assertEquals(TransactionStatus.OutcomeUnknown, unresolved.status)
            assertContains(unresolved.message.orEmpty(), "Stored transaction receipt")
            assertEquals(recorded, store.execute(model.get(key)).values.single())
            store.db.put(store.transactionMetadataHandle, receiptKey, valid)
            assertEquals(result, store.executeTransaction(request))
            assertEquals(recorded, store.execute(model.get(key)).values.single())
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun sharedAtomicContract() = runTest {
        val folder = createTestDBFolder("atomic")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try { assertTrue(store.supportsAtomicRequests); runAtomicDataStoreTests(store); runTransactionDataStoreTests(store) } finally { store.close(); deleteFolder(folder) }
    }
    @Test
    fun compactWritesAndLegacyReceiptsReplayAcrossReopens() = runTest {
        val folder = createTestDBFolder("mixed-receipts")
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        suspend fun reopenStore() = RocksDBDataStore.open(relativePath = folder, dataModelsById = models)
        var store = reopenStore()
        fun stored(id: String) = requireNotNull(store.db.get(
            store.transactionMetadataHandle, TransactionReceiptPrefix + id.encodeToByteArray(),
        ))
        fun request(id: String): TransactionRequest {
            val value = model.create { value with "ha-mixed" }
            return TransactionRequest(id, listOf(model.add(model.key(value) to value)), commit = true, initialStateChecks = true)
        }
        try {
            val first = request("compatible")
            val full = store.executeTransaction(first)
            assertEquals(TransactionStatus.Committed, full.status)
            assertEquals(4, stored(first.transactionId)[5].toInt())
            // Seed a full receipt as written by an older installation.
            val codec = AtomicReceiptCodec(models)
            store.db.put(
                store.transactionMetadataHandle, TransactionReceiptPrefix + first.transactionId.encodeToByteArray(),
                codec.transactionReceipt(codec.transactionFingerprint(first), full)
            )
            assertEquals(2, stored(first.transactionId)[5].toInt())
            store.close()
            store = RocksDBDataStore.open(relativePath = folder, dataModelsById = models)
            assertEquals(full, store.executeTransaction(first))
            val second = request("compact")
            val compact = store.executeTransaction(second)
            assertEquals(TransactionStatus.Committed, compact.status)
            assertEquals(4, stored(second.transactionId)[5].toInt())
            store.close()
            store = reopenStore()
            assertEquals(full, store.executeTransaction(first))
            assertEquals(compact, store.executeTransaction(second))
            assertEquals(2, stored(first.transactionId)[5].toInt())
            assertEquals(4, stored(second.transactionId)[5].toInt())
            assertEquals(2L, store.receiptStorageStatistics().receiptCount)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun receiptSurvivesReopen() = runTest {
        val folder = createTestDBFolder("atomic-receipt")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = dataModelsForTests)
        var store = open()
        try {
            val (request, committed) = createAtomicReceiptForReopen(store)
            val receiptOrigin = Uuid.random()
            val (journal, journalCommit) = createTransactionReceiptForReopen(store, receiptOrigin)
            val totals = store.receiptStorageStatistics()
            assertEquals(2L, totals.receiptCount)
            assertEquals(2L, totals.compactCount)
            assertEquals(2L, totals.entryCount)
            val receiptStoreId = requireNotNull(store.transactionReceiptStoreId)
            store.close()
            store = open()
            assertEquals(receiptStoreId, store.transactionReceiptStoreId)
            assertEquals(committed, store.executeAtomic(request))
            assertEquals(journalCommit, store.readTransactionReceipt(journal, receiptOrigin))
            assertEquals(journalCommit, store.executeTransaction(journal))
            assertEquals(totals, store.receiptStorageStatistics())
        } finally { store.close(); deleteFolder(folder) }
    }
    @Test
    fun transactionContractWithoutHistory() = runTest {
        val folder = createTestDBFolder("transaction-current")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = dataModelsForTests)
        try { runTransactionDataStoreTests(store) } finally { store.close(); deleteFolder(folder) }
    }

}
