package maryk.datastore.rocksdb

import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamContract
import maryk.deleteFolder

class WriteStreamTest {
    @Test
    fun orderedWrites() = runTest {
        val folder = createTestDBFolder("write-stream")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = dataModelsForTests)
        try { runWriteStreamContract(store) } finally { store.close(); deleteFolder(folder) }
    }
}
