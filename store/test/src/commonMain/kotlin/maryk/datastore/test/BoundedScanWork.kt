package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.scanPage
import maryk.datastore.shared.scanPageWithinBudget
import maryk.test.models.AnyValueSetIndexModel

/**
 * Grow the unread middle of the scan while holding the first two pages fixed.
 * Keys precede the original scan fixture. Single-entry index values surround it
 * so neither duplicate elimination nor rejection can justify reading ahead.
 */
internal suspend fun assertBoundedScanWork(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val sort = model.ref { setValues.any() }
    fun key(n: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = n.toByte() })
    var previous = 0
    for (size in listOf(16, 128)) {
        val added = store.execute(model.add(*Array(size - previous) { offset ->
            val n = previous + offset
            val value = if (n % 2 == 0) "0${100 + n}" else "~${999 - n}"
            key(n) to model.create {
                name with value
                setValues with setOf(value)
            }
        })).statuses.map { assertIs<AddSuccess<*>>(it).version }
        previous = size
        for (version in listOf(null, added.max())) for (limit in listOf(1u, 3u)) {
            for (order in listOf(null, sort.ascending(), sort.descending())) {
                val request = model.scan(
                    allowTableScan = order == null, order = order, limit = limit,
                    select = model.graph { listOf(name) }, toVersion = version,
                )
                var next = request
                for (pageNumber in 0..1) {
                    val context = "rows=$size limit=$limit order=$order version=$version page=$pageNumber"
                    // A historic fan-out index may replay earlier pages to suppress duplicate keys.
                    // Allow that prefix plus an anchor and a lookahead, never the unread tail.
                    val pages = if (version != null && order != null) pageNumber + 1 else 1
                    val budget = limit.toLong() * pages + 2
                    val page = if (store is AbstractDataStore) store.scanPageWithinBudget(next, budget)
                        else store.scanPage(next) // Remote does not transmit server counters.
                    if (order != null) assertIs<FetchByIndexScan>(page.response.dataFetchType, context)
                    val expected = List(limit.toInt()) { row ->
                        val position = pageNumber * limit.toInt() + row
                        key(when (order) {
                            null -> position
                            sort.ascending() -> position * 2
                            else -> position * 2 + 1
                        })
                    }
                    assertEquals(expected, page.values.map { it.key }, context)
                    val stats = page.readStats
                    if (store is AbstractDataStore) assertNotNull(stats.rangeEntriesVisited, context)
                    stats.rangeEntriesVisited?.let { assertTrue(it in limit.toLong()..budget, "$context $stats") }
                    stats.recordsHydrated?.let { assertTrue(it <= budget, "$context $stats") }
                    stats.indexEntriesVisited?.let {
                        if (order == null) assertEquals(0L, it, context)
                        else assertTrue(it in limit.toLong()..budget, "$context $stats")
                    }
                    next = request.withPage(assertNotNull(page.nextCursor, context))
                }
            }
        }
    }
}
