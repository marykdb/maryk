package maryk.datastore.memory

import maryk.datastore.test.AtomicRestoreBackup
import maryk.datastore.shared.DataStoreRestoreOptions
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.core.exceptions.RequestException
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.test.allocationOnlyRestoreModels
import maryk.datastore.test.atomicRestoreModels
import maryk.datastore.test.assertEquivalentScalarDoesNotAdvanceArchivedHead
import maryk.datastore.test.assertSparseRecordHistoryBackup
import maryk.datastore.test.recordHistoryBackupModels
import maryk.datastore.test.checkAllocationOnlyRestoreGroup
import maryk.datastore.test.checkAtomicRestore
import maryk.datastore.test.checkCrossModelRestoreFailureAndRetry
import maryk.datastore.test.checkAtomicRestoreSwap
import maryk.datastore.test.checkGroupedUniqueSwapHistory
import maryk.datastore.test.checkHistoryMergeAgainstHardDeletedKey
import maryk.datastore.test.checkHistoryMergeAgainstHardDeletedOwner
import maryk.datastore.test.checkHistoryMergeContinuesExistingUniqueOwner
import maryk.datastore.test.checkHistoryMergeUniqueOwnership
import maryk.datastore.test.checkHistoryMergeRejectsTemporaryUniqueDuplicate
import maryk.datastore.test.checkHistoryRestoreRequiresEmptyTargetWithRetainedDeletes
import maryk.datastore.test.historyMergeUniqueBoundaries
import maryk.datastore.test.checkInvalidAtomicRestore
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class AtomicRestoreTest {
    @Test
    fun restoresReceiverFirstAcrossChunks() = runTest(timeout = 3.minutes) {
        runCase("receiver-first") { source, target -> checkAtomicRestore(source, target, receiverFirst = true, batchSize = 1u) }
    }
    @Test
    fun restoresOwnerFirst() = runTest(timeout = 3.minutes) {
        runCase("owner-first") { source, target -> checkAtomicRestore(source, target, receiverFirst = false, batchSize = 2u) }
    }
    @Test
    fun restoresCyclicUniqueTransfer() = runTest(timeout = 3.minutes) {
        runCase("swap", check = ::checkAtomicRestoreSwap)
    }
    @Test
    fun populatedHistoryMergeChecksEveryHistoricalUniqueInterval() = runTest(timeout = 3.minutes) {
        for ((start, end) in historyMergeUniqueBoundaries) {
            runCase("merge-unique-$start-$end") { source, target -> checkHistoryMergeUniqueOwnership(source, target, start, end) }
        }
        runCase("merge-current-unique", check = ::checkHistoryMergeRejectsTemporaryUniqueDuplicate)
    }

    @Test
    fun historyMergeChecksHardDeletedOwnersAndAllowsTouchingIntervals() = runTest {
        for (incomingVersion in listOf(20uL, 30uL)) {
            runCase("merge-deleted-$incomingVersion") { source, target ->
                checkHistoryMergeAgainstHardDeletedOwner(source, target, incomingVersion)
            }
        }
    }

    @Test
    fun delegatedHistoryMergeChecksHardDeletedOwners() = runTest {
        runCase("merge-delegated-delete") { source, target ->
            val versioned = target as VersionedRestoreDataStore
            val delegated = object : IsDataStore by target, VersionedRestoreDataStore by versioned {}
            checkHistoryMergeAgainstHardDeletedOwner(source, delegated, incomingVersion = 20uL)
        }
    }

    @Test
    fun historyRestoreRejectsTargetContainingOnlyHardDeletedRecords() = runTest {
        runCase("restore-archived-history", check = ::checkHistoryRestoreRequiresEmptyTargetWithRetainedDeletes)
    }

    @Test
    fun historyMergeVerifiesHardDeletedKeysBeforePublishingAnyGroup() = runTest {
        for (compacted in listOf(false, true)) {
            for (creationVersion in listOf(20uL, 30uL, 31uL)) {
                runCase("merge-deleted-key-$creationVersion-compact-$compacted") { source, target ->
                    checkHistoryMergeAgainstHardDeletedKey(source, target, creationVersion) { throughVersion ->
                        if (compacted) (target as ReplicationTombstoneCompactor).compactReplicationTombstones(throughVersion)
                    }
                }
            }
        }
    }

    @Test
    fun populatedHistoryMergeContinuesAUniqueOwnerLifetime() = runTest(timeout = 3.minutes) {
        runCase("merge-unique-continuation", check = ::checkHistoryMergeContinuesExistingUniqueOwner)
    }

    @Test
    fun groupedUniqueSwapPreservesHistoricalOwnersAcrossRetry() = runTest(timeout = 3.minutes) {
        for (reverse in listOf(false, true)) {
            runCase("grouped-swap-$reverse") { _, target -> checkGroupedUniqueSwapHistory(target, reverse) }
        }
    }
    @Test
    fun equivalentScalarDoesNotAdvanceArchivedHead() = runTest(timeout = 3.minutes) {
        runCase("equivalent-scalar", models = recordHistoryBackupModels) { source, _ ->
            assertEquivalentScalarDoesNotAdvanceArchivedHead(source)
        }
    }

    @Test
    fun sparseHistoryPagesPreserveEveryRevisionAndWatermark() = runTest(timeout = 5.minutes) {
        runCase("sparse-history", models = recordHistoryBackupModels) { source, target ->
            assertSparseRecordHistoryBackup(source, target)
        }
    }

    @Test
    fun allocationOnlyRevisionIsAdmittedWithItsEntireGroup() = runTest(timeout = 3.minutes) {
        runCase("allocation-only", check = ::checkAllocationOnlyRestoreGroup, models = allocationOnlyRestoreModels)
    }

    @Test
    fun crossModelGroupFailureAndRetry() = runTest(timeout = 3.minutes) {
        runCase("cross-model-retry", check = ::checkCrossModelRestoreFailureAndRetry)
    }

    @Test
    fun invalidGroupRollsBack() = runTest(timeout = 3.minutes) {
        runCase("invalid", check = ::checkInvalidAtomicRestore)
    }
    @Test
    fun oversizedLateVersionGroupFailsBeforeAnyReplay() = runTest {
        runCase("oversized-group") { source, target ->
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha early" }))
            source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha ${"x".repeat(400)}" },
                SimpleMarykModel.create { value with "ha ${"y".repeat(400)}" },
            ))
            val backup = AtomicRestoreBackup()
            source.backup(backup, batchSize = 1u)
            assertFailsWith<RequestException> { target.restore(backup, true, DataStoreRestoreOptions(maxReplayBytes = 700)) }
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    private suspend fun runCase(name: String, models: Map<UInt, IsRootDataModel> = atomicRestoreModels, check: suspend (IsDataStore, IsDataStore) -> Unit) {
        suspend fun open() = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        val source = open()
        val target = open()
        try { check(source, target) } finally {
            source.close()
            target.close()
        }
    }
}
