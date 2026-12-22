package maryk.datastore.memory

import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamContract

class WriteStreamTest {
    @Test
    fun orderedWrites() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        try { runWriteStreamContract(store) } finally { store.close() }
    }
}
