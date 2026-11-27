package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.assertMultiRecordPagingAndReplay
import kotlin.random.Random
import kotlin.test.Test

class MultiRecordPagingAndReplayTest {
    @Test
    fun pagingAndReplayAgreeAcrossRecordLifetimes() = runTest {
        val id = Random.nextInt()
        assertMultiRecordPagingAndReplay(
            open = { label -> FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "paging-replay-$id-$label"),
                dataModelsById = mapOf(1u to HistoryBoundsModel), keepAllVersions = true, keepUpdateHistoryIndex = true,
            ) },
            supportsReopen = true,
        )
    }
}
