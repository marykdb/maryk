package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt8
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

object MixedFrameCursorModel : RootDataModel<MixedFrameCursorModel>(
    keyDefinition = { MixedFrameCursorModel.id.ref() },
    indexes = {
        MixedFrameCursorModel.run {
            listOf(Multiple(group.ref(), AnyOf(forward.ref(), Reversed(backward.ref()))))
        }
    },
) {
    val id by number(1u, type = UInt8, final = true)
    val group by number(2u, type = UInt8, final = true)
    val forward by string(3u, required = false)
    val backward by string(4u, required = false)
}

suspend fun assertMixedFrameCursorBounds(store: IsDataStore, descending: Boolean, historical: Boolean) {
    val model = MixedFrameCursorModel
    val cursorRow = model.create {
        id with 0.toUByte()
        group with 1.toUByte()
        backward with ""
    }
    val neighbor = model.create {
        id with 1.toUByte()
        group with 1.toUByte()
        forward with if (descending) "\uFFFF\u0200" else "\uFFFF\u0201\u0001"
    }
    val statuses = store.execute(model.add(cursorRow, neighbor)).statuses.map {
        assertIs<AddSuccess<MixedFrameCursorModel>>(it)
    }
    val keys = statuses.map { it.key }
    val version = statuses.maxOf { it.version }.takeIf { historical }
    val order = model.group.ref().let { if (descending) it.descending() else it.ascending() }
    val boundary = model.Meta.indexes!!.single().toStorageByteArraysForIndex(cursorRow, keys.first().bytes).single()
    val expectedStartKey = if (descending) boundary else boundary + 0.toByte()
    fun assertBound(fetch: DataFetchType?) {
        val scan = assertIs<FetchByIndexScan>(fetch)
        assertContentEquals(expectedStartKey, scan.startKey)
        assertEquals(descending, scan.startKeyExclusive)
    }
    val complete = store.execute(model.scan(order = order, toVersion = version))
    assertIs<FetchByIndexScan>(complete.dataFetchType)
    assertEquals(keys, complete.values.map { it.key }, "unpaged scan")

    val firstPage = store.execute(model.scan(order = order, toVersion = version, limit = 1u))
    val cursor = assertNotNull(firstPage.nextCursor)
    assertEquals(listOf(keys.first()), firstPage.values.map { it.key })
    val nextPage = store.execute(model.scan(order = order, toVersion = version, cursor = cursor))
    val afterStartKey = store.execute(
        model.scan(order = order, toVersion = version, startKey = keys.first(), includeStart = false)
    )
    assertEquals(
        listOf(listOf(keys.last()), listOf(keys.last())),
        listOf(nextPage.values.map { it.key }, afterStartKey.values.map { it.key }),
        "cursor continuation and explicit exclusive start",
    )
    assertBound(nextPage.dataFetchType)
    assertBound(afterStartKey.dataFetchType)

    val changes = store.execute(model.scanChanges(
        order = order, toVersion = version, startKey = keys.first(), includeStart = false,
    ))
    assertEquals(listOf(keys.last()), changes.changes.map { it.key }, "ScanChanges at the exclusive boundary")
    assertBound(changes.dataFetchType)

    val updates = store.execute(model.scanUpdates(
        order = order, toVersion = version, startKey = keys.first(), includeStart = false,
    ))
    assertEquals(listOf(keys.last()), assertIs<OrderedKeysUpdate<MixedFrameCursorModel>>(updates.updates.first()).keys,
        "ScanUpdates at the exclusive boundary")
    assertBound(updates.dataFetchType)
}
