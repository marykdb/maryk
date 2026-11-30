package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.MixedFrameCursorModel
import maryk.datastore.test.assertAnchoredIndexPagination
import maryk.datastore.test.assertMixedFrameCursorBounds
import maryk.test.models.AnyValueSetIndexModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class MixedFrameCursorTest {
    @Test
    fun ascendingCurrent() = runTest(timeout = 3.minutes) {
        checkBounds(descending = false, historical = false)
    }

    @Test
    fun ascendingHistorical() = runTest(timeout = 3.minutes) {
        checkBounds(descending = false, historical = true)
    }

    @Test
    fun descendingCurrent() = runTest(timeout = 3.minutes) {
        checkBounds(descending = true, historical = false)
    }

    @Test
    fun descendingHistorical() = runTest(timeout = 3.minutes) {
        checkBounds(descending = true, historical = true)
    }

    @Test
    fun anchoredMultiEntryPagesMatchOneShotScan() = runTest(timeout = 3.minutes) {
        for (historical in listOf(false, true)) {
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "anchored-index-pages", Random.nextInt().toString()),
                dataModelsById = mapOf(1u to AnyValueSetIndexModel),
                keepAllVersions = historical,
            )
            try {
                assertAnchoredIndexPagination(store, historical)
            } finally {
                store.close()
            }
        }
    }

    private suspend fun checkBounds(descending: Boolean, historical: Boolean) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "mixed-frames", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to MixedFrameCursorModel),
            keepAllVersions = historical,
        )
        try {
            assertMixedFrameCursorBounds(store, descending, historical)
        } finally {
            store.close()
        }
    }
}
