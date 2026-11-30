package maryk.datastore.remote

import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.test.assertWirePrecisionFilters
import maryk.datastore.test.filterWirePrecisionModels
import kotlin.test.Test

class FilterWirePrecisionTest {
    @Test
    fun nativeAndProtobufQueriesMatchAtStoredPrecision() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = filterWirePrecisionModels, keepAllVersions = true)
        try {
            withRemoteStateStore(store) { remote, _, _ -> assertWirePrecisionFilters(store, remote) }
        } finally {
            store.close()
        }
    }
}
