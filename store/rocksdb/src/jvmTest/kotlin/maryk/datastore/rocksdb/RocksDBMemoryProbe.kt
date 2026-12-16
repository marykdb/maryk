package maryk.datastore.rocksdb

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertSubscriptionGrowth
import maryk.datastore.test.checkNativeReads
import maryk.datastore.test.seedNativeReads
import maryk.rocksdb.FlushOptions

fun main() = runBlocking {
    val folder = Files.createTempDirectory("maryk-rocks-memory-").toFile()
    try {
        val store = RocksDBDataStore.open(
            relativePath = folder.absolutePath, dataModelsById = allocationModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            seedNativeReads(store)
            withTimeout(120_000L) { assertSubscriptionGrowth(store) }
            val families = store.getColumnFamilies(1u)
            FlushOptions().setWaitForFlush(true).use {
                store.db.flush(it, families.keys)
                store.db.flush(it, families.table)
            }
            checkNativeReads(store)
        } finally { store.close() }
    } finally { folder.deleteRecursively() }
}
