package maryk.datastore.foundationdb

import kotlin.random.Random
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamBenchmark

class WriteStreamBenchmarkTest {
    @Test
    fun compareWrites() = runBlocking {
        if (System.getenv("MARYK_WRITE_STREAM_BENCHMARK") != "1") return@runBlocking
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "write-stream", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try { runWriteStreamBenchmark(store) { store.bulkAdd(it) } } finally { store.close() }
    }
}
