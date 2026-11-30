package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertHistoryWindowSoftDelete
import kotlin.test.Test

class HistoryWindowSoftDeleteTest {
    @Test
    fun includedSoftDeleteMovesAnUncachedRowIntoTheWindow() = runTest {
        assertSoftDelete(false)
    }

    @Test
    fun filteredSoftDeleteKeepsAnUncachedRowOutOfTheWindow() = runTest {
        assertSoftDelete(true)
    }

    private suspend fun assertSoftDelete(filterSoftDeleted: Boolean) {
        val store = InMemoryDataStore.open(
            dataModelsById = mapOf(1u to LaggedSnapshotRecord),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )
        try {
            assertHistoryWindowSoftDelete(store, filterSoftDeleted)
        } finally {
            store.close()
        }
    }
}
