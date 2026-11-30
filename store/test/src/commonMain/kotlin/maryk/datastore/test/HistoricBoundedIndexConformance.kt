package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Orders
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
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore

private object HistoricWindowRow : RootDataModel<HistoricWindowRow>(
    keyDefinition = { HistoricWindowRow.id.ref() },
    indexes = { listOf(Multiple(HistoricWindowRow.bucket.ref(), HistoricWindowRow.rank.ref())) },
) {
    val id by number(1u, SInt32, final = true)
    val bucket by number(2u, SInt32)
    val rank by number(3u, SInt32)
    val included by boolean(4u)
}

val historicBoundedIndexModels: Map<UInt, IsRootDataModel> = mapOf(1u to HistoricWindowRow)

suspend fun assertBoundedHistoricIndexPages(store: IsDataStore) {
    val model = HistoricWindowRow
    fun rowBucket(id: Int) = if (id < 80) 1 else 2
    fun rowRank(id: Int) = id * 11 % 19
    val added = store.execute(model.add(*Array(96) { row ->
        model.create {
            id with row
            bucket with rowBucket(row)
            rank with rowRank(row)
            included with (row % 5 == 0)
        }
    })).statuses.map { assertIs<AddSuccess<HistoricWindowRow>>(it) }
    val cutoff = added.maxOf { it.version }
    val matches = (0 until 80 step 5).sortedWith(compareBy(::rowRank, { it }))
    val anchor = matches[matches.size / 2]
    assertIs<ChangeSuccess<HistoricWindowRow>>(store.execute(model.change(
        added[anchor].key.change(Change(model.rank.ref() with 99, model.included.ref() with false)),
    )).statuses.single())
    assertIs<DeleteSuccess<HistoricWindowRow>>(
        store.execute(model.delete(added[matches.first()].key)).statuses.single(),
    )
    val selected = model.graph { listOf(id, rank) }
    val primary = store.execute(model.get(
        *matches.map { added[it].key }.toTypedArray(), select = selected, toVersion = cutoff,
    )).values
    assertEquals(matches, primary.map { it.values { id } })
    val filter = And(Equals(model.bucket.ref() with 1), Equals(model.included.ref() with true))
    val ascending = Orders(model.bucket.ref().ascending(), model.rank.ref().ascending())
    val descending = Orders(model.bucket.ref().descending(), model.rank.ref().descending())
    for ((order, expected) in listOf(ascending to primary, descending to primary.asReversed())) {
        for (size in listOf(1u, 7u)) {
            var cursor: ScanCursor? = null
            val collected = mutableListOf<ValuesWithMetaData<HistoricWindowRow>>()
            var pages = 0
            do {
                val response = store.execute(model.scan(
                    where = filter, order = order, select = selected, toVersion = cutoff, limit = size, cursor = cursor,
                ))
                assertIs<FetchByIndexScan>(response.dataFetchType)
                assertTrue(response.values.size.toUInt() <= size)
                collected += response.values
                cursor = response.nextCursor
                assertTrue(++pages <= expected.size + 1)
            } while (cursor != null)
            assertEquals(expected, collected)
        }
        for (inclusive in listOf(true, false)) {
            val response = store.execute(model.scan(where = filter, order = order, select = selected,
                toVersion = cutoff, limit = 3u, startKey = added[anchor].key, includeStart = inclusive))
            val boundary = expected.indexOfFirst { it.key == added[anchor].key }
            assertEquals(expected.drop(boundary + if (inclusive) 0 else 1).take(3), response.values)
        }
    }
}
