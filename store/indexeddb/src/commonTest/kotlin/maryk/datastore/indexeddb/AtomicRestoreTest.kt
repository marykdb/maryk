package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.datastore.indexeddb.processors.toBigEndianBytes
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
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
import maryk.datastore.test.checkCompactedRestoreDeletion
import maryk.datastore.test.compactedRestoreKey
import maryk.datastore.test.checkAtomicRestoreSwap
import maryk.datastore.test.checkGroupedUniqueSwapHistory
import maryk.datastore.test.checkHistoryMergeContinuesExistingUniqueOwner
import maryk.datastore.test.checkHistoryMergeUniqueOwnership
import maryk.datastore.test.checkHistoryMergeRejectsTemporaryUniqueDuplicate
import maryk.datastore.test.historyMergeUniqueBoundaries
import maryk.datastore.test.checkInvalidAtomicRestore
import maryk.datastore.test.seedCompactedRestoreDeletion
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes
import kotlin.random.Random

class AtomicRestoreTest {
    @Test
    fun checksDeletionFloorAfterTheFirstRestoreKeyBatch() = runTest {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open("maryk-restore-batch-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val keys = List(RestoreTargetKeysTransportCodec.MAX_KEYS + 1) { index ->
                Key<IsRootDataModel>(ByteArray(model.Meta.keyByteSize).also { it[0] = index.toByte() })
            }
            val creations = keys.associateWith { 100uL }
            store.verifyRestoreTargetCreation(model, creations)
            store.byteStore.put("meta", restoreDeletionKey(1u, keys.last().bytes), 100uL.toBigEndianBytes())
            assertFailsWith<StorageException> { store.verifyRestoreTargetCreation(model, creations) }
        } finally {
            store.close()
        }
    }

    @Test
    fun historyMergeRespectsCompactedDeletionAfterReopen() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val models = mapOf(1u to SimpleMarykModel)
        for ((historyIndex, useLegacyHistory) in listOf(false to false, true to false, true to true)) {
            val name = "maryk-compacted-restore-$historyIndex-$useLegacyHistory-${Random.nextInt()}"
            suspend fun open(suffix: String) = IndexedDbDataStore.open(
                "$name-$suffix", models, keepAllVersions = true, keepUpdateHistoryIndex = historyIndex,
            )
            var target = open("target")
            val source = open("source")
            try {
                seedCompactedRestoreDeletion(target)
                if (useLegacyHistory) target.byteStore.delete("meta", restoreDeletionKey(1u, compactedRestoreKey.bytes))
                target.close()
                target = open("target")
                checkCompactedRestoreDeletion(source, target)
            } finally {
                source.close()
                target.close()
            }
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
        installIndexedDbForTests()
        suspend fun open(suffix: String) = IndexedDbDataStore.open("maryk-atomic-restore-$name-$suffix-${Random.nextInt()}", models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        val source = open("source")
        val target = open("target")
        try { check(source, target) } finally {
            source.close()
            target.close()
        }
    }
}
