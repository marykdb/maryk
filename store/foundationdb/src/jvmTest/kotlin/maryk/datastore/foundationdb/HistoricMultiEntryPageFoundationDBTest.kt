package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.query.orders.descending
import maryk.core.query.orders.ascending
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.test.models.AnyValueIncMapIndexModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class HistoricMultiEntryPageFoundationDBTest {
    @Test
    fun historicalPagesRetainTheOpeningWindowAndEmitEachRecordOnce() = runTest(timeout = 3.minutes) {
        val model = AnyValueIncMapIndexModel
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "historic-multi-entry-pages", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model),
            keepAllVersions = true,
        )
        try {
            val added = store.execute(model.add(
                model.create { name with "a"; incMapValues with mapOf(1u to "a1", 5u to "a5") },
                model.create { name with "b"; incMapValues with mapOf(2u to "b2", 9u to "b9") },
                model.create { name with "c"; incMapValues with mapOf(3u to "c3", 7u to "c7") },
                model.create { name with "d"; incMapValues with mapOf(4u to "d4", 6u to "d6") },
                model.create { name with "e"; incMapValues with mapOf(8u to "e8") },
            )).statuses.map { assertIs<AddSuccess<AnyValueIncMapIndexModel>>(it) }
            val cutoff = added.maxOf { it.version }
            // Incrementing-map wildcard order follows its native allocator order.
            val orders = listOf(
                model.ref { incMapValues.anyKey() }.ascending() to listOf("b", "e", "c", "d", "a"),
                model.ref { incMapValues.anyKey() }.descending() to listOf("a", "b", "c", "d", "e"),
            )
            for ((order, allNames) in orders) {
                val complete = store.execute(model.scan(order = order))
                assertIs<FetchByIndexScan>(complete.dataFetchType)
                assertEquals(allNames, complete.values.map { it.values { name } })
            }

            val scenarios = orders.flatMap { (order, _) ->
                listOf(null, added[2].key, added[0].key).flatMap { anchor ->
                    listOf(true, false).map { inclusive -> Triple(order, anchor, inclusive) }
                }
            }
            val expected = scenarios.map { (order, anchor, inclusive) ->
                store.execute(model.scan(order = order, startKey = anchor, includeStart = inclusive))
                    .values.map { it.values { name } }
            }

            assertIs<DeleteSuccess<AnyValueIncMapIndexModel>>(
                store.execute(model.delete(added[0].key)).statuses.single()
            )
            for ((index, scenario) in scenarios.withIndex()) {
                val (order, anchor, inclusive) = scenario
                val historical = store.execute(model.scan(
                    order = order, startKey = anchor, includeStart = inclusive, toVersion = cutoff,
                ))
                assertIs<FetchByIndexScan>(historical.dataFetchType)
                assertEquals(expected[index], historical.values.map { it.values { name } }, "scenario $index")

                var cursor: ScanCursor? = null
                val paged = mutableListOf<String?>()
                var pages = 0
                do {
                    val page = store.execute(if (cursor == null) model.scan(
                        order = order, startKey = anchor, includeStart = inclusive, toVersion = cutoff, limit = 1u,
                    ) else model.scan(order = order, toVersion = cutoff, cursor = cursor, limit = 1u))
                    assertIs<FetchByIndexScan>(page.dataFetchType)
                    paged += page.values.map { it.values { name } }
                    cursor = page.nextCursor
                    assertTrue(++pages <= added.size + 2, "scenario $index did not finish")
                } while (cursor != null)
                assertEquals(expected[index], paged, "scenario $index pages")
            }
        } finally {
            store.close()
        }
    }
}
