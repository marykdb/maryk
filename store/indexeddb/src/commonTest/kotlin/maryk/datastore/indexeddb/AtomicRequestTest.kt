package maryk.datastore.indexeddb

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import maryk.core.properties.types.Key
import maryk.core.query.pairs.with
import maryk.core.query.requests.atomicRequest
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.datastore.test.runAtomicDataStoreTests
import maryk.datastore.test.createAtomicReceiptForReopen
import maryk.datastore.test.assertConcurrentReceiptStoreIdentity
import maryk.datastore.test.createTransactionReceiptForReopen
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.executeAtomic
import kotlin.test.assertEquals
import maryk.datastore.test.testTransactionCompetingStores
import maryk.datastore.test.assertParallelTransactionPublication
import maryk.datastore.test.assertTransactionHistories
import maryk.datastore.test.testAtomicCompetingStores
import maryk.datastore.shared.supportsAtomicRequests
import kotlin.test.assertTrue
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.random.Random
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel

class AtomicRequestTest {
    @Test
    fun sharedAtomicContract() = runTest {
        // The thousand-record boundary runs last. Drop its dedicated database instead of
        // issuing 2,000 more delete requests after verifying the commit and rollback.
        withHistoryStore { runAtomicDataStoreTests(it, resetAfterLastCase = false) }
    }

    @Test
    fun sharedTransactionContractWithHistory() = runTest { withHistoryStore { runTransactionDataStoreTests(it) } }

    private suspend fun withHistoryStore(test: suspend (IndexedDbDataStore) -> Unit) {
        installIndexedDbForTests()
        val name = "maryk-atomic-${Uuid.random()}"
        val store = IndexedDbDataStore.open(databaseName = name, dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            assertTrue(store.supportsAtomicRequests)
            test(store)
        } finally {
            store.close()
            deleteTestDatabase(name)
        }
    }
    @Test
    fun competingBrowserContexts() = runTest {
        installIndexedDbForTests()
        val database = "maryk-atomic-race-${Random.nextInt()}"
        val first = IndexedDbDataStore.open(database, dataModelsForTests)
        try {
            val second = IndexedDbDataStore.open(database, dataModelsForTests)
            try {
                testAtomicCompetingStores(first, second)
                testTransactionCompetingStores(first, second)
                assertTransactionHistories(first, second)
            } finally {
                second.close()
            }
        } finally { first.close() }
    }
    @Test
    fun parallelCommitPublishesWholeCrossModelState() = runTest {
        installIndexedDbForTests()
        val database = "maryk-parallel-commit-publication-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(database, dataModelsForTests)
        val first = open()
        try {
            val second = open()
            try {
                val observer = open()
                try {
                    assertParallelTransactionPublication(first, second, observer)
                } finally {
                    observer.close()
                }
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun concurrentOpenKeepsOneReceiptStoreIdentity() = runTest {
        installIndexedDbForTests()
        val database = "maryk-receipt-identity-race-${Random.nextInt()}"
        assertConcurrentReceiptStoreIdentity {
            IndexedDbDataStore.open(database, dataModelsForTests)
        }
    }

    @Test
    fun receiptSurvivesReopen() = runTest {
        installIndexedDbForTests()
        val database = "maryk-atomic-receipt-${Random.nextInt()}"
        var store = IndexedDbDataStore.open(database, dataModelsForTests)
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
            store = IndexedDbDataStore.open(database, dataModelsForTests)
            assertEquals(receiptStoreId, store.transactionReceiptStoreId)
            assertEquals(committed, store.executeAtomic(request))
            assertEquals(journalCommit, store.readTransactionReceipt(journal, receiptOrigin))
            assertEquals(journalCommit, store.executeTransaction(journal))
            assertEquals(totals, store.receiptStorageStatistics())
        } finally { store.close() }
    }
    @Test
    fun transactionContractWithoutHistory() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(databaseName = "maryk-transaction-current-${Random.nextInt()}", dataModelsById = dataModelsForTests)
        try { runTransactionDataStoreTests(store) } finally { store.close() }
    }

    @Test
    fun failedReceiptQueueRollsBackTheNativeBatchUnderTheWriteLease() = runTest {
        installIndexedDbForTests()
        withoutWebLocks {
            val database = "maryk-atomic-queue-failure-${Random.nextInt()}"
            val writer = IndexedDbDataStore.open(database, dataModelsForTests)
            try {
                val observer = IndexedDbDataStore.open(database, dataModelsForTests)
                try {
                    val row = SimpleMarykModel.create { value with "haha-atomic-queue-failure" }
                    val person = Person.create { firstName with "Queue"; surname with "Failure" }
                    lateinit var key: Key<SimpleMarykModel>
                    lateinit var personKey: Key<Person>
                    val request = atomicRequest(database) {
                        key = add(SimpleMarykModel, row)
                        personKey = add(Person, person)
                    }
                    val receiptKey = "maryk.transaction/${request.changeSetId}".encodeToByteArray()
                    val before = observer.byteStore.scan(CommitJournalStoreName)
                    val failure = "Injected native receipt queue failure"
                    val restore = installReceiptQueueFailureForTests(database, failure) ?: return@withoutWebLocks
                    val failureInjected: Boolean
                    val failed = try {
                        writer.executeAtomic(request)
                    } finally {
                        failureInjected = restore()
                    }
                    assertTrue(failureInjected, "The native receipt write must be reached")
                    assertEquals(AtomicStatus.OutcomeUnknown, failed.status)
                    assertContains(assertNotNull(failed.message), failure)
                    assertTrue(observer.execute(SimpleMarykModel.get(key)).values.isEmpty())
                    assertTrue(observer.execute(Person.get(personKey)).values.isEmpty())
                    assertNull(observer.byteStore.get("meta", receiptKey))
                    val after = observer.byteStore.scan(CommitJournalStoreName)
                    assertEquals(before.size, after.size)
                    before.zip(after).forEach { (original, observed) ->
                        assertContentEquals(original.first, observed.first)
                        assertContentEquals(original.second, observed.second)
                    }

                    val committed = observer.executeAtomic(request)
                    assertEquals(AtomicStatus.Committed, committed.status)
                    val receipt = assertNotNull(observer.byteStore.get("meta", receiptKey))
                    assertEquals(committed, writer.executeAtomic(request))
                    assertContentEquals(receipt, observer.byteStore.get("meta", receiptKey))
                    assertEquals(row, observer.execute(SimpleMarykModel.get(key)).values.single().values)
                    assertEquals(person, observer.execute(Person.get(personKey)).values.single().values)
                } finally {
                    observer.close()
                }
            } finally {
                writer.close()
            }
        }
    }
}
