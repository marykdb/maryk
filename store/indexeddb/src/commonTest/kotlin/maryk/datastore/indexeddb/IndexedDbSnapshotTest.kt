package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.models.key
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.backup
import maryk.datastore.shared.executeTransaction
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IndexedDbSnapshotTest {
    @Test
    fun transactionReceiptReservesTheCheckpointForAnotherConnection() = runTest {
        installIndexedDbForTests()
        val name = "indexeddb-receipt-clock-${Random.nextInt()}"
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val writer = IndexedDbDataStore.open(name, models, keepAllVersions = true)
        val peer = IndexedDbDataStore.open(name, models, keepAllVersions = true)
        try {
            val seed = model.create { value with "ha replicated clock seed" }
            val key = model.key(seed)
            val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
            writer.processUpdate(UpdateResponse(model, AdditionUpdate(key, future, future, 0, false, seed)))
            val receipt = writer.executeTransaction(TransactionRequest(
                "read-tail",
                listOf(model.add(model.create { value with "ha committed with reads" })) + List(16) { model.get(key) },
                commit = true,
            ))
            assertEquals(TransactionStatus.Committed, receipt.status)
            val next = assertIs<AddSuccess<SimpleMarykModel>>(peer.execute(
                model.add(model.create { value with "ha next peer write" }),
            ).statuses.single())
            assertTrue(next.version > requireNotNull(receipt.version))
        } finally {
            peer.close()
            writer.close()
        }
    }

    @Test
    fun reopenedBackupIncludesPersistedFutureVersion() = runTest {
        installIndexedDbForTests()
        val databaseName = "maryk-snapshot-reopen-${Random.nextInt()}"
        val models = mapOf(1u to SimpleMarykModel)
        val values = SimpleMarykModel.create { value with "ha future version" }
        val key = SimpleMarykModel.key(values)
        val futureVersion = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        val original = IndexedDbDataStore.open(databaseName, models, keepAllVersions = true)
        val reserved = try {
            original.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key, futureVersion, futureVersion, 0, false, values,
            )))
            val first = original.captureSnapshotVersion()
            repeat(260) { assertEquals(first + it.toULong() + 1uL, original.captureSnapshotVersion()) }
            original.byteStore.get("meta", CommitClockMetadataKey)!!.readBigEndianULong()
        } finally {
            original.close()
        }
        val reopened = IndexedDbDataStore.open(databaseName, models, keepAllVersions = true)
        try {
            val chunks = mutableListOf<DataStoreBackupChunk>()
            val manifest = reopened.backup(object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) { chunks += chunk }
                override suspend fun complete() = Unit
            })
            assertTrue(reserved > futureVersion)
            assertTrue(manifest.snapshotVersion > reserved)
            assertEquals(key, chunks.single().records.single().key)
            assertEquals(futureVersion, chunks.single().records.single().changes.single().version)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun snapshotReservesCrossContextBoundaryBeforeJournalPolling() = runTest {
        installIndexedDbForTests()
        checkCrossContextReservation()
    }

    @Test
    fun leaseSnapshotReservesCrossContextBoundaryBeforeJournalPolling() = runTest {
        installIndexedDbForTests()
        withoutWebLocks { checkCrossContextReservation() }
    }

    private suspend fun checkCrossContextReservation() = withoutBroadcastChannelForTests {
        indexedDbJournalPollingPausedForTests = true
        val databaseName = "maryk-snapshot-context-${Random.nextInt()}"
        val models = mapOf(1u to SimpleMarykModel)
        val reader = IndexedDbDataStore.open(databaseName, models, keepAllVersions = true)
        val writer = IndexedDbDataStore.open(databaseName, models, keepAllVersions = true)
        try {
            val values = SimpleMarykModel.create { value with "ha external future version" }
            val key = SimpleMarykModel.key(values)
            val futureVersion = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
            writer.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key, futureVersion, futureVersion, 0, false, values,
            )))
            val first = reader.captureSnapshotVersion()
            val ceiling = reader.byteStore.get("meta", CommitClockMetadataKey)!!.readBigEndianULong()
            val snapshot = reader.captureSnapshotVersion()
            assertEquals(first + 1uL, snapshot)
            assertTrue(ceiling > snapshot)
            assertEquals(ceiling, reader.byteStore.get("meta", CommitClockMetadataKey)!!.readBigEndianULong())
            assertTrue(snapshot > futureVersion)
            assertEquals(values, reader.execute(SimpleMarykModel.get(key, toVersion = snapshot)).values.single().values)
            val next = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha after snapshot" }),
            ).statuses.single())
            assertTrue(next.version > ceiling)
            val afterWrite = reader.captureSnapshotVersion()
            assertTrue(afterWrite > next.version)
            val peer = writer.captureSnapshotVersion()
            assertTrue(peer > afterWrite)
            assertTrue(reader.captureSnapshotVersion() > peer)
            assertTrue(reader.execute(SimpleMarykModel.get(next.key, toVersion = snapshot)).values.isEmpty())
        } finally {
            writer.close()
            reader.close()
            indexedDbJournalPollingPausedForTests = false
        }
    }
}
