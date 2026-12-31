package maryk.datastore.rocksdb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import maryk.core.query.requests.scan
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertBoundedReadAllocations
import maryk.datastore.test.assertSubscriptionRetention
import maryk.datastore.test.ReadGrowthRecord
import maryk.rocksdb.FlushOptions

class ReadGrowthTest {
    @Test fun boundedPageAllocations() = checkReads(historyIndex = true)
    @Test fun boundedPageAllocationsWithoutHistoryIndex() = checkReads(historyIndex = false)

    private fun checkReads(historyIndex: Boolean) = runBlocking {
        val folder = createTestDBFolder("read-growth")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = allocationModels, keepAllVersions = true, keepUpdateHistoryIndex = historyIndex)
        try {
            assertBoundedReadAllocations(store)
            if (store.keepUpdateHistoryIndex) assertSubscriptionRetention(store)
            // Force reads from SST blocks. Heap allocation counters cannot see a
            // native iterator keeping a block pinned after the page is returned.
            val keys = store.getColumnFamilies(ReadGrowthRecord).keys
            FlushOptions().setWaitForFlush(true).use { store.db.flush(it, keys) }
            val request = ReadGrowthRecord.scan(limit = 8u, allowTableScan = true)
            suspend fun readAllPages(): RocksDBDiagnostics {
                var page = store.execute(request)
                var count = page.values.size
                while (true) {
                    val cursor = page.nextCursor ?: break
                    page = store.execute(request.withPage(cursor))
                    count += page.values.size
                }
                assertEquals(512, count)
                return store.diagnostics()
            }
            // Flush and compaction jobs also pin cache blocks. Isolate the page reader
            // after the synchronous flush so every sample has the same baseline.
            store.db.pauseBackgroundWork()
            try {
                val before = store.diagnostics()
                val warm = readAllPages()
                assertTrue(warm.blockCacheUsageBytes > 0)
                assertTrue(warm.blockCachePinnedBytes <= before.blockCachePinnedBytes, "Pinned blocks grew: $before -> $warm")
                repeat(4) {
                    val sample = readAllPages()
                    assertTrue(sample.blockCachePinnedBytes <= warm.blockCachePinnedBytes, "Pinned blocks grew: $sample")
                    assertTrue(sample.blockCacheUsageBytes <= sample.blockCacheCapacityBytes, "Cache exceeded capacity: $sample")
                    assertTrue(sample.tableReaderBytes <= warm.tableReaderBytes + 1024 * 1024, "Readers grew: $sample")
                }
            } finally {
                store.db.continueBackgroundWork()
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }
}
