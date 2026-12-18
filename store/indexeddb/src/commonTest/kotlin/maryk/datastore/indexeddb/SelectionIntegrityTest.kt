package maryk.datastore.indexeddb

import kotlin.random.Random
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertMapValueProjection
import maryk.datastore.test.assertScanPageContract
import maryk.datastore.test.assertReadViews
import maryk.datastore.test.revisionComparisonModels
import maryk.datastore.test.assertRevisionComparison
import maryk.datastore.test.assertSelectionIntegrity

class SelectionIntegrityTest {
    @Test
    fun compareProjectedRevisions() = runTest {
        withStore { assertRevisionComparison(it) }
    }

    @Test
    fun finiteAndObservedReadViews() = runTest {
        withStore { assertReadViews(it) }
    }

    private suspend fun withStore(block: suspend (IsDataStore) -> Unit) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "selection-integrity-${Random.nextInt()}", revisionComparisonModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentHistoricAndLiveSelectionsRespectEveryBranch() = runTest {
        withStore {
            assertSelectionIntegrity(it, indexedHistory = true)
            assertMapValueProjection(it)
            assertScanPageContract(it)
        }
    }
}
