package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import maryk.datastore.foundationdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.test.assertUnknownSoftDeleteFlagDoesNotMakeRecordLive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.remote.awaitBoundPort
import maryk.datastore.shared.readVerifiedUpdateHistory
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreState
import maryk.datastore.shared.DataStoreRestoreResult
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.test.assertRestoreRefusesAnIncompleteTargetDirectory
import kotlin.test.assertContains
import maryk.datastore.foundationdb.model.modelUpdateHistoryLifetimePrefix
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
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.models.key
import maryk.datastore.foundationdb.model.modelUpdateHistoryCoverageKey
import maryk.datastore.foundationdb.model.modelReplicationTombstoneBackfillCompleteKey
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packHistoricTableKey
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.test.assertMalformedUpdateHistoryMarkersCannotForgeEvents
import maryk.datastore.test.assertLiveReplicationUsesTheRecordRevision
import maryk.datastore.test.assertBackfillRejectsHiddenRecord
import maryk.datastore.test.assertTombstoneBackfillPreservesLiveReplication
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.test.assertTombstoneBackfillKeepsLiveScanOrder
import maryk.datastore.test.assertStaleDeletionMarkersDoNotRankLiveRecords
import maryk.datastore.test.assertScanUpdatesRejectsAStaleIndexEntryForTheLiveHead
import maryk.datastore.test.assertNewestFirstScanKeepsBoundaryTies
import maryk.core.models.migration.StorageFormat
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.assertReplayMovesHistoryWindow
import maryk.test.models.Log
import maryk.foundationdb.Range
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class UpdateHistoryBackfillTest {
    @Test
    fun unknownSoftDeleteFlagFailsReadsAndBackup() = runTest {
        withHistoryMutationStore { _, writer ->
            assertUnknownSoftDeleteFlagDoesNotMakeRecordLive(writer) { key, version, historic ->
                val dirs = writer.getTableDirs(1u) as HistoricTableDirectories
                val row = if (historic) packVersionedKey(dirs.historicTablePrefix, key.bytes,
                    encodeZeroFreeUsing01(byteArrayOf(SOFT_DELETE_INDICATOR)), version = version.toByteArray())
                else packKey(dirs.tablePrefix, key.bytes + SOFT_DELETE_INDICATOR)
                val original = writer.runTransaction { tr ->
                    val value = requireNotNull(tr.get(row).awaitResult())
                    tr.set(row, value.copyOf().also { it[it.lastIndex] = 2 })
                    value
                }
                suspend { writer.runTransaction { it.set(row, original) } }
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
        val path = listOf("maryk", "test", "unindexed-compaction", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = keepHistory, keepUpdateHistoryIndex = false)
        try {
            val dirs = store.getTableDirs(1u)
            assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                store.runTransaction(1u) { tr ->
                    tr.clear(packKey(dirs.keysPrefix, key.bytes))
                    tr.set(packKey(dirs.replicationTombstonePrefix, key.bytes), version.toByteArray())
                }
            }, checkPreserved = { key, version ->
                val row = store.runTransaction(1u) { it.get(packKey(dirs.replicationTombstonePrefix, key.bytes)).awaitResult() }
                assertContentEquals(version.toByteArray(), row)
            }, verifyRepair = false)
        } finally {
            store.close()
        }
    }

    @Test
    fun compactionRejectsTombstoneWhenPrimaryRowsSurvive() = runTest {
        val path = listOf("maryk", "test", "conflicting-compaction-tombstone", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = false, keepUpdateHistoryIndex = true)
        try {
            val dirs = store.getTableDirs(1u)
            val history = requireNotNull(dirs.updateHistoryPrefix)
            assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                store.runTransaction(1u) { tr ->
                    tr.clear(packKey(dirs.keysPrefix, key.bytes))
                    tr.set(packKey(dirs.replicationTombstonePrefix, key.bytes), version.toByteArray())
                }
            }, checkPreserved = { key, version ->
                store.runTransaction(1u) { tr ->
                    assertContentEquals(version.toByteArray(), tr.get(packKey(dirs.replicationTombstonePrefix, key.bytes)).awaitResult())
                    assertEquals(null, tr.get(packKey(history, version.toReversedVersionBytes(), key.bytes)).awaitResult())
                }
            })
        } finally {
            store.close()
        }
    }

    @Test
    fun staleDeletionMarkersDoNotRankLiveRecords() = runTest {
        withHistoryMutationStore { _, writer ->
            val history = requireNotNull(writer.getTableDirs(1u).updateHistoryPrefix)
            assertStaleDeletionMarkersDoNotRankLiveRecords(writer) { key, version ->
                val row = packKey(history, version.toReversedVersionBytes(), key.bytes)
                writer.runTransaction(1u) { it.set(row, byteArrayOf(1)) }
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
            val history = requireNotNull(writer.getTableDirs(1u).updateHistoryPrefix)
            assertScanUpdatesRejectsAStaleIndexEntryForTheLiveHead(writer) { key, version ->
                writer.runTransaction(1u) { it.clear(packKey(history, version.toReversedVersionBytes(), key.bytes)) }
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
                val prefix = writer.getTableDirs(1u).keysPrefix
                writer.runTransaction(1u) { it.clear(packKey(prefix, key.bytes)) }
            }
        }
    }

    @Test
    fun finiteHistoryRejectsDeletionOfHiddenRecord() = runTest {
        withHistoryMutationStore { _, writer ->
            val dirs = writer.getTableDirs(1u) as HistoricTableDirectories
            assertFiniteHistoryRejectsDeletionOfHiddenRecord(writer) { key, _, deletion ->
                writer.runTransaction(1u) { tr ->
                    tr.clear(packKey(dirs.keysPrefix, key.bytes))
                    tr.clear(packKey(dirs.historicTablePrefix, key.bytes))
                    tr.set(packKey(requireNotNull(dirs.updateHistoryPrefix), deletion.toReversedVersionBytes(), key.bytes), byteArrayOf(1))
                }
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
            val dirs = writer.getTableDirs(1u)
            assertDamagedReplicationMarkerStopsMutation(writer, check) { key ->
                writer.runTransaction(1u) { tr ->
                    tr.set(packKey(dirs.replicationTombstonePrefix, key.bytes), byteArrayOf(1))
                }
            }
        }
    }

    @Test
    fun missingPrimaryRevisionFailsHistory() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.History)

    @Test
    fun missingPrimaryRevisionFailsBackup() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.Backup)

    @Test
    fun missingPrimaryRevisionFailsIndexAudit() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.IndexAudit)

    private fun checkMissingPrimaryRevision(check: MissingRetainedRevisionCheck) = runTest {
        withHistoryMutationStore { _, writer ->
            val dirs = writer.getTableDirs(1u) as HistoricTableDirectories
            val reference = Log.ref { message }.toStorageByteArray()
            assertIndexedRevisionRequiresPrimaryEvidence(writer, check) { key, version ->
                writer.runTransaction(1u) { tr ->
                    tr.clear(packHistoricTableKey(dirs.historicTablePrefix, key.bytes, reference, version.toByteArray()))
                }
            }
        }
    }

    @Test
    fun staleReplicationCannotEraseRecordWithInvertedVersions() = runTest {
        withHistoryMutationStore { _, writer ->
            val dirs = writer.getTableDirs(1u)
            assertReplicationRejectsInvalidRecordHead(writer) { key ->
                writer.runTransaction(1u) { tr ->
                    tr.set(packKey(dirs.tablePrefix, key.bytes), 5uL.toByteArray())
                }
            }
        }
    }

    @Test
    fun staleReplicationCannotEraseRecordWithMissingLatestVersion() = runTest {
        withHistoryMutationStore { _, writer ->
            val dirs = writer.getTableDirs(1u)
            assertReplicationRejectsInvalidRecordHead(writer) { key ->
                writer.runTransaction(1u) { tr -> tr.clear(packKey(dirs.tablePrefix, key.bytes)) }
            }
        }
    }

    @Test
    fun replicationRefusesTombstoneWithSurvivingPrimaryRows() = runTest {
        withHistoryMutationStore { _, writer ->
            val dirs = writer.getTableDirs(1u)
            assertReplicationDoesNotAcknowledgeAConflictingTombstone(writer) { key, tombstone ->
                writer.runTransaction(1u) { tr ->
                    tr.clear(packKey(dirs.keysPrefix, key.bytes))
                    tr.set(packKey(dirs.replicationTombstonePrefix, key.bytes), tombstone.toByteArray())
                }
            }
        }
    }

    @Test
    fun backfillDoesNotTurnContradictoryTombstoneIntoNewestLiveRevision() = runTest {
        val path = listOf("maryk", "test", "tombstone-backfill-live-order", Uuid.random().toString())
        assertTombstoneBackfillKeepsLiveScanOrder(
            open = { indexed -> FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = indexed) },
            addContradictoryTombstone = { store, key, version ->
                store.runTransaction { it.set(packKey(store.getTableDirs(1u).replicationTombstonePrefix, key.bytes), version.toByteArray()) }
            },
        )
    }

    @Test
    fun currentOnlyAddRejectsHiddenRetainedHistory() = runTest {
        val path = listOf("maryk", "test", "hidden-retained-primary", Uuid.random().toString())
        suspend fun open(history: Boolean) = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to Log), keepAllVersions = history, keepUpdateHistoryIndex = false,
        )
        val original = Log("retained snapshot")
        val historical = open(true)
        val key = try {
            val added = assertIs<AddSuccess<Log>>(historical.execute(Log.add(original)).statuses.single())
            val dirs = historical.getTableDirs(1u)
            historical.runTransaction(1u) { tr ->
                tr.clear(packKey(dirs.keysPrefix, added.key.bytes))
                val primary = packKey(dirs.tablePrefix, added.key.bytes)
                tr.clear(Range(primary, primary.nextByteInSameLength()))
            }
            added.key
        } finally {
            historical.close()
        }
        val current = open(false)
        try {
            val replacement = original.copy { message with "replacement" }
            assertIs<ServerFail<Log>>(current.execute(Log.add(key to replacement)).statuses.single())
        } finally {
            current.close()
        }
    }

    private fun checkMutationRejectsMissingDirectory(replicatedDelete: Boolean) = runTest {
        withHistoryMutationStore { _, writer ->
            assertMutationRejectsMissingDirectory(writer, replicatedDelete) { key ->
                val prefix = writer.getTableDirs(1u).keysPrefix
                writer.runTransaction(1u) { it.clear(packKey(prefix, key.bytes)) }
            }
        }
    }

    private fun checkDamagedDeletionHistory(action: DamagedDeletionHistory) = runTest {
        withHistoryMutationStore { reader, writer ->
            assertDamagedDeletionHistoryIsHandled(reader, writer, action) { key, version ->
                val prefix = requireNotNull(writer.getTableDirs(1u).updateHistoryPrefix)
                val row = packKey(prefix, version.toReversedVersionBytes(), key.bytes)
                writer.runTransaction(1u) {
                    if (action == DamagedDeletionHistory.Compact || action == DamagedDeletionHistory.ReuseKey) it.clear(row)
                    else it.set(row, byteArrayOf(0))
                }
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
                val dirs = writer.getTableDirs(1u) as HistoricTableDirectories
                writer.runTransaction(1u) {
                    val prefix = packKey(dirs.historicTablePrefix, key.bytes)
                    if (retainHistoryRows) it.clear(prefix) else it.clear(Range(prefix, prefix.nextByteInSameLength()))
                    it.clear(packKey(requireNotNull(dirs.updateHistoryPrefix), version.toReversedVersionBytes(), key.bytes))
                }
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
        val directory = listOf("maryk", "remote-history-hidden-record", Uuid.random().toString())
        assertRestoreRefusesAnIncompleteTargetDirectory(
            history = history,
            merge = merge,
            archiveContainsHiddenKey = true,
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, keepAllVersions = history, dataModelsById = mapOf(1u to model)) },
            removeCurrentKey = { store, key ->
                val keys = store.getTableDirs(1u).keysPrefix
                store.runTransaction(1u) { it.clear(packKey(keys, key)) }
            },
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
    }

    private suspend fun withRemoteRestoreTarget(store: FoundationDBDataStore, block: suspend (RemoteDataStore) -> DataStoreRestoreResult): DataStoreRestoreResult {
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        try {
            val port = server.awaitBoundPort()
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { return block(remote) } finally { remote.close() }
        } finally { server.stop(500, 500) }
    }

    @Test
    fun revertedValueKeepsEveryRevisionAcrossReopenAndRestore() = runTest {
        val id = Uuid.random().toString()
        assertRevertedValueHistory { name ->
            FoundationDBDataStore.open(directoryPath = listOf("maryk", "test", "reverted", id, name),
                dataModelsById = mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true)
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
                    val modelPrefix = source.getTableDirs(1u).modelPrefix
                    source.runTransaction(1u) { it.clear(packKey(modelPrefix, modelUpdateHistoryLifetimePrefix, key.bytes)) }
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
                val modelPrefix = writer.getTableDirs(1u).modelPrefix
                writer.runTransaction(1u) { it.clear(packKey(modelPrefix, modelUpdateHistoryLifetimePrefix, key.bytes)) }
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

    private suspend fun withHistoryMutationStore(block: suspend (FoundationDBDataStore, FoundationDBDataStore) -> Unit) {
        val path = listOf("maryk", "test", "history-paging-mutation", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = historyPagingMutationModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        val reader = open()
        try {
            val writer = open()
            try {
                block(reader, writer)
            } finally {
                writer.close()
            }
        } finally {
            reader.close()
        }
    }

    @Test
    fun verificationRevisitsOnlyTheOverflowingRecord() = runTest {
        withHistoryMutationStore { store, _ ->
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            assertPagedRevisionVerification(store, { store.checkUpdateHistoryIndex(1u, false, revisionPageSize = it) }) { key, version ->
                store.runTransaction(1u) { it.clear(packKey(history, version.toReversedVersionBytes(), key.bytes)) }
            }
        }
    }

    @Test
    fun repairsMissingUpdateHistoryRevisions() = runTest {
        val path = listOf("maryk", "test", "missing-update-history", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            assertMissingUpdateHistoryRepair(store) { key, version ->
                store.runTransaction(1u) { it.clear(packKey(history, version.toReversedVersionBytes(), key.bytes)) }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun verificationAndRepairCheckRevisionsBeyondTheFirstHistoryBatch() = runTest {
        withHistoryMutationStore { store, _ ->
            val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("initial"))).statuses.single())
            var oldestChange = 0uL
            repeat(280) { index ->
                val change = Log.change(record.key.change(Change(Log.ref { message } with "revision $index")))
                val result = assertIs<ChangeSuccess<Log>>(store.execute(change).statuses.single())
                if (index == 0) oldestChange = result.version
            }
            assertTrue(store.verifyUpdateHistoryIndex(1u))
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            store.runTransaction(1u) {
                it.clear(packKey(history, oldestChange.toReversedVersionBytes(), record.key.bytes))
            }
            assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(Log.scanUpdateHistory(limit = 1u)) }
            assertFalse(store.verifyUpdateHistoryIndex(1u))
            store.repairUpdateHistoryIndex(1u)
            assertTrue(store.verifyUpdateHistoryIndex(1u))
        }
    }

    @Test
    fun historyContinuationDetectsMissingEarlierRevision() = runTest {
        val path = listOf("maryk", "test", "missing-history-continuation", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            assertHistoryContinuationDetectsMissingRow(store) { key, version ->
                store.runTransaction(1u) { it.clear(packKey(history, version.toReversedVersionBytes(), key.bytes)) }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun repairsMissingUpdateEntriesInCurrentOnlyMode() = runTest {
        val path = listOf("maryk", "test", "missing-current-update-index", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = false, keepUpdateHistoryIndex = true)
        try {
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            assertMissingCurrentUpdateIndexRepair(store) { key, version, _ ->
                store.runTransaction(1u) { it.clear(packKey(history, version.toReversedVersionBytes(), key.bytes)) }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun reopeningDoesNotBackfillTombstoneOverHiddenPrimaryData() = runTest {
        val path = listOf("maryk", "test", "hidden-tombstone-backfill", Uuid.random().toString())
        suspend fun open(indexed: Boolean) = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = false, keepUpdateHistoryIndex = indexed)
        assertBackfillRejectsHiddenRecord(
            open = { open(true) },
            removeDirectoryAndPrepareBackfill = { store, key, version ->
                val dirs = store.getTableDirs(1u)
                store.runTransaction { tr ->
                    val row = packKey(dirs.keysPrefix, key.bytes)
                    val directory = requireNotNull(tr.get(row).awaitResult())
                    tr.clear(row)
                    tr.clear(packKey(dirs.modelPrefix, modelUpdateHistoryCoverageKey))
                    tr.clear(packKey(dirs.modelPrefix, StorageMaintenanceMetadataKey))
                    tr.clear(packKey(dirs.modelPrefix, modelReplicationTombstoneBackfillCompleteKey))
                    tr.set(packKey(requireNotNull(dirs.updateHistoryPrefix), version.toReversedVersionBytes(), key.bytes), byteArrayOf(1))
                    directory
                }
            },
            restoreDirectoryAndReadTombstone = { key, directory ->
                val recovery = open(false)
                try {
                    val dirs = recovery.getTableDirs(1u)
                    recovery.runTransaction { tr ->
                        tr.set(packKey(dirs.keysPrefix, key.bytes), directory)
                        tr.get(packKey(dirs.replicationTombstonePrefix, key.bytes)).awaitResult()
                    }
                } finally {
                    recovery.close()
                }
            },
        )
    }

    @Test
    fun backfillDoesNotPromoteContradictoryHardDeleteMarkers() = runTest {
        val directory = listOf("maryk", "test", "contradictory-backfill", Uuid.random().toString())
        assertTombstoneBackfillPreservesLiveReplication(
            open = { FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = true) },
            prepare = { store, live, falseDelete, erased ->
                val dirs = store.getTableDirs(1u)
                store.runTransaction { tr ->
                    tr.clear(packKey(dirs.modelPrefix, modelUpdateHistoryCoverageKey))
                    tr.clear(packKey(dirs.modelPrefix, StorageMaintenanceMetadataKey))
                    tr.clear(packKey(dirs.modelPrefix, modelReplicationTombstoneBackfillCompleteKey))
                    tr.clear(packKey(dirs.modelPrefix, RestoreDeletionBackfillKey))
                    tr.clear(packKey(dirs.modelPrefix, retainedRestoreDeletionKey(erased.key.bytes)))
                    tr.clear(packKey(dirs.replicationTombstonePrefix, erased.key.bytes))
                    tr.set(packKey(requireNotNull(dirs.updateHistoryPrefix), falseDelete.toReversedVersionBytes(), live.bytes), byteArrayOf(1))
                }
            },
            hasTombstone = { store, key ->
                val dirs = store.getTableDirs(1u)
                store.runTransaction { transaction ->
                    val pending = transaction.get(packKey(dirs.replicationTombstonePrefix, key.bytes)).awaitResult()
                    assertContentEquals(pending, transaction.get(packKey(dirs.modelPrefix, retainedRestoreDeletionKey(key.bytes))).awaitResult())
                    pending != null
                }
            },
        )
    }

    @Test
    fun contradictoryTombstoneCannotAcknowledgeUnappliedLiveMutations() = runTest {
        val directory = listOf("maryk", "test", "contradictory-tombstone", Uuid.random().toString())
        val store = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to Log))
        try {
            assertLiveReplicationUsesTheRecordRevision(store) { key, version ->
                store.runTransaction { it.set(packKey(store.getTableDirs(1u).replicationTombstonePrefix, key.bytes), version.toByteArray()) }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun malformedMarkersCannotForgeUpdateHistoryEvents() = runTest {
        val directory = listOf("maryk", "test", "malformed-update-history-marker", Uuid.random().toString())
        val store = FoundationDBDataStore.open(
            directoryPath = directory, dataModelsById = mapOf(1u to Log), keepUpdateHistoryIndex = true,
        )
        try {
            val history = requireNotNull(store.getTableDirs(1u).updateHistoryPrefix)
            assertMalformedUpdateHistoryMarkersCannotForgeEvents(store) { key, version ->
                store.runTransaction { it.set(packKey(history, version.toReversedVersionBytes(), key.bytes), byteArrayOf(1, 0)) }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun hardDeleteInCurrentOnlyModeErasesDormantHistory() = runTest {
        val directory = listOf("maryk", "test", "retained-history-hard-delete", Uuid.random().toString())
        suspend fun open(retain: Boolean) = FoundationDBDataStore.open(
            directoryPath = directory, dataModelsById = mapOf(1u to Log), keepAllVersions = retain,
        )
        val historical = open(true)
        val key = try {
            assertIs<AddSuccess<Log>>(historical.execute(Log.add(Log("retained value"))).statuses.single()).key
        } finally {
            historical.close()
        }
        val current = open(false)
        try {
            assertIs<DeleteSuccess<Log>>(current.execute(Log.delete(key, hardDelete = true)).statuses.single())
            val families = current.openTableDirs(1u, Log.Meta.name, historic = true) as HistoricTableDirectories
            val actual = current.runTransaction { transaction ->
                listOf(families.historicTablePrefix, families.historicIndexPrefix).map { prefix ->
                    val cursor = transaction.getRange(Range.startsWith(prefix), 1).iterator()
                    try { cursor.hasNext() } finally { cursor.cancel() }
                }
            }
            assertEquals(listOf(false, false), actual)
        } finally {
            current.close()
        }
    }

    @Test
    fun unindexedHardDeletesSurviveTombstoneCompactionAndKeyReuse() = runTest {
        val directory = listOf("maryk", "test", "unindexed-hard-delete-history", Uuid.random().toString())
        suspend fun open(indexed: Boolean) = FoundationDBDataStore.open(
            directoryPath = directory, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = indexed,
        )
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
    }

    @Test
    fun restoresHardDeletesFromRetainedTombstonesDespiteLegacyCoverage() = runTest {
        val directory = listOf("maryk", "test", "retained-hard-delete-history", Uuid.random().toString())
        suspend fun open(indexed: Boolean) = FoundationDBDataStore.open(
            directoryPath = directory, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = indexed,
        )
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
            unindexed.runTransaction(1u) { transaction ->
                val modelPrefix = unindexed.getTableDirs(1u).modelPrefix
                transaction.set(packKey(modelPrefix, modelUpdateHistoryCoverageKey), byteArrayOf(1))
            }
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
    }

    @Test
    fun committedUnretainedWriteFencesHistoricalReadersAndReopens() = runTest {
        val directory = listOf("maryk", "test", "unretained-history", Uuid.random().toString())
        suspend fun open(retainHistory: Boolean) = FoundationDBDataStore.open(
            directoryPath = directory, keepAllVersions = retainHistory, dataModelsById = mapOf(1u to Log),
        )
        val values = Log("old")
        val key = Log.key(values)
        val historical = open(true)
        try {
            assertIs<AddSuccess<Log>>(historical.execute(Log.add(key to values)).statuses.single())
            val currentOnly = open(false)
            try {
                open(true).close()
                val changed = assertIs<ChangeSuccess<Log>>(currentOnly.execute(Log.change(key.change(
                    Change(Log.ref { message } with "current"),
                ))).statuses.single())
                assertEquals("current", currentOnly.execute(Log.get(key)).values.single().values { message })
                assertFailsWith<StorageException> { historical.execute(Log.get(key, toVersion = changed.version)) }
                assertFailsWith<StorageException> { open(true).close() }
            } finally {
                currentOnly.close()
            }
        } finally {
            historical.close()
        }
    }

    @Test
    fun reenablingUpdateHistoryRepairsCoverageAndFencesUnindexedConnections() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-coverage", Uuid.random().toString())
        suspend fun open(indexed: Boolean) = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = true,
            keepUpdateHistoryIndex = indexed,
            dataModelsById = mapOf(1u to Log),
        )
        val initial = Log("original")
        val key = Log.key(initial)
        val indexed = open(true)
        try {
            val addVersion = assertIs<AddSuccess<Log>>(indexed.execute(Log.add(key to initial)).statuses.single()).version
            val unindexed = open(false)
            try {
                assertFailsWith<StorageException> { indexed.execute(Log.scanUpdateHistory(limit = 10u)) }
                val middleVersion = assertIs<ChangeSuccess<Log>>(unindexed.execute(
                    Log.change(key.change(Change(Log.ref { message } with "while disabled"))),
                ).statuses.single()).version
                unindexed.runTransaction(1u) { transaction ->
                    // The old build left this maintenance bit set after disabling the index.
                    transaction.set(packKey(unindexed.getTableDirs(1u).modelPrefix, StorageMaintenanceMetadataKey),
                        byteArrayOf(StorageFormat.CURRENT.toByte(), 3))
                }
                val restored = open(true)
                try {
                    assertFailsWith<StorageException> { unindexed.runTransaction(1u) {} }
                    val lastVersion = assertIs<ChangeSuccess<Log>>(restored.execute(
                        Log.change(key.change(Change(Log.ref { message } with "after reenable"))),
                    ).statuses.single()).version
                    val response = restored.execute(Log.scanUpdateHistory(limit = 10u))
                    assertIs<FetchByUpdateHistoryIndex>(response.dataFetchType)
                    assertEquals(listOf(lastVersion, middleVersion, addVersion), response.updates.map { it.version })
                } finally {
                    restored.close()
                }
            } finally {
                unindexed.close()
            }
        } finally {
            indexed.close()
        }
    }

    @Test
    fun enablingUpdateHistoryIndexSkipsMalformedOverlongLatestVersion() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-backfill-malformed-latest", Uuid.random().toString())
        val values = Log("latest-state")
        val key = Log.key(values)

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = false,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to values)).statuses.first())
                val tableDirs = dataStore.getTableDirs(Log)
                val latestKey = packKey(tableDirs.tablePrefix, key.bytes)
                dataStore.runTransaction { tr ->
                    val latest = tr.get(latestKey).awaitResult()!!
                    tr.set(latestKey, latest + byteArrayOf(1))
                }
            } finally {
                dataStore.close()
            }
        }

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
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
    }

    @Test
    fun backfillUsesRetainedCreationWhenCurrentMetadataIsMalformed() = runTest {
        val path = listOf("maryk", "test", "backfill-retained-creation", Uuid.random().toString())
        suspend fun open(indexed: Boolean) = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = indexed,
        )
        val writer = open(false)
        val added = try {
            assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("retained"))).statuses.single()).also { result ->
                val keyRow = packKey(writer.getTableDirs(1u).keysPrefix, result.key.bytes)
                writer.runTransaction(1u) { tr ->
                    tr.set(keyRow, requireNotNull(tr.get(keyRow).awaitResult()) + byteArrayOf(1))
                }
            }
        } finally {
            writer.close()
        }
        val reader = open(true)
        try {
            val update = assertIs<AdditionUpdate<Log>>(reader.execute(Log.scanUpdateHistory()).updates.single())
            assertEquals(added.key, update.key)
            assertEquals(added.version, update.version)
            assertEquals(emptyList(), reader.execute(Log.get(added.key)).values)
        } finally {
            reader.close()
        }
    }

    @Test
    fun enablingUpdateHistoryIndexBackfillsSoftDeleteVersion() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-backfill-soft-delete", Uuid.random().toString())
        val values = Log("soft-delete-state")
        val key = Log.key(values)

        val deleteVersion = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = true,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to values)).statuses.first())
                assertIs<DeleteSuccess<*>>(
                    dataStore.execute(Log.delete(key, hardDelete = false)).statuses.first()
                ).version
            } finally {
                dataStore.close()
            }
        }

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(
                    Log.scanUpdateHistory(
                        fromVersion = deleteVersion,
                        limit = 10u,
                        filterSoftDeleted = false
                    )
                )

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertTrue(
                    scanResponse.updates
                        .filterIsInstance<ChangeUpdate<Log>>()
                        .any { it.key == key && it.version == deleteVersion }
                )
            } finally {
                dataStore.close()
            }
        }
    }

    @Test
    fun enablingUpdateHistoryIndexBackfillsLatestStateWithoutHistory() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-backfill-latest", Uuid.random().toString())
        val values = Log("latest-state")
        val key = Log.key(values)
        val modelId = 1u
        val models = mapOf(modelId to Log)

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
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
                dataStore.runTransaction(modelId) { transaction ->
                    val modelPrefix = dataStore.getTableDirs(modelId).modelPrefix
                    transaction.set(packKey(modelPrefix, StorageMaintenanceMetadataKey),
                        byteArrayOf(StorageFormat.CURRENT.toByte(), 3))
                }
            } finally {
                dataStore.close()
            }
        }

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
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
    }

    @Test
    fun enablingUpdateHistoryIndexReplaysHistoricChanges() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-backfill-history", Uuid.random().toString())
        val initial = Log("historic-state")
        val key = Log.key(initial)

        val (addVersion, watermark) = FoundationDBDataStore.open(
            directoryPath = directoryPath,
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

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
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
    }

    @Test
    fun enablingUpdateHistoryIndexReplaysLargeHistoryInChunks() = runTest {
        val directoryPath = listOf("maryk", "test", "update-history-backfill-large-history", Uuid.random().toString())
        val initial = Log("historic-state")
        val key = Log.key(initial)

        val firstChangeVersion = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = true,
            keepUpdateHistoryIndex = false,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                assertIs<AddSuccess<*>>(dataStore.execute(Log.add(key to initial)).statuses.first())

                var firstVersion: ULong? = null
                repeat(300) { index ->
                    val status = assertIs<ChangeSuccess<*>>(
                        dataStore.execute(
                            Log.change(
                                key.change(Change(Log.ref { message } with "historic-state-$index"))
                            )
                        ).statuses.first()
                    )
                    if (firstVersion == null) {
                        firstVersion = status.version
                    }
                }

                firstVersion ?: error("Expected at least one change version")
            } finally {
                dataStore.close()
            }
        }

        FoundationDBDataStore.open(
            directoryPath = directoryPath,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        ).let { dataStore ->
            try {
                val scanResponse = dataStore.execute(
                    Log.scanUpdateHistory(
                        fromVersion = firstChangeVersion,
                        limit = 500u
                    )
                )

                assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
                assertTrue(scanResponse.updates.filterIsInstance<ChangeUpdate<Log>>().isNotEmpty())
            } finally {
                dataStore.close()
            }
        }
    }
}
