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
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.PreparedCurrentSnapshot
import maryk.datastore.indexeddb.processors.scanIndexSnapshots
import maryk.datastore.shared.DEFAULT_READ_PAGE_BYTES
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
    fun largeIndexAndHistoryWindowsStopAfterTheCrossingRow() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = ShortHistoryRecord
        val store = IndexedDbDataStore.open(
            "large-index-history-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val payload = "x".repeat(300_000)
            val oversized = "y".repeat(DEFAULT_READ_PAGE_BYTES + 1)
            val keys = store.execute(model.add(*Array(8) { index ->
                model.create { sort with "$index"; title with "row-$index"; hidden with if (index == 7) oversized else payload }
            })).statuses.map { assertIs<AddSuccess<ShortHistoryRecord>>(it).key }
            val key = keys.first()
            val revisions = (1..9).map { n ->
                assertIs<ChangeSuccess<*>>(store.execute(model.change(
                    key.change(Change(model.hidden.ref() with if (n == 4) oversized else "$n$payload")),
                )).statuses.single()).version
            }
            var pending = 0
            var prepared = 0
            val counts = mutableListOf<Int>()
            val windows = mutableListOf<Int>()
            store.scanIndexSnapshots("i:1", "k:1", byteArrayOf(), model.Meta.keyByteSize,
                null, null, includeEnd = true, reverse = true, remaining = { 8u },
                prepareSnapshot = { bytes ->
                    pending += bytes.size
                    prepared++
                    PreparedCurrentSnapshot(bytes)
                },
                processRow = { _, _, _ ->
                    if (pending > 0) {
                        windows += pending
                        counts += prepared
                    }
                    pending = 0
                    prepared = 0
                    true
                },
            )
            val evidence = checkNotNull(store.historyLogEvidenceReader()?.readHistoryLogEvidence(
                1u, key.bytes, createChangeLogRowKey(key.bytes, 0uL),
                createChangeLogRowKey(key.bytes, ULong.MAX_VALUE), true, 128,
            ))
            val logBytes = evidence.rows.sumOf { it.first.size + it.second.size }
            val copyBytes = checkNotNull(evidence.copies).sumOf { it?.size ?: 0 }
            val measurement = "snapshot windows=$windows, log=$logBytes, copies=$copyBytes"
            assertEquals(listOf(1, 4, 3), counts, measurement)
            assertEquals(2, evidence.rows.size, measurement)
            assertEquals(2, evidence.copies.size, measurement)
            assertTrue(logBytes + copyBytes in DEFAULT_READ_PAGE_BYTES..1_300_000, measurement)
            val order = model.sort.ref().descending()
            assertEquals(keys.reversed(), store.execute(model.scan(order = order, limit = 8u)).values.map { it.key })
            val request = model.getChanges(key, maxVersions = 10u)
            assertEquals(revisions, store.execute(request).changes.single().changes.drop(1).map { it.version })
            val cutoff = model.getChanges(key, maxVersions = 10u, toVersion = revisions[7])
            assertEquals(revisions.take(8), store.execute(cutoff).changes.single().changes.drop(1).map { it.version })
            store.byteStore.put("uh:1", createUpdateHistoryRowKey(revisions[2], key.bytes), byteArrayOf(91, 71, 51))
            assertFailsWith<StorageException> { store.execute(request) }
            assertFailsWith<StorageException> { store.execute(cutoff) }
        } finally { store.close() }
    }

    @Test
    fun sparseProjectionChecksSnapshotsInBoundedPagesAndDetectsGaps() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = ShortHistoryRecord
        val store = IndexedDbDataStore.open(
            "sparse-history-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = store.execute(model.add(model.create { sort with "a"; title with "initial"; hidden with "0" }))
            val key = assertIs<AddSuccess<ShortHistoryRecord>>(added.statuses.single()).key
            suspend fun changeTitle(value: String) = assertIs<ChangeSuccess<*>>(
                store.execute(model.change(key.change(Change(model.title.ref() with value)))).statuses.single()
            ).version
            val selected = changeTitle("visible")
            var middle = 0uL
            repeat(260) { n ->
                val changed = store.execute(model.change(key.change(Change(model.hidden.ref() with "hidden-$n"))))
                val version = assertIs<ChangeSuccess<*>>(changed.statuses.single()).version
                if (n == 132) middle = version
            }
            val request = model.getChanges(key, select = model.graph { listOf(title) }, maxVersions = 1u)
            val router = store.byteStore as AtomicAwareIndexedDbByteStore
            val sizes = mutableListOf<Int>()
            router.onReadBatch = { name, size -> if (name == "ht:1") sizes += size }
            try {
                assertEquals(selected, store.execute(request).changes.single().changes.last().version)
            } finally { router.onReadBatch = null }
            assertEquals(listOf(128, 128, 5), sizes)
            val scan = model.scanChanges(select = model.graph { listOf(title) }, maxVersions = 1u)
            assertEquals(selected, store.execute(scan).changes.single().changes.last().version)
            val full = store.execute(model.getChanges(key, maxVersions = 260u)).changes.single().changes
            assertEquals(261, full.size)
            assertTrue(full.zipWithNext().all { (a, b) -> a.version < b.version })
            store.byteStore.delete("c:1", createChangeLogRowKey(key.bytes, middle))
            assertFailsWith<StorageException> { store.execute(request) }
            assertFailsWith<StorageException> { store.execute(scan) }
            // A gap outside the latest selected revision cannot affect a full one-row page.
            val latest = changeTitle("newest")
            assertEquals(latest, store.execute(request).changes.single().changes.last().version)
            sizes.clear()
            router.onReadBatch = { name, size -> if (name == "ht:1") sizes += size }
            try {
                assertEquals(latest, store.execute(scan).changes.single().changes.last().version)
            } finally { router.onReadBatch = null }
            assertTrue(sizes.isEmpty(), "The latest logged change needs no snapshot lookup, got batches $sizes")
        } finally { store.close() }
    }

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
