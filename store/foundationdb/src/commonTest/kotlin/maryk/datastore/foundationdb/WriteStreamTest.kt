package maryk.datastore.foundationdb

import kotlin.random.Random
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamContract

class WriteStreamTest {
    @Test
    fun orderedWrites() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "write-stream", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try { runWriteStreamContract(store) } finally { store.close() }
    }
}
