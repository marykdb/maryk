package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.MixedFrameCursorModel
import maryk.datastore.test.assertMixedFrameCursorBounds
import maryk.datastore.test.assertAnchoredIndexPagination
import maryk.test.models.AnyValueSetIndexModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class MixedFrameCursorTest {
    @Test
    fun anchoredMultiEntryPagesMatchOneShotScan() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        for (historic in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                databaseName = "maryk-anchored-pages-${Random.nextInt()}",
                dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = historic,
            )
            try {
                assertAnchoredIndexPagination(store, historic)
            } finally {
                store.close()
            }
        }
    }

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

    private suspend fun checkBounds(descending: Boolean, historical: Boolean) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "maryk-mixed-frames-${Random.nextInt()}",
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
