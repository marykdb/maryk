package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private object ShortHistoryRecord : RootDataModel<ShortHistoryRecord>(indexes = { listOf(ShortHistoryRecord.sort.ref()) }) {
    val sort by string(1u, final = true)
    val title by string(2u)
    val hidden by string(3u)
}

class ShortHistoryWindowTest {
    @Test
    fun boundedDescendingEvidenceAgreesWithWritesAndRejectsSelectedConflict() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = ShortHistoryRecord
        val modelId = 1u
        val store = IndexedDbDataStore.open(
            "maryk-short-history-windows-${Random.nextInt()}", mapOf(modelId to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val keys = List(25) { index -> Key<ShortHistoryRecord>(ByteArray(16).also { it[15] = index.toByte() }) }
            val additions = store.execute(model.add(*keys.mapIndexed { index, key ->
                key to model.create {
                    sort with index.toString().padStart(2, '0')
                    title with "title-$index"
                    hidden with "opaque"
                }
            }.toTypedArray())).statuses.map { assertIs<AddSuccess<ShortHistoryRecord>>(it) }.map { it.version }
            val revised = assertIs<ChangeSuccess<ShortHistoryRecord>>(store.execute(model.change(
                keys[17].change(Change(model.hidden.ref() with "new hidden")),
            )).statuses.single()).version
            val order = model.sort.ref().descending()
            val select = model.graph { listOf(title) }
            suspend fun verify() {
                val changes = store.execute(model.scanChanges(order = order, select = select, startKey = keys[24], includeStart = false, limit = 20u))
                assertEquals((23 downTo 4).map { keys[it] }, changes.changes.map { it.key })
                assertEquals((23 downTo 4).map { additions[it] }, changes.changes.map { it.changes.single().version })
                val updates = store.execute(model.scanUpdates(order = order, select = select, startKey = keys[24], includeStart = false, limit = 20u))
                assertEquals((23 downTo 4).map { keys[it] }, assertIs<OrderedKeysUpdate<ShortHistoryRecord>>(updates.updates.first()).keys)
                assertEquals((23 downTo 4).map { "title-$it" }, updates.updates.filterIsInstance<AdditionUpdate<ShortHistoryRecord>>().map { it.values { title } })
                assertTrue(updates.updates.all { it.version != revised || it is OrderedKeysUpdate<*> })
            }
            // Creation fallback comes from the independently retained snapshot.
            store.byteStore.delete("c:1", createChangeLogRowKey(keys[12].bytes, additions[12]))
            verify()
            // An excluded lookahead may be prefetched but its history cannot influence this window.
            store.byteStore.put("uh:1", createUpdateHistoryRowKey(additions[3], keys[3].bytes), byteArrayOf(91, 71, 51))
            verify()
            store.byteStore.put("uh:1", createUpdateHistoryRowKey(additions[13], keys[13].bytes), byteArrayOf(91, 71, 51))
            assertFailsWith<StorageException> {
                store.execute(model.scanChanges(order = order, select = select, startKey = keys[24], includeStart = false, limit = 20u))
            }
            assertFailsWith<StorageException> {
                store.execute(model.scanUpdates(order = order, select = select, startKey = keys[24], includeStart = false, limit = 20u))
            }
        } finally {
            store.close()
        }
    }
}
