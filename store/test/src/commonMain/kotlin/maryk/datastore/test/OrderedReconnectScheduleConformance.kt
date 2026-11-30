package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private data class RecordImage(
    val key: Key<LaggedSnapshotRecord>,
    val enabled: String,
    val rank: String,
    val items: List<String>,
    val firstVersion: ULong,
    val lastVersion: ULong = firstVersion,
) {
    fun row(projected: Boolean) = ValuesWithMetaData(key, LaggedSnapshotRecord.create {
        this.items with this@RecordImage.items
        if (!projected) {
            this.enabled with this@RecordImage.enabled
            this.rank with this@RecordImage.rank
        }
    }, firstVersion, lastVersion, false)
}

/** Execute every generated edit order, then interrupt and resume its opening against an independent row model. */
suspend fun assertOrderedReconnectSchedules(store: IsDataStore) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        for ((scenario, schedule) in leanReconnectEditOrders.withIndex()) {
            val model = LaggedSnapshotRecord
            val membership = "schedule-$scenario"
            val keys = List(4) { id ->
                model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = (scenario * 4 + id).toByte() })
            }
            val records = mutableMapOf<Int, RecordImage>()
            val trace = mutableListOf<String>()
            val where = Equals(model.enabled.ref() with membership)
            val select = model.graph { listOf(items) }
            val order = model.rank.ref().ascending()
            val query = model.scan(where = where, select = select, order = order, limit = 2u)
            fun context() = "schedule=$schedule trace=$trace"
            fun window() = records.entries.filter { it.value.enabled == membership }
                .sortedWith(compareBy({ it.value.rank }, { it.key })).take(2).map { it.value.row(projected = true) }

            suspend fun add(id: Int, rank: String, items: List<String>) {
                val pending = RecordImage(keys[id], membership, rank, items, 0uL)
                val result = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(
                    keys[id] to pending.row(projected = false).values,
                )).statuses.single(), context())
                records[id] = pending.copy(firstVersion = result.version, lastVersion = result.version)
            }

            suspend fun verifyQueries() {
                assertEquals(keys.indices.mapNotNull(records::get).map { it.row(projected = false) },
                    store.execute(model.get(*keys.toTypedArray())).values, context())
                assertEquals(window(), store.execute(query).values, context())
            }

            for ((id, rank) in listOf("a", "b", "c", "d").withIndex()) add(id, rank, listOf("original-$id", "stale"))
            verifyQueries()
            val baseline = store.execute(query).values
            val previousCheckpoint = baseline.maxOf { it.lastVersion }
            var hardDeleteVersion = 0uL

            for (edit in schedule) {
                when (edit) {
                    0 -> {
                        trace += "move-first"
                        val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                            keys[0].change(Change(model.rank.ref() with "e")),
                        )).statuses.single(), context())
                        records[0] = records.getValue(0).copy(rank = "e", lastVersion = result.version)
                    }
                    1 -> {
                        trace += "delete-and-reuse"
                        val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(
                            model.delete(keys[1], hardDelete = true),
                        ).statuses.single(), context())
                        hardDeleteVersion = deletion.version
                        records.remove(1)
                        verifyQueries()
                        add(1, "c", listOf("replacement"))
                        assertTrue(records.getValue(1).firstVersion > hardDeleteVersion, context())
                    }
                    2 -> {
                        trace += "leave-filter"
                        val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                            keys[2].change(Change(model.enabled.ref() with "excluded")),
                        )).statuses.single(), context())
                        records[2] = records.getValue(2).copy(enabled = "excluded", lastVersion = result.version)
                    }
                    else -> fail("Unknown edit $edit")
                }
                verifyQueries()
            }

            val target = window()
            val checkpoint = maxOf(previousCheckpoint, target.maxOf { it.lastVersion })
            fun resume(cached: List<ValuesWithMetaData<LaggedSnapshotRecord>>) = model.scanUpdates(
                where = where, select = select, order = order, limit = 2u,
                fromVersion = previousCheckpoint + 1uL, orderedKeys = cached.map { it.key },
            )

            suspend fun append(id: Int, item: String): ULong {
                val old = records.getValue(id)
                val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                    old.key.change(ListChange(model.items.ref().change(addValuesToEnd = listOf(item)))),
                )).statuses.single(), context())
                records[id] = old.copy(items = old.items + item, lastVersion = result.version)
                return result.version
            }

            suspend fun reconnect(
                cached: List<ValuesWithMetaData<LaggedSnapshotRecord>>, interrupt: Boolean,
            ): List<ValuesWithMetaData<LaggedSnapshotRecord>> {
                var replayed = cached
                var added = 0
                var sawHeader = false
                var liveVersion: ULong? = null
                var barrierSent = false
                withTimeout(10.seconds) {
                    store.executeFlow(resume(cached)).first { event ->
                        val before = replayed
                        replayed = processUpdateResponse(event, replayed)
                        when (event) {
                            is OrderedKeysUpdate -> {
                                assertTrue(!sawHeader, context())
                                assertEquals(target.map { it.key }, event.keys, context())
                                assertEquals(checkpoint, event.version, context())
                                sawHeader = true
                            }
                            is RemovalUpdate -> {
                                assertTrue(sawHeader && added == 0, context())
                                if (event.reason == HardDelete) {
                                    assertEquals(keys[1], event.key, context())
                                    assertEquals(hardDeleteVersion, event.version, context())
                                } else {
                                    assertEquals(NotInRange, event.reason, context())
                                    assertEquals(checkpoint, event.version, context())
                                }
                                val expected = before.filterNot {
                                    it.key == event.key && (event.reason == NotInRange || it.firstVersion <= hardDeleteVersion)
                                }
                                assertEquals(expected, replayed, context())
                            }
                            is AdditionUpdate -> {
                                assertTrue(sawHeader, context())
                                assertEquals(checkpoint, event.version, context())
                                assertEquals(target.take(++added), replayed, context())
                                if (interrupt) return@first true
                                if (added == target.size) {
                                    liveVersion = append(id = 1, item = "live")
                                }
                            }
                            is ChangeUpdate -> {
                                assertEquals(liveVersion, event.version, context())
                                assertEquals(window(), replayed, context())
                                if (barrierSent) return@first true
                                // A duplicate of the preceding append before this later write must fail the comparison.
                                liveVersion = append(id = 3, item = "barrier")
                                barrierSent = true
                            }
                            else -> fail("Unexpected event $event (${context()})")
                        }
                        false
                    }
                }
                return replayed
            }

            val declaration = if (scenario % 2 == 0) baseline else baseline.drop(1)
            assertEquals(target, processUpdateResponse(store.execute(resume(declaration)), declaration), context())
            val interrupted = reconnect(declaration, interrupt = true)
            assertEquals(target.take(1), interrupted, context())
            val live = reconnect(interrupted, interrupt = false)
            assertEquals(window(), live, context())
            verifyQueries()
        }
    }
