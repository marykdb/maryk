package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import maryk.core.models.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.test.ReadGrowthRecord
import maryk.datastore.test.allocationModels
import maryk.datastore.test.assertBoundedStateBackup
import maryk.datastore.test.assertSubscriptionGrowth
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReadGrowthTest {
    @Test fun indexBackfillEmitsBeforeReadingTheWholeRecordHistory() = runTest {
        installIndexedDbForTests()
        val model = ReadGrowthRecord
        val store = IndexedDbDataStore.open("index-growth-${Random.nextInt()}", allocationModels,
            keepAllVersions = true)
        try {
            val added = store.execute(model.add(model.create { name with "item"; position with "001" }))
            val key = assertIs<AddSuccess<ReadGrowthRecord>>(added.statuses.single()).key
            repeat(260) { n ->
                val request = model.change(key.change(Change(model.name.ref() with "revision$n")))
                assertIs<ChangeSuccess<*>>(store.execute(request).statuses.single())
            }
            var read = 0
            var written = 0
            var firstWriteAt = 0
            val router = store.byteStore as AtomicAwareIndexedDbByteStore
            router.onReadBatch = { name, size -> if (name == "ht:1") read += size }
            try {
                store.backfillIndexRows(model, requireNotNull(model.Meta.indexes), emptyList(), replaceAll = false) { batch ->
                    val rows = batch.count { it.storeName == "hi:1" }
                    if (written == 0 && rows > 0) firstWriteAt = read
                    written += rows
                }
            } finally { router.onReadBatch = null }
            assertEquals(261, read)
            assertEquals(read, written)
            assertTrue(firstWriteAt in 1 until read, "First index batch after $firstWriteAt of $read snapshots")
        } finally { store.close() }
    }

    @Test fun smallPagesDoNotCloneTheUnreadTail() = runTest {
        installIndexedDbForTests()
        val model = ReadGrowthRecord
        val store = IndexedDbDataStore.open("read-growth-${Random.nextInt()}", allocationModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        val router = store.byteStore as AtomicAwareIndexedDbByteStore
        try {
            val added = store.execute(model.add(*Array(48) { n ->
                model.create { name with "item"; position with n.toString().padStart(3, '0') }
            })).statuses.map { assertIs<AddSuccess<ReadGrowthRecord>>(it) }
            val key = added.first().key
            repeat(3) { n ->
                assertIs<ChangeSuccess<*>>(store.execute(model.change(key.change(Change(model.name.ref() with "new$n")))).statuses.single())
            }
            val violations = mutableListOf<String>()
            suspend fun checkBatch(label: String, table: String, max: Int, read: suspend () -> Unit) {
                val sizes = mutableListOf<Int>()
                router.onReadBatch = { name, size -> if (name == "$table:1") sizes += size }
                try { read() } finally { router.onReadBatch = null }
                if (sizes.isEmpty() || sizes.first() !in 1..max) violations += "$label read $sizes"
            }
            for (order in listOf(null, model.position.ref().ascending(), model.position.ref().descending())) {
                val table = if (order == null) "k" else "i"
                checkBatch("scan $order", table, 1) {
                    assertEquals(1, store.execute(model.scan(order = order, limit = 1u)).values.size)
                }
                checkBatch("flow $order", table, 1) {
                    val initial = store.executeFlow(model.scan(order = order, limit = 1u)).first()
                    assertEquals(1, assertIs<InitialValuesUpdate<*>>(initial).values.size)
                }
                checkBatch("changes $order", table, 1) {
                    assertEquals(1, store.execute(model.scanChanges(order = order, limit = 1u)).changes.size)
                }
                checkBatch("updates $order", table, 1) {
                    // A zero version without ordering requests the newest rows across the entire table.
                    assertTrue(store.execute(model.scanUpdates(order = order, fromVersion = 1uL, limit = 1u)).updates.isNotEmpty())
                }
            }
            for (select in listOf(null, model.graph { listOf(name) })) {
                var scan = model.scanUpdateHistory(limit = 1u, select = select)
                var point = model.getUpdateHistory(key, limit = 1u, select = select)
                repeat(2) { page ->
                    checkBatch("history scan page=$page projected=${select != null}", "uh", 2) {
                        val result = store.execute(scan)
                        assertEquals(1, result.updates.size)
                        scan = scan.copy(cursor = requireNotNull(result.nextCursor))
                    }
                    checkBatch("key history page=$page projected=${select != null}", "uh", 2) {
                        val result = store.execute(point)
                        assertEquals(1, result.updates.size)
                        point = point.copy(cursor = requireNotNull(result.nextCursor))
                    }
                }
            }
            checkBatch("backup", "k", 7) { assertBoundedStateBackup(store, 48, batchSize = 7) }
            assertTrue(violations.isEmpty(), violations.joinToString())
            assertSubscriptionGrowth(store)
        } finally { store.close() }
    }
}
