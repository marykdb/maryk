package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.test.SelectedCollectionRecord
import maryk.datastore.test.assertSelectedCollectionCountIntegrity
import maryk.datastore.test.assertSelectedEmbeddedMarkerIntegrity
import kotlin.test.Test
import kotlin.uuid.Uuid

class SelectedCollectionIntegrityTest {
    @Test
    fun missingFinalListItemIsRejectedWhenTheListIsSelected() = runBoundedIntegrationTest {
        withStore { store ->
            val directory = store.getTableDirs(1u).tablePrefix
            assertSelectedCollectionCountIntegrity(store) { key, qualifier ->
                store.runTransaction(1u) { it.clear(packKey(directory, key.bytes + qualifier)) }
            }
        }
    }

    @Test
    fun missingEmbeddedMarkerIsRejectedWhenTheBranchIsSelected() = runBoundedIntegrationTest {
        withStore { store ->
            val directory = store.getTableDirs(1u).tablePrefix
            assertSelectedEmbeddedMarkerIntegrity(store) { key, qualifier ->
                store.runTransaction(1u) { it.clear(packKey(directory, key.bytes + qualifier)) }
            }
        }
    }

    private suspend fun withStore(check: suspend (FoundationDBDataStore) -> Unit) {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "selected-collection", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SelectedCollectionRecord),
        )
        try {
            check(store)
        } finally {
            store.close()
        }
    }
}
