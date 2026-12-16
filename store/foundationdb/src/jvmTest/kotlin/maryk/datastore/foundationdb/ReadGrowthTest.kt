package maryk.datastore.foundationdb

import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlin.uuid.Uuid
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertBoundedReadAllocations
import maryk.datastore.test.assertSubscriptionRetention

class ReadGrowthTest {
    @Test fun boundedPageAllocations() = checkReads(historyIndex = true)
    @Test fun boundedPageAllocationsWithoutHistoryIndex() = checkReads(historyIndex = false)

    private fun checkReads(historyIndex: Boolean) = runBlocking {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "read-growth", Uuid.random().toString()),
            dataModelsById = allocationModels, keepAllVersions = true, keepUpdateHistoryIndex = historyIndex,
        )
        try {
            assertBoundedReadAllocations(store)
            if (store.keepUpdateHistoryIndex) assertSubscriptionRetention(store)
        } finally {
            store.close()
        }
    }
}
