package maryk.datastore.indexeddb

import maryk.datastore.test.assertUnknownSoftDeleteFlagDoesNotMakeRecordLive
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.StorageException
import maryk.core.query.changes.Change
import maryk.datastore.indexeddb.processors.updateHistoryLifetimeKey
import maryk.datastore.shared.readVerifiedUpdateHistory
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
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
import maryk.datastore.test.seedHistoryForRecovery
import maryk.datastore.test.assertHistoryPagingErasureAtTiedRangeBoundary
import maryk.datastore.test.assertReferencedHistoryPagingChecksLaterRanges
import maryk.datastore.test.assertReferencedHistoryPagingIgnoresErasureBehindCursor
import maryk.datastore.test.assertReferencedHistoryPagingKeepsUnchangedMatches
import maryk.datastore.test.assertReferencedHistoryPagingRejectsRetroactiveEdit
import maryk.datastore.test.historyPagingMutationModels
import maryk.datastore.test.assertMissingCurrentUpdateIndexRepair
import maryk.datastore.test.assertHistoryContinuationDetectsMissingRow
import maryk.datastore.test.assertMissingUpdateHistoryRepair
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
import maryk.datastore.indexeddb.processors.createHistoricSnapshotRowKey
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.decodeCurrentSnapshot
import maryk.datastore.indexeddb.processors.encodeCurrentSnapshot
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.toBigEndianBytes
import maryk.datastore.indexeddb.processors.createHardDeleteHistoryRowKey
import maryk.datastore.test.assertLiveReplicationUsesTheRecordRevision
import maryk.datastore.test.assertBackfillRejectsHiddenRecord
import maryk.datastore.test.assertTombstoneBackfillPreservesLiveReplication
import maryk.test.models.Log
import maryk.test.models.SimpleMarykModel
import maryk.datastore.shared.encryption.ContextualFieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionContext
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertContentEquals

class UpdateHistoryMalformedEntryTest {
    @Test
    fun overlongPropertyQualifierFailsSnapshotProjection() = runTest {
        withHistoryMutationStore { _, writer ->
            val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("stored"))).statuses.single())
            val (meta, rows) = decodeCurrentSnapshot(requireNotNull(writer.byteStore.get("k:1", added.key.bytes)))
            val alias = byteArrayOf(0x89.toByte(), 0) to (byteArrayOf(1) + "alias".encodeToByteArray())
            writer.byteStore.put("k:1", added.key.bytes, encodeCurrentSnapshot(meta, rows + alias))
            val select = Log.graph { listOf(message) }
            assertFails { writer.execute(Log.get(added.key, select = select)) }
        }
    }

    @Test
    fun unknownSoftDeleteFlagFailsReadsAndBackup() = runTest {
        withHistoryMutationStore { _, writer ->
            assertUnknownSoftDeleteFlagDoesNotMakeRecordLive(writer) { key, version, historic ->
                val table = if (historic) "ht:1" else "k:1"
                val row = if (historic) createHistoricSnapshotRowKey(key.bytes, version) else key.bytes
                val original = requireNotNull(writer.byteStore.get(table, row))
                writer.byteStore.put(table, row, original.copyOf().also { it[16] = 2 })
                suspend { writer.byteStore.put(table, row, original) }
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
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("unindexed-compaction-${Random.nextInt()}", mapOf(1u to Log),
            keepAllVersions = keepHistory, keepUpdateHistoryIndex = false)
        try {
            assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                store.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("k:1", key.bytes),
                    IndexedDbWriteOperation.Put("hd:1", key.bytes, version.toBigEndianBytes()),
                ))
            }, checkPreserved = { key, version ->
                assertContentEquals(version.toBigEndianBytes(), store.byteStore.get("hd:1", key.bytes))
            }, verifyRepair = false)
        } finally {
            store.close()
        }
    }

    @Test
    fun compactionRejectsTombstoneWhenPrimaryRowsSurvive() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("conflicting-compaction-tombstone-${Random.nextInt()}", mapOf(1u to Log),
            keepAllVersions = false, keepUpdateHistoryIndex = true)
        try {
            assertCompactionRejectsConflictingTombstone(store, prepare = { key, version ->
                store.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("k:1", key.bytes),
                    IndexedDbWriteOperation.Put("hd:1", key.bytes, version.toBigEndianBytes()),
                ))
            }, checkPreserved = { key, version ->
                assertContentEquals(version.toBigEndianBytes(), store.byteStore.get("hd:1", key.bytes))
                assertNull(store.byteStore.get("uh:1", createUpdateHistoryRowKey(version, key.bytes)))
                assertNull(store.byteStore.get("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version)))
            })
        } finally {
            store.close()
        }
    }

    @Test
    fun compactionDoesNotRetainADeletionContradictedByTheCurrentRecord() = runTest {
        installIndexedDbForTests()
        for (historyIndex in listOf(false, true)) {
            val store = IndexedDbDataStore.open("contradictory-restore-deletion-${Random.nextInt()}", mapOf(1u to Log),
                keepAllVersions = true, keepUpdateHistoryIndex = historyIndex)
            try {
                val add = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("still live"))).statuses.single())
                val contradiction = add.version + 100uL
                store.byteStore.put("hd:1", add.key.bytes, contradiction.toBigEndianBytes())

                store.compactReplicationTombstones(contradiction)

                assertNull(store.byteStore.get("hd:1", add.key.bytes))
                assertNull(store.byteStore.get("meta", restoreDeletionKey(1u, add.key.bytes)))
                assertEquals("still live", store.execute(Log.get(add.key)).values.single().values { message })
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun repairsMissingKeyOrderedDeletionAfterTombstoneCompaction() = runTest {
        withHistoryMutationStore { reader, writer ->
            val erased = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("erase me"))).statuses.single())
            val deletion = assertIs<DeleteSuccess<Log>>(
                writer.execute(Log.delete(erased.key, hardDelete = true)).statuses.single()
            )
            writer.compactReplicationTombstones(deletion.version)
            writer.byteStore.delete("hdk:1", createHardDeleteHistoryRowKey(erased.key.bytes, deletion.version))
            assertNull(writer.byteStore.get("hd:1", erased.key.bytes))
            val history = assertIs<RemovalUpdate<Log>>(reader.execute(Log.getUpdateHistory(erased.key)).updates.single())
            assertEquals(listOf(history), reader.execute(Log.getUpdateHistory(
                erased.key, fromVersion = deletion.version, toVersion = deletion.version,
            )).updates)
            val catchUp = Log.getUpdates(erased.key, fromVersion = deletion.version, toVersion = deletion.version)

            assertTrue(reader.execute(catchUp).updates.filterIsInstance<RemovalUpdate<*>>().isEmpty())
            assertFalse(writer.verifyUpdateHistoryIndex(1u))
            writer.repairUpdateHistoryIndex(1u)
            assertTrue(writer.verifyUpdateHistoryIndex(1u))
            assertEquals(listOf(history), reader.execute(catchUp).updates.filterIsInstance<RemovalUpdate<*>>())
        }
    }

    @Test
    fun pointHistoryAdvancesPastAnEntirePageOfOtherKeys() = runTest {
        withHistoryMutationStore { reader, writer ->
            val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("keep me"))).statuses.single())
            val newer = added.version + 1uL
            writer.byteStore.writeBatch(List(1025) { row ->
                val bytes = added.key.bytes.copyOf()
                bytes[0] = bytes[0].inc()
                bytes[1] = (row ushr 8).toByte()
                bytes[2] = row.toByte()
                IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(newer, bytes), byteArrayOf(0))
            })
            val response = reader.execute(Log.getUpdateHistory(added.key, limit = 1u))
            val history = assertIs<AdditionUpdate<Log>>(response.updates.single())
            assertEquals(added.key, history.key)
            assertEquals(added.version, history.version)
            assertNull(response.nextCursor)
            val unrelated = Log.key(added.key.bytes.copyOf().also { it[0] = it[0].inc() })
            assertTrue(reader.execute(Log.getUpdateHistory(
                unrelated, fromVersion = added.version, toVersion = added.version,
            )).updates.isEmpty())
        }
    }

    @Test
    fun addRejectsMissingDirectoryWithRetainedData() = checkMutationRejectsMissingDirectory(replicatedDelete = false)

    @Test
    fun replicatedDeleteRejectsMissingDirectoryWithRetainedData() = checkMutationRejectsMissingDirectory(replicatedDelete = true)

    @Test
    fun updateReconciliationRejectsHiddenPrimaryData() = runTest {
        withHistoryMutationStore { _, writer ->
            assertWindowReconciliationRejectsHiddenPrimaryData(writer) { key -> writer.byteStore.delete("k:1", key.bytes) }
        }
    }

    @Test
    fun finiteHistoryRejectsDeletionOfHiddenRecord() = checkDeletionAgainstSurvivingPrimary(hideDirectory = true)

    @Test
    fun finiteHistoryRejectsDeletionWhenTheCurrentSnapshotSurvives() = checkDeletionAgainstSurvivingPrimary(hideDirectory = false)

    @Test
    fun historyRestoreToEmptyStoreRejectsStaleCreationBeforeReplay() = runTest {
        withHistoryMutationStore { _, writer -> assertHistoryMergeChecksDeletionVersionBeforeReplay(writer, requireEmpty = true) }
    }

    @Test
    fun historyMergeRejectsStaleCreationBeforeReplay() = runTest {
        withHistoryMutationStore { _, writer -> assertHistoryMergeChecksDeletionVersionBeforeReplay(writer) }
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
            assertDamagedReplicationMarkerStopsMutation(writer, check) { key ->
                writer.byteStore.put("hd:1", key.bytes, byteArrayOf(1))
            }
        }
    }

    @Test
    fun missingPrimaryRevisionFailsBackup() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.Backup)

    @Test
    fun missingPrimaryRevisionFailsIndexAudit() = checkMissingPrimaryRevision(MissingRetainedRevisionCheck.IndexAudit)

    private fun checkMissingPrimaryRevision(check: MissingRetainedRevisionCheck) = runTest {
        withHistoryMutationStore { _, writer ->
            assertIndexedRevisionRequiresPrimaryEvidence(writer, check) { key, version ->
                writer.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("ht:1", createHistoricSnapshotRowKey(key.bytes, version)),
                    IndexedDbWriteOperation.Delete("c:1", createChangeLogRowKey(key.bytes, version)),
                ))
            }
        }
    }

    @Test
    fun staleReplicationCannotEraseRecordWithInvertedVersions() = runTest {
        withHistoryMutationStore { _, writer ->
            assertReplicationRejectsInvalidRecordHead(writer) { key ->
                val metadata = assertNotNull(writer.byteStore.get("k:1", key.bytes))
                5uL.toBigEndianBytes().copyInto(metadata, ULong.SIZE_BYTES)
                writer.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put("k:1", key.bytes, metadata)))
            }
        }
    }

    @Test
    fun replicationRefusesTombstoneWithSurvivingPrimaryRows() = runTest {
        withHistoryMutationStore { _, writer ->
            assertReplicationDoesNotAcknowledgeAConflictingTombstone(writer) { key, tombstone ->
                writer.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("k:1", key.bytes),
                    IndexedDbWriteOperation.Put("hd:1", key.bytes, tombstone.toBigEndianBytes()),
                ))
            }
        }
    }

    private fun checkDeletionAgainstSurvivingPrimary(hideDirectory: Boolean) = runTest {
        withHistoryMutationStore { _, writer ->
            assertFiniteHistoryRejectsDeletionOfHiddenRecord(writer) { key, version, deletion ->
                if (hideDirectory) writer.byteStore.delete("k:1", key.bytes)
                writer.byteStore.delete("ht:1", createHistoricSnapshotRowKey(key.bytes, version))
                writer.byteStore.put("uh:1", createUpdateHistoryRowKey(deletion, key.bytes), byteArrayOf(1))
            }
        }
    }

    private fun checkMutationRejectsMissingDirectory(replicatedDelete: Boolean) = runTest {
        withHistoryMutationStore { _, writer ->
            assertMutationRejectsMissingDirectory(writer, replicatedDelete) { key -> writer.byteStore.delete("k:1", key.bytes) }
        }
    }

    @Test
    fun hardDeleteRemovesHistoryIndexWhenOnlyItsSnapshotRemains() = runTest {
        withHistoryMutationStore { reader, writer ->
            val erased = assertIs<AddSuccess<Log>>(
                writer.execute(Log.add(Log("erase me", timestamp = LocalDateTime(2026, 1, 1, 0, 0)))).statuses.single()
            )
            val retained = assertIs<AddSuccess<Log>>(
                writer.execute(Log.add(Log("keep me", timestamp = LocalDateTime(2026, 1, 2, 0, 0)))).statuses.single()
            )
            writer.byteStore.delete("c:1", createChangeLogRowKey(erased.key.bytes, erased.version))
            assertEquals(listOf(erased.version), reader.execute(Log.getUpdateHistory(erased.key)).updates.map { it.version })

            val deletion = assertIs<DeleteSuccess<Log>>(
                writer.execute(Log.delete(erased.key, hardDelete = true)).statuses.single()
            )

            assertEquals(setOf(retained.version, deletion.version), reader.execute(Log.scanUpdateHistory()).updates.map { it.version }.toSet())
            assertNull(writer.byteStore.get("uh:1", createUpdateHistoryRowKey(erased.version, erased.key.bytes)))
        }
    }

    private fun checkDamagedDeletionHistory(action: DamagedDeletionHistory) = runTest {
        withHistoryMutationStore { reader, writer ->
            assertDamagedDeletionHistoryIsHandled(reader, writer, action) { key, version ->
                val row = createUpdateHistoryRowKey(version, key.bytes)
                if (action == DamagedDeletionHistory.Compact || action == DamagedDeletionHistory.ReuseKey) {
                    writer.byteStore.writeBatch(listOf(
                        IndexedDbWriteOperation.Delete("uh:1", row),
                        IndexedDbWriteOperation.Delete("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version)),
                    ))
                } else {
                    writer.byteStore.put("uh:1", row, byteArrayOf(0))
                    if (action == DamagedDeletionHistory.VerifyAndRepair) {
                        writer.byteStore.put("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version), byteArrayOf(0))
                    }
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
                writer.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("ht:1", createHistoricSnapshotRowKey(key.bytes, version)),
                    IndexedDbWriteOperation.Delete("uh:1", createUpdateHistoryRowKey(version, key.bytes)),
                ))
                if (!retainHistoryRows) writer.byteStore.delete("c:1", createChangeLogRowKey(key.bytes, version))
            }
        }
    }

    @Test
    fun historyPagingRetryCannotReplaceAProofForAnIssuedCursorAfterRestore() = runTest {
        withHistoryMutationStore { _, source ->
            withHistoryMutationStore { reader, writer ->
                val key = seedHistoryForRecovery(source)
                source.byteStore.delete("meta", updateHistoryLifetimeKey(1u, key.bytes))
                source.processUpdate(UpdateResponse(Log, ChangeUpdate(
                    key, 30uL, 0, listOf(Change(Log.ref { message } with "before capture")),
                )))
                val archive = AtomicRestoreBackup()
                source.backup(archive, snapshotVersion = 31uL)
                writer.restore(archive)

                val scan = Log.scanUpdateHistory(toVersion = 30uL, limit = 1u)
                val middle = scan.copy(cursor = assertNotNull(reader.readVerifiedUpdateHistory(scan).nextCursor))
                val second = reader.readVerifiedUpdateHistory(middle)
                assertEquals(20uL, second.updates.single().version)
                val tail = scan.copy(cursor = assertNotNull(second.nextCursor))

                reader.beforeUpdateHistoryPageVerification = {
                    reader.beforeUpdateHistoryPageVerification = null
                    val erased = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(key, hardDelete = true)).statuses.single())
                    assertIs<ReplicationTombstoneCompactor>(writer).compactReplicationTombstones(erased.version)
                    writer.restore(archive, requireEmpty = false)
                }
                // The concurrent restore forces a retry of this page after its entries have been read.
                assertFailsWith<StorageException> { reader.readVerifiedUpdateHistory(middle) }
                // The discarded read attempt must leave the already-issued cursor's evidence intact.
                assertFailsWith<StorageException> { reader.readVerifiedUpdateHistory(tail) }
            }
        }
    }

    @Test
    fun revertedValueKeepsEveryRevisionAcrossReopenAndRestore() = runTest {
        installIndexedDbForTests()
        val id = Random.nextInt()
        assertRevertedValueHistory { name ->
            IndexedDbDataStore.open("reverted-$id-$name", mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true)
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
                    source.byteStore.delete("meta", updateHistoryLifetimeKey(1u, key.bytes))
                }
            }
        }
    }

    @Test
    fun historyPagingKeepsOlderRevisionsAfterEditAndSoftDelete() = runTest {
        withHistoryMutationStore { reader, writer -> assertHistoryPagingPreservesOlderRevisionsAfterEdit(reader, writer) }
    }

    @Test
    fun historyPageContinuesAfterTheOpeningBatchContainsOnlySoftDeletes() = runTest {
        withHistoryMutationStore { reader, writer ->
            val additions = (1..3).map { number ->
                assertIs<AddSuccess<Log>>(writer.execute(Log.add(
                    Log("record $number", timestamp = LocalDateTime(2026, 1, number, 0, 0)),
                )).statuses.single())
            }
            val deleted = writer.execute(Log.delete(*additions.map { it.key }.toTypedArray())).statuses
            for (status in deleted) {
                assertTrue(assertIs<DeleteSuccess<Log>>(status).version > additions.last().version)
            }

            val request = Log.scanUpdateHistory(limit = 1u)
            var page = reader.execute(request)
            for ((index, added) in additions.asReversed().withIndex()) {
                val event = assertIs<AdditionUpdate<Log>>(page.updates.single())
                assertEquals(added.key, event.key)
                assertEquals(added.version, event.version)
                if (index < additions.lastIndex) {
                    page = reader.execute(request.copy(cursor = assertNotNull(page.nextCursor)))
                } else {
                    assertNull(page.nextCursor)
                }
            }
        }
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
                writer.byteStore.delete("meta", updateHistoryLifetimeKey(1u, key.bytes))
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

    private suspend fun withHistoryMutationStore(block: suspend (IndexedDbDataStore, IndexedDbDataStore) -> Unit) {
        installIndexedDbForTests()
        val database = "history-paging-mutation-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(
            database, historyPagingMutationModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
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
    fun repairsMissingUpdateHistoryRevisions() = runTest {
        installIndexedDbForTests()
        val name = "missing-update-history-${Random.nextInt()}"
        val store = IndexedDbDataStore.open(name, mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            assertMissingUpdateHistoryRepair(store) { key, version ->
                store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Delete("uh:1", createUpdateHistoryRowKey(version, key.bytes))))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun historyContinuationDetectsMissingEarlierRevision() = runTest {
        installIndexedDbForTests()
        val name = "missing-history-continuation-${Random.nextInt()}"
        val store = IndexedDbDataStore.open(name, mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            assertHistoryContinuationDetectsMissingRow(store) { key, version ->
                store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Delete("uh:1", createUpdateHistoryRowKey(version, key.bytes))))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun repairsMissingUpdateEntriesInCurrentOnlyMode() = runTest {
        installIndexedDbForTests()
        val name = "missing-current-update-index-${Random.nextInt()}"
        val store = IndexedDbDataStore.open(name, mapOf(1u to Log), keepAllVersions = false, keepUpdateHistoryIndex = true)
        try {
            assertMissingCurrentUpdateIndexRepair(store, usesIndexForLiveRecords = false) { key, version, deleted ->
                if (deleted) store.byteStore.delete("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version))
                store.byteStore.delete("uh:1", createUpdateHistoryRowKey(version, key.bytes))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun reopeningDoesNotBackfillTombstoneOverHiddenPrimaryData() = runTest {
        installIndexedDbForTests()
        val name = "hidden-tombstone-backfill-${Random.nextInt()}"
        assertBackfillRejectsHiddenRecord(
            open = { IndexedDbDataStore.open(name, mapOf(1u to Log), keepAllVersions = false, keepUpdateHistoryIndex = true) },
            removeDirectoryAndPrepareBackfill = { store, key, version ->
                val directory = requireNotNull(store.byteStore.get("k:1", key.bytes))
                store.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("k:1", key.bytes),
                    IndexedDbWriteOperation.Delete("meta", StorageFormatMetadataKey),
                    IndexedDbWriteOperation.Delete("meta", "hard-delete-history:1".encodeToByteArray()),
                    IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(version, key.bytes), byteArrayOf(1)),
                ))
                directory
            },
            restoreDirectoryAndReadTombstone = { key, directory ->
                val recovery = openIndexedDbByteStore(name, setOf("k:1", "hd:1"))
                try {
                    recovery.put("k:1", key.bytes, directory)
                    recovery.get("hd:1", key.bytes)
                } finally {
                    recovery.close()
                }
            },
        )
    }

    @Test
    fun backfillDoesNotPromoteContradictoryHardDeleteMarkers() = runTest {
        installIndexedDbForTests()
        val name = "contradictory-backfill-${Random.nextInt()}"
        assertTombstoneBackfillPreservesLiveReplication(
            open = { IndexedDbDataStore.open(name, mapOf(1u to Log), keepAllVersions = true, keepUpdateHistoryIndex = true) },
            prepare = { store, live, falseDelete, erased ->
                store.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("meta", StorageFormatMetadataKey),
                    IndexedDbWriteOperation.Delete("meta", "hard-delete-history:1".encodeToByteArray()),
                    IndexedDbWriteOperation.Delete("hd:1", erased.key.bytes),
                    IndexedDbWriteOperation.Delete("hdk:1", createHardDeleteHistoryRowKey(erased.key.bytes, erased.version)),
                    IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(erased.version, erased.key.bytes), byteArrayOf(1)),
                    IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(falseDelete, live.bytes), byteArrayOf(1)),
                ))
            },
            hasTombstone = { store, key -> store.byteStore.get("hd:1", key.bytes) != null },
        )
    }

    @Test
    fun contradictoryTombstoneCannotAcknowledgeUnappliedLiveMutations() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("contradictory-tombstone-${Random.nextInt()}", mapOf(1u to Log))
        try {
            assertLiveReplicationUsesTheRecordRevision(store) { key, version ->
                store.byteStore.put("hd:1", key.bytes, version.toBigEndianBytes())
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun malformedChangeLogIdentitiesDoNotHideValidChanges() = runTest {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open("malformed-change-log-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val add = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(model.create { value with "haha" })).statuses.single())
            val row = createChangeLogRowKey(add.key.bytes, add.version)
            store.byteStore.put("c:1", row + byteArrayOf(0), byteArrayOf(3))
            val result = store.execute(model.getChanges(add.key))
            assertEquals(listOf(add.version), result.changes.single().changes.map { it.version })
        } finally {
            store.close()
        }
    }

    @Test
    fun sensitiveHistoryMigrationSkipsMalformedIdentities() = runTest {
        installIndexedDbForTests()
        val name = "malformed-sensitive-history-${Random.nextInt()}"
        val models = mapOf(1u to SensitiveHistoryModel)
        val provider = IdentityTestEncryptionProvider()
        var store = IndexedDbDataStore.open(name, models, keepAllVersions = true, keepUpdateHistoryIndex = true, fieldEncryptionProvider = provider)
        try {
            val added = assertIs<AddSuccess<SensitiveHistoryModel>>(
                store.execute(SensitiveHistoryModel.add(SensitiveHistoryModel.create { value with "secret" })).statuses.single()
            )
            val malformed = byteArrayOf(2)
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Delete("meta", "sensitive-change-log-v1:1:history".encodeToByteArray()),
                IndexedDbWriteOperation.Put("uh:1", byteArrayOf(0), malformed),
                IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(added.version, added.key.bytes) + byteArrayOf(1), malformed),
            ))
            store.close()
            store = IndexedDbDataStore.open(name, models, keepAllVersions = true, keepUpdateHistoryIndex = true, fieldEncryptionProvider = provider)
            assertContentEquals(malformed, store.byteStore.get("uh:1", byteArrayOf(0)))
            assertEquals("secret", store.execute(SensitiveHistoryModel.get(added.key)).values.single().values[SensitiveHistoryModel.ref { value }])
            assertEquals(listOf(added.version), store.execute(SensitiveHistoryModel.scanUpdateHistory()).updates.map { it.version })
        } finally {
            store.close()
        }
    }

    @Test
    fun historyAcceptsIndependentlyEncryptedCopiesOfTheSameChange() = runTest {
        installIndexedDbForTests()
        val model = SensitiveHistoryModel
        val models = mapOf(1u to model)
        val provider = object : ContextualFieldEncryptionProvider by IdentityTestEncryptionProvider() {
            var nonce = 0
            override suspend fun encrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int) =
                byteArrayOf((nonce++).toByte()) + value.copyOfRange(offset, offset + length)

            override suspend fun decrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int) =
                value.copyOfRange(offset + 1, offset + length)
        }
        val store = IndexedDbDataStore.open(
            "distinct-encrypted-history-${Random.nextInt()}", models, keepAllVersions = true,
            keepUpdateHistoryIndex = true, fieldEncryptionProvider = provider,
        )
        try {
            val added = assertIs<AddSuccess<SensitiveHistoryModel>>(
                store.execute(model.add(model.create { value with "secret" })).statuses.single(),
            )
            val index = createUpdateHistoryRowKey(added.version, added.key.bytes)
            val existing = assertNotNull(store.byteStore.get("uh:1", index))
            val fields = IndexedDbSensitiveFieldSupport(models, provider)
            val plaintext = fields.decryptChangeLogPayloadIfNeeded(1u, added.key.bytes, added.version, existing)
            val alternate = fields.encryptChangeLogPayload(1u, added.key.bytes, added.version, plaintext)
            assertFalse(existing.contentEquals(alternate))
            store.byteStore.put("uh:1", index, alternate)

            assertTrue(store.verifyUpdateHistoryIndex(1u))
            assertEquals(listOf(added.version), store.execute(model.getUpdateHistory(added.key)).updates.map { it.version })
            val filtered = store.execute(model.scanUpdateHistory(where = Equals(model.ref { value } with "secret")))
            assertEquals(listOf(added.version), filtered.updates.map { it.version })
        } finally {
            store.close()
        }
    }

    @Test
    fun historyPagingSkipsShortAndLongMalformedEntriesBeforeDecoding() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "malformed-history-read-${Random.nextInt()}",
            dataModelsById = mapOf(1u to SimpleMarykModel),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(
                store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })).statuses.single()
            )
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Put("uh:1", byteArrayOf(0), byteArrayOf(1)),
                IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(added.version, added.key.bytes) + byteArrayOf(1), byteArrayOf(1)),
            ))
            for (page in listOf(
                store.execute(SimpleMarykModel.getUpdateHistory(added.key, limit = 1u)),
                store.execute(SimpleMarykModel.scanUpdateHistory(limit = 1u))
            )) {
                assertEquals(listOf(added.version), page.updates.map { it.version })
                assertNull(page.nextCursor)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun hardDeleteHistoryMigrationSkipsMalformedIdentities() = runTest {
        installIndexedDbForTests()
        val name = "malformed-history-migrate-${Random.nextInt()}"
        val models = mapOf(1u to SimpleMarykModel)
        var store = IndexedDbDataStore.open(name, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(
                store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })).statuses.single()
            )
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Delete("meta", "hard-delete-history:1".encodeToByteArray()),
                IndexedDbWriteOperation.Put("uh:1", byteArrayOf(0), byteArrayOf(1)),
                IndexedDbWriteOperation.Put("uh:1", createUpdateHistoryRowKey(added.version, added.key.bytes) + byteArrayOf(1), byteArrayOf(1)),
            ))
            store.close()
            store = IndexedDbDataStore.open(name, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
            assertEquals(0, store.byteStore.scan("hd:1").size)
            assertEquals(0, store.byteStore.scan("hdk:1").size)
        } finally {
            store.close()
        }
    }
}

private object SensitiveHistoryModel : RootDataModel<SensitiveHistoryModel>() {
    val value by string(1u, sensitive = true)
}

private class IdentityTestEncryptionProvider : ContextualFieldEncryptionProvider {
    override suspend fun encrypt(value: ByteArray, offset: Int, length: Int) = value.copyOfRange(offset, offset + length)
    override suspend fun decrypt(value: ByteArray, offset: Int, length: Int) = value.copyOfRange(offset, offset + length)
    override suspend fun encrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int) = value.copyOfRange(offset, offset + length)
    override suspend fun decrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int) = value.copyOfRange(offset, offset + length)
}
