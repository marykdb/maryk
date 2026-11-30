package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertNormalizedReferenceScan
import maryk.datastore.test.normalizedReferenceScanModels
import kotlin.test.Test

class NormalizedReferenceScanTest {
    @Test
    fun normalizedIndexAndReferencesUseTheSameHistoricalVersion() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = normalizedReferenceScanModels, keepAllVersions = true)
        try {
            assertNormalizedReferenceScan(store)
        } finally {
            store.close()
        }
    }
}
