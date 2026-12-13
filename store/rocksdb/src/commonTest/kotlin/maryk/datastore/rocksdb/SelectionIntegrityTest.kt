package maryk.datastore.rocksdb

import maryk.test.models.SelectionIntegrityModel
import maryk.test.models.SelectionIntegrityLeaf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import maryk.core.models.graph
import maryk.core.properties.graph.eachValueGraph
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.scanPage
import maryk.datastore.test.assertMapValueProjection
import maryk.datastore.test.assertScanPageContract
import maryk.datastore.test.assertReadViews
import maryk.datastore.test.scanPageModels
import maryk.datastore.test.assertSelectionIntegrity
import maryk.deleteFolder

class SelectionIntegrityTest {
    @Test
    fun finiteAndObservedReadViews() = runTest(timeout = 3.minutes) {
        withStore(indexedHistory = true) { assertReadViews(it) }
    }

    private suspend fun withStore(indexedHistory: Boolean = false, block: suspend (IsDataStore) -> Unit) {
        val folder = createTestDBFolder("selection-integrity")
        val store = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = scanPageModels, keepAllVersions = true,
            keepUpdateHistoryIndex = indexedHistory,
        )
        try {
            block(store)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun mapProjectionSkipsDecodingUnselectedPayloads() = runTest(timeout = 3.minutes) {
        withStore { store ->
            val model = SelectionIntegrityModel
            val wide = SelectionIntegrityLeaf.create {
                first with "a"
                second with "b".repeat(8192)
            }
            val row = model.create { records with mapOf("a" to wide, "b" to wide) }
            val version = (store.execute(model.add(row)).statuses.single() as AddSuccess<*>).version
            for (cutoff in listOf(null, version)) {
                val full = store.scanPage(model.scan(allowTableScan = true, toVersion = cutoff))
                val fields = model.graph { listOf(records.eachValueGraph { listOf(first) }) }
                val slim = store.scanPage(model.scan(allowTableScan = true, toVersion = cutoff, select = fields))
                assertEquals(2, slim.values.single().values { records }?.size)
                assertEquals(1L, slim.readStats.recordsHydrated)
                assertTrue(requireNotNull(slim.readStats.qualifiersVisited) > 0)
                val saved = requireNotNull(full.readStats.decodedValueBytes) - requireNotNull(slim.readStats.decodedValueBytes)
                assertTrue(saved >= 16384, "Expected both large fields to be skipped, saved $saved bytes")
                val metadata = store.scanPage(model.scan(
                    allowTableScan = true, toVersion = cutoff, select = model.graph { emptyList() },
                ))
                assertEquals(full.values.single().key, metadata.values.single().key)
                assertEquals(full.values.single().lastVersion, metadata.values.single().lastVersion)
                assertEquals(0L, metadata.readStats.decodedValueBytes)
            }
        }
    }

    @Test
    fun currentHistoricAndLiveSelectionsRespectEveryBranch() = runTest(timeout = 3.minutes) {
        withStore {
            assertSelectionIntegrity(it)
            assertMapValueProjection(it)
            assertScanPageContract(it)
        }
    }
}
