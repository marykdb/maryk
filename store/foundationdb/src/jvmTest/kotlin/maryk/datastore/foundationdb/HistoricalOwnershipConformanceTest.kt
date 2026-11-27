package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertExplicitKeyAndReferenceMigration
import maryk.datastore.test.HistoricalOwnershipConformance
import maryk.datastore.test.historicalOwnershipModels
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class HistoricalOwnershipConformanceTest {
    private val cases = HistoricalOwnershipConformance { name ->
        FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "test", name, Random.nextInt().toString()), keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = historicalOwnershipModels)
    }

    @Test
    fun explicitKeyRewritePreservesReferencesHistoryAndUniqueClaims() = runTest(timeout = 3.minutes) {
        val scope = Random.nextInt().toString()
        assertExplicitKeyAndReferenceMigration { role, models ->
            FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "test", "explicit-key-rewrite", scope, role),
                keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = models)
        }
    }

    @Test
    fun tiedHistorySurvivesAnInterruptedRestoreAndRetry() = runTest(timeout = 3.minutes) {
        cases.tiedHistorySurvivesAnInterruptedRestoreAndRetry()
    }

    @Test
    fun reversedRecordHistoriesPreserveUniqueOwnership() = runTest(timeout = 3.minutes) {
        cases.reversedRecordHistoriesPreserveUniqueOwnership()
    }

    @Test
    fun equalVersionTransfersRetainAppliedOrder() = runTest(timeout = 3.minutes) {
        cases.equalVersionTransfersRetainAppliedOrder()
    }

    @Test
    fun hardDeletedKeyReusePreservesHistoricalIncarnations() = runTest(timeout = 3.minutes) {
        cases.hardDeletedKeyReusePreservesHistoricalIncarnations()
    }
}
