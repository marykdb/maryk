package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.test.checkCompactedRestoreDeletion
import maryk.datastore.test.compactedRestoreKey
import maryk.datastore.test.seedCompactedRestoreDeletion
import maryk.datastore.test.allocationOnlyRestoreModels
import maryk.datastore.test.atomicRestoreModels
import maryk.datastore.test.assertEquivalentScalarDoesNotAdvanceArchivedHead
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertHistoryBackupVerifiesTheExportedRevisions
import maryk.datastore.test.assertSparseRecordHistoryBackup
import maryk.datastore.test.recordHistoryBackupModels
import maryk.datastore.test.checkAllocationOnlyRestoreGroup
import maryk.datastore.test.checkAtomicRestore
import maryk.datastore.test.checkCrossModelRestoreFailureAndRetry
import maryk.datastore.test.checkAtomicRestoreSwap
import maryk.datastore.test.checkGroupedUniqueSwapHistory
import maryk.datastore.test.checkHistoryMergeContinuesExistingUniqueOwner
import maryk.datastore.test.checkHistoryMergeUniqueOwnership
import maryk.datastore.test.checkHistoryMergeRejectsTemporaryUniqueDuplicate
import maryk.datastore.test.historyMergeUniqueBoundaries
import maryk.datastore.test.checkInvalidAtomicRestore
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.random.Random
import maryk.test.models.SimpleMarykModel

class AtomicRestoreTest {
    @Test
    fun historyMergeRespectsCompactedLegacyDeletion() = runTest(timeout = 3.minutes) {
        val name = "compacted-restore-${Random.nextInt()}"
        suspend fun open(suffix: String) = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", name, suffix),
            dataModelsById = mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        val source = open("source")
        var target = open("target")
        try {
            seedCompactedRestoreDeletion(target)
            val metadata = target.getTableDirs(1u).modelPrefix
            target.runTransaction { transaction ->
                transaction.clear(packKey(metadata, RestoreDeletionBackfillKey))
                transaction.clear(packKey(metadata, retainedRestoreDeletionKey(compactedRestoreKey.bytes)))
            }
            target.close()
            target = open("target")
            checkCompactedRestoreDeletion(source, target)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyBackupRechecksTheExportedIntermediateRevisions() = runTest(timeout = 3.minutes) {
        for (replace in listOf(false, true)) {
            runCase("verify-revisions-$replace", models = mapOf(1u to LaggedSnapshotRecord)) { source, _ ->
                assertHistoryBackupVerifiesTheExportedRevisions(source, replace)
            }
        }
    }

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
    private suspend fun runCase(name: String, models: Map<UInt, IsRootDataModel> = atomicRestoreModels, check: suspend (IsDataStore, IsDataStore) -> Unit) {
        suspend fun open(suffix: String) = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "atomic-restore-$name-$suffix-${Random.nextInt()}"), dataModelsById = models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        val source = open("source")
        val target = open("target")
        try { check(source, target) } finally {
            source.close()
            target.close()
        }
    }
}
