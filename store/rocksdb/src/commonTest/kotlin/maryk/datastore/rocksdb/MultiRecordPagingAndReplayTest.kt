package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.assertMultiRecordPagingAndReplay
import kotlin.test.Test

class MultiRecordPagingAndReplayTest {
    @Test
    fun pagingAndReplayAgreeAcrossRecordLifetimes() = runTest {
        val folders = mutableMapOf<String, String>()
        try {
            assertMultiRecordPagingAndReplay(
                open = { label -> RocksDBDataStore.open(
                    relativePath = folders.getOrPut(label) { createTestDBFolder("paging-replay-$label") },
                    dataModelsById = mapOf(1u to HistoryBoundsModel), keepAllVersions = true, keepUpdateHistoryIndex = true,
                ) },
                supportsReopen = true,
            )
        } finally {
            folders.values.forEach(::deleteFolder)
        }
    }
}
