package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.datastore.test.MixedFrameCursorModel
import maryk.datastore.test.assertMixedFrameCursorBounds
import maryk.deleteFolder
import kotlin.test.Test

class MixedFrameCursorTest {
    @Test
    fun descendingCurrent() = runTest {
        assertMixedFrameCursorBounds(descending = true, historical = false)
    }

    @Test
    fun ascendingCurrent() = runTest {
        assertMixedFrameCursorBounds(descending = false, historical = false)
    }

    @Test
    fun descendingHistorical() = runTest {
        assertMixedFrameCursorBounds(descending = true, historical = true)
    }

    @Test
    fun ascendingHistorical() = runTest {
        assertMixedFrameCursorBounds(descending = false, historical = true)
    }

    private suspend fun assertMixedFrameCursorBounds(descending: Boolean, historical: Boolean) {
        val folder = createTestDBFolder("mixed-frame-cursor")
        try {
            RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = historical,
                dataModelsById = mapOf(1u to MixedFrameCursorModel),
            ).use {
                assertMixedFrameCursorBounds(this, descending, historical)
            }
        } finally {
            deleteFolder(folder)
        }
    }
}
