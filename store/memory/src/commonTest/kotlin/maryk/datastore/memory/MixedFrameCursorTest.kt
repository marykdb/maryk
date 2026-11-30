package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.datastore.test.MixedFrameCursorModel
import maryk.datastore.test.assertMixedFrameCursorBounds
import maryk.datastore.test.assertAnchoredIndexPagination
import maryk.test.models.AnyValueSetIndexModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MixedFrameCursorTest {
    @Test
    fun anchoredMultiEntryPagesMatchOneShotScan() = runTest {
        for (historic in listOf(false, true)) {
            val store = InMemoryDataStore.open(
                dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = historic,
            )
            try {
                assertAnchoredIndexPagination(store, historic)
            } finally {
                store.close()
            }
        }
    }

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
        val store = InMemoryDataStore.open(
            keepAllVersions = historical,
            dataModelsById = mapOf(1u to MixedFrameCursorModel),
        )
        try {
            assertMixedFrameCursorBounds(store, descending, historical)
        } finally {
            store.close()
        }
    }
}
