package maryk.datastore.memory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertNormalizedLiveScan
import maryk.datastore.test.assertNormalizedLiveScanChanges
import maryk.datastore.test.normalizedLiveScanModels
import kotlin.test.Test

class NormalizedLiveScanTest {
    @Test
    fun scanMaintainsNormalizedMembership() = runTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = false) }
    }

    @Test
    fun scanUpdatesMaintainsNormalizedMembership() = runTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = true) }
    }

    @Test
    fun scanChangesDeliversRowsMatchingItsNormalizedIndex() = runTest {
        withStore { assertNormalizedLiveScanChanges(it) }
    }

    private suspend fun withStore(block: suspend (IsDataStore) -> Unit) = withContext(Dispatchers.Default) {
        val store = InMemoryDataStore.open(dataModelsById = normalizedLiveScanModels, keepAllVersions = true)
        try {
            block(store)
        } finally {
            store.close()
        }
    }
}
