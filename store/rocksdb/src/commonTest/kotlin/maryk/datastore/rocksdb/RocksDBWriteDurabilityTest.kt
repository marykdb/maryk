package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.models.key
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.deleteFolder
import maryk.test.models.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RocksDBWriteDurabilityTest {
    @Test
    fun syncIsPerOpenAndCoversOrdinaryAtomicAndTransactionCommits() = runTest {
        val models = mapOf(1u to Log)
        val records = (0..3).map { Log("message-$it", timestamp = LocalDateTime(2026, 12, 1, 0, it)) }
        val atomic = AtomicRequest("sync-atomic", Log.add(records[1]), Log.add(records[2]))
        val transaction = TransactionRequest("sync-transaction", listOf(Log.add(records[3])), commit = true)
        val folder = createTestDBFolder("write-durability")
        try {
            val synced = RocksDBDataStore.open(
                writeDurability = RocksDBWriteDurability.SyncWal,
                relativePath = folder,
                dataModelsById = models,
            )
            fun syncs() = synced.diagnostics().counters.getValue("walSyncs")
            synced.use {
                assertTrue(synced.defaultWriteOptions.sync())
                assertFalse(synced.defaultWriteOptions.disableWAL())
                val initial = syncs()
                assertIs<AddSuccess<*>>(synced.execute(Log.add(records[0])).statuses.single())
                val single = syncs()
                assertTrue(single > initial)
                assertEquals(AtomicStatus.Committed, synced.executeAtomic(atomic).status)
                val batch = syncs()
                assertTrue(batch > single)
                assertEquals(TransactionStatus.Committed, synced.executeTransaction(transaction).status)
                assertTrue(syncs() > batch)
            }

            val reopened = RocksDBDataStore.open(relativePath = folder, dataModelsById = models)
            reopened.use {
                assertEquals(RocksDBWriteDurability.AsyncWal, reopened.writeDurability)
                assertFalse(reopened.defaultWriteOptions.sync())
                assertFalse(reopened.defaultWriteOptions.disableWAL())
                assertEquals(AtomicStatus.Committed, reopened.executeAtomic(atomic).status)
                assertEquals(TransactionStatus.Committed, reopened.executeTransaction(transaction).status)
                val keys = records.map { Log.key(it) }
                assertEquals(keys, reopened.execute(Log.get(*keys.toTypedArray())).values.map { it.key })
            }
        } finally {
            deleteFolder(folder)
        }
    }
}
