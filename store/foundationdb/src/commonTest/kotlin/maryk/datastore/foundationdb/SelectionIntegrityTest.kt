package maryk.datastore.foundationdb

import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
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
    fun finiteAndObservedReadViews() = runTest(timeout = 3.minutes) {
        withStore(indexedHistory = true) { assertReadViews(it) }
    }

    private suspend fun withStore(indexedHistory: Boolean = false, block: suspend (IsDataStore) -> Unit) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "selection-integrity-${Random.nextInt()}"),
            dataModelsById = revisionComparisonModels, keepAllVersions = true,
            keepUpdateHistoryIndex = indexedHistory,
        )
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentHistoricAndLiveSelectionsRespectEveryBranch() = runTest(timeout = 3.minutes) {
        withStore {
            assertSelectionIntegrity(it)
            assertMapValueProjection(it)
            assertScanPageContract(it)
        }
    }
}
