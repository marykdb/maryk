package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Order
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertNull

suspend fun assertMultiRecordPagingAndReplay(open: suspend (String) -> IsDataStore, supportsReopen: Boolean) {
    val model = HistoryBoundsModel
    val keys = (1..3).map { id -> model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() }) }
    val expected = mutableMapOf<Int, ValuesWithMetaData<HistoryBoundsModel>>()
    val revisions = mutableListOf<ValuesWithMetaData<HistoryBoundsModel>>()
    var source = open("source")
    fun expectedRows() = keys.indices.mapNotNull(expected::get)
    fun values(label: String) = model.create { first with label; second with "unchanged" }

    suspend fun add(id: Int, label: String) {
        val key = keys[id]
        val image = values(label)
        val result = assertIs<AddSuccess<*>>(source.execute(model.add(key to image)).statuses.single())
        val row = ValuesWithMetaData(key, image, result.version, result.version, false)
        expected[id] = row
        revisions += row
    }

    suspend fun edit(id: Int, label: String, lastVersion: ULong) {
        val result = assertIs<ChangeSuccess<*>>(source.execute(model.change(keys[id].change(
            Change(model.ref { first } with label), lastVersion = lastVersion
        ))).statuses.single())
        val row = expected.getValue(id).copy(values = values(label), lastVersion = result.version)
        expected[id] = row
        revisions += row
    }

    suspend fun rows(store: IsDataStore): List<ValuesWithMetaData<HistoryBoundsModel>> {
        val result = mutableListOf<ValuesWithMetaData<HistoryBoundsModel>>()
        var cursor: ScanCursor? = null
        do {
            val page = store.execute(model.scan(limit = 1u, order = Order.ascending, cursor = cursor, allowTableScan = true))
            assertTrue(page.values.size <= 1)
            if (page.values.isEmpty()) assertNull(page.nextCursor)
            result += page.values
            check(result.size <= expected.size) { "Record scan exceeded the expected row count" }
            cursor = page.nextCursor
        } while (cursor != null)
        return result
    }

    val history = model.scanUpdateHistory(limit = 1u, filterSoftDeleted = false)
    suspend fun historyPages(store: IsDataStore, firstPage: UpdatesResponse<HistoryBoundsModel>, ledger: List<ValuesWithMetaData<HistoryBoundsModel>>) {
        var page = firstPage
        for ((index, row) in ledger.asReversed().withIndex()) {
            val event = page.updates.single()
            assertEquals(row.lastVersion, event.version)
            if (row.firstVersion == row.lastVersion) {
                val addition = assertIs<AdditionUpdate<HistoryBoundsModel>>(event)
                assertEquals(row.key, addition.key)
                assertEquals(row.values, addition.values)
            } else {
                val change = assertIs<ChangeUpdate<HistoryBoundsModel>>(event)
                assertEquals(row.key, change.key)
                assertEquals(listOf(Change(model.ref { first } with row.values[model.ref { first }]!!)), change.changes)
            }
            if (index < ledger.lastIndex) page = store.execute(history.copy(cursor = assertNotNull(page.nextCursor)))
            else assertNull(page.nextCursor)
        }
    }

    suspend fun checkState(store: IsDataStore) {
        assertEquals(expectedRows(), rows(store))
        for ((id, key) in keys.withIndex()) assertEquals(listOfNotNull(expected[id]), store.execute(model.get(key)).values)
    }

    suspend fun replay(store: IsDataStore, client: List<ValuesWithMetaData<HistoryBoundsModel>>, from: ULong) =
        processUpdateResponse(
            store.execute(model.scanUpdates(fromVersion = from, orderedKeys = client.map { it.key }, order = Order.ascending)),
            client,
        )

    try {
        for ((id, label) in listOf(2 to "third", 0 to "first", 1 to "second")) {
            val previous = expectedRows()
            val from = (revisions.lastOrNull()?.lastVersion ?: 0uL) + 1uL
            add(id, label)
            checkState(source)
            for (cached in listOf(emptyList(), previous.take(1), previous)) {
                assertEquals(expectedRows(), replay(source, cached, from))
            }
        }
        val client = rows(source)
        val bootstrap = source.execute(model.scanUpdates(order = Order.ascending))
        assertEquals(client, processUpdateResponse(bootstrap, emptyList()))
        val pointUpdates = source.execute(model.getUpdates(keys[1], keys[0], keys[2]))
        assertEquals(listOf(client[1], client[0], client[2]), processUpdateResponse(pointUpdates, emptyList()))
        val pinned = revisions.toList()
        val firstPage = source.execute(history)
        fun snapshotScan(cursor: ScanCursor? = null) = model.scan(cursor = cursor, limit = 1u, order = Order.ascending, allowTableScan = true, toVersion = pinned.last().lastVersion)
        var tablePage = source.execute(snapshotScan())
        val newestRequest = model.scanUpdates(orderedKeys = emptyList(), limit = 2u)
        val newestTwo = source.execute(newestRequest)
        val expectedNewest = expectedRows().sortedByDescending { it.lastVersion }.take(2)
        for (cached in listOf(emptyList(), listOf(keys[1]), listOf(keys[2], keys[1]))) {
            val request = model.scanUpdates(orderedKeys = cached, limit = 2u)
            var replayed = cached.map { key -> client.single { it.key == key } }
            val streamed = withContext(Dispatchers.Default) {
                withTimeout(5000) { source.executeFlow(request).take(1 + cached.size + expectedNewest.size).toList() }
            }
            assertEquals(expectedNewest.map { it.key }, assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(streamed.first()).keys)
            for (event in streamed) replayed = processUpdateResponse(event, replayed)
            assertEquals(expectedNewest, replayed, "The live opening must rebuild the newest window for cached keys $cached")
        }
        assertEquals(expectedNewest, processUpdateResponse(newestTwo, emptyList()))
        val catchUp = replay(source, emptyList(), pinned.last().lastVersion + 1uL)
        val guard = catchUp.single { it.key == keys[2] }.lastVersion
        edit(2, "edited third", guard)
        assertIs<ValidationFail<*>>(source.execute(model.change(keys[2].change(
            Change(model.ref { first } with "stale edit"), lastVersion = guard,
        ))).statuses.single())
        checkState(source)
        for ((index, row) in client.withIndex()) {
            assertEquals(listOf(row), tablePage.values)
            if (index < client.lastIndex) tablePage = source.execute(snapshotScan(assertNotNull(tablePage.nextCursor)))
            else tablePage.nextCursor?.let { cursor ->
                val terminal = source.execute(snapshotScan(cursor))
                assertTrue(terminal.values.isEmpty())
                assertNull(terminal.nextCursor)
            }
        }
        val filter = Equals(model.ref { second } with "unchanged")
        val historical = source.execute(model.scanUpdates(
            toVersion = pinned.last().lastVersion, where = filter, orderedKeys = emptyList(), limit = 1u,
        ))
        assertEquals(client.take(1), processUpdateResponse(historical, emptyList()), "version-capped window")
        val incremental = model.scanUpdates(
            fromVersion = pinned.last().lastVersion + 1uL, where = filter, orderedKeys = emptyList(), limit = 1u,
        )
        val incrementalResult = source.execute(incremental)
        assertEquals(expectedRows().take(1), processUpdateResponse(incrementalResult, emptyList()), "filtered incremental window")
        historyPages(source, firstPage, pinned)

        suspend fun verifyBeforeErasure(store: IsDataStore) {
            checkState(store)
            historyPages(store, store.execute(history), revisions)
            assertEquals(expectedRows(), replay(store, client, pinned.last().lastVersion + 1uL))
        }
        verifyBeforeErasure(source)
        if (supportsReopen) {
            source.close()
            source = open("source")
            verifyBeforeErasure(source)
        }
        val archive = SerializedBackup(source)
        source.backup(archive, snapshotVersion = revisions.last().lastVersion + 1uL)
        val restored = open("restored")
        try {
            restored.restore(archive)
            verifyBeforeErasure(restored)
        } finally { restored.close() }

        val beforeDelete = expectedRows()
        val oldLedger = revisions.toList()
        val oldPage = source.execute(history)
        val deletion = assertIs<DeleteSuccess<*>>(source.execute(model.delete(keys[1], hardDelete = true)).statuses.single())
        expected.remove(1)
        val afterDelete = replay(source, beforeDelete, deletion.version)
        assertEquals(expectedRows(), afterDelete)
        add(1, "replacement")
        checkState(source)
        val newestAfterReuse = source.execute(model.scanUpdates(orderedKeys = emptyList(), limit = 1u))
        assertEquals(listOf(expected.getValue(1)), processUpdateResponse(newestAfterReuse, emptyList()),
            "Reusing a key must keep the newest row in the limited window")
        assertEquals(expectedRows(), replay(source, afterDelete, deletion.version + 1uL))
        // An engine retaining the old lifetime may finish the pinned scan. An engine
        // erasing it must fail explicitly rather than return an incomplete history.
        try {
            historyPages(source, oldPage, oldLedger)
        } catch (error: Exception) {
            when (error) {
                is RequestException -> assertContains(error.message.orEmpty(), "restart the scan")
                is StorageException -> Unit
                else -> throw error
            }
            // Starting a fresh scan still exposes the replacement lifetime.
            val fresh = source.execute(history.copy(fromVersion = revisions.last().lastVersion))
            historyPages(source, fresh, revisions.takeLast(1))
        }
    } finally { source.close() }
}
