package maryk.datastore.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.pairs.with
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.executeAtomic
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.datastore.test.runAtomicDataStoreTests
import maryk.datastore.shared.supportsAtomicRequests
import kotlin.test.assertTrue
import kotlin.test.Test

class AtomicRequestTest {
    @Test
    fun alreadyCancelledCallerCannotEnqueueAnOrdinaryOrAtomicWrite() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        try {
            val scan = SimpleMarykModel.scan(allowTableScan = true)
            store.execute(scan) // Warm up the actor so sending to the queue need not suspend.
            for (atomic in listOf(false, true)) {
                val add = SimpleMarykModel.add(SimpleMarykModel.create { value with "ha cancelled" })
                assertFailsWith<CancellationException> {
                    coroutineScope {
                        cancel()
                        if (atomic) store.executeAtomic(AtomicRequest("cancel-before-send", add))
                        else store.execute(add)
                    }
                }
                assertTrue(store.execute(scan).values.isEmpty())
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun sharedAtomicContract() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try { assertTrue(store.supportsAtomicRequests); runAtomicDataStoreTests(store); runTransactionDataStoreTests(store) } finally { store.close() }
    }
    @Test
    fun olderImplementationsRejectWithoutFallback() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        try {
            val legacy = object : IsDataStore by store {}
            assertEquals(false, legacy.supportsAtomicRequests)
            val request = AtomicRequest("unsupported", SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-unsupported" }))
            assertEquals(AtomicStatus.Unsupported, legacy.executeAtomic(request).status)
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally { store.close() }
    }
    @Test
    fun transactionContractWithoutHistory() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        try { runTransactionDataStoreTests(store) } finally { store.close() }
    }

}
