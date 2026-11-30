package maryk.datastore.test

import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.query.ValueRange
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.Range
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.AnyValueSetIndexModel
import kotlin.test.assertEquals
import kotlin.test.assertIs

suspend fun assertPaginatedMultiEntryPlanMatchesPrimary(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val index = model.ref { setValues.any() }
    val residual = Equals(model.ref { name } with "plan-keep")
    val select = model.graph { listOf(name) }
    val sources = listOf(
        true to setOf("plan-a", "plan-c", "plan-y"),
        false to setOf("plan-bb", "plan-c", "plan-zz"),
        true to setOf("plan-d", "plan-e", "plan-z"),
        true to setOf("plan-c", "plan-e", "plan-x"),
        true to setOf("plan-a", "plan-b"),
        true to null,
        false to setOf("plan-cc", "plan-e", "plan-z"),
        true to setOf("plan-f", "plan-y"),
    )
    val keys = sources.indices.map { position ->
        model.key(ByteArray(model.Meta.keyByteSize) { 11 }.also { it[it.lastIndex] = position.toByte() })
    }
    val added = store.execute(model.add(*keys.zip(sources.map { (accepted, members) ->
        model.create {
            name with if (accepted) "plan-keep" else "plan-drop"
            if (members != null) setValues with members
        }
    }).toTypedArray())).statuses.map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it) }

    suspend fun checkAt(version: ULong?) {
        val primary = store.execute(model.get(*keys.toTypedArray(), toVersion = version)).values
        val lower = index with "plan-b"
        for (bounded in listOf(false, true)) {
            val where = if (bounded) And(Range(lower.reference with ValueRange("plan-b", "plan-z", false, false)), residual)
                else And(GreaterThan(lower), residual)
            for (descending in listOf(false, true)) {
                val order = if (descending) index.descending() else index.ascending()
                val positioned = primary.filter { it.values { name } == "plan-keep" }.mapNotNull { row ->
                    val eligible = row.values { setValues }.orEmpty().filter {
                        it > "plan-b" && (!bounded || it < "plan-z")
                    }
                    val representative = if (descending) eligible.maxOrNull() else eligible.minOrNull()
                    representative?.let { it to row }
                }
                val inOrder = positioned.sortedWith(compareBy({ it.first }, { it.second.key }))
                val expected = (if (descending) inOrder.asReversed() else inOrder)
                    .map { (_, row) -> row.copy(values = row.values.filterWithSelect(select)) }
                var offset = 0
                var cursor: ScanCursor? = null
                val pageSizes = listOf(1, 2, 1)
                for (pageNumber in 0..expected.size) {
                    val size = pageSizes[pageNumber % pageSizes.size]
                    val page = store.execute(model.scan(
                        where = where, order = order, cursor = cursor, toVersion = version,
                        limit = size.toUInt(), select = select,
                    ))
                    val context = "bounded=$bounded descending=$descending version=$version offset=$offset"
                    assertIs<FetchByIndexScan>(page.dataFetchType, context)
                    assertEquals(expected.drop(offset).take(size), page.values, context)
                    offset += page.values.size
                    cursor = page.nextCursor
                    if (cursor == null) break
                }
                assertEquals(expected.size, offset)
                assertEquals(null, cursor)
            }
        }
    }

    try {
        checkAt(null)
        if (store.keepAllVersions) {
            val snapshot = added.maxOf { it.version }
            assertIs<ChangeSuccess<AnyValueSetIndexModel>>(store.execute(model.change(
                keys[0].change(Change(model.ref { name } with "plan-drop")),
            )).statuses.single())
            checkAt(snapshot)
            checkAt(null)
        }
    } finally {
        store.execute(model.delete(*keys.toTypedArray(), hardDelete = true))
    }
}
