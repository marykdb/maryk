package maryk.datastore.rocksdb

import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.Float64
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.retainedRestoreDeletionKey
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
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.test.models.SimpleMarykModel

class AtomicRestoreTest {
    @Test
    fun historyMergeRespectsCompactedLegacyDeletion() = runTest(timeout = 3.minutes) {
        val sourcePath = createTestDBFolder("compacted-restore-source")
        val targetPath = createTestDBFolder("compacted-restore-target")
        suspend fun open(path: String) = RocksDBDataStore.open(relativePath = path,
            dataModelsById = mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        val source = open(sourcePath)
        var target = open(targetPath)
        try {
            seedCompactedRestoreDeletion(target)
            val metadata = target.getColumnFamilies(1u).model
            target.db.delete(metadata, RestoreDeletionBackfillKey)
            target.db.delete(metadata, retainedRestoreDeletionKey(compactedRestoreKey.bytes))
            target.close()
            target = open(targetPath)
            checkCompactedRestoreDeletion(source, target)
        } finally {
            source.close()
            target.close()
            deleteFolder(sourcePath)
            deleteFolder(targetPath)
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
        runCase("allocation-only", models = allocationOnlyRestoreModels, check = ::checkAllocationOnlyRestoreGroup)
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
    fun preservesExistingFloatingPointUniqueLookupBytes() = runTest {
        runCase("float-unique", models = mapOf(1u to FloatingUniqueRestoreModel)) { source, target ->
            val numbers = listOf(Double.fromBits(0x7ff8000000000001L), Double.fromBits(0x7ff8000000000002L))
            source.execute(FloatingUniqueRestoreModel.add(*numbers.map { value -> FloatingUniqueRestoreModel.create { number with value } }.toTypedArray()))
            val backup = AtomicRestoreBackup()
            source.backup(backup)
            target.restore(backup)
            val actual = target.execute(FloatingUniqueRestoreModel.scan(allowTableScan = true)).values
                .map { it.values { number }!!.toRawBits() }.sorted()
            assertEquals(numbers.map { it.toRawBits() }.sorted(), actual)
        }
    }

    private suspend fun runCase(name: String, models: Map<UInt, IsRootDataModel> = atomicRestoreModels, check: suspend (IsDataStore, IsDataStore) -> Unit) {
        val sourceFolder = createTestDBFolder("atomic-restore-source-$name")
        val targetFolder = createTestDBFolder("atomic-restore-target-$name")
        val source = RocksDBDataStore.open(relativePath = sourceFolder, dataModelsById = models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        val target = RocksDBDataStore.open(relativePath = targetFolder, dataModelsById = models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try { check(source, target) } finally {
            source.close()
            target.close()
            deleteFolder(sourceFolder)
            deleteFolder(targetFolder)
        }
    }
}

private object FloatingUniqueRestoreModel : RootDataModel<FloatingUniqueRestoreModel>() {
    val number by number(1u, type = Float64, unique = true)
}
