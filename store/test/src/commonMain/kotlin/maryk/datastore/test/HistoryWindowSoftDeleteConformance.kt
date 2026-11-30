package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

suspend fun assertHistoryWindowSoftDelete(store: IsDataStore, filterSoftDeleted: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        val candidate = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val anchor = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
        for ((key, name) in listOf(candidate to "candidate", anchor to "anchor")) {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
                enabled with "yes"
                items with listOf(name)
                rank with name
            })).statuses.single())
        }

        val select = model.graph { listOf(items) }
        val request = model.scanUpdates(
            limit = 1u, orderedKeys = emptyList(), filterSoftDeleted = filterSoftDeleted, select = select,
        )
        assertIs<FetchByUpdateHistoryIndex>(store.execute(request).dataFetchType)
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { store.executeFlow(request).collect(events::send) }
        try {
            suspend fun nextEvent() = withTimeout(10.seconds) { events.receive() }

            assertEquals(listOf(anchor), assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(nextEvent()).keys)
            val opening = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(nextEvent())
            val image = processUpdateResponse(opening, emptyList())
            assertEquals(store.execute(model.get(anchor, select = select)).values, image)
            val deleted = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(candidate)).statuses.single())
            assertEquals(
                listOf(if (filterSoftDeleted) anchor else candidate),
                assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(store.execute(request).updates.first()).keys,
            )
            // A subsequent edit lets the test detect a missing deletion event without waiting for a timeout.
            val barrier = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                anchor.change(Change(model.ref { items } with listOf("after deletion"))),
            )).statuses.single())

            if (filterSoftDeleted) {
                val next = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(nextEvent())
                assertEquals(anchor, next.key)
                assertEquals(barrier.version, next.version)
                assertEquals(store.execute(model.get(anchor, select = select)).values, processUpdateResponse(next, image))
            } else {
                val removal = RemovalUpdate(anchor, deleted.version, NotInRange)
                assertEquals(removal, nextEvent())
                val addition = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(nextEvent())
                assertEquals(candidate, addition.key)
                assertEquals(deleted.version, addition.version)
                assertTrue(addition.isDeleted)
                val expected = store.execute(model.get(candidate, filterSoftDeleted = false, select = select)).values
                assertEquals(expected, processUpdateResponse(addition, processUpdateResponse(removal, image)))
            }
        } finally {
            collector.cancelAndJoin()
            events.close()
            store.execute(model.delete(candidate, anchor, hardDelete = true))
        }
    }
