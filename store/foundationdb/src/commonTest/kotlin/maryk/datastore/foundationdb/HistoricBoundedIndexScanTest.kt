package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import maryk.datastore.test.assertBoundedHistoricIndexPages
import maryk.datastore.test.historicBoundedIndexModels

class HistoricBoundedIndexScanTest {
    @Test
    fun boundedAscendingPagesMatchTheRetainedPrimaryView() = runTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "historic-bounded-window", Random.nextInt().toString()),
            dataModelsById = historicBoundedIndexModels,
            keepAllVersions = true,
        )
        try {
            assertBoundedHistoricIndexPages(store)
        } finally {
            store.close()
        }
    }
}
