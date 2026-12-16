package maryk.datastore.test

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.shared.IsDataStore


/** Include dispatcher and driver threads. Use the quietest warmed sample to reduce unrelated JVM noise. */
internal suspend fun allocationFloor(read: suspend () -> Unit): Long {
    val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
    check(bean.isThreadAllocatedMemoryEnabled) { "These tests require JVM thread allocation accounting" }
    repeat(3) { read() }
    var minimum = Long.MAX_VALUE
    repeat(7) {
        val start = bean.totalThreadAllocatedBytes
        read()
        minimum = minOf(minimum, bean.totalThreadAllocatedBytes - start)
    }
    check(minimum >= 0)
    return minimum
}

internal fun checkAllocationGrowth(name: String, baseline: Long, actual: Long) {
    // Permit a page of bookkeeping and variation in transport and driver overhead.
    val ceiling = baseline + baseline / 2 + 16 * 1024
    assertTrue(actual <= ceiling, "$name allocated $actual bytes for a fixed page, baseline $baseline, ceiling $ceiling")
}

/** Keep both ends identical while growing only the unread middle of the table and index. */
suspend fun assertBoundedReadAllocations(store: IsDataStore) {
    val model = ReadGrowthRecord
    val sort = model.position.ref()
    val baseline = mutableMapOf<String, Long>()
    var previous = 0
    for (size in listOf(16, 512)) {
        // Alternate low and high ranks so the first and last three records never move.
        val additions = (previous until size).chunked(64)
        var cutoff = 0uL
        for (batch in additions) {
            val rows = batch.map { n ->
                val rank = if (n % 2 == 0) n else 10000 - n
                val key = model.key(ByteArray(model.Meta.keyByteSize).apply {
                    this[lastIndex - 1] = (rank shr 8).toByte()
                    this[lastIndex] = rank.toByte()
                })
                key to model.create {
                    name with "row-$rank"
                    position with rank.toString().padStart(5, '0')
                }
            }
            val statuses = store.execute(model.add(*rows.toTypedArray())).statuses
            assertEquals(rows.size, statuses.size)
            cutoff = maxOf(cutoff, statuses.maxOf { assertIs<AddSuccess<*>>(it).version })
        }
        for (version in listOf(null, cutoff)) for (order in listOf(null, sort.ascending(), sort.descending())) {
            val request = model.scan(order = order, toVersion = version, allowTableScan = order == null, limit = 3u)
            val expected = if (order == sort.descending()) listOf(9999, 9997, 9995) else listOf(0, 2, 4)
            val cursor = requireNotNull(store.execute(request).nextCursor)
            for (resume in listOf(false, true)) {
                val page = if (resume) request.withPage(cursor) else request
                val label = "historic=${version != null} order=$order resume=$resume"
                val names = expected.map { "row-${if (!resume) it else if (order == sort.descending()) it - 6 else it + 6}" }
                val bytes = allocationFloor {
                    val response = store.execute(page)
                    if (order != null) assertIs<FetchByIndexScan>(response.dataFetchType)
                    assertEquals(names, response.values.map { it.values { name } }, label)
                }
                if (previous == 0) baseline[label] = bytes
                else checkAllocationGrowth(label, baseline.getValue(label), bytes)
            }
        }
        suspend fun measureWork(label: String, work: suspend () -> Unit) {
            val bytes = allocationFloor(work)
            if (previous == 0) baseline[label] = bytes
            else checkAllocationGrowth(label, baseline.getValue(label), bytes)
        }
        for (order in listOf(null, sort.descending())) {
            val request = model.scan(order = order, allowTableScan = order == null, limit = 3u)
            val expected = store.execute(request).values
            measureWork("open flow order=$order") {
                val initial = assertIs<InitialValuesUpdate<*>>(store.executeFlow(request).first())
                assertEquals(expected, initial.values)
            }
        }
        // Change two interior keys without disturbing either end of the scan fixture.
        var iteration = 0
        measureWork("two-record change") {
            val value = "batch-$size-${iteration++}"
            val request = model.change(*listOf(12, 14).map { rank ->
                val key = model.key(ByteArray(model.Meta.keyByteSize).apply { this[lastIndex] = rank.toByte() })
                key.change(Change(model.name.ref() with value))
            }.toTypedArray())
            val statuses = store.execute(request).statuses
            assertEquals(2, statuses.size)
            statuses.forEach { assertIs<ChangeSuccess<*>>(it) }
        }
        assertBoundedStateBackup(store, size, batchSize = 13)
        previous = size
    }

    // Hold the table and output sizes fixed, now increasing only the depth of a single record.
    val key = model.key(ByteArray(model.Meta.keyByteSize))
    var revision = 0
    for (depth in listOf(8, 128)) {
        var latest = 0uL
        while (revision < depth) {
            val name = "change-${(++revision).toString().padStart(3, '0')}"
            val result = store.execute(model.change(key.change(Change(model.name.ref() with name))))
            latest = assertIs<ChangeSuccess<*>>(result.statuses.single()).version
        }
        suspend fun measure(label: String, read: suspend () -> Unit) {
            val bytes = allocationFloor(read)
            if (depth == 8) baseline[label] = bytes
            else checkAllocationGrowth(label, baseline.getValue(label), bytes)
        }
        val changes = model.getChanges(key, maxVersions = 1u)
        val scanChanges = model.scanChanges(order = sort.ascending(), limit = 1u, maxVersions = 1u)
        val updates = model.getUpdates(key, maxVersions = 1u)
        val scanUpdates = model.scanUpdates(order = sort.ascending(), limit = 1u, maxVersions = 1u)
        measure("getChanges") {
            assertEquals(latest, store.execute(changes).changes.single().changes.last().version)
        }
        measure("scanChanges") {
            assertEquals(latest, store.execute(scanChanges).changes.single().changes.last().version)
        }
        measure("getUpdates") { assertTrue(store.execute(updates).updates.isNotEmpty()) }
        measure("scanUpdates") { assertTrue(store.execute(scanUpdates).updates.isNotEmpty()) }
        val projection = model.graph { listOf(name) }
        for (version in listOf(null, latest)) {
            val get = model.get(key, select = projection, toVersion = version)
            measure("get historic=${version != null}") {
                assertEquals(latest, store.execute(get).values.single().lastVersion)
            }
        }
        if (!store.keepUpdateHistoryIndex) continue
        for (select in listOf(null, projection)) {
            val point = model.getUpdateHistory(key, select = select, limit = 1u)
            val scan = model.scanUpdateHistory(select = select, limit = 1u)
            val pointCursor = requireNotNull(store.execute(point).nextCursor)
            val scanCursor = requireNotNull(store.execute(scan).nextCursor)
            for (resume in listOf(false, true)) {
                val label = "projected=${select != null} resume=$resume"
                val pointPage = if (resume) point.copy(cursor = pointCursor) else point
                val scanPage = if (resume) scan.copy(cursor = scanCursor) else scan
                measure("getUpdateHistory $label") { assertEquals(1, store.execute(pointPage).updates.size) }
                measure("scanUpdateHistory $label") { assertEquals(1, store.execute(scanPage).updates.size) }
            }
        }
    }
}
