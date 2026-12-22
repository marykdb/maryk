package maryk.datastore.rocksdb

import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import maryk.createTestDBFolder
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamBenchmark
import maryk.deleteFolder

class WriteStreamBenchmarkTest {
    @Test
    fun compareWrites() = runBlocking {
        if (System.getenv("MARYK_WRITE_STREAM_BENCHMARK") != "1") return@runBlocking
        val folder = createTestDBFolder("write-stream")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = dataModelsForTests)
        try { runWriteStreamBenchmark(store) } finally { store.close(); deleteFolder(folder) }
    }
}
