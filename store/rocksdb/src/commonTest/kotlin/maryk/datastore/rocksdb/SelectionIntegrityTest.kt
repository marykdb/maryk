package maryk.datastore.rocksdb

import maryk.test.models.SelectionIntegrityModel
import maryk.test.models.SelectionIntegrityLeaf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.embed
import maryk.core.models.graph
import maryk.core.models.key
import maryk.test.models.AnyValueSetIndexModel
import maryk.core.properties.graph.eachValueGraph
import maryk.core.properties.graph.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.change
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scanChanges
import maryk.core.query.responses.statuses.ChangeSuccess
import kotlin.test.assertIs
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.scanPage
import maryk.datastore.test.assertMapValueProjection
import maryk.datastore.test.assertScanPageContract
import maryk.datastore.test.assertReadViews
import maryk.datastore.test.assertRevisionComparison
import maryk.datastore.test.scanPageModels
import maryk.datastore.test.assertSelectionIntegrity
import maryk.deleteFolder

private object ChangeProjectionModel : RootDataModel<ChangeProjectionModel>(minimumKeyScanByteRange = 0u) {
    val details by embed(1u, required = false, dataModel = { SelectionIntegrityLeaf })
}

class SelectionIntegrityTest {
    @Test
    fun compareProjectedRevisions() = runTest {
        withStore { assertRevisionComparison(it) }
    }

    @Test
    fun successiveCellsDecodeOnlyTheirOwnBytesWhenWidthsChange() = runTest(timeout = 3.minutes) {
        withStore { store ->
            val model = AnyValueSetIndexModel
            val texts = listOf("x".repeat(4096), "é", "abc", "😀".repeat(4096), "", "z".repeat(300_000), "last")
            val input = texts.mapIndexed { i, text ->
                model.key(ByteArray(model.Meta.keyByteSize) { i.toByte() }) to model.create { name with text }
            }
            store.execute(model.add(*input.toTypedArray())).statuses.forEach {
                assertTrue(it is AddSuccess<*>)
            }
            val query = model.scan(allowTableScan = true)
            val first = store.execute(query).values
            assertEquals(texts, first.map { it.values { name } })
            assertEquals(first, store.execute(query).values)
        }
    }

    @Test
    fun deletedRowsDoNotConsumeCurrentTablePageLimit() = runTest {
        withStore { store ->
            val model = SelectionIntegrityModel
            val rows = (1..5).map { i ->
                model.create { details with SelectionIntegrityLeaf.create { first with "row-$i" } }
            }
            store.execute(model.add(*rows.toTypedArray()))
            val all = store.execute(model.scan(allowTableScan = true)).values
            assertEquals(5, all.size)
            store.execute(model.delete(all[0].key, all[2].key))
            val page = store.execute(model.scan(allowTableScan = true, limit = 2u))
            assertEquals(listOf(all[1], all[3]), page.values)
            val tail = store.execute(model.scan(allowTableScan = true, limit = 2u, cursor = requireNotNull(page.nextCursor)))
            assertEquals(listOf(all[4]), tail.values)
            val inclusive = store.execute(model.scan(allowTableScan = true, filterSoftDeleted = false))
            assertEquals(listOf(true, false, true, false, false), inclusive.values.map { it.isDeleted })
        }
    }

    @Test
    fun finiteAndObservedReadViews() = runTest(timeout = 3.minutes) {
        withStore(indexedHistory = true) { assertReadViews(it) }
    }

    @Test
    fun incrementalChangesIncludeRemovedFieldsAndParents() = runTest {
        withStore { store ->
            val model = ChangeProjectionModel
            val leaf = SelectionIntegrityLeaf.create {
                first with "selected"
                second with "sibling"
            }
            val added = assertIs<AddSuccess<ChangeProjectionModel>>(
                store.execute(model.add(model.create { details with leaf })).statuses.single()
            )
            val select = model.graph { listOf(graph(details) { listOf(first) }) }
            suspend fun verify(removal: Change, previous: ULong): ULong {
                val changed = assertIs<ChangeSuccess<*>>(
                    store.execute(model.change(added.key.change(removal))).statuses.single()
                )
                val start = previous + 1uL
                val expected = store.execute(model.getChanges(
                    added.key, fromVersion = start, select = select, toVersion = changed.version
                )).changes.single().changes
                assertEquals(changed.version, expected.single().version)
                assertEquals(expected, store.execute(model.getChanges(
                    added.key, fromVersion = start, select = select
                )).changes.single().changes)
                assertEquals(expected, store.execute(model.scanChanges(
                    fromVersion = start, select = select
                )).changes.single().changes)
                return changed.version
            }
            val cleared = verify(Change(model.ref { details { first } } with null), added.version)
            verify(Change(model.ref { details } with null), cleared)
        }
    }

    private suspend fun withStore(indexedHistory: Boolean = false, block: suspend (IsDataStore) -> Unit) {
        val folder = createTestDBFolder("selection-integrity")
        val store = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = scanPageModels + (3u to ChangeProjectionModel), keepAllVersions = true,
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
