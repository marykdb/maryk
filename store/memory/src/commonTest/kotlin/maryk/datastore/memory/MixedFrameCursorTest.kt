package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

private object MixedFrameCursorModel : RootDataModel<MixedFrameCursorModel>(
    keyDefinition = { MixedFrameCursorModel.id.ref() },
    indexes = {
        MixedFrameCursorModel.run {
            listOf(Multiple(group.ref(), AnyOf(forward.ref(), Reversed(backward.ref()))))
        }
    },
) {
    val id by number(1u, type = UInt8, final = true)
    val group by number(2u, type = UInt8)
    val forward by string(3u, required = false)
    val backward by string(4u, required = false)
}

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

    @Test
    fun descendingSubscriptionAdmitsGapRowAndExcludesTheExactCursor() = runTest {
        val model = MixedFrameCursorModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val cursorRow = model.create {
            id with 0.toUByte()
            group with 1.toUByte()
            backward with ""
        }
        val cursorKey = assertIs<AddSuccess<MixedFrameCursorModel>>(
            store.execute(model.add(cursorRow)).statuses.single()
        ).key
        val request = model.scan(order = model.group.ref().descending(), startKey = cursorKey, includeStart = false)
        val events = Channel<IsUpdateResponse<MixedFrameCursorModel>>(Channel.UNLIMITED)
        val listener = launch { store.executeFlow(request).collect(events::send) }
        try {
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<MixedFrameCursorModel>>(events.receive()).values)
            store.execute(model.delete(cursorKey, hardDelete = true))
            val statuses = store.execute(model.add(
                cursorRow,
                model.create {
                    id with 1.toUByte()
                    group with 1.toUByte()
                    forward with "\uFFFF\u0200"
                },
                model.create {
                    id with 2.toUByte()
                    group with 1.toUByte()
                    forward with "A"
                },
            )).statuses.map { assertIs<AddSuccess<MixedFrameCursorModel>>(it) }
            val expected = statuses.drop(1).map { it.key }
            assertEquals(expected.first(), assertIs<AdditionUpdate<MixedFrameCursorModel>>(events.receive()).key)
            assertEquals(expected.last(), assertIs<AdditionUpdate<MixedFrameCursorModel>>(events.receive()).key)
            assertEquals(expected, store.execute(request).values.map { it.key })
        } finally {
            listener.cancelAndJoin()
            store.close()
        }
    }

    private suspend fun assertMixedFrameCursorBounds(descending: Boolean, historical: Boolean) {
        val model = MixedFrameCursorModel
        val store = InMemoryDataStore.open(keepAllVersions = historical, dataModelsById = mapOf(1u to model))
        try {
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
        } finally {
            store.close()
        }
    }
}
