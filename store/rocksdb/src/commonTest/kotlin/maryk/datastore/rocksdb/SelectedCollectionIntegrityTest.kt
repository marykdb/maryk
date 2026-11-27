package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.datastore.test.SelectedCollectionRecord
import maryk.datastore.test.assertSelectedCollectionCountIntegrity
import maryk.datastore.test.assertSelectedEmbeddedMarkerIntegrity
import maryk.deleteFolder
import kotlin.test.Test

class SelectedCollectionIntegrityTest {
    @Test
    fun missingFinalListItemIsRejectedWhenTheListIsSelected() = runTest {
        withStore { store ->
            assertSelectedCollectionCountIntegrity(store) { key, qualifier ->
                store.db.delete(store.getColumnFamilies(1u).table, key.bytes + qualifier)
            }
        }
    }

    @Test
    fun missingEmbeddedMarkerIsRejectedWhenTheBranchIsSelected() = runTest {
        withStore { store ->
            assertSelectedEmbeddedMarkerIntegrity(store) { key, qualifier ->
                store.db.delete(store.getColumnFamilies(1u).table, key.bytes + qualifier)
            }
        }
    }

    private suspend fun withStore(check: suspend (RocksDBDataStore) -> Unit) {
        val folder = createTestDBFolder("selected-collection")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to SelectedCollectionRecord))
        try {
            check(store)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }
}
