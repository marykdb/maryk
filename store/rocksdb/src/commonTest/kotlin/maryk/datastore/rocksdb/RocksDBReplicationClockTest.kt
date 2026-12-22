package maryk.datastore.rocksdb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.clock.HLC
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.rocksdb.model.modelHlcWatermarkKey
import maryk.datastore.rocksdb.model.modelTransactionHlcWatermarkRepairCompleteKey
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.test.models.Log
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RocksDBReplicationClockTest {
    @Test
    fun singleWritesAndRejectedRequestsPersistTheirClock() = runTest {
        val folder = createTestDBFolder("single-write-clock")
        val model = Log("original", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val key = Log.key(model)
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log))
        var store = open()
        fun watermark() = requireNotNull(store.db.get(store.getColumnFamilies(1u).model, modelHlcWatermarkKey)).readVersionBytes()
        try {
            val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(model)).statuses.single())
            assertEquals(added.version, watermark())

            assertIs<AlreadyExists<Log>>(store.execute(Log.add(model)).statuses.single())
            val rejectedAdd = watermark()
            assertTrue(rejectedAdd > added.version)
            assertEquals(added.version, store.execute(Log.get(key)).values.single().lastVersion)

            val changed = assertIs<ChangeSuccess<Log>>(store.execute(Log.change(
                key.change(Change(Log.ref { message } with "changed")),
            )).statuses.single())
            assertTrue(changed.version > rejectedAdd)
            assertEquals(changed.version, watermark())

            assertIs<ValidationFail<Log>>(store.execute(Log.delete(key, lastVersion = added.version)).statuses.single())
            val rejectedDelete = watermark()
            assertTrue(rejectedDelete > changed.version)
            assertEquals(changed.version, store.execute(Log.get(key)).values.single().lastVersion)

            store.close()
            store = open()
            assertEquals(rejectedDelete, watermark())
            val deleted = assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(key)).statuses.single())
            assertTrue(deleted.version > rejectedDelete)
            assertEquals(deleted.version, watermark())
            assertTrue(store.execute(Log.get(key)).values.isEmpty())
            assertEquals(changed.version, store.execute(Log.get(key, toVersion = changed.version)).values.single().lastVersion)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun changeBatchPersistsItsClockAcrossPartialAndTotalFailure() = runTest {
        val folder = createTestDBFolder("batch-change-clock")
        val left = Log("left", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val right = Log("right", timestamp = LocalDateTime(2026, 2, 2, 1, 0))
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log))
        var store = open()
        fun watermark() = requireNotNull(store.db.get(store.getColumnFamilies(1u).model, modelHlcWatermarkKey)).readVersionBytes()
        try {
            val (first, second) = store.execute(Log.add(left, right)).statuses.map { assertIs<AddSuccess<Log>>(it) }
            val messageRef = Log.ref { message }
            val partiallyAccepted = store.execute(Log.change(
                first.key.change(Change(messageRef with "committed")),
                second.key.change(Change(messageRef with "staged"), Check(messageRef with "different")),
            ))
            val committed = assertIs<ChangeSuccess<Log>>(partiallyAccepted.statuses[0])
            assertIs<ValidationFail<Log>>(partiallyAccepted.statuses[1])
            assertTrue(committed.version > maxOf(first.version, second.version))
            assertEquals(committed.version, watermark())

            val rejected = store.execute(Log.change(
                first.key.change(Change(messageRef with "rejected"), lastVersion = 1uL),
                second.key.change(Change(messageRef with "rejected"), lastVersion = 1uL),
            ))
            rejected.statuses.forEach { assertIs<ValidationFail<Log>>(it) }
            val reserved = watermark()
            assertTrue(reserved > committed.version)

            store.close()
            store = open()
            assertEquals(reserved, watermark())
            val values = store.execute(Log.get(first.key, second.key)).values
            assertEquals(listOf("committed", "right"), values.map { it.values { message } })
            assertEquals(listOf(committed.version, second.version), values.map { it.lastVersion })
            assertEquals("left", store.execute(Log.get(first.key, toVersion = first.version)).values.single().values { message })
            val changed = store.execute(Log.change(
                first.key.change(Change(messageRef with "next left"), lastVersion = committed.version),
                second.key.change(Change(messageRef with "next right"), lastVersion = second.version),
            )).statuses.map { assertIs<ChangeSuccess<Log>>(it) }
            val finalWatermark = watermark()
            assertTrue(changed.all { it.version == finalWatermark && it.version > reserved })
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun readOnlyCommitVersionSurvivesReopeningWithoutItsModel() = runTest {
        for (removeLegacyWatermark in listOf(false, true)) {
            val folder = createTestDBFolder("read-only-receipt-clock-$removeLegacyWatermark")
            val allModels = mapOf(1u to Log, 2u to SimpleMarykModel)
            suspend fun open(subset: Boolean = false) = RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = if (subset) allModels - 1u else allModels,
                keepAllVersions = true,
                keepUpdateHistoryIndex = true,
            )
            var store = open()
            try {
                val value = Log("future source", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
                val key = Log.key(value)
                val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
                store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, future, future, 0, false, value)))
                val request = TransactionRequest("read-only-clock", List(20) { Log.get(key) }, commit = true)
                val receipt = store.executeTransaction(request)
                assertEquals(TransactionStatus.Committed, receipt.status)
                val watermark = requireNotNull(receipt.version)
                if (removeLegacyWatermark) store.db.delete(store.transactionMetadataHandle, TransactionReceiptWatermarkKey)
                store.close()
                store = open(subset = true)
                val next = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                    SimpleMarykModel.add(SimpleMarykModel.create { this.value with "haha after receipt" }),
                ).statuses.single())
                assertTrue(next.version > watermark, "New write ${next.version} must follow receipt $watermark")
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun subsetReopenPreservesClockFromOmittedModelsAndLegacyRecords() = runTest {
        for (removeLegacyWatermark in listOf(false, true)) {
            val folder = createTestDBFolder("subset-clock-$removeLegacyWatermark")
            val allModels = mapOf(1u to Log, 2u to SimpleMarykModel)
            val replicated = Log("future source", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
            val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
            suspend fun open(subset: Boolean = false) = RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = if (subset) allModels - 1u else allModels,
            )
            var store = open()
            try {
                val key = Log.key(replicated)
                store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, future, future, 0, false, replicated)))
                if (removeLegacyWatermark) {
                    val model = store.getColumnFamilies(1u).model
                    store.db.delete(model, modelHlcWatermarkKey)
                    store.db.delete(model, StorageMaintenanceMetadataKey)
                }
                store.close()
                store = open(subset = true)
                val next = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                    SimpleMarykModel.add(SimpleMarykModel.create { value with "haha after subset reopen" }),
                ).statuses.single())
                assertTrue(next.version > future)
                val snapshot = store.captureSnapshotVersion()
                assertTrue(snapshot > next.version)
                store.close()
                store = open()
                assertEquals(future, store.execute(Log.get(key, toVersion = snapshot - 1uL)).values.single().lastVersion)
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun exhaustedSnapshotRangeStillReturnsReceiptsAndRejectsNewWrites() = runTest {
        val folder = createTestDBFolder("exhausted-snapshot-transaction-range")
        val original = Log("original", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val imported = Log("imported", timestamp = LocalDateTime(2026, 2, 2, 1, 0))
        val later = Log("must not commit", timestamp = LocalDateTime(2026, 2, 2, 2, 0))
        val transaction = TransactionRequest("before-exhaustion", listOf(Log.add(original)), commit = true)
        val atomic = AtomicRequest("before-exhaustion-atomic", listOf(Log.add(
            Log("atomic", timestamp = LocalDateTime(2026, 2, 2, 3, 0)),
        )))
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log))
        var store = open()
        try {
            val committed = store.executeTransaction(transaction)
            val atomicReceipt = store.executeAtomic(atomic)
            assertEquals(TransactionStatus.Committed, committed.status)
            assertEquals(AtomicStatus.Committed, atomicReceipt.status)
            val importedVersion = ULong.MAX_VALUE - 2uL
            val importedKey = Log.key(imported)
            store.processUpdate(UpdateResponse(Log, AdditionUpdate(
                importedKey, importedVersion, importedVersion, 0, false, imported,
            )))
            assertEquals(ULong.MAX_VALUE, store.captureSnapshotVersion())
            assertEquals(committed, store.executeTransaction(transaction))
            assertEquals(atomicReceipt, store.executeAtomic(atomic))
            store.close()
            store = open()
            assertEquals(committed, store.executeTransaction(transaction))
            assertEquals(atomicReceipt, store.executeAtomic(atomic))

            val rejected = store.executeTransaction(TransactionRequest("exhausted", listOf(Log.add(later)), commit = true))
            assertEquals(TransactionStatus.Aborted, rejected.status)
            assertEquals(AtomicFailureCode.InvalidState, rejected.failure?.code)
            val rejectedAtomic = store.executeAtomic(AtomicRequest("exhausted-atomic", listOf(Log.add(later))))
            assertEquals(AtomicStatus.Rejected, rejectedAtomic.status)
            assertEquals(AtomicFailureCode.InvalidState, rejectedAtomic.failure?.code)
            assertEquals(importedVersion, store.execute(Log.get(importedKey)).values.single().lastVersion)
            assertTrue(store.execute(Log.get(Log.key(later))).values.isEmpty())
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun previewAndRejectedAtomicDoNotPublishWatermarksOrReceipts() = runTest {
        val folder = createTestDBFolder("uncommitted-hlc-watermark")
        val dataStore = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log))
        val original = Log("original", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val duplicate = Log("existing", timestamp = LocalDateTime(2026, 2, 2, 1, 0))
        val key = Log.key(original)
        try {
            dataStore.execute(Log.add(original, duplicate))
            val model = dataStore.getColumnFamilies(1u).model
            val watermark = dataStore.db.get(model, modelHlcWatermarkKey)
            val change = Log.change(key.change(Change(Log.ref { message } with "uncommitted")))
            val transaction = dataStore.beginTransaction()
            transaction.execute(change)
            assertContentEquals(watermark, dataStore.db.get(model, modelHlcWatermarkKey))
            assertNull(dataStore.db.get(dataStore.transactionMetadataHandle, "maryk.transaction/${transaction.id}".encodeToByteArray()))
            transaction.rollback()
            assertEquals(AtomicStatus.Rejected, dataStore.executeAtomic(AtomicRequest("rejected-clock", change, Log.add(duplicate))).status)
            assertContentEquals(watermark, dataStore.db.get(model, modelHlcWatermarkKey))
            assertNull(dataStore.db.get(dataStore.transactionMetadataHandle, "maryk.transaction/rejected-clock".encodeToByteArray()))
            assertEquals("original", dataStore.execute(Log.get(key)).values.single().values { message })
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun reopenedSnapshotIncludesAtomicCommits() = runTest {
        checkCommittedWatermark(useTransaction = false, repairLegacyWatermark = false)
    }

    @Test
    fun reopenedSnapshotIncludesTransactionCommits() = runTest {
        checkCommittedWatermark(useTransaction = true, repairLegacyWatermark = false)
    }

    @Test
    fun concurrentCapturesShareDurableRangesUntilAWrite() = runTest {
        val folder = createTestDBFolder("snapshot-clock-ranges")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log))
        try {
            val before = store.db.getLatestSequenceNumber()
            val boundaries = List(513) {
                async(Dispatchers.Default) { store.captureSnapshotVersion() }
            }.awaitAll().sorted()
            assertTrue(boundaries.zipWithNext().all { (left, right) -> right == left + 1uL })
            // 513 consecutive ticks always span three aligned 256-tick ranges.
            assertEquals(before + 3L, store.db.getLatestSequenceNumber())
            val value = Log("between captures", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
            val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(value)).statuses.single())
            assertTrue(added.version > boundaries.last())
            val afterWrite = store.db.getLatestSequenceNumber()
            assertTrue(store.captureSnapshotVersion() > added.version)
            assertEquals(afterWrite + 1L, store.db.getLatestSequenceNumber())
            assertTrue(store.execute(Log.get(added.key, toVersion = boundaries.last())).values.isEmpty())
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun reservedSnapshotExcludesNewWritesAfterReopen() = runTest {
        val folder = createTestDBFolder("reserved-snapshot-watermark")
        val models = mapOf(1u to Log)
        val original = Log("before snapshot", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val key = Log.key(original)
        val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        var store = RocksDBDataStore.open(relativePath = folder, dataModelsById = models, keepAllVersions = true)
        try {
            store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, future, future, 0, false, original)))
            repeat(5) { store.captureSnapshotVersion() }
            val snapshot = store.captureSnapshotVersion()
            store.close()
            store = RocksDBDataStore.open(relativePath = folder, dataModelsById = models, keepAllVersions = true)
            store.execute(Log.change(key.change(Change(Log.ref { message } with "after snapshot"))))
            assertEquals("after snapshot", store.execute(Log.get(key)).values.single().values { message })
            assertEquals("before snapshot", store.execute(Log.get(key, toVersion = snapshot - 1uL)).values.single().values { message })
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun reopenRepairsLegacyWatermarkBehindCommittedRecords() = runTest {
        checkCommittedWatermark(useTransaction = false, repairLegacyWatermark = true)
    }

    private suspend fun checkCommittedWatermark(useTransaction: Boolean, repairLegacyWatermark: Boolean) {
        val folder = createTestDBFolder("committed-hlc-watermark")
        val models = mapOf(1u to Log)
        val values = Log("replicated", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        val key = Log.key(values)
        val futureVersion = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        var dataStore = RocksDBDataStore.open(relativePath = folder, dataModelsById = models, keepAllVersions = true)
        try {
            dataStore.processUpdate(UpdateResponse(Log, AdditionUpdate(key, futureVersion, futureVersion, 0, false, values)))
            repeat(2) { index ->
                val request = Log.change(key.change(Change(Log.ref { message } with "committed-$index")))
                if (useTransaction) {
                    val transaction = dataStore.beginTransaction()
                    transaction.execute(request)
                    assertEquals(TransactionStatus.Committed, transaction.commit().status)
                } else {
                    assertEquals(AtomicStatus.Committed, dataStore.executeAtomic(AtomicRequest("clock-$index", request)).status)
                }
            }
            val latestVersion = dataStore.execute(Log.get(key)).values.single().lastVersion
            if (repairLegacyWatermark) {
                val model = dataStore.getColumnFamilies(1u).model
                dataStore.db.put(model, modelHlcWatermarkKey, HLC.toStorageBytes(HLC(futureVersion)))
                dataStore.db.delete(model, modelTransactionHlcWatermarkRepairCompleteKey)
                dataStore.db.delete(model, StorageMaintenanceMetadataKey)
            }
            dataStore.close()
            dataStore = RocksDBDataStore.open(relativePath = folder, dataModelsById = models, keepAllVersions = true)
            val snapshot = dataStore.captureSnapshotVersion()
            assertTrue(snapshot > latestVersion)
            assertEquals("committed-1", dataStore.execute(Log.get(key, toVersion = snapshot)).values.single().values { message })
            val next = assertIs<AddSuccess<Log>>(dataStore.execute(
                Log.add(Log("after reopen", timestamp = LocalDateTime(2026, 2, 2, 1, 0))),
            ).statuses.single())
            assertTrue(next.version > snapshot)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun staleRemovalDoesNotDeleteRecordChangedAtNewerVersion() = runTest {
        val folder = createTestDBFolder("stale-replicated-removal")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to Log),
        )
        val values = Log("created", timestamp = LocalDateTime(2026, 2, 1, 0, 0))
        val key = Log.key(values)
        try {
            dataStore.processUpdate(
                UpdateResponse(Log, AdditionUpdate(key, 10uL, 10uL, 0, false, values))
            )
            dataStore.processUpdate(
                UpdateResponse(
                    Log,
                    ChangeUpdate(
                        key,
                        30uL,
                        0,
                        listOf(Change(Log.ref { message } with "newer change")),
                    ),
                )
            )
            dataStore.processUpdate(
                UpdateResponse(Log, RemovalUpdate(key, 20uL, HardDelete))
            )

            val stored = dataStore.execute(Log.get(key)).values.single()
            assertEquals("newer change", stored.values { message })
            assertEquals(30uL, stored.lastVersion)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun reopenedStoreAdvancesBeyondDurableReplicatedVersion() = runTest {
        val folder = createTestDBFolder("durable-hlc-watermark")
        val futureVersion = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
        val replicatedValues = Log("future replicated", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
        var dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to Log),
        )
        try {
            dataStore.processUpdate(
                UpdateResponse(
                    Log,
                    AdditionUpdate(
                        Log.key(replicatedValues),
                        futureVersion,
                        futureVersion,
                        0,
                        false,
                        replicatedValues,
                    ),
                )
            )
            dataStore.close()

            dataStore = RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = mapOf(1u to Log),
            )
            val snapshotVersion = dataStore.captureSnapshotVersion()
            val localStatus = assertIs<AddSuccess<Log>>(
                dataStore.execute(
                    Log.add(Log("after reopen", timestamp = LocalDateTime(2026, 2, 2, 1, 0)))
                ).statuses.single()
            )

            assertTrue(snapshotVersion > futureVersion)
            assertTrue(localStatus.version > futureVersion)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }
}
