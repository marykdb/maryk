package maryk.datastore.shared.updates

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class ReferencedViewTest {
    @Test
    fun slidingAndReorderingDoNotConfuseSurvivorsWithDepartures() = runTest {
        val model = SimpleMarykModel
        val values = model.create { value with "owner" }
        val (a, b, c, d) = List(4) { i ->
            ValuesWithMetaData(model.key(ByteArray(16) { i.toByte() }), values, 1uL, 1uL, false)
        }
        val opening = listOf(a, b, a, c)
        val listener = UpdateListenerForGet(model.get(a.key, b.key, a.key, c.key, d.key), ValuesResponse(model, opening))
        var current = listOf(b, c, d)
        val view = ReferencedView(listener, { ReferencedViewSnapshot(current, FlowSnapshotBoundary(3)) },
            { _, _ -> error("All departures have deletion evidence") })
        try {
            view.refresh(listOf(FlowUpdate(Update.Deletion(model, a.key, 2uL, true), 1))) { emptyList() }
            current = listOf(d, b)
            view.refresh(listOf(FlowUpdate(Update.Deletion(model, c.key, 3uL, true), 2))) { emptyList() }
            val events = listener.getFlow().take(5).toList()
            assertEquals(RemovalUpdate(a.key, 2uL, HardDelete), events[1])
            val addition = assertIs<AdditionUpdate<SimpleMarykModel>>(events[2])
            assertEquals(2, addition.insertionIndex)
            assertEquals(d.key, addition.key)
            assertEquals(RemovalUpdate(c.key, 3uL, HardDelete), events[3])
            assertEquals(current, assertIs<InitialValuesUpdate<SimpleMarykModel>>(events[4]).values)
        } finally {
            listener.close()
        }
    }

    @Test
    fun anAppendPreservesDuplicatesButAChangedPrefixRequiresFreshValues() = runTest {
        val model = SimpleMarykModel
        val keys = List(3) { index -> model.key(ByteArray(16) { index.toByte() }) }
        val values = model.create { value with "owner" }
        val first = ValuesWithMetaData(keys[0], values, 1uL, 1uL, false)
        val second = first.copy(key = keys[1], lastVersion = ULong.MAX_VALUE)
        val third = first.copy(key = keys[2], lastVersion = 3uL)
        val listener = UpdateListenerForGet(model.get(keys[0], keys[1], keys[1], keys[2]), ValuesResponse(model, listOf(first)))
        var current = listOf(first, second, second)
        val view = ReferencedView(listener, { ReferencedViewSnapshot(current, FlowSnapshotBoundary(1)) },
            { _, _ -> error("No owner departed") })
        try {
            view.refresh(emptyList()) { emptyList() }
            current = listOf(first.copy(lastVersion = 3uL), second, second, third)
            view.refresh(emptyList()) { emptyList() }
            val events = listener.getFlow().take(4).toList()
            assertEquals(listOf(first), assertIs<InitialValuesUpdate<SimpleMarykModel>>(events[0]).values)
            for (index in 1..2) {
                val addition = assertIs<AdditionUpdate<SimpleMarykModel>>(events[index])
                assertEquals(index, addition.insertionIndex)
                assertEquals(second.key, addition.key)
                assertEquals(ULong.MAX_VALUE, addition.version)
            }
            assertEquals(current, assertIs<InitialValuesUpdate<SimpleMarykModel>>(events[3]).values)
        } finally {
            listener.close()
        }
    }

    @Test
    fun aKnownDeletionPrecedesReplacementAtEveryRequestedOccurrence() = runTest {
        val model = SimpleMarykModel
        val key = model.key(ByteArray(16))
        val values = model.create { value with "original" }
        val previous = ValuesWithMetaData(key, values, 10uL, 11uL, false)
        val latest = previous.copy(firstVersion = 40uL, lastVersion = 40uL)
        val listener = UpdateListenerForGet(model.get(key, key), ValuesResponse(model, listOf(previous, previous)))
        val view = ReferencedView(listener, { ReferencedViewSnapshot(listOf(latest, latest), FlowSnapshotBoundary(1)) }, { _, _ -> error("Deletion needs no point read") })
        try {
            view.refresh(listOf(FlowUpdate(Update.Deletion(model, key, 15uL, true), 1))) { emptyList() }
            val events = listener.getFlow().take(4).toList()
            assertEquals(listOf(previous, previous), assertIs<InitialValuesUpdate<SimpleMarykModel>>(events[0]).values)
            assertEquals(RemovalUpdate(key, 15uL, HardDelete), events[1])
            assertEquals(listOf(40uL, 40uL), events.drop(2).map { assertIs<AdditionUpdate<SimpleMarykModel>>(it).firstVersion })
        } finally {
            listener.close()
        }
    }

    @Test
    fun laterLifetimeDeletionDoesNotHideAnUnprovenPriorDeparture() = runTest {
        val model = SimpleMarykModel
        val key = model.key(ByteArray(16))
        val values = model.create { value with "owner" }
        val previous = ValuesWithMetaData(key, values, 10uL, 11uL, false)
        val latest = previous.copy(firstVersion = 40uL, lastVersion = 40uL)
        val opening = ValuesResponse(model, listOf(previous))
        val listener = UpdateListenerForGet(model.get(key), opening)
        val events = Channel<IsUpdateResponse<SimpleMarykModel>>(4)
        val collector = launch { listener.getFlow().collect(events::send) }
        var pointReads = 0
        val view = ReferencedView(listener, { ReferencedViewSnapshot(listOf(latest), FlowSnapshotBoundary(5)) }, { keys, _ ->
            assertEquals(listOf(key), keys)
            pointReads++
            listOf(latest)
        })
        try {
            assertIs<InitialValuesUpdate<SimpleMarykModel>>(events.receive())
            assertFailsWith<UpdateStreamGapException> {
                view.refresh(listOf(FlowUpdate(Update.Change(model, key, 14uL, emptyList()), 1))) {
                    listOf(
                        FlowUpdate(Update.Addition(model, key, 20uL, values), 2),
                        FlowUpdate(Update.Deletion(model, key, 25uL, true), 3),
                        FlowUpdate(Update.Addition(model, key, 30uL, values), 4),
                        FlowUpdate(Update.Deletion(model, key, 35uL, true), 5),
                    )
                }
            }
            assertEquals(1, pointReads)
            assertNull(withTimeoutOrNull(1.milliseconds) { events.receive() })
        } finally {
            collector.cancelAndJoin()
            listener.close()
        }
    }
}
