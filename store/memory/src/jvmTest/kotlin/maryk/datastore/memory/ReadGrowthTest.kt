package maryk.datastore.memory

import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertBoundedReadAllocations
import maryk.datastore.test.assertSubscriptionRetention

class ReadGrowthTest {
    @Test fun boundedPageAllocations() = checkReads(historyIndex = true)
    @Test fun boundedPageAllocationsWithoutHistoryIndex() = checkReads(historyIndex = false)

    private fun checkReads(historyIndex: Boolean) = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = allocationModels, keepAllVersions = true, keepUpdateHistoryIndex = historyIndex)
        try {
            assertBoundedReadAllocations(store)
            if (store.keepUpdateHistoryIndex) assertSubscriptionRetention(store)
        } finally {
            store.close()
        }
    }
}
