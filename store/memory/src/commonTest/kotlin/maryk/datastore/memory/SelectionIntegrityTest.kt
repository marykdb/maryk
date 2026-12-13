package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertMapValueProjection
import maryk.datastore.test.assertScanPageContract
import maryk.datastore.test.assertSelectionIntegrity
import maryk.datastore.test.assertReadViews
import maryk.datastore.test.scanPageModels
import kotlin.test.Test

class SelectionIntegrityTest {
    @Test
    fun finiteAndObservedReadViews() = runTest {
        val store = InMemoryDataStore.open(
            dataModelsById = scanPageModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            assertReadViews(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentHistoricAndLiveSelectionsRespectEveryBranch() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = scanPageModels, keepAllVersions = true)
        try {
            assertSelectionIntegrity(store)
            assertMapValueProjection(store)
            assertScanPageContract(store)
        } finally { store.close() }
    }
}
