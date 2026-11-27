package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.assertMultiRecordPagingAndReplay
import kotlin.test.Test

class MultiRecordPagingAndReplayTest {
    @Test
    fun pagingAndReplayAgreeAcrossRecordLifetimes() = runTest {
        assertMultiRecordPagingAndReplay(
            open = { InMemoryDataStore.open(dataModelsById = mapOf(1u to HistoryBoundsModel), keepAllVersions = true, keepUpdateHistoryIndex = true) },
            supportsReopen = false,
        )
    }
}
