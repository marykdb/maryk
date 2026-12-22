package maryk.datastore.remote

import kotlin.test.Test
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamBenchmark

class WriteStreamBenchmarkTest {
    @Test
    fun compareWrites() = runBoundedIntegrationTest {
        if (System.getenv("MARYK_WRITE_STREAM_BENCHMARK") != "1") return@runBoundedIntegrationTest
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        val port = server.awaitBoundPort()
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { runWriteStreamBenchmark(remote) } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }
}
