package maryk.datastore.indexeddb

import kotlin.random.Random
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamContract

class WriteStreamTest {
    @Test
    fun orderedWrites() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(databaseName = "maryk-write-stream-${Random.nextInt()}", dataModelsById = dataModelsForTests)
        try { runWriteStreamContract(store) } finally { store.close() }
    }
}
