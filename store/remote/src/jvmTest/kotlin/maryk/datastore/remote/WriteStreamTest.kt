package maryk.datastore.remote

import kotlin.test.Test
import kotlin.test.assertTrue
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamContract

class WriteStreamTest {
    @Test
    fun orderedWrites() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        val port = server.awaitBoundPort()
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { runWriteStreamContract(remote) } finally { remote.close() }
            assertTrue(store.receiptStorageStatistics().compactCount > 0)
        } finally { server.stop(0, 1000); store.close() }
    }
}
