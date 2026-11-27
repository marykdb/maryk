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
import maryk.datastore.test.allocationOnlyRestoreModels
import maryk.datastore.test.atomicRestoreModels
import maryk.datastore.test.assertEquivalentScalarDoesNotAdvanceArchivedHead
import maryk.datastore.test.assertSparseRecordHistoryBackup
import maryk.datastore.test.recordHistoryBackupModels
import maryk.datastore.test.checkAllocationOnlyRestoreGroup
import maryk.datastore.test.checkAtomicRestore
import maryk.datastore.test.checkCrossModelRestoreFailureAndRetry
import maryk.datastore.test.checkAtomicRestoreSwap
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
