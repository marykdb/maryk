package maryk.datastore.foundationdb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.graph
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.test.models.AnyValueMapIndexModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

class CurrentOnlyReconnectTest {
    @Test
    fun orderedReconnectCanMoveSeveralCachedRowsAndInsertAnUncachedRow() = runTest {
        withContext(Dispatchers.Default) {
            val model = AnyValueMapIndexModel
            val order = model.ref { mapValues.anyKey() }.ascending()
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "current-only-reorder", Uuid.random().toString()),
                keepAllVersions = false,
                dataModelsById = mapOf(1u to model),
            )
            try {
                suspend fun add(label: String) = assertIs<AddSuccess<AnyValueMapIndexModel>>(store.execute(model.add(model.create {
                    name with label
                    mapValues with mapOf(label to label)
                })).statuses.single())
                val original = listOf("b", "c", "d", "e").map { add(it) }
                val cached = store.execute(model.scan(order = order)).values
                suspend fun move(index: Int, label: String) {
                    val before = original[index]
                    assertIs<ChangeSuccess<AnyValueMapIndexModel>>(store.execute(model.change(before.key.change(
                        Change(model.ref { mapValues } with mapOf(label to label)), lastVersion = before.version,
                    ))).statuses.single())
                }
                move(0, "f")
                move(1, "g")
                val newest = add("a")
                val expected = store.execute(model.scan(order = order)).values
                val events = Channel<IsUpdateResponse<AnyValueMapIndexModel>>(6)
                val request = model.scanUpdates(
                    fromVersion = original.last().version + 1uL, order = order, orderedKeys = cached.map { it.key },
                )
                val listener = launch { store.executeFlow(request).collect { events.send(it) } }
                try {
                    withTimeout(15_000) {
                        val header = assertIs<OrderedKeysUpdate<AnyValueMapIndexModel>>(events.receive())
                        assertEquals(newest.version, header.version)
                        assertEquals(expected.map { it.key }, header.keys)
                        assertEquals(expected, replayOrderedOpening(events, cached, header))
                    }
                } finally {
                    listener.cancelAndJoin()
                    events.cancel()
                }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun pointSubscriptionReplacesMembersRemovedWhileDisconnected() = runTest {
        assertReconnect(point = true)
    }

    @Test
    fun orderedSubscriptionReplacesMembersRemovedWhileDisconnected() = runTest {
        assertReconnect(point = false)
    }

    private suspend fun assertReconnect(point: Boolean) = withContext(Dispatchers.Default) {
        val model = AnyValueMapIndexModel
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "current-only-reconnect", Uuid.random().toString()),
            keepAllVersions = false,
            dataModelsById = mapOf(1u to model),
        )
        try {
            val selection = model.graph { listOf(mapValues) }
            val order = model.ref { mapValues.anyKey() }.ascending()
            val added = assertIs<AddSuccess<AnyValueMapIndexModel>>(store.execute(model.add(model.create {
                name with "unselected"
                mapValues with mapOf("obsolete" to "old")
            })).statuses.single())
            val peer = assertIs<AddSuccess<AnyValueMapIndexModel>>(store.execute(model.add(model.create {
                name with "unchanged"
                mapValues with mapOf("pivot" to "peer")
            })).statuses.single())
            suspend fun readView() = if (point) {
                store.execute(model.get(added.key, peer.key, select = selection)).values
            } else {
                store.execute(model.scan(order = order, select = selection)).values
            }
            val cached = readView()
            val disconnectedEdit = Change(model.ref { mapValues } with mapOf("replacement" to "new"))
            val changed = assertIs<ChangeSuccess<AnyValueMapIndexModel>>(store.execute(
                model.change(added.key.change(disconnectedEdit, lastVersion = added.version)),
            ).statuses.single())
            val request = if (point) {
                model.getUpdates(added.key, peer.key, fromVersion = peer.version + 1uL, select = selection)
            } else {
                model.scanUpdates(fromVersion = peer.version + 1uL, select = selection,
                    order = order, orderedKeys = cached.map { it.key })
            }
            val events = Channel<IsUpdateResponse<AnyValueMapIndexModel>>(4)
            val listener = launch { store.executeFlow(request).collect { events.send(it) } }
            try {
                withTimeout(15_000) {
                    val header = assertIs<OrderedKeysUpdate<AnyValueMapIndexModel>>(events.receive())
                    val snapshot = readView()
                    assertEquals(snapshot.map { it.key }, header.keys)
                    val resumed = if (point) {
                        val reset = assertIs<InitialValuesUpdate<AnyValueMapIndexModel>>(events.receive())
                        assertEquals(emptyList(), reset.values)
                        var rebuilt = processUpdateResponse(reset, cached)
                        repeat(header.keys.size) { rebuilt = processUpdateResponse(events.receive(), rebuilt) }
                        rebuilt
                    } else {
                        replayOrderedOpening(events, cached, header)
                    }
                    assertEquals(snapshot, resumed)

                    val liveEdit = Change(model.ref { mapValues } with mapOf("next" to "live"))
                    val next = assertIs<ChangeSuccess<AnyValueMapIndexModel>>(store.execute(
                        model.change(added.key.change(liveEdit, lastVersion = changed.version)),
                    ).statuses.single())
                    val liveUpdate = assertIs<ChangeUpdate<AnyValueMapIndexModel>>(events.receive())
                    assertEquals(next.version, liveUpdate.version)
                    assertEquals(readView(), processUpdateResponse(liveUpdate, resumed))
                }
            } finally {
                listener.cancelAndJoin()
                events.cancel()
            }
        } finally {
            store.close()
        }
    }

    private suspend fun replayOrderedOpening(
        events: Channel<IsUpdateResponse<AnyValueMapIndexModel>>,
        cached: List<ValuesWithMetaData<AnyValueMapIndexModel>>,
        header: OrderedKeysUpdate<AnyValueMapIndexModel>,
    ): List<ValuesWithMetaData<AnyValueMapIndexModel>> {
        var replayed = cached
        val removed = List(cached.size) {
            val removal = assertIs<RemovalUpdate<AnyValueMapIndexModel>>(events.receive())
            assertEquals(NotInRange, removal.reason)
            assertEquals(header.version, removal.version)
            replayed = processUpdateResponse(removal, replayed)
            removal.key
        }
        assertEquals(cached.map { it.key }.toSet(), removed.toSet())
        assertEquals(emptyList(), replayed)
        header.keys.forEachIndexed { index, key ->
            val addition = assertIs<AdditionUpdate<AnyValueMapIndexModel>>(events.receive())
            assertEquals(key, addition.key)
            assertEquals(index, addition.insertionIndex)
            replayed = processUpdateResponse(addition, replayed)
            assertEquals(header.keys.take(index + 1), replayed.map { it.key })
        }
        return replayed
    }
}
