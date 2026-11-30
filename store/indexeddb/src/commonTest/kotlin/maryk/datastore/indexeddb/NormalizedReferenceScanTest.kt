package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertNormalizedReferenceScan
import maryk.datastore.test.normalizedReferenceScanModels
import kotlin.random.Random
import kotlin.test.Test

class NormalizedReferenceScanTest {
    @Test
    fun normalizedIndexAndReferencesUseTheSameHistoricalVersion() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "normalized-reference-scan-${Random.nextInt()}", normalizedReferenceScanModels, keepAllVersions = true,
        )
        try {
            assertNormalizedReferenceScan(store)
        } finally {
            store.close()
        }
    }
}
