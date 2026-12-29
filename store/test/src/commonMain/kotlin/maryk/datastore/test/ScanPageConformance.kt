package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.graph.eachValueGraph
import maryk.core.properties.graph.get
import maryk.core.properties.graph.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.requests.deleteIfCurrent
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ScanPosition
import maryk.datastore.shared.getAligned
import maryk.datastore.shared.getOrNull
import maryk.datastore.shared.scanMatching
import maryk.datastore.shared.scanPage
import maryk.datastore.shared.scanPages
import maryk.datastore.shared.scanRows
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.SelectionIntegrityLeaf
import maryk.test.models.SelectionIntegrityModel

val scanPageModels = mapOf(1u to SelectionIntegrityModel, 2u to AnyValueSetIndexModel)

/** Compare every position with an ordinary scan before and after the boundary record moves. */
suspend fun assertScanPageContract(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val keys = (1..8).map { n -> model.key(ByteArray(model.Meta.keyByteSize) { n.toByte() }) }
    val rows = keys.mapIndexed { i, key ->
        key to model.create {
            name with if (i == 3) "omit" else "keep"
            setValues with setOf("a${i / 2}", "m$i", "z${i / 2}")
        }
    }
    val versions = store.execute(model.add(*rows.toTypedArray())).statuses.map {
        assertIs<AddSuccess<AnyValueSetIndexModel>>(it).version
    }
    val cutoff = versions.max()
    val sort = model.ref { setValues.any() }
    val fields = model.graph { listOf(name) }
    val filter = Equals(model.ref { name } with "keep")
    for (order in listOf(sort.descending(), sort.ascending())) {
        for (explicitStart in listOf(false, true)) {
            fun scan(cursor: ScanCursor? = null, limit: UInt = 20u) = model.scan(
                startKey = keys[4].takeIf { explicitStart && cursor == null },
                includeStart = false, cursor = cursor, order = order,
                where = filter, toVersion = cutoff, select = fields, limit = limit,
            )
            val baseline = store.execute(scan())
            assertTrue(baseline.values.size >= 2)
            val page = store.scanPage(scan())
            assertEquals(baseline.values, page.values)
            assertEquals(page.values.size, page.readStats.returnedRows)
            page.readStats.indexEntriesVisited?.let { assertTrue(it >= page.values.size) }
            page.readStats.recordsHydrated?.let { assertEquals(page.values.size.toLong(), it) }
            assertEquals(ScanPosition.Unchanged, page.cursorAfter(0))
            assertEquals(ScanPosition.End, page.cursorAfter(page.values.size))
            assertFailsWith<IllegalArgumentException> { page.cursorAfter(-1) }
            assertFailsWith<IllegalArgumentException> { page.cursorAfter(page.values.size + 1) }
            for (count in 1 until page.values.size) {
                val cursor = assertIs<ScanPosition.Continue>(page.cursorAfter(count)).cursor
                assertEquals(store.execute(scan(limit = count.toUInt())).nextCursor, cursor)
                assertEquals(baseline.values.drop(count), store.execute(scan(cursor)).values)
            }
            val full = store.scanPage(scan(limit = 2u))
            assertEquals(ScanPosition.Continue(requireNotNull(full.nextCursor)), full.cursorAfter(2))
            assertFails { store.scanPage(scan(), maxBoundaryBytes = 1) }
            val first = assertIs<ScanPosition.Continue>(page.cursorAfter(1)).cursor
            assertFails { store.execute(model.scan(cursor = first, order = order, where = filter, toVersion = cutoff)) }
            var cursor: ScanCursor? = null
            var consumed = 0
            while (consumed < baseline.values.size) {
                val part = store.scanPage(scan(cursor, 4u))
                assertEquals(baseline.values.drop(consumed).take(4), part.values)
                val count = minOf(part.values.size, consumed % 3 + 1)
                consumed += count
                cursor = (part.cursorAfter(count) as? ScanPosition.Continue)?.cursor
                if (cursor == null) break
            }
            assertEquals(baseline.values.size, consumed)
        }
    }

    val request = model.scan(order = sort.descending(), toVersion = cutoff, select = fields)
    val page = store.scanPage(request)
    val boundary = page.values[1].key
    assertIs<ChangeSuccess<*>>(store.execute(model.change(
        boundary.change(Change(model.ref { setValues } with setOf("new"))),
    )).statuses.single())
    val cursor = assertIs<ScanPosition.Continue>(page.cursorAfter(2)).cursor
    val suffix = store.execute(model.scan(order = sort.descending(), cursor = cursor, toVersion = cutoff, select = fields))
    assertEquals(page.values.drop(2), suffix.values)
    val current = store.scanPage(model.scan(allowTableScan = true))
    current.readStats.indexEntriesVisited?.let { assertEquals(0L, it) }
    val tableCursor = assertIs<ScanPosition.Continue>(current.cursorAfter(3)).cursor
    assertEquals(current.values.drop(3), store.execute(model.scan(cursor = tableCursor, allowTableScan = true)).values)
    val terminal = store.scanPage(model.scan(startKey = current.values.last().key, includeStart = false, allowTableScan = true))
    assertTrue(terminal.values.isEmpty())
    assertEquals(ScanPosition.Unchanged, terminal.cursorAfter(0))
    assertEquals(null, terminal.nextCursor)

    val query = model.scan(startKey = keys.last(), includeStart = false, select = fields, where = filter,
        order = sort.descending(), toVersion = cutoff, limit = 3u)
    val expected = store.execute(query.withPage(limit = 20u)).values
    assertTrue(expected.size >= 5)
    val stream = store.scanRows(query)
    assertEquals(expected.take(2), stream.take(2).toList())
    assertEquals(expected, stream.toList())
    val pages = store.scanPages(query).toList()
    assertEquals(expected, pages.flatMap { it.values })
    assertEquals(expected.drop(3), store.scanRows(query.withPage(requireNotNull(pages.first().nextCursor))).toList())

    // Stop mid-page in both the first and the second request. Resume after rejected candidates too.
    val first = store.scanMatching(query, limit = 1u, maxExamined = 5u) { it.key == expected[1].key }
    assertEquals(listOf(expected[1]), first.values)
    assertEquals(2u, first.examinedCount)
    assertEquals(false, first.budgetExhausted)
    val rest = query.withPage(requireNotNull(first.nextCursor))
    val none = store.scanMatching(rest, limit = 1u, maxExamined = 2u) { false }
    assertTrue(none.values.isEmpty())
    assertEquals(2u, none.examinedCount)
    assertTrue(none.budgetExhausted)
    val remaining = store.scanMatching(query.withPage(requireNotNull(none.nextCursor)), 20u, 20u) { true }
    assertEquals(expected.drop(4), remaining.values)
    assertEquals(null, remaining.nextCursor)
    assertEquals(false, remaining.budgetExhausted)
    val spanning = store.scanMatching(query, 2u, 20u) { it == expected[1] || it == expected[3] }
    assertEquals(listOf(expected[1], expected[3]), spanning.values)
    assertEquals(4u, spanning.examinedCount)
    assertEquals(expected.drop(4), store.scanRows(query.withPage(requireNotNull(spanning.nextCursor))).toList())

    val missing = model.key(ByteArray(model.Meta.keyByteSize) { 99 })
    assertEquals(null, store.getOrNull(model, missing))
    val aligned = store.getAligned(model, listOf(expected[1].key, missing, keys[3], expected[0].key, expected[1].key),
        select = fields, where = filter, toVersion = cutoff, batchSize = 2u)
    assertEquals(listOf(expected[1], null, null, expected[0], expected[1]), aligned)
    assertEquals(page.values[1], store.getOrNull(model, boundary, select = fields, toVersion = cutoff))
    assertBoundedScanWork(store)
    assertByteLimitedScans(store)
}

private suspend fun assertByteLimitedScans(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val rows = (1..45).map { i ->
        val key = model.key(ByteArray(model.Meta.keyByteSize) { (150 + i).toByte() })
        key to model.create {
            name with "x".repeat(50_000)
            setValues with setOf("large-$i", "other-$i")
        }
    }
    val version = rows.chunked(4).flatMap { batch ->
        store.execute(model.add(*batch.toTypedArray())).statuses.map { assertIs<AddSuccess<*>>(it).version }
    }.max()
    val sort = model.ref { setValues.any() }
    for (order in listOf(null, sort.descending())) {
        val request = model.scan(limit = 256u, allowTableScan = true, order = order,
            toVersion = if (order == null) null else version)
        val ordinary = store.execute(request)
        assertEquals(null, ordinary.nextCursor)
        assertTrue(ordinary.values.map { it.key }.containsAll(rows.map { it.first }))
        val pages = store.scanPages(request.withByteLimitedPages()).toList()
        assertTrue(pages.size > 1, "Large records must split before reaching the row limit")
        assertEquals(ordinary.values, pages.flatMap { it.values })
        val stream = store.scanRows(request)
        // A consumer can pause a native reader to issue its own read. It must not
        // hold the only read permit or lose the continuation when it stops early.
        var checked = false
        val prefix = stream.onEach { record ->
            if (!checked && record.key == rows.first().first) {
                checked = true
                assertEquals(record.key, store.getOrNull(model, record.key)?.key)
            }
        }.take(ordinary.values.indexOfFirst { it.key == rows.first().first } + 1).toList()
        assertTrue(checked)
        assertEquals(ordinary.values.take(prefix.size), prefix)
        val failure = IllegalStateException("collector stopped")
        val thrown = assertFails { stream.onEach { throw failure }.toList() }
        assertEquals(failure, thrown)
        assertEquals(ordinary.values, stream.toList())
    }
}

suspend fun assertMapValueProjection(store: IsDataStore) {
    val model = SelectionIntegrityModel
    val leaf = SelectionIntegrityLeaf.create { first with "visible"; second with "detail" }
    val partial = SelectionIntegrityLeaf.create { first with "visible" }
    val hidden = SelectionIntegrityLeaf.create { second with "omitted" }
    val blank = SelectionIntegrityLeaf.create {}
    val original = model.create {
        records with mapOf("a" to leaf, "b" to hidden, "*" to leaf, "whole" to leaf)
        allocated with mapOf(1u to leaf, 3u to hidden)
        details with SelectionIntegrityLeaf.create { children with mapOf("child" to leaf) }
    }
    val expected = model.create {
        records with mapOf("a" to partial, "b" to blank, "*" to leaf, "whole" to leaf)
        allocated with mapOf(1u to partial, 3u to blank)
        details with SelectionIntegrityLeaf.create { children with mapOf("child" to partial) }
    }
    val empty = model.create { records with emptyMap(); allocated with emptyMap() }
    val absent = model.create { details with SelectionIntegrityLeaf.create { first with "ignored" } }
    val added = store.execute(model.add(original, empty, absent)).statuses.map {
        assertIs<AddSuccess<SelectionIntegrityModel>>(it)
    }
    val projection = model.graph {
        listOf(records.graph("*") { listOf(second) }, records.eachValueGraph { listOf(first) },
            records["whole"], records.eachValueGraph { listOf(first) },
            allocated.eachValueGraph { listOf(first) },
            graph(details) { listOf(children.eachValueGraph { listOf(first) }) })
    }
    val key = added.first().key
    val update = assertIs<ChangeSuccess<*>>(store.execute(model.change(
        key.change(Change(model.ref { records } with mapOf("a" to hidden, "added" to leaf)))
    )).statuses.single())
    for (version in listOf(added.maxOf { it.version }, null)) {
        val page = store.scanPage(model.scan(select = projection, toVersion = version, allowTableScan = true))
        val results = page.values.associateBy { it.key }
        val point = store.execute(model.get(key, select = projection, toVersion = version)).values.single()
        assertEquals(results.getValue(key), point)
        assertEquals(if (version == null) update.version else added.first().version, point.lastVersion)
        if (version != null) assertEquals(expected, point.values)
        else assertEquals(mapOf("a" to blank, "added" to partial), point.values { records })
        assertEquals(empty, results.getValue(added[1].key).values)
        assertEquals(null, results.getValue(added[2].key).values { records })
        val cursor = assertIs<ScanPosition.Continue>(page.cursorAfter(1)).cursor
        assertEquals(page.values.drop(1), store.execute(model.scan(
            select = projection, toVersion = version, cursor = cursor, allowTableScan = true,
        )).values)
        assertFails { store.execute(model.scan(cursor = cursor, toVersion = version, allowTableScan = true)) }
    }
    assertFails { store.executeFlow(model.get(key, select = projection)) }
    assertFails { store.execute(model.getChanges(key, select = projection)) }

    val row = requireNotNull(store.getOrNull(model, key, select = projection))
    val map = model.ref { allocated }
    val append = row.changeIfCurrent(IncMapChange(map.change(addValues = listOf(leaf))))
    val success = assertIs<ChangeSuccess<*>>(store.execute(append).statuses.single())
    assertEquals(4u, success.singleAddedKey(map))
    val latest = requireNotNull(store.getOrNull(model, key))
    assertEquals(mapOf(1u to leaf, 3u to hidden, 4u to leaf), latest.values[map])
    val mismatch = VersionMismatch(row.lastVersion, success.version)
    val stale = assertIs<ValidationFail<*>>(store.execute(append).statuses.single())
    assertEquals(mismatch, stale.versionMismatch)
    val legacy = assertIs<InvalidValueException>(stale.exceptions.single())
    assertEquals(null, legacy.reference)
    assertEquals("Version of object was different than given: ${row.lastVersion} < ${success.version}", legacy.value)
    assertEquals(mismatch, assertIs<ValidationFail<*>>(store.execute(row.deleteIfCurrent(true)).statuses.single()).versionMismatch)
    val future = latest.copy(lastVersion = success.version + 1uL)
    val rejected = store.execute(future.changeIfCurrent(IncMapChange(map.change(addValues = listOf(leaf)))))
    val failure = assertIs<ValidationFail<*>>(rejected.statuses.single())
    assertEquals(VersionMismatch(future.lastVersion, success.version), failure.versionMismatch)
    assertEquals("Version of object was different than given: ${future.lastVersion} > ${success.version}",
        assertIs<InvalidValueException>(failure.exceptions.single()).value)
    assertEquals(latest, store.getOrNull(model, key))
    assertIs<DeleteSuccess<*>>(store.execute(latest.deleteIfCurrent()).statuses.single())
    assertEquals(null, store.getOrNull(model, key))
    assertEquals(true, store.getAligned(model, listOf(key), filterSoftDeleted = false).single()?.isDeleted)
}
