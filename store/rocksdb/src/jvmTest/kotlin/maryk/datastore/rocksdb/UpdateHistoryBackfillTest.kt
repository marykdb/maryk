package maryk.datastore.rocksdb

import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.test.assertUnknownSoftDeleteFlagDoesNotMakeRecordLive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import maryk.datastore.shared.updateHistoryLifetimeKey
import maryk.datastore.test.HistoryPagingErasure
import maryk.datastore.test.assertHistoryPagingAfterManyHardDeletes
import maryk.datastore.test.assertHistoryPagingIgnoresUnrelatedErasure
import maryk.datastore.test.assertHistoryPagingRestartsAfterReplay
import maryk.datastore.test.assertHistoryPagingPreservesEarlierHardDelete
import maryk.datastore.test.assertHistoryPagingPreservesOlderRevisionsAfterEdit
import maryk.datastore.test.assertHistoryPagingRejectsErasedLifetime
import maryk.datastore.test.assertHistoryPagingRejectsReplayedErasedRevisions
import maryk.datastore.test.assertRevertedValueHistory
import maryk.datastore.test.assertRestoredHistoryPagingRejectsErasure
import maryk.datastore.test.assertHistoryRestoreRejectsConflictingNewerLifetime
import maryk.datastore.test.assertHistoryMergeRejectsOverlappingRecordLifetimes
import maryk.datastore.test.assertHistoryPagingErasureAtTiedRangeBoundary
import maryk.datastore.test.assertReferencedHistoryPagingChecksLaterRanges
import maryk.datastore.test.assertReferencedHistoryPagingIgnoresErasureBehindCursor
import maryk.datastore.test.assertReferencedHistoryPagingKeepsUnchangedMatches
import maryk.datastore.test.assertReferencedHistoryPagingRejectsRetroactiveEdit
import maryk.datastore.test.historyPagingMutationModels
import maryk.datastore.test.assertMissingCurrentUpdateIndexRepair
import maryk.datastore.test.assertHistoryContinuationDetectsMissingRow
import maryk.datastore.test.assertMissingUpdateHistoryRepair
import maryk.datastore.test.assertPagedRevisionVerification
import maryk.datastore.test.DamagedDeletionHistory
import maryk.datastore.test.assertDamagedDeletionHistoryIsHandled
import maryk.datastore.test.assertCompactionRejectsConflictingTombstone
import maryk.datastore.test.assertReadOnlyTransactionCannotCompactTombstones
import maryk.datastore.test.assertWindowReconciliationRejectsHiddenPrimaryData
import maryk.datastore.test.assertFiniteHistoryRejectsDeletionOfHiddenRecord
import maryk.datastore.test.assertReplicationDoesNotAcknowledgeAConflictingTombstone
import maryk.datastore.test.assertReplicationRejectsInvalidRecordHead
import maryk.datastore.test.MissingRetainedRevisionCheck
import maryk.datastore.test.DamagedReplicationMarkerCheck
import maryk.datastore.test.assertDamagedReplicationMarkerStopsMutation
import maryk.datastore.test.assertHistoryMergeChecksDeletionVersionBeforeReplay
import maryk.datastore.test.assertIndexedRevisionRequiresPrimaryEvidence
import maryk.datastore.test.assertMutationRejectsMissingDirectory
import maryk.datastore.test.assertHistoryRejectsMissingRevisionWithOtherRetainedEvidence
import maryk.lib.extensions.compare.nextByteInSameLength
import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.models.key
import maryk.core.models.IsRootDataModel
import maryk.createTestDBFolder
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.remote.awaitBoundPort
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreState
import maryk.datastore.shared.DataStoreRestoreResult
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.test.assertRestoreRefusesAnIncompleteTargetDirectory
import kotlin.test.assertContains
import maryk.core.models.migration.StorageFormat
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.datastore.rocksdb.model.modelReplicationTombstoneBackfillCompleteKey
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.test.assertMalformedUpdateHistoryMarkersCannotForgeEvents
import maryk.datastore.test.assertLiveReplicationUsesTheRecordRevision
import maryk.datastore.test.assertBackfillRejectsHiddenRecord
import maryk.datastore.test.assertTombstoneBackfillPreservesLiveReplication
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.test.assertTombstoneBackfillKeepsLiveScanOrder
import maryk.datastore.test.assertStaleDeletionMarkersDoNotRankLiveRecords
import maryk.datastore.test.assertScanUpdatesRejectsAStaleIndexEntryForTheLiveHead
import maryk.datastore.test.assertNewestFirstScanKeepsBoundaryTies
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.assertReplayMovesHistoryWindow
import maryk.deleteFolder
import maryk.test.models.Log
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UpdateHistoryBackfillTest {
    @Test
    fun unknownSoftDeleteFlagFailsReadsAndBackup() = runTest {
        withHistoryMutationStore { _, writer ->
            assertUnknownSoftDeleteFlagDoesNotMakeRecordLive(writer) { key, version, historic ->
                val families = writer.getColumnFamilies(1u) as HistoricTableColumnFamilies
                val family = if (historic) families.historic.table else families.table
                val prefix = key.bytes + SOFT_DELETE_INDICATOR
                val row = if (historic) prefix + version.toReversedVersionBytes() else prefix
                val original = requireNotNull(writer.db.get(family, row))
                writer.db.put(family, row, original.copyOf().also { it[it.lastIndex] = 2 })
                suspend { writer.db.put(family, row, original) }
            }
        }
    }

    @Test
    fun detectsAndRepairsWrongHardDeleteIndexMarker() = checkDamagedDeletionHistory(DamagedDeletionHistory.VerifyAndRepair)

    @Test
    fun historyContinuationRejectsChangedHardDeleteIndexMarker() = checkDamagedDeletionHistory(DamagedDeletionHistory.Continue)

    @Test
    fun tombstoneCompactionPreservesDamagedHardDeleteHistory() = checkDamagedDeletionHistory(DamagedDeletionHistory.Compact)

    @Test
    fun keyReusePreservesDamagedHardDeleteHistory() = checkDamagedDeletionHistory(DamagedDeletionHistory.ReuseKey)

    @Test
    fun currentOnlyCompactionPreservesConflictingTombstones() = checkUnindexedCompaction(keepHistory = false)

    @Test
    fun historyOnlyCompactionPreservesConflictingTombstones() = checkUnindexedCompaction(keepHistory = true)

    private fun checkUnindexedCompaction(keepHistory: Boolean) = runTest {
        val folder = createTestDBFolder("unindexed-compaction")
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log),
                keepAllVersions = keepHistory, keepUpdateHistoryIndex = false)
            try {
                val families = store.getColumnFamilies(1u)
                assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                    store.db.delete(families.keys, key.bytes)
                    store.db.put(families.replicationTombstones, key.bytes, version.toByteArray())
                }, checkPreserved = { key, version ->
                    assertContentEquals(version.toByteArray(), store.db.get(families.replicationTombstones, key.bytes))
                }, verifyRepair = false)
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun compactionRejectsTombstoneWhenPrimaryRowsSurvive() = runTest {
        val directory = createTestDBFolder("conflicting-compaction-tombstone")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log),
                keepAllVersions = false, keepUpdateHistoryIndex = true)
            try {
                val families = store.getColumnFamilies(1u)
                val history = requireNotNull(families.updateHistory)
                assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                    store.db.delete(families.keys, key.bytes)
                    store.db.put(families.replicationTombstones, key.bytes, version.toByteArray())
                }, checkPreserved = { key, version ->
                    assertContentEquals(version.toByteArray(), store.db.get(families.replicationTombstones, key.bytes))
                    assertEquals(null, store.db.get(history, version.toReversedVersionBytes() + key.bytes))
                })
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun staleDeletionMarkersDoNotRankLiveRecords() = runTest {
        withHistoryMutationStore { _, writer ->
            val history = requireNotNull(writer.getColumnFamilies(1u).updateHistory)
            assertStaleDeletionMarkersDoNotRankLiveRecords(writer) { key, version ->
                writer.db.put(history, version.toReversedVersionBytes() + key.bytes, byteArrayOf(1))
            }
        }
    }

    @Test
    fun newestFirstScanKeepsBoundaryTies() = runTest {
        withHistoryMutationStore { _, writer -> assertNewestFirstScanKeepsBoundaryTies(writer) }
    }

    @Test
    fun newestFirstScanRejectsAStaleIndexEntryForTheLiveHead() = runTest {
        withHistoryMutationStore { _, writer ->
            val history = requireNotNull(writer.getColumnFamilies(1u).updateHistory)
            assertScanUpdatesRejectsAStaleIndexEntryForTheLiveHead(writer) { key, version ->
                writer.db.delete(history, version.toReversedVersionBytes() + key.bytes)
            }
        }
    }

    @Test
    fun addRejectsMissingDirectoryWithRetainedData() = checkMutationRejectsMissingDirectory(replicatedDelete = false)

    @Test
    fun replicatedDeleteRejectsMissingDirectoryWithRetainedData() = checkMutationRejectsMissingDirectory(replicatedDelete = true)

    @Test
    fun updateReconciliationRejectsHiddenPrimaryData() = runTest {
        withHistoryMutationStore { _, writer ->
            assertWindowReconciliationRejectsHiddenPrimaryData(writer) { key ->
                writer.db.delete(writer.getColumnFamilies(1u).keys, key.bytes)
            }
        }
    }

    @Test
    fun finiteHistoryRejectsDeletionOfHiddenRecord() = runTest {
        withHistoryMutationStore { _, writer ->
            val families = writer.getColumnFamilies(1u) as HistoricTableColumnFamilies
            assertFiniteHistoryRejectsDeletionOfHiddenRecord(writer) { key, _, deletion ->
                writer.db.delete(families.keys, key.bytes)
                writer.db.delete(families.historic.table, key.bytes)
                writer.db.put(requireNotNull(families.updateHistory), deletion.toReversedVersionBytes() + key.bytes, byteArrayOf(1))
            }
        }
    }

    @Test
    fun historyRestoreToEmptyStoreRejectsStaleCreationBeforeReplay() = runTest {
        withHistoryMutationStore { _, writer -> assertHistoryMergeChecksDeletionVersionBeforeReplay(writer, requireEmpty = true) }
    }

    @Test
    fun historyMergeRejectsStaleCreationBeforeReplay() = runTest {
        withHistoryMutationStore { _, writer -> assertHistoryMergeChecksDeletionVersionBeforeReplay(writer) }
    }

    @Test
    fun remoteHistoryMergeRejectsStaleCreationBeforeReplay() = runBlocking {
        withHistoryMutationStore { _, writer ->
            assertHistoryMergeChecksDeletionVersionBeforeReplay(writer) { archive ->
                withRemoteRestoreTarget(writer) { it.restore(archive, requireEmpty = false) }
            }
        }
    }

    @Test
    fun malformedReplicationMarkerRejectsStaleReplay() = checkMalformedReplicationMarker(DamagedReplicationMarkerCheck.Replay)

    @Test
    fun malformedReplicationMarkerRejectsMergeBeforeReplay() = checkMalformedReplicationMarker(DamagedReplicationMarkerCheck.Merge)

    @Test
    fun malformedReplicationMarkerRejectsCompaction() = checkMalformedReplicationMarker(DamagedReplicationMarkerCheck.Compaction)

    @Test
    fun malformedReplicationMarkerFailsIndexAudit() = checkMalformedReplicationMarker(DamagedReplicationMarkerCheck.IndexAudit)

    @Test
    fun readOnlyTransactionCannotCompactReplicationTombstones() = runTest {
        withHistoryMutationStore { _, writer -> assertReadOnlyTransactionCannotCompactTombstones(writer) }
    }

    private fun checkMalformedReplicationMarker(check: DamagedReplicationMarkerCheck) = runTest {
        withHistoryMutationStore { _, writer ->
            val families = writer.getColumnFamilies(1u)
            assertDamagedReplicationMarkerStopsMutation(writer, check) { key ->
                writer.db.put(families.replicationTombstones, key.bytes, byteArrayOf(1))
            }
        }
    }

    @Test
    fun missingPrimaryRevisionFailsHistory() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.History)

    @Test
    fun missingPrimaryRevisionFailsBackup() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.Backup)

    @Test
    fun backupRechecksCoverageWhenBothScansMissTheSameRecord() = runTest {
        val folder = createTestDBFolder("backup-coverage-recheck")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val old = Log("at cutoff", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
            val later = Log("after cutoff", timestamp = LocalDateTime(2026, 2, 2, 1, 0))
            val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(old)).statuses.single())
            var checks = 0
            val source = object : IsDataStore by store, TransactionalDataStore by store, HistoryBackupCoverage {
                override suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
                    checks++
                    store.verifyHistoryBackupCoverage(model, toVersion)
                    if (checks == 1) {
                        val inserted = assertIs<AddSuccess<Log>>(store.execute(Log.add(later)).statuses.single())
                        assertTrue(inserted.version > toVersion)
                        store.db.delete(store.getColumnFamilies(1u).keys, added.key.bytes)
                    }
                }
            }
            var completed = false
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                override suspend fun complete() { completed = true }
            }
            assertFailsWith<StorageException> { source.backup(writer, snapshotVersion = added.version + 1uL) }
            assertEquals(2, checks)
            assertEquals(false, completed)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun missingPrimaryRevisionFailsIndexAudit() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.IndexAudit)

    private fun checkMissingPrimaryRevision(check: MissingRetainedRevisionCheck) = runTest {
        withHistoryMutationStore { _, writer ->
            val families = writer.getColumnFamilies(1u) as HistoricTableColumnFamilies
            val reference = Log.ref { message }.toStorageByteArray()
            assertIndexedRevisionRequiresPrimaryEvidence(writer, check) { key, version ->
                writer.db.delete(families.historic.table, key.bytes + reference + version.toReversedVersionBytes())
            }
        }
    }

    @Test
    fun staleReplicationCannotEraseRecordWithInvertedVersions() = runTest {
        withHistoryMutationStore { _, writer ->
            val families = writer.getColumnFamilies(1u)
            assertReplicationRejectsInvalidRecordHead(writer) { key ->
                writer.db.put(families.table, key.bytes + LAST_VERSION_INDICATOR, 5uL.toByteArray())
            }
        }
    }

    @Test
    fun replicationRefusesTombstoneWithSurvivingPrimaryRows() = runTest {
        withHistoryMutationStore { _, writer ->
            val families = writer.getColumnFamilies(1u)
            assertReplicationDoesNotAcknowledgeAConflictingTombstone(writer) { key, tombstone ->
                writer.db.delete(families.keys, key.bytes)
                writer.db.put(families.replicationTombstones, key.bytes, tombstone.toByteArray())
            }
        }
    }

    @Test
    fun backfillDoesNotTurnContradictoryTombstoneIntoNewestLiveRevision() = runTest {
        val folder = createTestDBFolder("tombstone-backfill-live-order")
        try {
            assertTombstoneBackfillKeepsLiveScanOrder(
                open = { indexed -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = indexed) },
                addContradictoryTombstone = { store, key, version ->
                    store.db.put(store.getColumnFamilies(1u).replicationTombstones, key.bytes, version.toByteArray())
                },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    private fun checkMutationRejectsMissingDirectory(replicatedDelete: Boolean) = runTest {
        withHistoryMutationStore { _, writer ->
            assertMutationRejectsMissingDirectory(writer, replicatedDelete) { key ->
                writer.db.delete(writer.getColumnFamilies(1u).keys, key.bytes)
            }
        }
    }

    private fun checkDamagedDeletionHistory(action: DamagedDeletionHistory) = runTest {
        withHistoryMutationStore { reader, writer ->
            assertDamagedDeletionHistoryIsHandled(reader, writer, action) { key, version ->
                val family = requireNotNull(writer.getColumnFamilies(1u).updateHistory)
                val row = version.toReversedVersionBytes() + key.bytes
                if (action == DamagedDeletionHistory.Compact || action == DamagedDeletionHistory.ReuseKey) writer.db.delete(family, row)
                else writer.db.put(family, row, byteArrayOf(0))
            }
        }
    }

    @Test
    fun historyReadsRejectMissingRevisionWithOtherRetainedEvidence() = checkMissingHistoryEvidence(retainHistoryRows = true)

    @Test
    fun historyReadsRejectMissingCreationWithOnlyCurrentEvidence() = checkMissingHistoryEvidence(retainHistoryRows = false)

    private fun checkMissingHistoryEvidence(retainHistoryRows: Boolean) = runTest {
        withHistoryMutationStore { reader, writer ->
            assertHistoryRejectsMissingRevisionWithOtherRetainedEvidence(reader) { key, version ->
                val families = writer.getColumnFamilies(1u) as HistoricTableColumnFamilies
                Transaction(writer).use {
                    if (retainHistoryRows) it.delete(families.historic.table, key.bytes)
                    else it.deleteRange(families.historic.table, key.bytes, key.bytes.nextByteInSameLength())
                    it.commit()
                }
                writer.db.delete(requireNotNull(families.updateHistory), version.toReversedVersionBytes() + key.bytes)
            }
        }
    }

    @Test
    fun remoteMergeRejectsHiddenRecordBeforeReplayingAnyGroup() = checkRemoteRestoreDirectory(history = true, merge = true)

    @Test
    fun delegatedRemoteMergeRejectsHiddenRecordBeforeReplay() = checkRemoteRestoreDirectory(history = true, merge = true, delegate = true)

    @Test
    fun remoteHistoryRestoreRejectsApparentlyEmptyTargetBeforeReplay() = checkRemoteRestoreDirectory(history = true)

    @Test
    fun remoteStateRestoreRejectsApparentlyEmptyTargetBeforeReplay() = checkRemoteRestoreDirectory(history = false)

    private fun checkRemoteRestoreDirectory(history: Boolean, merge: Boolean = false, delegate: Boolean = false) = runBlocking {
        val folder = createTestDBFolder("remote-history-hidden-record")
        try {
            assertRestoreRefusesAnIncompleteTargetDirectory(
                history = history,
                merge = merge,
                archiveContainsHiddenKey = true,
                open = { model -> RocksDBDataStore.open(relativePath = folder, keepAllVersions = history, dataModelsById = mapOf(1u to model)) },
                removeCurrentKey = { store, key -> store.db.delete(store.getColumnFamilies(1u).keys, key) },
                restoreHistory = { store, archive, requireEmpty ->
                    withRemoteRestoreTarget(store) { remote ->
                        val target = if (delegate) object : IsDataStore by remote, VersionedRestoreDataStore by remote {} else remote
                        target.restore(archive, requireEmpty = requireEmpty)
                    }
                },
                restoreStateArchive = { store, archive ->
                    withRemoteRestoreTarget(store) { remote ->
                        val target = object : IsDataStore by remote, StateBackupDataStore by remote {}
                        target.restoreState(archive)
                    }
                },
                checkRestoreFailure = { assertContains(assertIs<IllegalStateException>(it).message.orEmpty(), "HTTP 409") },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    private suspend fun withRemoteRestoreTarget(store: RocksDBDataStore, block: suspend (RemoteDataStore) -> DataStoreRestoreResult): DataStoreRestoreResult {
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        try {
            val port = server.awaitBoundPort()
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { return block(remote) } finally { remote.close() }
        } finally { server.stop(500, 500) }
    }

    @Test
    fun revertedValueKeepsEveryRevisionAcrossReopenAndRestore() = runTest {
        val folders = mutableMapOf<String, String>()
        try {
            assertRevertedValueHistory { name ->
                RocksDBDataStore.open(relativePath = folders.getOrPut(name) { createTestDBFolder("reverted-$name") },
                    dataModelsById = mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true)
            }
        } finally {
            folders.values.forEach(::deleteFolder)
        }
    }

    @Test
    fun historyMergeRejectsOverlappingRecordLifetimes() = runTest {
        for (targetCreation in listOf(15uL, 20uL)) {
            withHistoryMutationStore { _, source ->
                withHistoryMutationStore { _, target ->
                    assertHistoryMergeRejectsOverlappingRecordLifetimes(source, target, targetCreation)
                }
            }
        }
    }

    @Test
    fun historyRestoreRejectsConflictingNewerLifetime() = runTest {
        withHistoryMutationStore { _, source ->
            withHistoryMutationStore { _, target ->
                assertHistoryRestoreRejectsConflictingNewerLifetime(source, target)
            }
        }
    }

    @Test
    fun historyPagingRejectsErasureAfterRestoringLegacyHistoryBackup() = runTest {
        withHistoryMutationStore { _, source ->
            withHistoryMutationStore { reader, writer ->
                assertRestoredHistoryPagingRejectsErasure(source, reader, writer) { key ->
                    source.db.delete(source.getColumnFamilies(1u).model, updateHistoryLifetimeKey(key.bytes))
                }
            }
        }
    }

    @Test
    fun historyPagingKeepsOlderRevisionsAfterEditAndSoftDelete() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingPreservesOlderRevisionsAfterEdit(reader, writer) }
    }

    @Test
    fun historyPagingContinuesAfterUnrelatedHardDeleteInSameModel() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingIgnoresUnrelatedErasure(reader, writer) }
    }

    @Test
    fun historyPagingRestartsAfterReplay() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingRestartsAfterReplay(reader, writer) }
    }

    @Test
    fun historyPagingContinuesAfterMoreThan64UnrelatedHardDeletes() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingAfterManyHardDeletes(reader, writer, HistoryPagingErasure.Unrelated) }
    }

    @Test
    fun historyPagingRejectsErasedUnreadLifetimeAfterMoreThan64HardDeletes() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingAfterManyHardDeletes(reader, writer, HistoryPagingErasure.Needed) }
    }

    @Test
    fun historyPagingRejectsErasedAndReplayedLegacyLifetimeAfterMoreThan64HardDeletes() = runTest {
        withHistoryMutationStore { reader, writer ->
            assertHistoryPagingAfterManyHardDeletes(reader, writer, HistoryPagingErasure.NeededAndReplayed) { key ->
                writer.db.delete(writer.getColumnFamilies(1u).model, updateHistoryLifetimeKey(key.bytes))
            }
        }
    }

    @Test
    fun historyPagingRejectsHardDeletedLifetime() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingRejectsErasedLifetime(reader, writer, recreate = false) }
    }

    @Test
    fun historyPagingRejectsHardDeletedAndRecreatedLifetime() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingRejectsErasedLifetime(reader, writer, recreate = true) }
    }

    @Test
    fun historyPagingKeepsEarlierHardDeleteAfterErasingReplacement() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingPreservesEarlierHardDelete(reader, writer) }
    }

    @Test
    fun historyPagingRejectsReplacementAtTheSameRevisions() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingRejectsReplayedErasedRevisions(reader, writer) }
    }

    @Test
    fun historyPagingIgnoresErasedReferenceOnlyUsedBehindCursor() = runTest {
        withHistoryMutationStore { reader, writer -> assertReferencedHistoryPagingIgnoresErasureBehindCursor(reader, writer) }
    }

    @Test
    fun historyPagingContinuesAfterUnrelatedReferencedModelWrites() = runTest {
        withHistoryMutationStore { reader, writer -> assertReferencedHistoryPagingKeepsUnchangedMatches(reader, writer) }
    }

    @Test
    fun historyPagingDetectsErasureAcrossATiedRangeBoundary() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingErasureAtTiedRangeBoundary(reader, writer) }
    }

    @Test
    fun historyPagingDetectsNewMatchesInLaterRanges() = runTest {
        withHistoryMutationStore { reader, writer -> assertReferencedHistoryPagingChecksLaterRanges(reader, writer) }
    }

    @Test
    fun historyPagingRejectsRetroactiveReferencedEdit() = runTest {
        withHistoryMutationStore { reader, writer -> assertReferencedHistoryPagingRejectsRetroactiveEdit(reader, writer) }
    }

    private suspend fun withHistoryMutationStore(block: suspend (RocksDBDataStore, RocksDBDataStore) -> Unit) {
        val folder = createTestDBFolder("history-paging-mutation")
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = historyPagingMutationModels,
                keepAllVersions = true, keepUpdateHistoryIndex = true)
            try {
                block(store, store)
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun verificationRevisitsOnlyTheOverflowingRecord() = runTest {
        withHistoryMutationStore { store, _ ->
            val history = requireNotNull(store.getColumnFamilies(1u).updateHistory)
            assertPagedRevisionVerification(store, { store.checkUpdateHistoryIndex(1u, false, revisionPageSize = it) }) { key, version ->
                store.db.delete(history, version.toReversedVersionBytes() + key.bytes)
            }
        }
    }

    @Test
    fun repairsMissingUpdateHistoryRevisions() = runTest {
        val directory = createTestDBFolder("missing-update-history")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log),
                keepAllVersions = true, keepUpdateHistoryIndex = true)
            try {
                val history = requireNotNull(store.getColumnFamilies(1u).updateHistory)
                assertMissingUpdateHistoryRepair(store) { key, version ->
                    store.db.delete(history, version.toReversedVersionBytes() + key.bytes)
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun historyContinuationDetectsMissingEarlierRevision() = runTest {
        val directory = createTestDBFolder("missing-history-continuation")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log),
                keepAllVersions = true, keepUpdateHistoryIndex = true)
            try {
                val history = requireNotNull(store.getColumnFamilies(1u).updateHistory)
                assertHistoryContinuationDetectsMissingRow(store) { key, version ->
                    store.db.delete(history, version.toReversedVersionBytes() + key.bytes)
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun repairsMissingUpdateEntriesInCurrentOnlyMode() = runTest {
        val directory = createTestDBFolder("missing-current-update-index")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log),
                keepAllVersions = false, keepUpdateHistoryIndex = true)
            try {
                val history = requireNotNull(store.getColumnFamilies(1u).updateHistory)
                assertMissingCurrentUpdateIndexRepair(store) { key, version, _ ->
                    store.db.delete(history, version.toReversedVersionBytes() + key.bytes)
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun reopeningDoesNotBackfillTombstoneOverHiddenPrimaryData() = runTest {
        val folder = createTestDBFolder("hidden-tombstone-backfill")
        suspend fun open(indexed: Boolean) = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to Log),
            keepAllVersions = false, keepUpdateHistoryIndex = indexed)
        try {
            assertBackfillRejectsHiddenRecord(
                open = { open(true) },
                removeDirectoryAndPrepareBackfill = { store, key, version ->
                    val families = store.getColumnFamilies(1u)
                    val directory = requireNotNull(store.db.get(families.keys, key.bytes))
                    store.db.delete(families.keys, key.bytes)
                    store.db.delete(families.model, StorageMaintenanceMetadataKey)
                    store.db.delete(families.model, modelReplicationTombstoneBackfillCompleteKey)
                    store.db.put(requireNotNull(families.updateHistory), version.toReversedVersionBytes() + key.bytes, byteArrayOf(1))
                    directory
                },
                restoreDirectoryAndReadTombstone = { key, directory ->
                    val recovery = open(false)
                    try {
                        val families = recovery.getColumnFamilies(1u)
                        recovery.db.put(families.keys, key.bytes, directory)
                        recovery.db.get(families.replicationTombstones, key.bytes)
                    } finally {
                        recovery.close()
                    }
                },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun backfillDoesNotPromoteContradictoryHardDeleteMarkers() = runTest {
        val directory = createTestDBFolder("contradictory-backfill")
        try {
            assertTombstoneBackfillPreservesLiveReplication(
                open = { RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = true) },
                prepare = { store, live, falseDelete, erased ->
                    val families = store.getColumnFamilies(1u)
                    store.db.delete(families.model, StorageMaintenanceMetadataKey)
                    store.db.delete(families.model, modelReplicationTombstoneBackfillCompleteKey)
                    store.db.delete(families.model, RestoreDeletionBackfillKey)
                    store.db.delete(families.model, retainedRestoreDeletionKey(erased.key.bytes))
                    store.db.delete(families.replicationTombstones, erased.key.bytes)
                    store.db.put(requireNotNull(families.updateHistory), falseDelete.toReversedVersionBytes() + live.bytes, byteArrayOf(1))
                },
                hasTombstone = { store, key ->
                    val families = store.getColumnFamilies(1u)
                    val pending = store.db.get(families.replicationTombstones, key.bytes)
                    assertContentEquals(pending, store.db.get(families.model, retainedRestoreDeletionKey(key.bytes)))
                    pending != null
                },
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun contradictoryTombstoneCannotAcknowledgeUnappliedLiveMutations() = runTest {
        val directory = createTestDBFolder("contradictory-tombstone")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to Log))
            try {
                assertLiveReplicationUsesTheRecordRevision(store) { key, version ->
                    store.db.put(store.getColumnFamilies(1u).replicationTombstones, key.bytes, version.toByteArray())
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun malformedMarkersCannotForgeUpdateHistoryEvents() = runTest {
        val directory = createTestDBFolder("malformed-update-history-marker")
        try {
            val store = RocksDBDataStore.open(
                relativePath = directory, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = true,
            )
            try {
                val history = requireNotNull(store.getColumnFamilies(1u).updateHistory)
                assertMalformedUpdateHistoryMarkersCannotForgeEvents(store) { key, version ->
                    store.db.put(history, version.toReversedVersionBytes() + key.bytes, byteArrayOf(1, 0))
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun hardDeleteInCurrentOnlyModeErasesDormantHistory() = runTest {
        val directory = createTestDBFolder("retained-history-hard-delete")
        suspend fun open(retain: Boolean) = RocksDBDataStore.open(
            relativePath = directory, dataModelsById = mapOf(1u to Log), keepAllVersions = retain,
        )
        try {
            val historical = open(true)
            val key = try {
                assertIs<AddSuccess<Log>>(historical.execute(Log.add(Log("retained value"))).statuses.single()).key
            } finally {
                historical.close()
            }
            val current = open(false)
            try {
                assertIs<DeleteSuccess<Log>>(current.execute(Log.delete(key, hardDelete = true)).statuses.single())
                val history = requireNotNull(current.historyForHardDelete(current.getColumnFamilies(1u))).historic
                val actual = listOf(history.table, history.index).map { family ->
                    current.db.newIterator(family).use { it.seekToFirst(); it.isValid() }
                }
                assertEquals(listOf(false, false), actual)
            } finally {
                current.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun unindexedHardDeletesSurviveTombstoneCompactionAndKeyReuse() = runTest {
        val folder = createTestDBFolder("unindexed-hard-delete-history")
        suspend fun open(indexed: Boolean) = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = indexed,
        )
        try {
            val unindexed = open(false)
            val deletions = try {
                val compacted = assertIs<AddSuccess<Log>>(unindexed.execute(Log.add(Log("compacted tombstone", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0)))).statuses.single()).key
                val reusedTimestamp = LocalDateTime(2026, 1, 1, 0, 0, 1)
                val reused = assertIs<AddSuccess<Log>>(unindexed.execute(Log.add(Log("reused key", timestamp = reusedTimestamp))).statuses.single()).key
                val compactedVersion = assertIs<DeleteSuccess<Log>>(unindexed.execute(Log.delete(compacted, hardDelete = true)).statuses.single()).version
                unindexed.compactReplicationTombstones(compactedVersion)
                val reusedVersion = assertIs<DeleteSuccess<Log>>(unindexed.execute(Log.delete(reused, hardDelete = true)).statuses.single()).version
                assertIs<AddSuccess<Log>>(unindexed.execute(Log.add(reused to Log("new lifetime", timestamp = reusedTimestamp))).statuses.single())
                listOf(compacted to compactedVersion, reused to reusedVersion)
            } finally {
                unindexed.close()
            }
            repeat(2) {
                val indexed = open(true)
                try {
                    for ((key, version) in deletions) {
                        val updates = indexed.execute(Log.scanUpdateHistory(fromVersion = version, toVersion = version)).updates
                        assertEquals(1, updates.size, "Deletion at $version must survive tombstone compaction or key reuse")
                        val removal = assertIs<RemovalUpdate<Log>>(updates.single())
                        assertEquals(key, removal.key)
                        assertEquals(RemovalReason.HardDelete, removal.reason)
                    }
                } finally {
                    indexed.close()
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun restoresHardDeletesFromRetainedTombstonesDespiteLegacyCoverage() = runTest {
        val folder = createTestDBFolder("retained-hard-delete-history")
        suspend fun open(indexed: Boolean) = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = indexed,
        )
        try {
            val beforeDeletion = open(true)
            val key = try {
                assertIs<AddSuccess<Log>>(beforeDeletion.execute(Log.add(Log("will be deleted"))).statuses.single()).key
            } finally {
                beforeDeletion.close()
            }
            val unindexed = open(false)
            val version = try {
                val deleted = assertIs<DeleteSuccess<Log>>(unindexed.execute(Log.delete(key, hardDelete = true)).statuses.single())
                // Earlier releases could already have published their old coverage marker.
                unindexed.db.put(unindexed.getColumnFamilies(1u).model, StorageMaintenanceMetadataKey,
                    byteArrayOf(StorageFormat.CURRENT.toByte(), 7))
                deleted.version
            } finally {
                unindexed.close()
            }
            repeat(2) {
                val rebuilt = open(true)
                try {
                    val response = rebuilt.execute(Log.scanUpdateHistory(fromVersion = version, toVersion = version))
                    val removal = assertIs<RemovalUpdate<Log>>(response.updates.single())
                    assertEquals(key, removal.key)
                    assertEquals(version, removal.version)
                    assertEquals(RemovalReason.HardDelete, removal.reason)
                } finally {
                    rebuilt.close()
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun doesNotAdvertiseFullHistoryAfterAnUnretainedWrite() = runTest {
        val folder = createTestDBFolder("unretained-history")
        suspend fun open(retainHistory: Boolean) = RocksDBDataStore.open(
            relativePath = folder, keepAllVersions = retainHistory, dataModelsById = mapOf(1u to Log),
        )
        val values = Log("old")
        val key = Log.key(values)
        try {
            val historical = open(true)
            try {
                assertIs<AddSuccess<Log>>(historical.execute(Log.add(key to values)).statuses.single())
            } finally {
                historical.close()
            }
            open(false).close()
            open(true).close() // Changing configuration without committing data leaves history intact.
            val currentOnly = open(false)
            try {
                assertIs<ChangeSuccess<Log>>(currentOnly.execute(Log.change(key.change(
                    Change(Log.ref { message } with "current"),
                ))).statuses.single())
                assertEquals("current", currentOnly.execute(Log.get(key)).values.single().values { message })
            } finally {
                currentOnly.close()
            }
            assertFailsWith<StorageException> { open(true).close() }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun reenablingUpdateHistoryRestoresMissingVersionsDespiteLegacyReadyMarker() = runTest {
        val folder = createTestDBFolder("update-history-coverage")
        suspend fun open(indexed: Boolean) = RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = indexed,
            dataModelsById = mapOf(1u to Log),
        )
        val initial = Log("original")
        val key = Log.key(initial)
        suspend fun <T> withStore(indexed: Boolean, block: suspend (RocksDBDataStore) -> T): T {
            val store = open(indexed)
            try {
                return block(store)
            } finally {
                store.close()
            }
        }
        try {
            val addVersion = withStore(true) { store ->
                assertIs<AddSuccess<Log>>(store.execute(Log.add(key to initial)).statuses.single()).version
            }
            val middleVersion = withStore(false) { store ->
                val version = assertIs<ChangeSuccess<Log>>(store.execute(
                    Log.change(key.change(Change(Log.ref { message } with "while disabled"))),
                ).statuses.single()).version
                // Previous builds left only the original completion bit set.
                store.db.put(store.getColumnFamilies(1u).model, StorageMaintenanceMetadataKey,
                    byteArrayOf(StorageFormat.CURRENT.toByte(), 2))
                version
            }
            withStore(true) { store ->
                val response = store.execute(Log.scanUpdateHistory(limit = 10u))
                assertIs<FetchByUpdateHistoryIndex>(response.dataFetchType)
                assertEquals(listOf(middleVersion, addVersion), response.updates.map { it.version })
            }
            val laterVersion = withStore(false) { store ->
                assertIs<ChangeSuccess<Log>>(store.execute(
                    Log.change(key.change(Change(Log.ref { message } with "disabled again"))),
                ).statuses.single()).version
            }
            repeat(2) {
                withStore(true) { store ->
                    val response = store.execute(Log.scanUpdateHistory(limit = 10u))
                    assertIs<FetchByUpdateHistoryIndex>(response.dataFetchType)
                    assertEquals(listOf(laterVersion, middleVersion, addVersion), response.updates.map { it.version })
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun enablingUpdateHistoryIndexSkipsMalformedOverlongLatestVersion() = runTest {
        val folder = createTestDBFolder("update-history-backfill-malformed-latest")
        val values = Log("latest-state")
        val key = Log.key(values)

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = false,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to values)).statuses.first())
                val columnFamilies = dataStore.getColumnFamilies(Log)
                val latestKey = key.bytes + LAST_VERSION_INDICATOR
                val latest = dataStore.db.get(columnFamilies.table, latestKey)!!
                dataStore.db.put(columnFamilies.table, latestKey, latest + byteArrayOf(1))
            } finally {
                dataStore.close()
            }
        }

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = false,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(Log.scanUpdates(limit = 1u))

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertEquals(emptyList(), assertIs<OrderedKeysUpdate<Log>>(scanResponse.updates.first()).keys)
            } finally {
                dataStore.close()
            }
        }

        deleteFolder(folder)
    }

    @Test
    fun backfillUsesRetainedCreationWhenCurrentMetadataIsMalformed() = runTest {
        val folder = createTestDBFolder("update-history-backfill-malformed-creation")
        val values = Log("latest-state")
        val key = Log.key(values)

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to values)).statuses.first())
                val columnFamilies = dataStore.getColumnFamilies(Log)
                val current = dataStore.db.get(columnFamilies.keys, key.bytes)!!
                dataStore.db.put(columnFamilies.keys, key.bytes, current + byteArrayOf(1))
            } finally {
                dataStore.close()
            }
        }

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(
                    Log.scanUpdateHistory(
                        fromVersion = 0uL,
                        limit = 10u
                    )
                )

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertEquals(key, assertIs<AdditionUpdate<Log>>(scanResponse.updates.single()).key)
                assertEquals(emptyList(), dataStore.execute(Log.get(key)).values)
            } finally {
                dataStore.close()
            }
        }

        deleteFolder(folder)
    }

    @Test
    fun enablingUpdateHistoryIndexBackfillsLatestStateWithoutHistory() = runTest {
        val folder = createTestDBFolder("update-history-backfill-latest")
        val values = Log("latest-state")
        val key = Log.key(values)
        val modelId = 1u
        val models = mapOf(modelId to Log)

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = false,
            keepUpdateHistoryIndex = false,
            dataModelsById = models,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<Log>>(dataStore.execute(Log.add(key to values)).statuses.single())
                val other = assertIs<AddSuccess<Log>>(dataStore.execute(Log.add(
                    Log("other head", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0)),
                )).statuses.single())
                dataStore.processUpdate(UpdateResponse(Log, ChangeUpdate(key, other.version + 2uL, 0, emptyList())))
                // Released stores could have marked coverage complete while omitting the latest no-op.
                dataStore.db.put(dataStore.getColumnFamilies(modelId).model, StorageMaintenanceMetadataKey,
                    byteArrayOf(StorageFormat.CURRENT.toByte(), 3))
            } finally {
                dataStore.close()
            }
        }

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = false,
            keepUpdateHistoryIndex = true,
            dataModelsById = models,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(Log.scanUpdates(limit = 1u))

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertEquals(listOf(key), assertIs<OrderedKeysUpdate<Log>>(scanResponse.updates.first()).keys)
                assertEquals(key, assertIs<AdditionUpdate<Log>>(scanResponse.updates[1]).key)
                val newer = assertIs<AddSuccess<Log>>(dataStore.execute(Log.add(
                    Log("latest comparison", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 1)),
                )).statuses.single())
                assertReplayMovesHistoryWindow(dataStore, Log, key, newer.key, newer.version + 2uL)
            } finally {
                dataStore.close()
            }
        }

        deleteFolder(folder)
    }

    @Test
    fun enablingUpdateHistoryIndexReplaysHistoricChanges() = runTest {
        val folder = createTestDBFolder("update-history-backfill-history")
        val initial = Log("historic-state")
        val key = Log.key(initial)

        val (addVersion, watermark) = RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val addStatus = assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to initial)).statuses.first())
                val changeStatus = assertIs<ChangeSuccess<*>>(
                    dataStore.execute(
                        Log.change(
                            key.change(Change(Log.ref { message } with "historic-state-updated"))
                        )
                    ).statuses.first()
                )
                assertTrue(changeStatus.version > addStatus.version)
                val watermark = changeStatus.version + 2uL
                dataStore.processUpdate(UpdateResponse(Log, ChangeUpdate(key, watermark, 0, emptyList())))
                addStatus.version to watermark
            } finally {
                dataStore.close()
            }
        }

        RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(
                    Log.scanUpdateHistory(
                        fromVersion = addVersion + 1uL,
                        limit = 2u
                    )
                )

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertEquals(2, scanResponse.updates.size)
                val indexedWatermark = assertIs<ChangeUpdate<Log>>(scanResponse.updates.first())
                assertEquals(key, indexedWatermark.key)
                assertEquals(watermark, indexedWatermark.version)
                assertEquals(emptyList(), indexedWatermark.changes)
                assertEquals(key, assertIs<ChangeUpdate<Log>>(scanResponse.updates.last()).key)
                val catchUp = dataStore.execute(Log.scanUpdates(fromVersion = watermark))
                    .updates.filterIsInstance<ChangeUpdate<Log>>()
                assertEquals(listOf(watermark), catchUp.map { it.version })
                assertEquals(emptyList(), catchUp.single().changes)
            } finally {
                dataStore.close()
            }
        }

        deleteFolder(folder)
    }
}
