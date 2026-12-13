package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.RequestException
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.requireAllSuccessful
import maryk.core.query.responses.requireSingleSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.NonUniqueResultException
import maryk.datastore.shared.RecordNotFoundException
import maryk.datastore.shared.ScanRangeLimitExceeded
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.datastore.shared.exists
import maryk.datastore.shared.getByKeys
import maryk.datastore.shared.getMetadata
import maryk.datastore.shared.getMetadataByKeys
import maryk.datastore.shared.getOrNull
import maryk.datastore.shared.getOrThrow
import maryk.datastore.shared.hasAny
import maryk.datastore.shared.historyEntries
import maryk.datastore.shared.historyPages
import maryk.datastore.shared.historyStates
import maryk.datastore.shared.observeOne
import maryk.datastore.shared.observeRows
import maryk.datastore.shared.readAtSnapshot
import maryk.datastore.shared.revisionVersions
import maryk.datastore.shared.scanFirstOrNull
import maryk.datastore.shared.scanKeys
import maryk.datastore.shared.scanMapNotNull
import maryk.datastore.shared.scanUniqueOrNull
import maryk.test.models.AnyValueSetIndexModel

/** Run on a fresh versioned store with the update history index enabled. */
suspend fun assertReadViews(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val keys = (1..4).map { n -> model.key(ByteArray(model.Meta.keyByteSize) { n.toByte() }) }
    val main = keys.first()
    val missing = keys.last()
    val fields = model.graph { listOf(name) }
    val visible = Equals(model.ref { name } with "visible")
    val query = model.scan(where = visible, select = fields, order = model.ref { setValues.any() }.ascending(), limit = 1u)
    assertFalse(store.hasAny(query))
    assertNull(store.scanFirstOrNull(query))
    assertNull(store.scanUniqueOrNull(query))
    assertFalse(store.exists(model, missing))
    assertNull(store.getMetadata(model, missing))
    assertEquals(missing, assertFailsWith<RecordNotFoundException> { store.getOrThrow(model, missing) }.key)
    val writes = keys.take(3).mapIndexed { index, key ->
        key to model.create {
            name with if (index == 2) "hidden" else "visible"
            setValues with setOf(listOf("b", "a", "c")[index], "z")
        }
    }
    val added = store.execute(model.add(*writes.toTypedArray())).requireAllSuccessful()
    val cutoff = added.maxOf { it.version }
    val original = store.getOrThrow(model, main)
    assertEquals(added.first().version, original.lastVersion)
    assertTrue(store.exists(model, main, where = visible))
    assertFalse(store.exists(model, keys[2], where = visible))
    assertFailsWith<RecordNotFoundException> { store.getOrThrow(model, keys[2], where = visible) }
    assertEquals(added.first().version, store.getMetadata(model, main)?.firstVersion)
    val expectedKeys = listOf(keys[1], main)
    val byKey = store.getByKeys(model, listOf(keys[1], missing, keys[2], main, keys[1]),
        select = fields, where = visible, batchSize = 2u)
    assertEquals(expectedKeys, byKey.keys.toList())
    assertNull(byKey.getValue(main).values { setValues })
    assertFailsWith<NonUniqueResultException> { store.scanUniqueOrNull(query) }
    assertEquals(expectedKeys, store.scanKeys(query).toList())
    assertTrue(store.hasAny(query))
    val first = store.execute(query)
    assertEquals(first.values.single(), store.scanFirstOrNull(query.withPage(limit = 50u)))
    val resume = query.withPage(assertNotNull(first.nextCursor))
    assertEquals(byKey[main], store.scanUniqueOrNull(resume))
    assertEquals(listOf(main), store.scanKeys(resume).toList())
    assertTrue(store.hasAny(resume))
    val wide = query.withPage(limit = 10u)
    val mapped = store.scanMapNotNull(wide, limit = 1u, maxExamined = 10u) { it.key.toString() }
    assertEquals(listOf(keys[1].toString()), mapped.values)
    assertEquals(1u, mapped.examinedCount)
    assertFalse(mapped.budgetExhausted)
    val rest = store.scanMapNotNull(wide.withPage(assertNotNull(mapped.nextCursor)), 2u, 10u) { it.key }
    assertEquals(listOf(main), rest.values)
    assertNull(rest.nextCursor)
    val edited = store.execute(model.change(main.change(Change(model.ref { name } with "edited")))).requireSingleSuccess()
    val deleted = store.execute(model.delete(main)).requireSingleSuccess()
    assertFalse(store.exists(model, main))
    assertNull(store.getMetadata(model, main))
    val metadata = assertNotNull(store.getMetadata(model, main, filterSoftDeleted = false))
    assertTrue(metadata.isDeleted)
    assertEquals(deleted.version, metadata.lastVersion)
    assertEquals(original.firstVersion, metadata.firstVersion)
    assertEquals(edited.version, store.getMetadata(model, main, toVersion = edited.version)?.lastVersion)
    assertEquals(metadata, store.getMetadataByKeys(model, keys, filterSoftDeleted = false)[main])
    assertEquals(listOf(keys[1]), store.getMetadataByKeys(model, keys, where = visible).keys.toList())
    assertEquals(first.values.single(), store.scanUniqueOrNull(query))
    assertFalse(main in store.getByKeys(model, keys))
    assertTrue(store.getByKeys(model, keys, filterSoftDeleted = false).getValue(main).isDeleted)
    val history = model.getUpdateHistory(main, limit = 1u, filterSoftDeleted = false)
    val versions = listOf(deleted.version, edited.version, original.lastVersion)
    assertEquals(versions, store.revisionVersions(model, main, filterSoftDeleted = false, pageSize = 1u).toList())
    val states = store.historyStates(history).toList()
    assertEquals(versions, states.map { it.version })
    assertTrue(assertNotNull(states.first().state).isDeleted)
    assertEquals("edited", states[1].state?.values?.invoke { name })
    assertEquals(original, states.last().state)
    assertEquals(versions.take(2), store.historyEntries(history).take(2).toList().map { it.version })
    val pages = store.historyPages(history).toList()
    assertEquals(versions, pages.map { it.updates.single().version })
    assertNull(pages.last().nextCursor)
    val continued = history.copy(cursor = assertNotNull(pages.first().nextCursor))
    assertEquals(versions.drop(1), store.historyEntries(continued).toList().map { it.version })
    val global = model.scanUpdateHistory(limit = 1u, filterSoftDeleted = false, select = fields)
    // Positions are relative to the response page. Each streamed page here contains one event.
    val baseline = store.execute(global.copy(limit = 50u)).updates.map { event ->
        when (event) {
            is AdditionUpdate -> event.copy(insertionIndex = 0)
            is ChangeUpdate -> event.copy(index = 0)
            else -> event
        }
    }
    assertEquals(baseline, store.historyEntries(global).toList())
    val selected = store.historyStates(global).toList()
    assertEquals(baseline, selected.map { it.event })
    for (entry in selected) {
        assertEquals(store.getOrNull(model, entry.key, select = fields, toVersion = entry.version,
            filterSoftDeleted = false), entry.state)
    }
    if (store is UpdateHistoryIndexMaintenance) {
        assertEquals(baseline, store.historyEntries(global, verified = true).toList())
        assertEquals(selected, store.historyStates(global, verified = true).toList())
    }
    val historical = store.readAtSnapshot(cutoff) {
        assertEquals(cutoff, version)
        assertTrue(exists(model, main))
        assertEquals(original, getOrThrow(model, main))
        assertEquals(original.lastVersion, getMetadata(model, main)?.lastVersion)
        val metadataByKey = getMetadataByKeys(model, listOf(keys[1], missing, keys[2], main, keys[1]),
            where = visible, batchSize = 2u)
        assertEquals(expectedKeys, metadataByKey.keys.toList())
        assertEquals(getMetadata(model, main), metadataByKey[main])
        val table = model.scan(allowTableScan = true, where = Equals(model.ref { name } with "absent"))
        assertFailsWith<RequestException> { scanPageWithinBudget(model.scan(toVersion = deleted.version), 10L) }
        if (store is AbstractDataStore) {
            assertFailsWith<IllegalArgumentException> { scanPageWithinBudget(table, 0L) }
            val over = assertFailsWith<ScanRangeLimitExceeded> { scanPageWithinBudget(table, 2L) }
            assertEquals(2L, over.maxRangeEntries)
            val empty = scanPageWithinBudget(table, 3L)
            assertTrue(empty.values.isEmpty())
            assertEquals(3L, empty.readStats.rangeEntriesVisited)
            assertEquals(0L, empty.readStats.indexEntriesVisited)
            val indexed = scanPageWithinBudget(wide, 20L)
            assertEquals(expectedKeys, indexed.values.map { it.key })
            assertEquals(indexed.readStats.indexEntriesVisited, indexed.readStats.rangeEntriesVisited)
            assertTrue(assertNotNull(indexed.readStats.rangeEntriesVisited) > expectedKeys.size)
        } else {
            assertFailsWith<RequestException> { scanPageWithinBudget(table, 3L) }
            assertNull(scanPage(table).readStats.rangeEntriesVisited)
        }
        assertEquals(original, execute(model.get(main)).values.single())
        assertEquals(listOf(original, null, original), getAligned(model, listOf(main, missing, main), batchSize = 1u))
        assertEquals(mapOf(main to original), getByKeys(model, listOf(main, missing, main)))
        assertFailsWith<NonUniqueResultException> { scanUniqueOrNull(query) }
        assertEquals(listOf(main), scanMapNotNull(query, 1u, 2u) { it.key.takeIf { key -> key == main } }.values)
        assertEquals(original, historyStates(history).toList().single().state)
        assertEquals(expectedKeys, scanKeys(query).toList())
        assertTrue(hasAny(query))
        assertEquals(first.values.single(), scanFirstOrNull(query))
        assertEquals(expectedKeys, scanPages(query).toList().flatMap { it.values }.map { it.key })
        assertEquals(expectedKeys, scanMatching(query, 2u, 3u) { true }.values.map { it.key })
        assertEquals(listOf(original.lastVersion), historyEntries(history).toList().map { it.version })
        assertEquals(listOf(original.lastVersion), revisionVersions(model, main).toList())
        assertFailsWith<RequestException> { execute(model.get(main, toVersion = deleted.version)) }
        assertFailsWith<RequestException> { scanRows(model.scan(toVersion = deleted.version)) }
        assertFailsWith<RequestException> { historyPages(history.copy(toVersion = deleted.version)) }
        scanRows(query)
    }
    assertEquals(expectedKeys, historical.toList().map { it.key })
    assertEquals(listOf(keys[1]), store.scanKeys(query).toList())
    assertLiveViews(store)
}

private suspend fun assertLiveViews(store: IsDataStore) = withContext(Dispatchers.Default) {
    withTimeout(30_000) {
        val model = AnyValueSetIndexModel
        val live = model.key(ByteArray(model.Meta.keyByteSize) { 9 })
        val projection = model.graph { listOf(name) }
        val visible = Equals(model.ref { name } with "visible")
        val ordered = model.scan(where = visible, order = model.ref { setValues.any() }.ascending(), select = projection)
        val point = store.observeOne(model, live, select = projection, where = visible)
        val list = store.observeRows(ordered)
        val records = Channel<ValuesWithMetaData<AnyValueSetIndexModel>?>(Channel.UNLIMITED)
        val windows = Channel<List<ValuesWithMetaData<AnyValueSetIndexModel>>>(Channel.UNLIMITED)
        val pointJob = launch { point.collect { records.send(it) } }
        val listJob = launch { list.collect { windows.send(it) } }
        try {
            assertNull(records.receive())
            val before = windows.receive()
            assertEquals(1, before.size)
            val added = store.execute(model.add(live to model.create {
                name with "visible"
                setValues with setOf("x")
            })).requireSingleSuccess()
            val initial = assertNotNull(records.receive())
            assertEquals(added.version, initial.lastVersion)
            assertNull(initial.values { setValues })
            assertEquals(before + initial, windows.receive())
            // The projected name stays the same while an unselected edit moves this row.
            val moved = store.execute(model.change(live.change(
                Change(model.ref { setValues } with setOf("0"))
            ))).requireSingleSuccess()
            val updated = assertNotNull(records.receive())
            assertEquals(moved.version, updated.lastVersion)
            assertEquals(initial.values, updated.values)
            assertEquals(listOf(updated) + before, windows.receive())
            store.execute(model.change(live.change(Change(model.ref { name } with "hidden")))).requireSingleSuccess()
            assertNull(records.receive())
            assertEquals(before, windows.receive())
            store.execute(model.change(live.change(Change(model.ref { name } with "visible")))).requireSingleSuccess()
            val visibleAgain = assertNotNull(records.receive())
            assertEquals(listOf(visibleAgain) + before, windows.receive())
            store.execute(model.delete(live)).requireSingleSuccess()
            assertNull(records.receive())
            assertEquals(before, windows.receive())
        } finally {
            pointJob.cancelAndJoin()
            listJob.cancelAndJoin()
        }
        assertNull(point.take(1).toList().single())
        assertEquals(store.execute(ordered).values, list.take(1).toList().single())
    }
}
