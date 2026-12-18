package maryk.datastore.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.values.ValueItem
import maryk.datastore.shared.readAtSnapshot
import maryk.datastore.shared.scanRows
import maryk.test.models.AnyValueSetIndexModel
import maryk.datastore.test.assertMapValueProjection
import maryk.datastore.test.assertScanPageContract
import maryk.datastore.test.revisionComparisonModels
import maryk.datastore.test.assertSelectionIntegrity
import maryk.datastore.test.assertReadViews
import maryk.datastore.test.assertRevisionComparison
import maryk.datastore.test.scanPageModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SelectionIntegrityTest {
    @Test
    fun compareProjectedRevisions() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = revisionComparisonModels, keepAllVersions = true)
        try {
            assertRevisionComparison(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun scalarAndCollectionRowsKeepIndependentValuesWithinAScan() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = scanPageModels)
        try {
            val model = AnyValueSetIndexModel
            val rows = Array(12) { i ->
                model.key(ByteArray(model.Meta.keyByteSize) { i.toByte() }) to model.create {
                    name with "row-$i"
                    if (i % 3 == 1) setValues with setOf("item-$i")
                }
            }
            store.execute(model.add(*rows)).statuses.forEach { assertIs<AddSuccess<*>>(it) }
            val query = model.scan(allowTableScan = true)
            val found = store.scanRows(query).toList()
            assertEquals(rows.map { it.second }, found.map { it.values })
            found.first().values.mutate { arrayOf(ValueItem(name.index, "edited")) }
            assertEquals("row-3", found[3].values { name })
            assertEquals(rows.map { it.second }, store.execute(query).values.map { it.values })
        } finally {
            store.close()
        }
    }

    @Test
    fun snapshotContinuesAfterASingleOversizedRecord() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = scanPageModels, keepAllVersions = true)
        try {
            val model = AnyValueSetIndexModel
            val rows = listOf("x".repeat(2_200_000), "tail").mapIndexed { i, text ->
                model.key(ByteArray(model.Meta.keyByteSize) { i.toByte() }) to model.create { name with text }
            }
            val version = store.execute(model.add(*rows.toTypedArray())).statuses.maxOf { assertIs<AddSuccess<*>>(it).version }
            val query = model.scan(allowTableScan = true)
            store.readAtSnapshot(version) {
                val pages = scanPages(query.withByteLimitedPages()).toList()
                assertEquals(listOf(1, 1), pages.map { it.values.size })
                assertEquals(rows.map { it.first }, pages.flatMap { it.values }.map { it.key })
                assertEquals(execute(query).values, pages.flatMap { it.values })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun finiteAndObservedReadViews() = runTest {
        val store = InMemoryDataStore.open(
            dataModelsById = scanPageModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            assertReadViews(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentHistoricAndLiveSelectionsRespectEveryBranch() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = scanPageModels, keepAllVersions = true)
        try {
            assertSelectionIntegrity(store)
            assertMapValueProjection(store)
            assertScanPageContract(store)
        } finally { store.close() }
    }
}
