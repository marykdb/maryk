package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.test.models.SimpleMarykModel
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

class RocksDBSynchronousCloseTest {
    @Test
    fun interruptedThreadCanCloseAndReleaseTheDatabase() = runTest {
        val directory = Files.createTempDirectory("maryk-interrupted-close").toFile()
        val models = mapOf(1u to SimpleMarykModel)
        try {
            val store = RocksDBDataStore.open(relativePath = directory.absolutePath, dataModelsById = models)
            try {
                val closed = FutureTask {
                    Thread.currentThread().interrupt()
                    store.closeResources()
                    Thread.currentThread().isInterrupted
                }
                Thread(closed).apply { isDaemon = true }.start()
                assertTrue(closed.get(10, TimeUnit.SECONDS))
                RocksDBDataStore.open(relativePath = directory.absolutePath, dataModelsById = models).close()
            } finally {
                store.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
