package maryk.datastore.memory

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import maryk.core.exceptions.StorageException
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.backupState
import maryk.datastore.shared.executeAtomic
import maryk.datastore.test.SerializedStateBackup
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClosedStoreMemoryTest {
    @Test
    fun cancelledCallersLeaveNoPendingResponsesWhileStoreRemainsOpen() = runTest {
        withContext(Dispatchers.Default) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                val archive = SerializedStateBackup(store)
                val backup = launch {
                    store.backupState(object : DataStoreStateBackupWriter by archive {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) {
                            archive.begin(manifest)
                            entered.complete(Unit)
                            release.await()
                        }
                    })
                }
                entered.await()
                val query = SimpleMarykModel.scan(allowTableScan = true)
                repeat(8) {
                    val reads = List(128) {
                        launch(start = CoroutineStart.UNDISPATCHED) { store.execute(query) }
                    }
                    reads.forEach { it.cancel() }
                    reads.joinAll()
                }
                release.complete(Unit)
                backup.join()
                store.execute(query)
                val pending = AbstractDataStore::class.java.getDeclaredField("pendingResponses")
                pending.isAccessible = true
                assertTrue((pending.get(store) as Set<*>).isEmpty())
            } finally {
                release.complete(Unit)
                store.close()
            }
        }
    }

    @Test
    fun concurrentCloseReleasesRecordAndReceiptGraphsAndRemainsTerminal() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        try {
            assertEquals(AtomicStatus.Committed, store.executeAtomic(AtomicRequest("retained-receipt",
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha close" }),
            )).status)
            fun retainedMap(name: String): Map<*, *> = store.javaClass.getDeclaredField(name).let { field ->
                field.isAccessible = true
                field.get(store) as Map<*, *>
            }
            val records = retainedMap("atomicDataStores")
            val receipts = retainedMap("atomicReceipts")
            assertTrue(records.isNotEmpty())
            assertTrue(receipts.isNotEmpty())
            List(4) { async { store.close() } }.awaitAll()
            assertTrue(records.isEmpty())
            assertTrue(receipts.isEmpty())
            assertFailsWith<StorageException> { store.execute(SimpleMarykModel.scan(allowTableScan = true)) }
        } finally { store.close() }
    }
}
