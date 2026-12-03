package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.test.AtomicInterruptionEncryptionProvider
import maryk.datastore.test.assertReadsDuringAtomicWrite
import maryk.datastore.test.interruptedAtomicModels
import maryk.test.models.Log
import kotlin.test.Test

class IndependentReadTest {
    @Test
    fun readsSeeCommittedStateDuringAtomicWrite() = runTest {
        val provider = AtomicInterruptionEncryptionProvider()
        val folder = createTestDBFolder("independent-read-atomic")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = interruptedAtomicModels + (2u to Log),
            keepAllVersions = true, keepUpdateHistoryIndex = true, fieldEncryptionProvider = provider)
        try {
            assertReadsDuringAtomicWrite(store, provider)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }
}
