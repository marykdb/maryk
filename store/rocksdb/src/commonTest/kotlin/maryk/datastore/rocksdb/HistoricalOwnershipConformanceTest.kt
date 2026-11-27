package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertExplicitKeyAndReferenceMigration
import maryk.datastore.test.HistoricalOwnershipConformance
import maryk.datastore.test.historicalOwnershipModels
import maryk.createTestDBFolder
import maryk.deleteFolder
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class HistoricalOwnershipConformanceTest {
    private val cases = HistoricalOwnershipConformance { name ->
        RocksDBDataStore.open(relativePath = createTestDBFolder(name), keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = historicalOwnershipModels)
    }

    @Test
    fun explicitKeyRewritePreservesReferencesHistoryAndUniqueClaims() = runTest(timeout = 3.minutes) {
        val source = createTestDBFolder("explicit-key-rewrite-source")
        val target = createTestDBFolder("explicit-key-rewrite-target")
        try {
            assertExplicitKeyAndReferenceMigration { role, models ->
                RocksDBDataStore.open(relativePath = if (role == "source") source else target,
                    keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = models)
            }
        } finally {
            deleteFolder(source)
            deleteFolder(target)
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
