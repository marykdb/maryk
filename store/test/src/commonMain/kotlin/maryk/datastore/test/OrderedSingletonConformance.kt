package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.resolveCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

object OrderedSingletonRecord : RootDataModel<OrderedSingletonRecord>(
    keyDefinition = { OrderedSingletonRecord.id.ref() },
    indexes = { listOf(OrderedSingletonRecord.rank.ref()) },
) {
    val id by number(1u, SInt32, final = true)
    val token by string(2u, unique = true)
    val rank by number(3u, SInt32, required = false)
}

suspend fun assertOrderedSingletonScan(store: IsDataStore) {
    val model = OrderedSingletonRecord
    fun row(key: Int, code: String, position: Int?) = model.create {
        id with key
        token with code
        position?.let { rank with it }
    }
    val statuses = store.execute(model.add(row(10, "target", 200), row(20, "anchor", 20), row(30, "unranked", null)))
        .statuses.map { assertIs<AddSuccess<OrderedSingletonRecord>>(it) }
    val (target, anchor, unranked) = statuses.map { it.key }
    val select = model.graph { listOf(id) }
    val targetByUnique = Equals(model.token.ref() with "target")
    val targetByKey = Equals(model.id.ref() with 10)
    val ascending = model.rank.ref().ascending()
    val descending = model.rank.ref().descending()
    for (order in listOf(ascending, descending)) {
        for (filter in listOf(targetByUnique, targetByKey)) {
            val page = store.execute(model.scan(select = select, where = filter, order = order, limit = 1u))
            assertIs<FetchByIndexScan>(page.dataFetchType)
            assertEquals(listOf(target), page.values.map { it.key })
            assertEquals(model.create { id with 10 }, page.values.single().values)
            val next = model.scan(select = select, where = filter, order = order, limit = 1u, cursor = assertNotNull(page.nextCursor))
            assertNotNull(next.resolveCursor()?.orderKey)
            assertEquals(emptyList(), store.execute(next).values)
        }
    }
    for (filter in listOf(Equals(model.id.ref() with 30), Equals(model.token.ref() with "unranked"))) {
        val page = store.execute(model.scan(where = filter, order = ascending, limit = 1u))
        assertIs<FetchByIndexScan>(page.dataFetchType)
        assertEquals(emptyList(), page.values, "A record without a rank has no secondary posting")
    }
    assertEquals(listOf(target), store.execute(model.scan(
        startKey = anchor, where = targetByUnique, order = ascending,
    )).values.map { it.key })
    assertEquals(emptyList(), store.execute(model.scan(startKey = anchor, where = targetByUnique, order = descending)).values)
    assertEquals(listOf(unranked), store.execute(model.scan(where = Equals(model.token.ref() with "unranked"))).values.map { it.key })

    val cursor = assertNotNull(store.execute(model.scan(where = targetByUnique, order = ascending, limit = 1u)).nextCursor)
    assertIs<DeleteSuccess<OrderedSingletonRecord>>(store.execute(model.delete(target, hardDelete = true)).statuses.single())
    val nextOwner = assertIs<AddSuccess<OrderedSingletonRecord>>(store.execute(model.add(row(40, "target", 300))).statuses.single())
    val continued = store.execute(model.scan(where = targetByUnique, order = ascending, limit = 1u, cursor = cursor))
    assertEquals(listOf(nextOwner.key), continued.values.map { it.key })
}
