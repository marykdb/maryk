package maryk.datastore.test

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.Prefix
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.orders.Order
import maryk.core.query.pairs.with
import maryk.core.query.requests.UpdateHistoryCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.get
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.backup
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.restore
import maryk.lib.extensions.compare.compareTo
import kotlin.random.Random
import kotlin.time.TimeSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

suspend fun assertTransactionReceiptArbitratesCompetingAppends(store: IsDataStore, peer: IsDataStore = store) {
    val model = HistoryBoundsModel
    val start = assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(model.create {
        first with "initial"
        second with "initial"
        replayItems with listOf("initial")
    })).statuses.single())
    val id = "competing-appends"
    val opened = store.executeTransaction(TransactionRequest(id))
    assertEquals(TransactionStatus.Staged, opened.status)
    val requests = listOf("left", "right").associateWith { value ->
        val change = ListChange(model.replayItems.ref().change(addValuesToEnd = listOf(value)))
        TransactionRequest(
            id, listOf(model.change(start.key.change(change))), opened.revision, opened.version, commit = true
        )
    }
    val replies = coroutineScope {
        val release = CompletableDeferred<Unit>()
        val attempts = (requests.entries.toList() + requests.entries.reversed()).mapIndexed { index, (value, request) ->
            async {
                release.await()
                val connection = if (index % 2 == 0) store else peer
                value to connection.executeTransaction(request)
            }
        }
        release.complete(Unit)
        attempts.map { it.await() }
    }
    val accepted = replies.filter { it.second.status == TransactionStatus.Committed }
    assertEquals(2, accepted.size)
    val (winner, receipt) = accepted.first()
    assertTrue(accepted.all { it.first == winner && it.second == receipt })
    val loser = requests.keys.single { it != winner }
    replies.filter { it.first == loser }.forEach { (_, response) ->
        assertEquals(TransactionStatus.Aborted, response.status)
        assertEquals(AtomicFailureCode.ChangeSetMismatch, response.failure?.code)
    }
    val durableVersion = assertIs<ChangeSuccess<HistoryBoundsModel>>(
        assertIs<ChangeResponse<HistoryBoundsModel>>(receipt.responses.single()).statuses.single()
    ).version
    val intervening = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(
        model.change(start.key.change(Change(model.second.ref() with "after receipt")))
    ).statuses.single())
    for (connection in listOf(store, peer).distinct()) {
        assertEquals(receipt, connection.executeTransaction(requests.getValue(winner)))
        assertEquals(AtomicFailureCode.ChangeSetMismatch, connection.executeTransaction(requests.getValue(loser)).failure?.code)
    }
    val row = store.execute(model.get(start.key)).values.single()
    assertEquals(listOf("initial", winner), row.values { replayItems })
    assertEquals("after receipt", row.values { second })
    assertEquals(intervening.version, row.lastVersion)
    assertEquals(listOf(intervening.version, durableVersion), store.execute(
        model.getUpdateHistory(start.key, fromVersion = durableVersion)
    ).updates.map { it.version })
}

/** Native requests only: every engine must preserve event bounds before paging. */
class HistoryBoundsRegressionCases(private val createStore: suspend (String) -> IsDataStore) {
    suspend fun unicodeIndexOrderAgreesWithPrimaryFilters() = withStore("unicode-index-order") { store ->
        val model = HistoryBoundsModel
        val strings = listOf("", "A", "A\u0000", "AA", "\uD7FF", "\uD800\uDC00", "\uD83D\uDE00", "\uE000", "\uFFFF")
        val added = store.execute(model.add(*strings.map { text ->
            model.create {
                first with "tie"
                second with text
            }
        }.toTypedArray())).statuses.map { assertIs<AddSuccess<HistoryBoundsModel>>(it) }
        val keys = added.map { it.key }
        val reference = model.second.ref()
        for (version in listOf(null, added.maxOf { it.version })) {
            assertEquals(keys, store.execute(model.scan(order = reference.ascending(), toVersion = version)).values.map { it.key })
            assertEquals(keys.asReversed(), store.execute(model.scan(order = reference.descending(), toVersion = version)).values.map { it.key })

            val bounds = listOf(
                GreaterThan(reference with "\uD83D\uDE00") to keys.takeLast(2),
                LessThan(reference with "\uE000") to keys.dropLast(2),
            )
            for ((filter, expected) in bounds) {
                val primary = store.execute(model.get(*keys.toTypedArray(), where = filter, toVersion = version))
                assertEquals(expected, primary.values.map { it.key }, "UTF-16 primary comparison")
                val indexed = store.execute(model.scan(where = filter, order = reference.ascending(), toVersion = version))
                assertIs<FetchByIndexScan>(indexed.dataFetchType)
                assertEquals(expected, indexed.values.map { it.key }, "UTF-16 indexed comparison")
            }
        }
    }

    suspend fun transactionReceiptArbitratesCompetingAppends() = withStore("transaction-receipt-race") { store ->
        assertTransactionReceiptArbitratesCompetingAppends(store)
    }

    suspend fun historicalIndexPagesKeepSnapshotThroughLaterWrites() = withStore("historical-index-pages") { store ->
        val model = HistoryBoundsModel
        val groups = listOf("a", "m", "m", "m", "m", "m", "z")
        val added = store.execute(model.add(*groups.map { group ->
            model.create {
                first with "tie"
                second with group
            }
        }.toTypedArray())).statuses.map { assertIs<AddSuccess<HistoryBoundsModel>>(it) }
        val keys = added.map { it.key }
        val later = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(model.change(
            keys.last().change(Change(model.replayItems.ref() with listOf("after index entry"))),
        )).statuses.single())
        val toVersion = later.version
        assertTrue(toVersion > added.maxOf { it.version })
        val primaryRead = model.get(*keys.toTypedArray(), toVersion = toVersion)
        val reference = store.execute(primaryRead).values.sortedWith { a, b ->
            compareValues(a.values { second }, b.values { second }).takeIf { it != 0 }
                ?: (a.key.bytes compareTo b.key.bytes)
        }
        assertEquals(groups.size, reference.size)
        val orders = listOf(model.second.ref().ascending(), model.second.ref().descending())
        suspend fun assertAnchoredScans() {
            for ((direction, order) in orders.withIndex()) {
                val expected = if (direction == 0) reference else reference.asReversed()
                for (position in listOf(0, 2)) {
                    for (includeStart in listOf(true, false)) {
                        val anchored = store.execute(model.scan(
                            order = order, startKey = expected[position].key, includeStart = includeStart,
                            toVersion = toVersion,
                        ))
                        assertIs<FetchByIndexScan>(anchored.dataFetchType)
                        val offset = if (includeStart) position else position + 1
                        assertEquals(expected.drop(offset), anchored.values)
                    }
                }
            }
        }
        assertAnchoredScans()
        val firstPages = orders.map { store.execute(model.scan(order = it, toVersion = toVersion, limit = 1u)) }
        firstPages.forEach { assertIs<FetchByIndexScan>(it.dataFetchType) }
        assertEquals(listOf(reference.first(), reference.last()), firstPages.map { it.values.single() })

        val moved = store.execute(model.change(
            keys.first().change(Change(model.second.ref() with "zz")),
            keys.last().change(Change(model.second.ref() with "0")),
            keys[2].change(Change(model.second.ref() with "n")),
        )).statuses.map { assertIs<ChangeSuccess<HistoryBoundsModel>>(it) }
        assertTrue(moved.all { it.version > toVersion })
        assertIs<DeleteSuccess<HistoryBoundsModel>>(store.execute(model.delete(keys[3])).statuses.single())
        assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(model.create {
            first with "tie"
            second with "m"
        })).statuses.single())
        assertAnchoredScans()

        for ((direction, order) in orders.withIndex()) {
            val expected = if (direction == 0) reference else reference.asReversed()
            var cursor = assertNotNull(firstPages[direction].nextCursor)
            var consumed = 1
            for (size in listOf(2, 1, 4)) {
                val page = store.execute(model.scan(order = order, toVersion = toVersion, limit = size.toUInt(), cursor = cursor))
                assertEquals(expected.drop(consumed).take(size), page.values)
                consumed += page.values.size
                if (consumed < expected.size) cursor = assertNotNull(page.nextCursor)
                else assertNull(page.nextCursor)
            }
            assertEquals(expected.size, consumed)
        }
        assertEquals(reference.associateBy { it.key }, store.execute(primaryRead).values.associateBy { it.key })
    }

    suspend fun prefixScanKeepsMatchingSuffixesAndResidualPredicates() = withStore("prefix-range-coverage") { store ->
        val model = HistoryBoundsModel
        val prefixes = listOf("a\u00FF", "\uFFFF")
        val rows = prefixes.flatMap { prefix ->
            listOf("z0" to prefix, "n1" to "${prefix}A", "p2" to "${prefix}\u0000", "a3" to "${prefix}AA")
        } + listOf("z4" to "a\u00FE", "z5" to "a\u0100", "z6" to "\uFFFE")
        val keys = store.execute(model.add(*rows.map { (label, group) ->
            model.create { first with label; second with group }
        }.toTypedArray())).statuses.map { assertIs<AddSuccess<HistoryBoundsModel>>(it).key }
        val primaryRows = store.execute(model.get(*keys.toTypedArray())).values
        assertEquals(rows.size, primaryRows.size)

        for (prefix in prefixes) {
            val filter = And(Prefix(model.second.ref() with prefix), GreaterThan(model.first.ref() with "m"))
            val reference = primaryRows.filter {
                it.values { second }!!.startsWith(prefix) && it.values { first }!! > "m"
            }.sortedWith(compareBy({ it.values { second } }, { it.values { first } })).map { it.key }
            assertEquals(3, reference.size)
            for (descending in listOf(false, true)) {
                val order = model.second.ref().let { if (descending) it.descending() else it.ascending() }
                val expected = if (descending) reference.asReversed() else reference
                val full = store.execute(model.scan(where = filter, order = order))
                assertIs<FetchByIndexScan>(full.dataFetchType)
                assertEquals(expected, full.values.map { it.key }, "unpaged prefix scan")

                var cursor: ScanCursor? = null
                for ((index, key) in expected.withIndex()) {
                    val page = store.execute(model.scan(where = filter, order = order, limit = 1u, cursor = cursor))
                    assertEquals(listOf(key), page.values.map { it.key }, "prefix scan page $index")
                    cursor = if (index == expected.lastIndex) page.nextCursor else assertNotNull(page.nextCursor)
                }
                cursor?.let {
                    assertEquals(emptyList(), store.execute(model.scan(where = filter, order = order, cursor = it)).values)
                }
            }
        }
    }

    suspend fun membershipRemovalUsesTheSameCheckpointAsOtherWindowChanges() = withStore("membership-removal-checkpoint") { store ->
        val model = HistoryBoundsModel
        val filter = Equals(model.ref { second } with "visible")
        val rows = listOf("filtered", "deleted").map { label ->
            assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(model.create {
                first with label
                second with "visible"
            })).statuses.single())
        }
        val removedByFilter = rows.first()
        val removedByDelete = rows.last()
        assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(model.change(removedByFilter.key.change(
            Change(model.ref { second } with "excluded"),
        ))).statuses.single())
        val deletion = assertIs<DeleteSuccess<HistoryBoundsModel>>(store.execute(model.delete(removedByDelete.key)).statuses.single())

        for (ordered in listOf(rows, rows.reversed())) {
            val result = store.execute(model.scanUpdates(
                where = filter, fromVersion = removedByDelete.version + 1uL, orderedKeys = ordered.map { it.key },
            ))
            assertEquals(deletion.version, assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(result.updates.first()).version)
            assertEquals(listOf(
                RemovalUpdate(removedByDelete.key, deletion.version, SoftDelete),
                RemovalUpdate(removedByFilter.key, deletion.version, NotInRange),
            ), result.updates.drop(1))
        }
    }

    suspend fun shrinkingFilteredWindowKeepsItsCheckpoint() = withStore("shrinking-window-checkpoint") { store ->
        val model = HistoryBoundsModel
        val filter = Equals(model.ref { second } with "visible")
        val rows = listOf("older", "newer").map { label ->
            assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(model.create {
                first with label
                second with "visible"
            })).statuses.single())
        }
        val initial = store.execute(model.scanUpdates(where = filter, orderedKeys = emptyList()))
        val cached = processUpdateResponse(initial, emptyList())
        val checkpoint = assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(initial.updates.first()).version
        assertEquals(rows.last().version, checkpoint)
        val newer = rows.last().key
        assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(model.change(newer.change(
            Change(model.ref { second } with "excluded"), lastVersion = checkpoint,
        ))).statuses.single())

        val scan = store.execute(model.scanUpdates(
            where = filter, fromVersion = checkpoint + 1uL, orderedKeys = cached.map { it.key },
        ))
        val header = assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(scan.updates.first())
        assertTrue(header.version >= checkpoint, "The scan checkpoint regressed as its newest key left")
        val removal = assertIs<RemovalUpdate<HistoryBoundsModel>>(scan.updates.last())
        assertEquals(newer, removal.key)
        assertEquals(NotInRange, removal.reason)
        assertEquals(header.version, removal.version)
        assertEquals(listOf(rows.first().key), processUpdateResponse(scan, cached).map { it.key })

        val point = store.execute(model.getUpdates(newer, where = filter, fromVersion = checkpoint + 1uL))
        val empty = assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(point.updates.single())
        assertEquals(emptyList(), empty.keys)
        assertTrue(empty.version >= checkpoint, "An empty point response reset its checkpoint")
    }

    suspend fun repeatedPointKeysDoNotRepeatRevisions() = withStore("point-update-duplicate-keys") { store ->
        val added = store.addRecord()
        val response = store.execute(HistoryBoundsModel.getUpdates(added.key, added.key))
        assertEquals(listOf(added.key, added.key), response.updates.filterIsInstance<OrderedKeysUpdate<HistoryBoundsModel>>().single().keys)
        assertEquals(store.execute(HistoryBoundsModel.get(added.key, added.key)).values, processUpdateResponse(response, emptyList()))
        assertEquals(listOf(added.version), response.updates.filterIsInstance<AdditionUpdate<HistoryBoundsModel>>().map { it.version })
    }

    suspend fun repeatedPointKeysKeepLiveInsertionPositions() = withStore("live-point-duplicate-keys") { store ->
        withContext(Dispatchers.Default) {
            val model = HistoryBoundsModel
            val firstKey = model.key(ByteArray(model.Meta.keyByteSize))
            val secondKey = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = 1 })
            val request = model.getUpdates(firstKey, secondKey, firstKey)
            val events = Channel<IsUpdateResponse<HistoryBoundsModel>>(4)
            val listener = launch { store.executeFlow(request).collect { events.send(it) } }
            try {
                withTimeout(5000) {
                    assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(events.receive()).keys)
                    assertEquals(emptyList(), assertIs<InitialValuesUpdate<HistoryBoundsModel>>(events.receive()).values)
                    val values = model.create { first with "live first"; second with "live second" }
                    var cache = emptyList<ValuesWithMetaData<HistoryBoundsModel>>()
                    suspend fun applyNextAddition(key: Key<HistoryBoundsModel>, vararg positions: Int) {
                        for (position in positions) {
                            val event = assertIs<AdditionUpdate<HistoryBoundsModel>>(events.receive())
                            assertEquals(key, event.key)
                            assertEquals(position, event.insertionIndex)
                            cache = processUpdateResponse(event, cache)
                        }
                        assertEquals(store.execute(model.get(firstKey, secondKey, firstKey)).values, cache)
                    }
                    assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(firstKey to values)).statuses.single())
                    applyNextAddition(firstKey, 0, 1)
                    assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(secondKey to values)).statuses.single())
                    applyNextAddition(secondKey, 1)
                    val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(store.execute(
                        model.delete(firstKey, hardDelete = true),
                    ).statuses.single())
                    val removal = events.receive()
                    assertEquals(RemovalUpdate(firstKey, deleted.version, HardDelete), removal)
                    cache = processUpdateResponse(removal, cache)
                    assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(firstKey to values)).statuses.single())
                    applyNextAddition(firstKey, 0, 2)
                    val latest = store.execute(request)
                    assertEquals(listOf(firstKey, secondKey, firstKey), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(latest.updates.first()).keys)
                    val reconnect = model.getUpdates(firstKey, secondKey, firstKey, fromVersion = latest.updates.first().version)
                    val reopened = store.executeFlow(reconnect).take(5).toList()
                    assertEquals(cache, reopened.fold(emptyList<ValuesWithMetaData<HistoryBoundsModel>>()) { current, event ->
                        processUpdateResponse(event, current)
                    })
                }
            } finally {
                listener.cancelAndJoin()
                events.cancel()
            }
        }
    }

    suspend fun filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges(checkHistory: Boolean = true) = withStore("filtered-catch-up-membership") { store ->
        val model = HistoryBoundsModel
        val keys = (1..12).map { id -> model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() }) }
        val expected = mutableMapOf<Int, ValuesWithMetaData<HistoryBoundsModel>>()
        val filter = Equals(model.ref { second } with "included")
        val projection = model.graph { listOf(second) }
        val clients = mutableMapOf<Order, List<ValuesWithMetaData<HistoryBoundsModel>>>()
        val compoundClients = mutableMapOf<Order, List<ValuesWithMetaData<HistoryBoundsModel>>>()
        var checkpoint = 0uL
        var writesChecked = 0

        suspend fun verify(id: Int, version: ULong, deleted: Boolean = false, expectedChange: IsChange? = null) {
            val key = keys[id]
            val row = expected[id]
            assertEquals(listOfNotNull(row), store.execute(model.get(key, filterSoftDeleted = false)).values)
            assertEquals(listOfNotNull(row?.takeUnless { it.isDeleted }), store.execute(model.scan(
                where = Equals(model.ref { uniqueLabel } with "unique-$id"), limit = 1u,
            )).values)
            val projected = store.execute(model.get(key, select = projection, filterSoftDeleted = false)).values
            assertEquals(listOfNotNull(row?.values?.let { expectedValues -> model.create { second with expectedValues { second } } }),
                projected.map { it.values })
            if (checkHistory) {
                val event = store.execute(model.getUpdateHistory(key, fromVersion = version, toVersion = version,
                    filterSoftDeleted = false)).updates.single()
                assertEquals(version, event.version)
                when {
                    deleted -> assertEquals(RemovalUpdate(key, version, HardDelete), event)
                    row?.firstVersion == version -> {
                        val creation = assertIs<AdditionUpdate<HistoryBoundsModel>>(event)
                        assertEquals(key, creation.key)
                        assertEquals(row.values, creation.values)
                    }
                    else -> {
                        val update = assertIs<ChangeUpdate<HistoryBoundsModel>>(event)
                        assertEquals(key, update.key)
                        assertNotNull(expectedChange)
                        assertTrue(expectedChange in update.changes, "history change at $version must include $expectedChange")
                    }
                }
            }

            for (order in listOf(Order.ascending, Order.descending)) {
                val candidates = keys.indices.mapNotNull(expected::get).filter { !it.isDeleted && it.values { second } == "included" }
                val window = (if (order == Order.ascending) candidates else candidates.asReversed()).take(3)
                assertEquals(window, store.execute(model.scan(where = filter, order = order, limit = 3u,
                    allowTableScan = true)).values)
                val compoundOrder = if (order == Order.ascending) {
                    Orders(model.ref { second }.ascending(), model.ref { first }.ascending())
                } else {
                    Orders(model.ref { second }.descending(), model.ref { first }.descending())
                }
                val sorted = candidates.sortedWith(compareBy({ it.values { first } }, { it.key }))
                val compoundWindow = (if (order == Order.ascending) sorted else sorted.asReversed()).take(3)
                assertEquals(compoundWindow, store.execute(model.scan(where = filter, order = compoundOrder, limit = 3u)).values)
                val cached = clients[order].orEmpty()
                val response = store.execute(model.scanUpdates(where = filter, order = order, limit = 3u,
                    orderedKeys = cached.map { it.key }, fromVersion = checkpoint + 1uL))
                clients[order] = processUpdateResponse(response, cached)
                assertEquals(window, clients[order], "replayed window at $version for $order")

                val cachedCompound = compoundClients[order].orEmpty()
                val partialCache = if (writesChecked % 12 == 0) cachedCompound.drop(1) else cachedCompound
                val compoundResponse = store.execute(model.scanUpdates(where = filter, order = compoundOrder, limit = 3u,
                    orderedKeys = partialCache.map { it.key }, fromVersion = checkpoint + 1uL))
                compoundClients[order] = processUpdateResponse(compoundResponse, partialCache)
                assertEquals(compoundWindow, compoundClients[order], "replayed compound window at $version for $compoundOrder")
            }
            checkpoint = version
            writesChecked++
        }

        suspend fun add(id: Int, membership: String) {
            val key = keys[id]
            val values = model.create { first with "record-${id.toString().padStart(2, '0')}"; second with membership; uniqueLabel with "unique-$id" }
            val version = assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(model.add(key to values)).statuses.single()).version
            expected[id] = ValuesWithMetaData(key, values, version, version, false)
            verify(id, version)
        }

        suspend fun edit(id: Int, membership: String? = null) {
            val before = expected.getValue(id)
            val change = if (membership == null) ObjectSoftDeleteChange(false) else Change(model.ref { second } with membership)
            val version = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(
                model.change(before.key.change(change, lastVersion = before.lastVersion)),
            ).statuses.single()).version
            expected[id] = before.copy(
                values = if (membership == null) before.values else before.values.copy { second with membership },
                isDeleted = false, lastVersion = version,
            )
            verify(id, version, expectedChange = change)
        }

        suspend fun delete(id: Int, hard: Boolean) {
            val before = expected.getValue(id)
            val version = assertIs<DeleteSuccess<HistoryBoundsModel>>(store.execute(
                model.delete(before.key, hardDelete = hard, lastVersion = before.lastVersion),
            ).statuses.single()).version
            if (hard) expected.remove(id) else expected[id] = before.copy(isDeleted = true, lastVersion = version)
            verify(id, version, deleted = hard, expectedChange = ObjectSoftDeleteChange(true))
        }

        for (id in listOf(4, 2, 5, 0, 1, 3)) add(id, if (id == 1 || id == 4) "excluded" else "included")
        edit(1, "included")
        edit(2, "excluded")
        delete(0, hard = false)
        edit(0)
        delete(5, hard = true)
        add(5, "excluded")
        edit(5, "included")
        delete(1, hard = true)
        add(1, "included")
        edit(4, "included")

        val batchIds = listOf(1, 3)
        val batchChange = Change(model.ref { first } with "record-30")
        val changeSecond = Change(model.ref { second } with "excluded")
        val move = model.change(keys[1].change(changeSecond))
        val reorder = model.change(keys[3].change(batchChange))
        val committed = store.executeAtomic(AtomicRequest("generated-compound-edit", move, reorder))
        assertEquals(AtomicStatus.Committed, committed.status)
        val revisions = committed.responses.map {
            assertIs<ChangeSuccess<HistoryBoundsModel>>(assertIs<ChangeResponse<HistoryBoundsModel>>(it).statuses.single()).version
        }
        for ((index, id) in batchIds.withIndex()) {
            val row = expected.getValue(id)
            expected[id] = row.copy(values = if (id == 1) row.values.copy { second with "excluded" }
                else row.values.copy { first with "record-30" }, lastVersion = revisions[index])
        }
        verify(1, revisions[0], expectedChange = changeSecond)
        verify(3, revisions[1], expectedChange = batchChange)

        val random = Random(4813)
        repeat(96) {
            val id = random.nextInt(keys.size)
            val existing = expected[id]
            when {
                existing == null -> add(id, if (random.nextBoolean()) "included" else "excluded")
                existing.isDeleted -> if (random.nextBoolean()) edit(id) else delete(id, hard = true)
                else -> when (random.nextInt(3)) {
                    0 -> edit(id, if (existing.values { second } == "included") "excluded" else "included")
                    1 -> delete(id, hard = false)
                    else -> delete(id, hard = true)
                }
            }
        }
    }

    suspend fun competingGuardedWritersPublishOnlyTheWinner(openPeer: (suspend () -> IsDataStore)? = null) =
        withStore("guarded-writer-race") { store ->
            val added = store.addRecord()
            val model = HistoryBoundsModel
            val peer = openPeer?.invoke()
            try {
                val writers = listOf(store, peer ?: store)
                val statuses = coroutineScope {
                    val ready = Channel<Unit>(writers.size)
                    val start = CompletableDeferred<Unit>()
                    val attempts = writers.mapIndexed { index, writer ->
                        async(Dispatchers.Default) {
                            val label = "writer $index"
                            ready.send(Unit)
                            start.await()
                            label to writer.execute(model.change(added.key.change(
                                Change(model.ref { first } with label), lastVersion = added.version,
                            ))).statuses.single()
                        }
                    }
                    repeat(writers.size) { ready.receive() }
                    start.complete(Unit)
                    attempts.map { it.await() }
                }
                val (winner, response) = statuses.single { it.second is ChangeSuccess<*> }
                assertIs<ValidationFail<*>>(statuses.single { it.first != winner }.second)
                val version = assertIs<ChangeSuccess<*>>(response).version
                for (reader in listOfNotNull(store, peer)) {
                    val current = reader.execute(model.get(added.key)).values.single()
                    assertEquals(winner, current.values { first })
                    assertEquals(version, current.lastVersion)
                    val delta = reader.execute(model.getUpdateHistory(added.key, fromVersion = added.version + 1uL)).updates.single()
                    val change = assertIs<ChangeUpdate<HistoryBoundsModel>>(delta)
                    assertEquals(version, change.version)
                    assertEquals(listOf(Change(model.ref { first } with winner)), change.changes)
                }
            } finally {
                peer?.close()
            }
        }

    suspend fun closingWriterDoesNotPublishStagedChanges(openPeer: suspend () -> IsDataStore) =
        withStore("writer-close-with-staged-changes") { writer ->
            val model = HistoryBoundsModel
            val added = writer.addRecord()
            val reader = openPeer()
            try {
                val abandoned = writer.beginTransaction()
                val staged = Change(model.ref { first } with "abandoned")
                abandoned.execute(model.change(added.key.change(staged, lastVersion = added.version)))
                assertEquals("abandoned", abandoned.execute(model.get(added.key)).response.values.single().values { first })
                assertEquals(added.version, reader.execute(model.get(added.key)).values.single().lastVersion)
                writer.close()
                assertEquals(added.version, reader.execute(model.get(added.key)).values.single().lastVersion)

                val committed = Change(model.ref { first } with "peer committed")
                val success = assertIs<ChangeSuccess<HistoryBoundsModel>>(reader.execute(
                    model.change(added.key.change(committed, lastVersion = added.version)),
                ).statuses.single())
                val reopened = openPeer()
                try {
                    val current = reopened.execute(model.get(added.key)).values.single()
                    assertEquals("peer committed", current.values { first })
                    assertEquals(success.version, current.lastVersion)
                    val history = reopened.execute(model.getUpdateHistory(added.key, fromVersion = added.version + 1uL))
                    val update = assertIs<ChangeUpdate<HistoryBoundsModel>>(history.updates.single())
                    assertEquals(success.version, update.version)
                    assertEquals(listOf(committed), update.changes)
                } finally {
                    reopened.close()
                }
            } finally {
                reader.close()
            }
        }

    suspend fun subscribersRecoverAfterDisconnectDuringWriteTraffic() = withStore("subscriber-reconnect-traffic") { store ->
        withContext(Dispatchers.Default) {
            val model = HistoryBoundsModel
            val payload = "p".repeat(4096)
            val inputs = Array(256) { index ->
                val key = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = index.toByte() })
                key to model.create {
                    first with "record-$index"
                    second with "traffic"
                    uniqueLabel with "traffic-$index"
                    body with payload
                }
            }
            val inserted = TimeSource.Monotonic.markNow()
            val added = inputs.asList().chunked(32).flatMap { batch ->
                store.execute(model.add(*batch.toTypedArray())).statuses.map { status ->
                    assertIs<AddSuccess<HistoryBoundsModel>>(status, "Seeding subscription workload failed: $status")
                }
            }
            val insertMillis = inserted.elapsedNow().inWholeMilliseconds
            val key = added.first().key
            val request = model.get(key, select = model.graph { listOf(first) })
            fun subscribe() = Channel<IsUpdateResponse<HistoryBoundsModel>>(32).let { events ->
                launch { store.executeFlow(request).collect { events.send(it) } } to events
            }
            val subscribers = MutableList(8) { subscribe() }
            try {
                suspend fun initial(events: Channel<IsUpdateResponse<HistoryBoundsModel>>, expected: String) {
                    val initial = assertIs<InitialValuesUpdate<HistoryBoundsModel>>(withTimeout(15_000) { events.receive() })
                    assertEquals(expected, initial.values.single().values { first })
                }
                for ((_, events) in subscribers) initial(events, "record-0")

                val writeTimes = mutableListOf<Long>()
                var revision = added.first().version
                repeat(32) { index ->
                    if (index == 8) subscribers.removeAt(0).let { (job, events) ->
                        job.cancelAndJoin()
                        events.cancel()
                    }
                    if (index == 16) {
                        val returning = subscribe()
                        subscribers += returning
                        initial(returning.second, "write-15")
                    }
                    val change = Change(model.ref { first } with "write-$index")
                    val started = TimeSource.Monotonic.markNow()
                    revision = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(
                        model.change(key.change(change, lastVersion = revision)),
                    ).statuses.single()).version
                    writeTimes += started.elapsedNow().inWholeMicroseconds
                    for ((_, events) in subscribers) {
                        val event = assertIs<ChangeUpdate<HistoryBoundsModel>>(withTimeout(15_000) { events.receive() })
                        assertEquals(revision, event.version)
                        assertEquals(listOf(change), event.changes.filterNot { it is IndexChange })
                    }
                }
                val final = store.execute(model.get(key)).values.single()
                assertEquals("write-31", final.values { first })
                assertEquals(payload, final.values { body })
                assertEquals(revision, final.lastVersion)
                val sorted = writeTimes.sorted()
                println("subscriber workload store=${store::class.simpleName} rows=${added.size} subscribers=8 writes=${sorted.size} " +
                    "seed_ms=$insertMillis write_p50_us=${sorted[15]} write_p95_us=${sorted[30]}")
            } finally {
                for ((job, events) in subscribers) {
                    job.cancelAndJoin()
                    events.cancel()
                }
            }
        }
    }

    suspend fun deletedRecordHistoryPreservesLimitsAndCursorCeiling() = withStore("history-delete-pages") { store ->
        val added = store.addRecord()
        val versions = mutableListOf(added.version)
        repeat(505) { index ->
            versions += assertIs<ChangeSuccess<HistoryBoundsModel>>(
                store.execute(HistoryBoundsModel.change(added.key.change(
                    Change(HistoryBoundsModel.ref { first } with "change $index")
                ))).statuses.single()
            ).version
        }
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = false)).statuses.single()
        )
        versions += deleted.version
        val expected = versions.reversed()
        val get = HistoryBoundsModel.getUpdateHistory(added.key, limit = 600u, filterSoftDeleted = false)
        val scan = HistoryBoundsModel.scanUpdateHistory(limit = 600u, filterSoftDeleted = false)
        for (page in listOf(store.execute(get), store.execute(scan))) {
            assertEquals(expected.size, page.updates.size)
            assertEquals(expected, page.updates.map { it.version })
            assertNull(page.nextCursor)
        }

        val getFirst = store.execute(get.copy(limit = 3u))
        val scanFirst = store.execute(scan.copy(limit = 3u))
        assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(ObjectSoftDeleteChange(false)))).statuses.single()
        )
        assertPages(expected, getFirst) { cursor -> store.execute(get.copy(limit = 3u, cursor = cursor)) }
        assertPages(expected, scanFirst) { cursor -> store.execute(scan.copy(limit = 3u, cursor = cursor)) }
    }

    suspend fun projectedHistoryKeepsDeletionAndRestorationWithinBounds() = withStore("history-project-bounds") { store ->
        val added = store.addRecord()
        val firstVersion = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(
                Change(HistoryBoundsModel.ref { first } with "selected change")
            ))).statuses.single()
        ).version
        assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(
                Change(HistoryBoundsModel.ref { second } with "filter value")
            ))).statuses.single()
        )
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = false)).statuses.single()
        ).version
        val restored = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(ObjectSoftDeleteChange(false)))).statuses.single()
        ).version
        val projection = HistoryBoundsModel.graph { listOf(first) }
        val get = HistoryBoundsModel.getUpdateHistory(
            added.key, fromVersion = firstVersion, toVersion = restored, select = projection, filterSoftDeleted = false, limit = 1u
        )
        val scan = HistoryBoundsModel.scanUpdateHistory(
            fromVersion = firstVersion, toVersion = restored, select = projection, filterSoftDeleted = false, limit = 1u
        )
        val expected = listOf(restored, deleted, firstVersion)
        assertPages(expected, store.execute(get)) { cursor -> store.execute(get.copy(cursor = cursor)) }
        assertPages(expected, store.execute(scan)) { cursor -> store.execute(scan.copy(cursor = cursor)) }

        val empty = HistoryBoundsModel.graph { emptyList() }
        for (page in listOf(
            store.execute(get.copy(select = empty, limit = 10u)),
            store.execute(scan.copy(select = empty, limit = 10u))
        )) {
            assertEquals(listOf(restored, deleted), page.updates.map { it.version })
            assertEquals(listOf(ObjectSoftDeleteChange(false)), assertIs<ChangeUpdate<HistoryBoundsModel>>(page.updates[0]).changes)
            assertEquals(listOf(ObjectSoftDeleteChange(true)), assertIs<ChangeUpdate<HistoryBoundsModel>>(page.updates[1]).changes)
        }
        for (page in listOf(
            store.execute(get.copy(toVersion = deleted, filterSoftDeleted = true, limit = 10u)),
            store.execute(scan.copy(toVersion = deleted, filterSoftDeleted = true, limit = 10u))
        )) assertEquals(listOf(firstVersion), page.updates.map { it.version })
        val filter = Equals(HistoryBoundsModel.ref { second } with "filter value")
        for (page in listOf(
            store.execute(get.copy(where = filter, limit = 10u)),
            store.execute(scan.copy(where = filter, limit = 10u))
        )) assertEquals(listOf(restored, deleted), page.updates.map { it.version })
    }

    suspend fun changesAndUpdatesRespectDeletionAndRestorationWindows() = withStore("changes-delete-bounds") { store ->
        val added = store.addRecord()
        val changed = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(
                Change(HistoryBoundsModel.ref { first } with "changed")
            ))).statuses.single()
        ).version
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = false)).statuses.single()
        ).version
        val restored = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(added.key.change(ObjectSoftDeleteChange(false)))).statuses.single()
        ).version
        for (upper in listOf(changed, deleted, restored)) {
            val expected = listOf(changed, deleted, restored).filter { it <= upper }
            for (response in listOf(
                store.execute(HistoryBoundsModel.getChanges(added.key, fromVersion = changed, toVersion = upper, maxVersions = 100u, filterSoftDeleted = false)),
                store.execute(HistoryBoundsModel.scanChanges(fromVersion = changed, toVersion = upper, maxVersions = 100u, filterSoftDeleted = false))
            )) {
                assertEquals(expected, response.changes.single().changes.map { it.version })
            }
            for (response in listOf(
                store.execute(HistoryBoundsModel.getUpdates(added.key, fromVersion = changed, toVersion = upper, maxVersions = 100u, filterSoftDeleted = false)),
                store.execute(HistoryBoundsModel.scanUpdates(fromVersion = changed, toVersion = upper, maxVersions = 100u, filterSoftDeleted = false))
            )) {
                assertTrue(response.updates.all { it.version <= upper })
                assertEquals(expected, response.updates.filterIsInstance<ChangeUpdate<HistoryBoundsModel>>().map { it.version })
            }
        }
    }

    suspend fun filteredCursorKeepsTiesAfterLaterSoftDeletion() = withStore("history-filter-cursor-ties") { store ->
        val adds = store.execute(HistoryBoundsModel.add(
            HistoryBoundsModel.create { first with "one"; second with "initial" },
            HistoryBoundsModel.create { first with "two"; second with "initial" },
        )).statuses.map { assertIs<AddSuccess<HistoryBoundsModel>>(it) }
        val keys = adds.map { it.key }.sortedWith { left, right -> left.bytes compareTo right.bytes }
        val version = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(*keys.map { key ->
                key.change(Change(HistoryBoundsModel.ref { first } with "changed"))
            }.toTypedArray())).statuses.first()
        ).version
        val scan = HistoryBoundsModel.scanUpdateHistory(fromVersion = version, limit = 1u)
        val get = HistoryBoundsModel.getUpdateHistory(keys[0], limit = 1u)
        val first = store.execute(scan)
        val firstGet = store.execute(get)
        assertEquals(keys[0], assertIs<ChangeUpdate<HistoryBoundsModel>>(first.updates.single()).key)
        store.execute(HistoryBoundsModel.delete(*keys.toTypedArray(), hardDelete = false))
        val next = store.execute(scan.copy(cursor = assertNotNull(first.nextCursor)))
        assertEquals(keys[1], assertIs<ChangeUpdate<HistoryBoundsModel>>(next.updates.single()).key)
        assertEquals(version, next.updates.single().version)
        assertNull(next.nextCursor)
        val nextGet = store.execute(get.copy(cursor = assertNotNull(firstGet.nextCursor)))
        assertIs<AdditionUpdate<HistoryBoundsModel>>(nextGet.updates.single())
        assertEquals(adds.first().version, nextGet.updates.single().version)
        assertNull(nextGet.nextCursor)
    }

    suspend fun hardDeleteHistorySurvivesKeyReuseWithinItsWindow() = withStore("history-hard-delete-reuse") { store ->
        val added = store.addRecord()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = true)).statuses.single()
        ).version
        store.execute(HistoryBoundsModel.add(added.key to HistoryBoundsModel.create { first with "new record"; second with "new value" }))
        for (response in listOf(
            store.execute(HistoryBoundsModel.getUpdateHistory(added.key, fromVersion = deleted, toVersion = deleted, filterSoftDeleted = false)),
            store.execute(HistoryBoundsModel.scanUpdateHistory(fromVersion = deleted, toVersion = deleted, filterSoftDeleted = false))
        )) {
            val removal = assertIs<RemovalUpdate<HistoryBoundsModel>>(response.updates.single())
            assertEquals(deleted, removal.version)
            assertEquals(HardDelete, removal.reason)
            assertNull(response.nextCursor)
        }
    }

    suspend fun boundedScanUpdatesIncludeHardDeletesWithoutOrderedKeys() = withStore("scan-updates-hard-delete") { store ->
        val added = store.addRecord()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = true)).statuses.single(),
        ).version
        store.execute(HistoryBoundsModel.add(added.key to HistoryBoundsModel.create {
            first with "new record"; second with "new value"
        }))

        val request = HistoryBoundsModel.scanUpdates(fromVersion = deleted, toVersion = deleted)
        val response = store.execute(request)
        val header = assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(response.updates.first())
        assertEquals(emptyList(), header.keys)
        assertEquals(listOf(RemovalUpdate(added.key, deleted, HardDelete)), response.updates.drop(1))
        assertEquals(deleted, header.version)
        val beforeDelete = HistoryBoundsModel.scanUpdates(fromVersion = deleted - 1uL, toVersion = deleted - 1uL)
        assertEquals(emptyList(), store.execute(beforeDelete).updates.drop(1))
    }

    suspend fun orderedKeysSoftDeleteUsesTransitionVersion() = withStore("ordered-soft-delete-version") { store ->
        val model = HistoryBoundsModel
        val added = store.addRecord()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(model.delete(added.key, hardDelete = false)).statuses.single(),
        ).version
        store.addRecord()
        val response = store.execute(model.scanUpdates(fromVersion = deleted, orderedKeys = listOf(added.key)))
        assertEquals(listOf(RemovalUpdate(added.key, deleted, SoftDelete)), response.updates.filterIsInstance<RemovalUpdate<*>>())

        // These requests exclude the cached row by key boundary. The delete
        // is either outside the snapshot or allowed by the query policy.
        for ((cutoff, filterSoftDeleted) in listOf(deleted - 1uL to true, deleted to false, null to false)) {
            val request = model.scanUpdates(
                order = Order.ascending, startKey = added.key, includeStart = false,
                fromVersion = added.version, toVersion = cutoff, filterSoftDeleted = filterSoftDeleted,
                orderedKeys = listOf(added.key),
            )
            val bounded = store.execute(request)
            val header = assertIs<OrderedKeysUpdate<*>>(bounded.updates.first())
            assertEquals(listOf(RemovalUpdate(added.key, header.version, NotInRange)),
                bounded.updates.filterIsInstance<RemovalUpdate<*>>())
            val primary = store.execute(model.scan(
                order = Order.ascending, startKey = added.key, includeStart = false, toVersion = cutoff,
                filterSoftDeleted = filterSoftDeleted, allowTableScan = true,
            )).values
            assertEquals(primary, bounded.orderedView?.values)
        }
    }

    suspend fun orderedKeysSoftDeleteOutsideRequestedWindowIsMembershipOnly() = withStore("ordered-soft-delete-window") { store ->
        val added = store.addRecord()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = false)).statuses.single(),
        ).version
        val response = store.execute(HistoryBoundsModel.scanUpdates(fromVersion = deleted + 1uL, orderedKeys = listOf(added.key)))
        assertEquals(NotInRange, response.updates.filterIsInstance<RemovalUpdate<*>>().single().reason)
    }

    suspend fun orderedKeysNewMemberAppearsOnceWithItsLatestValues() = withStore("ordered-new-member-once") { store ->
        val added = store.addRecord()
        for (value in listOf("earlier", "latest")) {
            assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(HistoryBoundsModel.change(
                added.key.change(Change(HistoryBoundsModel.ref { first } with value))
            )).statuses.single())
        }
        val response = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = added.version, maxVersions = 3u, orderedKeys = emptyList(),
        ))
        val addition = assertIs<AdditionUpdate<HistoryBoundsModel>>(response.updates.drop(1).single())
        assertEquals(added.key, addition.key)
        assertEquals("latest", addition.values { first })
    }

    suspend fun orderedKeysCanReadCurrentSnapshotOnAHistoryRequest() = withStore("ordered-current-snapshot") { store ->
        val added = store.addRecord()
        val changed = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(HistoryBoundsModel.change(
            added.key.change(Change(HistoryBoundsModel.ref { first } with "latest"))
        )).statuses.single()).version
        val response = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = changed + 1uL, maxVersions = 2u, orderedKeys = emptyList(),
        ))
        val addition = assertIs<AdditionUpdate<HistoryBoundsModel>>(response.updates.drop(1).single())
        assertEquals("latest", addition.values { first })
    }

    suspend fun orderedKeysReconcileHardDeleteAtItsOriginalVersionOnce() = withStore("scan-updates-ordered-delete") { store ->
        val added = store.addRecord()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = true)).statuses.single(),
        ).version
        val surviving = store.addRecord()

        suspend fun assertReconciliation(limit: UInt) {
            val response = store.execute(HistoryBoundsModel.scanUpdates(orderedKeys = listOf(added.key), limit = limit))
            assertEquals(
                listOf(RemovalUpdate(added.key, deleted, HardDelete)),
                response.updates.filterIsInstance<RemovalUpdate<HistoryBoundsModel>>(),
            )
            assertEquals(listOf(deleted, surviving.version), response.updates.drop(1).map { it.version })
        }
        assertReconciliation(10u)
        assertReconciliation(1u)
        (store as ReplicationTombstoneCompactor).compactReplicationTombstones(deleted)
        assertReconciliation(1u)
    }

    suspend fun pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse(retainsHistoricalValues: Boolean = true) = withStore("get-updates-hard-delete") { store ->
        val added = store.addRecord()
        val original = store.execute(HistoryBoundsModel.get(added.key)).values.single()
        val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = true)).statuses.single(),
        ).version
        (store as ReplicationTombstoneCompactor).compactReplicationTombstones(deleted)

        suspend fun assertDeleteInWindow(revision: ULong): RemovalUpdate<HistoryBoundsModel> {
            val request = HistoryBoundsModel.getUpdates(added.key, fromVersion = revision, toVersion = revision.takeIf { retainsHistoricalValues })
            val response = store.execute(request)
            assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(response.updates.first()).keys)
            assertEquals(revision, response.updates.first().version)
            val removal = assertIs<RemovalUpdate<HistoryBoundsModel>>(response.updates.drop(1).single())
            assertEquals(RemovalUpdate(added.key, revision, HardDelete), removal)
            return removal
        }
        val firstRetirement = assertDeleteInWindow(deleted)
        val recreated = assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(HistoryBoundsModel.add(
            added.key to HistoryBoundsModel.create { first with "new record"; second with "new value" },
        )).statuses.single())
        if (retainsHistoricalValues) assertDeleteInWindow(deleted)
        val latest = store.execute(HistoryBoundsModel.getUpdates(added.key, fromVersion = deleted))
        assertEquals(listOf(deleted, recreated.version), latest.updates.drop(1).map { it.version })

        val deletedAgain = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(added.key, hardDelete = true)).statuses.single(),
        ).version
        store.compactReplicationTombstones(deletedAgain)
        if (retainsHistoricalValues) assertDeleteInWindow(deleted)
        val secondRetirement = assertDeleteInWindow(deletedAgain)
        val current = store.execute(HistoryBoundsModel.getUpdates(added.key, fromVersion = deleted))
        assertEquals(listOf(RemovalUpdate(added.key, deletedAgain, HardDelete)), current.updates.drop(1))

        val third = assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(HistoryBoundsModel.add(
            added.key to HistoryBoundsModel.create { first with "third lifetime"; second with "current" },
        )).statuses.single())
        val primary = store.execute(HistoryBoundsModel.get(added.key)).values
        assertEquals(third.version, primary.single().firstVersion)
        assertTrue(deletedAgain < third.version)
        if (retainsHistoricalValues) {
            assertEquals(firstRetirement, assertDeleteInWindow(deleted))
            assertEquals(secondRetirement, assertDeleteInWindow(deletedAgain))
            if (store.keepUpdateHistoryIndex) {
                for (expected in listOf(firstRetirement, secondRetirement)) {
                    val revision = expected.version
                    val point = store.execute(HistoryBoundsModel.getUpdateHistory(
                        added.key, fromVersion = revision, toVersion = revision,
                    ))
                    val scan = store.execute(HistoryBoundsModel.scanUpdateHistory(
                        fromVersion = revision, toVersion = revision,
                    ))
                    assertEquals(listOf(expected), point.updates)
                    assertEquals(listOf(expected), scan.updates)
                }
            }
        }
        val catchUp = store.execute(HistoryBoundsModel.getUpdates(added.key, fromVersion = deleted))
        assertEquals(primary, processUpdateResponse(catchUp, listOf(original)))

        val occurrences = primary + primary
        for (retirements in listOf(listOf(firstRetirement, secondRetirement), listOf(secondRetirement, firstRetirement))) {
            var cache = occurrences
            for (retirement in retirements) {
                cache = processUpdateResponse(retirement, cache)
                assertEquals(occurrences, cache)
            }
        }
    }

    suspend fun retainedDeletionsSurviveUpdateHistoryIndexToggle(open: suspend (Boolean) -> IsDataStore) {
        val model = HistoryBoundsModel
        suspend fun erase(store: IsDataStore, key: Key<HistoryBoundsModel>): ULong {
            val revision = assertIs<DeleteSuccess<HistoryBoundsModel>>(
                store.execute(model.delete(key, hardDelete = true)).statuses.single(),
            ).version
            (store as ReplicationTombstoneCompactor).compactReplicationTombstones(revision)
            return revision
        }

        val indexed = open(true)
        val (key, oldest) = try {
            val added = indexed.addRecord()
            added.key to erase(indexed, added.key)
        } finally {
            indexed.close()
        }
        suspend fun assertBoundedReads(store: IsDataStore, upper: ULong, expected: ULong) {
            val deletion = listOf(RemovalUpdate(key, expected, HardDelete))
            val point = store.execute(model.getUpdates(key, fromVersion = oldest, toVersion = upper))
            assertEquals(deletion, point.updates.drop(1))
            val ordered = store.execute(model.scanUpdates(fromVersion = oldest, toVersion = upper, orderedKeys = listOf(key)))
            assertEquals(deletion, ordered.updates.drop(1))
        }

        val unindexed = open(false)
        val newest = try {
            assertBoundedReads(unindexed, oldest, oldest)
            assertIs<AddSuccess<HistoryBoundsModel>>(unindexed.execute(model.add(
                key to model.create { first with "replacement"; second with "value" },
            )).statuses.single())
            val newer = erase(unindexed, key)
            assertBoundedReads(unindexed, oldest, oldest)
            assertBoundedReads(unindexed, newer, newer)
            newer
        } finally {
            unindexed.close()
        }
        val reenabled = open(true)
        try {
            assertBoundedReads(reenabled, oldest, oldest)
            assertBoundedReads(reenabled, newest, newest)
        } finally {
            reenabled.close()
        }
    }

    suspend fun contradictoryDeleteMarkerPreservesARecordedChange(
        overwriteHistoryMarker: suspend (IsDataStore, ByteArray, ULong) -> Unit,
    ) = withStore("contradictory-history-delete") { store ->
        val added = store.addRecord()
        val changed = assertIs<ChangeSuccess<HistoryBoundsModel>>(store.execute(HistoryBoundsModel.change(
            added.key.change(Change(HistoryBoundsModel.ref { first } with "recorded change")),
        )).statuses.single())
        overwriteHistoryMarker(store, added.key.bytes, changed.version)
        val finite = store.execute(HistoryBoundsModel.getUpdateHistory(
            added.key, fromVersion = changed.version, toVersion = changed.version,
        )).updates
        val chronological = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = changed.version, toVersion = changed.version,
        )).updates.drop(1)
        val expected = listOf(ChangeUpdate(added.key, changed.version, 0, listOf(Change(
            HistoryBoundsModel.ref { first } with "recorded change",
        ))))
        assertEquals(listOf(expected, expected), listOf(finite, chronological))
    }

    suspend fun sameRevisionReplaysRemovalBeforeAReplacementClaim() = withStore("same-version-unique-transfer") { source ->
        val model = HistoryBoundsModel
        val before = model.create { first with "previous"; second with "previous"; uniqueLabel with "shared@example.org" }
        val after = model.create { first with "replacement"; second with "replacement"; uniqueLabel with "shared@example.org" }
        val added = assertIs<AddSuccess<HistoryBoundsModel>>(source.execute(model.add(before)).statuses.single())
        val key = model.key(after)
        val version = added.version + 1uL
        val removal = RemovalUpdate(added.key, version, HardDelete)
        val addition = AdditionUpdate(key, version, version, 0, false, after)
        source.processUpdate(UpdateResponse(model, removal))
        source.processUpdate(UpdateResponse(model, addition))
        val filter = Equals(model.uniqueLabel.ref() with "shared@example.org")
        assertEquals(key, source.execute(model.scan(where = filter)).values.single().key)

        val scan = source.execute(model.scanUpdates(fromVersion = version, toVersion = version))
        val get = source.execute(model.getUpdates(key, added.key, fromVersion = version, toVersion = version))
        assertEquals(listOf(listOf(removal, addition), listOf(removal, addition)), listOf(scan.updates.drop(1), get.updates.drop(1)))
        withStore("same-version-unique-transfer-replica") { replica ->
            replica.processUpdate(UpdateResponse(model, AdditionUpdate(added.key, added.version, added.version, 0, false, before)))
            for (event in scan.updates.drop(1)) replica.processUpdate(UpdateResponse(model, event))
            assertEquals(key, replica.execute(model.scan(where = filter)).values.single().key)
        }
    }

    suspend fun historyBackupIncludesTheHighestSupportedRecordRevision() = withStore("history-exclusive-clock-boundary") { source ->
        val model = HistoryBoundsModel
        val values = model.create { first with "durable"; second with "highest supported revision" }
        val key = model.key(values)
        val version = ULong.MAX_VALUE - 2uL
        source.processUpdate(UpdateResponse(model, AdditionUpdate(key, version, version, 0, false, values)))
        val original = source.execute(model.get(key)).values.single()
        assertEquals(version, original.lastVersion)
        assertFailsWith<RequestException> {
            source.execute(model.change(key.change(Change(model.first.ref() with "unsafe local revision"))))
        }
        assertEquals(listOf(original), source.execute(model.get(key)).values)
        val backup = SerializedBackup(source)
        val manifest = source.backup(backup, snapshotVersion = version + 1uL)
        assertEquals(version + 1uL, manifest.snapshotVersion)
        withStore("history-exclusive-clock-restore") { target ->
            assertEquals(1uL, target.restore(backup).records)
            assertEquals(listOf(original), target.execute(model.get(key, toVersion = version)).values)
        }
    }

    suspend fun recordCreatedAfterTheCutoffIsNotAHardDelete() = withStore("before-first-lifetime") { store ->
        val added = store.addRecord()
        val updates = store.execute(HistoryBoundsModel.scanUpdates(
            toVersion = added.version - 1uL, orderedKeys = listOf(added.key),
        )).updates
        val membership = assertIs<RemovalUpdate<HistoryBoundsModel>>(updates.drop(1).single())
        assertEquals(added.key, membership.key)
        assertEquals(NotInRange, membership.reason)
    }

    suspend fun sameRevisionReplaysSoftDeleteBeforeAReplacementClaim() = withStore("soft-version-unique-transfer") { source ->
        val model = HistoryBoundsModel
        val oldKey = model.key(ByteArray(model.Meta.keyByteSize) { 8 })
        val newKey = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val values = model.create { first with "value"; second with "value"; uniqueLabel with "shared@example.org" }
        val added = assertIs<AddSuccess<HistoryBoundsModel>>(source.execute(model.add(oldKey to values)).statuses.single())
        val version = added.version + 1uL
        source.processUpdate(UpdateResponse(model, RemovalUpdate(oldKey, version, SoftDelete)))
        val replacement = AdditionUpdate(newKey, version, version, 0, false, values)
        source.processUpdate(UpdateResponse(model, replacement))

        val scan = source.execute(model.scanUpdates(fromVersion = version, toVersion = version, filterSoftDeleted = false))
        val get = source.execute(model.getUpdates(newKey, oldKey, fromVersion = version, toVersion = version, filterSoftDeleted = false))
        val expected = listOf(ChangeUpdate(oldKey, version, 1, listOf(ObjectSoftDeleteChange(true))), replacement)
        assertEquals(listOf(expected, expected), listOf(scan.updates.drop(1), get.updates.drop(1)))
        withStore("soft-version-unique-transfer-replica") { replica ->
            replica.processUpdate(UpdateResponse(model, AdditionUpdate(oldKey, added.version, added.version, 0, false, values)))
            for (event in scan.updates.drop(1)) replica.processUpdate(UpdateResponse(model, event))
            assertEquals(newKey, replica.execute(model.scan(where = Equals(model.uniqueLabel.ref() with "shared@example.org"))).values.single().key)
        }
        val backup = SerializedBackup(source)
        source.backup(backup, snapshotVersion = version + 1uL, batchSize = 1u)
        withStore("soft-version-unique-transfer-restore") { target ->
            assertEquals(2uL, target.restore(backup).records)
            assertEquals(newKey, target.execute(model.scan(where = Equals(model.uniqueLabel.ref() with "shared@example.org"))).values.single().key)
            assertEquals(true, target.execute(model.get(oldKey, filterSoftDeleted = false)).values.single().isDeleted)
        }
    }

    suspend fun sameRevisionReplaysValueChangeBeforeAReplacementClaim(
        retainsArchivedLifetimes: Boolean = false,
    ) = withStore("change-version-unique-transfer") { source ->
        val model = HistoryBoundsModel
        val oldKey = model.key(ByteArray(model.Meta.keyByteSize) { 8 })
        val newKey = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val shared = "shared@example.org"
        val values = model.create { first with "value"; second with "value"; uniqueLabel with shared }
        val added = assertIs<AddSuccess<HistoryBoundsModel>>(source.execute(model.add(oldKey to values)).statuses.single())
        val version = added.version + 1uL
        val change = ChangeUpdate(oldKey, version, 1, listOf(Change(model.uniqueLabel.ref() with "new@example.org")))
        val replacement = AdditionUpdate(newKey, version, version, 0, false, values)
        source.processUpdate(UpdateResponse(model, change))
        source.processUpdate(UpdateResponse(model, replacement))

        val scan = source.execute(model.scanUpdates(fromVersion = version, toVersion = version, filterSoftDeleted = false))
        val get = source.execute(model.getUpdates(newKey, oldKey, fromVersion = version, toVersion = version, filterSoftDeleted = false))
        val expected = listOf(change, replacement)
        assertEquals(listOf(expected, expected), listOf(scan.updates.drop(1), get.updates.drop(1)))
        withStore("change-version-unique-transfer-replica") { replica ->
            replica.processUpdate(UpdateResponse(model, AdditionUpdate(oldKey, added.version, added.version, 0, false, values)))
            for (event in scan.updates.drop(1)) replica.processUpdate(UpdateResponse(model, event))
            assertEquals(newKey, replica.execute(model.scan(where = Equals(model.uniqueLabel.ref() with shared))).values.single().key)
        }
        val history = source.execute(model.scanChanges(
            fromVersion = version, toVersion = version, filterSoftDeleted = false,
        ))
        assertEquals(listOf(newKey, oldKey), history.changes.map { it.key })
        withStore("change-version-unique-transfer-initial-replica") { replica ->
            replica.processUpdate(UpdateResponse(model, AdditionUpdate(oldKey, added.version, added.version, 0, false, values)))
            val replay = replica.processUpdate(UpdateResponse(model, InitialChangesUpdate(version + 1uL, history.changes)))
            val statuses = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(replay.result).statuses
            assertEquals(newKey, assertIs<AddSuccess<HistoryBoundsModel>>(statuses[0]).key)
            assertEquals(version, assertIs<ChangeSuccess<HistoryBoundsModel>>(statuses[1]).version)
            assertEquals(shared, replica.execute(model.get(oldKey, toVersion = added.version))
                .values.single().values[model.uniqueLabel.ref()])
            assertEquals(newKey, replica.execute(model.scan(where = Equals(model.uniqueLabel.ref() with shared))).values.single().key)
        }

        val finalKey = model.key(ByteArray(model.Meta.keyByteSize) { 3 })
        val released = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            source.execute(model.delete(newKey, hardDelete = false)).statuses.single(),
        )
        val acquired = assertIs<AddSuccess<HistoryBoundsModel>>(source.execute(model.add(finalKey to values)).statuses.single())
        val erased = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            source.execute(model.delete(newKey, hardDelete = true)).statuses.single(),
        )
        val unique = model.uniqueLabel.ref()
        val where = Equals(unique with shared)
        for ((bound, keys) in listOf(
            added.version to listOf(oldKey),
            version to if (retainsArchivedLifetimes) listOf(newKey) else emptyList(),
            released.version to emptyList(),
            acquired.version to listOf(finalKey),
            erased.version to listOf(finalKey),
            null to listOf(finalKey),
        )) {
            val primary = source.execute(model.get(
                oldKey, newKey, finalKey, toVersion = bound, filterSoftDeleted = false,
            )).values.filter { !it.isDeleted && it.values[unique] == shared }
            assertEquals(keys, primary.map { it.key })
            assertEquals(primary, source.execute(model.scan(where = where, toVersion = bound)).values)
        }
    }

    suspend fun sameRevisionInitialReplayReleasesChainedUniqueClaims() = withStore("chained-unique-source") { source ->
        val model = HistoryBoundsModel
        val keys = (1..12).map { id -> model.key(ByteArray(model.Meta.keyByteSize) { id.toByte() }) }
        val labels = (1..keys.size + 1).map { "claim-$it@example.org" }
        val values = labels.dropLast(1).mapIndexed { index, label ->
            model.create {
                first with "value"
                second with "value"
                uniqueLabel with label
                if (index == 0) replayItems with listOf("initial")
            }
        }
        val originals = source.execute(model.add(*keys.zip(values).toTypedArray())).statuses.map {
            assertIs<AddSuccess<HistoryBoundsModel>>(it)
        }
        val version = originals.maxOf { it.version } + 1uL
        for (index in keys.indices.reversed()) {
            val update = ChangeUpdate(keys[index], version, index, listOf(Change(model.uniqueLabel.ref() with labels[index + 1])))
            val applied = source.processUpdate(UpdateResponse(model, update))
            assertIs<ChangeSuccess<HistoryBoundsModel>>(assertIs<ChangeResponse<HistoryBoundsModel>>(applied.result).statuses.single())
        }
        val history = source.execute(model.scanChanges(fromVersion = version, toVersion = version, filterSoftDeleted = false))
        assertEquals(keys, history.changes.map { it.key })
        withStore("chained-unique-replica") { replica ->
            for ((index, original) in originals.withIndex()) {
                replica.processUpdate(UpdateResponse(model, AdditionUpdate(
                    original.key, original.version, original.version, index, false, values[index],
                )))
            }
            val frame = UpdateResponse(model, InitialChangesUpdate(version + 1uL, history.changes))
            val response = replica.processUpdate(frame)
            val statuses = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(response.result).statuses
            assertEquals(keys.size, statuses.size)
            assertTrue(statuses.all { it is ChangeSuccess && it.version == version }, statuses.joinToString())
            assertEquals(labels.drop(1), replica.execute(model.get(*keys.toTypedArray())).values.map { it.values[model.uniqueLabel.ref()] })
            for ((index, label) in labels.drop(1).withIndex()) {
                val owner = replica.execute(model.scan(where = Equals(model.uniqueLabel.ref() with label))).values.single().key
                assertEquals(keys[index], owner)
            }
            val afterReplay = replica.execute(model.get(*keys.toTypedArray())).values
            val retry = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(replica.processUpdate(frame).result).statuses
            assertEquals(keys.size, retry.size)
            assertTrue(retry.all { it is ChangeSuccess && it.version == version })
            assertEquals(afterReplay, replica.execute(model.get(*keys.toTypedArray())).values)

            val swapVersion = version + 1uL
            val swap = listOf(keys[0] to labels[2], keys[1] to labels[1]).map { (key, label) ->
                DataObjectVersionedChange(key, changes = listOf(VersionedChanges(swapVersion, listOf(
                    Change(model.uniqueLabel.ref() with label),
                ))))
            }
            val rejected = replica.processUpdate(UpdateResponse(model, InitialChangesUpdate(swapVersion + 1uL, swap)))
            val rejectedStatuses = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(rejected.result).statuses
            assertTrue(rejectedStatuses.all { it is ValidationFail })
            assertEquals(labels.drop(1), replica.execute(model.get(*keys.toTypedArray())).values.map { it.values[model.uniqueLabel.ref()] })

            val appendVersion = swapVersion + 1uL
            val items = model.replayItems.ref()
            val append = ListChange(items.change(addValuesToEnd = listOf("appended")))
            val appendFrame = UpdateResponse(model, InitialChangesUpdate(appendVersion, listOf(
                DataObjectVersionedChange(keys.first(), changes = listOf(VersionedChanges(appendVersion, listOf(append)))),
            )))
            repeat(2) {
                val result = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(replica.processUpdate(appendFrame).result)
                assertEquals(appendVersion, assertIs<ChangeSuccess<HistoryBoundsModel>>(result.statuses.single()).version)
                val row = replica.execute(model.get(keys.first())).values.single()
                assertEquals(listOf("initial", "appended"), row.values[items])
                assertEquals(appendVersion, row.lastVersion)
            }
        }
    }

    suspend fun partialInitialReplayResumesUniqueTransferWithoutRepeatingAppend() = withStore("partial-unique-replica") { replica ->
        val model = HistoryBoundsModel
        val first = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val second = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
        val claim = model.uniqueLabel.ref()
        val items = model.replayItems.ref()
        replica.execute(model.add(
            first to model.create {
                this.first with "first"
                this.second with "first"
                uniqueLabel with "first@example.org"
            },
            second to model.create {
                this.first with "second"
                this.second with "second"
                uniqueLabel with "second@example.org"
                replayItems with listOf("original")
            },
        )).statuses.forEach { assertIs<AddSuccess<HistoryBoundsModel>>(it) }
        val version = replica.execute(model.get(first, second)).values.maxOf { it.lastVersion } + 1uL
        val moveClaim = DataObjectVersionedChange(first, changes = listOf(VersionedChanges(version, listOf(
            Change(claim with "second@example.org"),
        ))))
        val releaseAndAppend = DataObjectVersionedChange(second, changes = listOf(VersionedChanges(version, listOf(
            Change(claim with "third@example.org"),
            ListChange(items.change(addValuesToEnd = listOf("appended"))),
        ))))
        val prefix = UpdateResponse(model, InitialChangesUpdate(version, listOf(releaseAndAppend)))
        assertIs<ChangeSuccess<HistoryBoundsModel>>(
            assertIs<AddOrChangeResponse<HistoryBoundsModel>>(replica.processUpdate(prefix).result).statuses.single()
        )
        // The frame is in key order; the committed prefix is in dependency order.
        val full = UpdateResponse(model, InitialChangesUpdate(version, listOf(moveClaim, releaseAndAppend)))
        val statuses = assertIs<AddOrChangeResponse<HistoryBoundsModel>>(replica.processUpdate(full).result).statuses
        assertEquals(listOf(version, version), statuses.map { assertIs<ChangeSuccess<HistoryBoundsModel>>(it).version })
        val rows = replica.execute(model.get(first, second)).values
        assertEquals(listOf(version, version), rows.map { it.lastVersion })
        assertEquals(listOf("original", "appended"), rows.last().values[items])
        for ((key, label) in listOf(first to "second@example.org", second to "third@example.org")) {
            assertEquals(key, replica.execute(model.scan(where = Equals(claim with label))).values.single().key)
        }
    }

    suspend fun completeHistoryPreservesCreationValuesThroughReplay() = withStore("complete-scan-creation") { source ->
        val model = HistoryBoundsModel
        val original = model.create { first with "original"; second with "unchanged" }
        val added = assertIs<AddSuccess<HistoryBoundsModel>>(source.execute(model.add(original)).statuses.single())
        val first = model.first.ref()
        val changed = assertIs<ChangeSuccess<HistoryBoundsModel>>(source.execute(model.change(
            added.key.change(Change(first with "updated")),
        )).statuses.single())
        val scan = source.execute(model.scanChanges(toVersion = changed.version, maxVersions = 10u))
        val get = source.execute(model.getChanges(added.key, toVersion = changed.version, maxVersions = 10u))
        val maximum = source.execute(model.getChanges(added.key, toVersion = changed.version, maxVersions = 1000u))
        for (records in listOf(scan.changes, get.changes, maximum.changes)) {
            val creation = records.single().changes.first()
            assertEquals(added.version, creation.version)
            assertEquals("original", creation.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }
                .singleOrNull { it.reference == first }?.value)
        }
        withStore("complete-scan-creation-replica") { replica ->
            replica.processUpdate(UpdateResponse(model, InitialChangesUpdate(changed.version + 1uL, scan.changes)))
            assertEquals(original, replica.execute(model.get(added.key, toVersion = added.version)).values.single().values)
            assertEquals("updated", replica.execute(model.get(added.key)).values.single().values[first])
        }
    }

    suspend fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = withStore("scan-updates-delete-window") { store ->
        suspend fun add(id: Int, label: String, suffix: Int = 0) = assertIs<AddSuccess<HistoryBoundsModel>>(store.execute(
            HistoryBoundsModel.add(HistoryBoundsModel.key(ByteArray(HistoryBoundsModel.Meta.keyByteSize).apply {
                this[0] = id.toByte()
                this[1] = suffix.toByte()
            }) to HistoryBoundsModel.create { first with label; second with label }),
        ).statuses.single())

        val deletedEarlyKey = add(2, "before early delete").key
        val old = add(4, "before reuse")
        val oldEdit = Change(HistoryBoundsModel.ref { first } with "retired edit")
        assertIs<ChangeSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.change(old.key.change(oldEdit))).statuses.single(),
        )
        val oldEvents = store.execute(HistoryBoundsModel.getUpdates(old.key, maxVersions = 2u)).updates.drop(1)
        assertIs<AdditionUpdate<HistoryBoundsModel>>(oldEvents.first())
        assertIs<ChangeUpdate<HistoryBoundsModel>>(oldEvents.last())
        val firstDelete = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(deletedEarlyKey, hardDelete = true)).statuses.single(),
        ).version
        val secondDelete = assertIs<DeleteSuccess<HistoryBoundsModel>>(
            store.execute(HistoryBoundsModel.delete(old.key, hardDelete = true)).statuses.single(),
        ).version
        val middle = add(5, "middle")
        val last = add(8, "last")

        val ascending = store.execute(HistoryBoundsModel.scanUpdates(fromVersion = firstDelete, limit = 2u))
        assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(ascending.updates.first()).keys)
        assertEquals(listOf(
            RemovalUpdate(deletedEarlyKey, firstDelete, HardDelete),
            RemovalUpdate(old.key, secondDelete, HardDelete),
        ), ascending.updates.drop(1))
        assertEquals(secondDelete, ascending.updates.first().version)

        val descending = store.execute(HistoryBoundsModel.scanUpdates(
            startKey = last.key, includeStart = false, order = Order.descending, fromVersion = firstDelete, limit = 2u,
        ))
        assertEquals(listOf(middle.key), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(descending.updates.first()).keys)
        assertEquals(RemovalUpdate(old.key, secondDelete, HardDelete), descending.updates[1])
        assertEquals(middle.key, assertIs<AdditionUpdate<HistoryBoundsModel>>(descending.updates[2]).key)

        val new = add(4, "recreated")
        val response = store.execute(HistoryBoundsModel.scanUpdates(
            startKey = old.key, fromVersion = secondDelete, toVersion = new.version, limit = 1u,
        ))
        assertEquals(listOf(old.key), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(response.updates.first()).keys)
        assertEquals(listOf(secondDelete, new.version), response.updates.drop(1).map { it.version })
        val replacement = store.execute(HistoryBoundsModel.get(new.key)).values
        val delayed = oldEvents + response.updates.filterIsInstance<RemovalUpdate<HistoryBoundsModel>>()
        var replayed = replacement
        for (event in delayed) {
            replayed = processUpdateResponse(event, replayed)
            assertEquals(replacement, replayed)
        }
        val legacy = UpdatesResponse(HistoryBoundsModel, listOf(
            OrderedKeysUpdate(listOf(new.key), version = new.version),
        ) + delayed)
        assertEquals(replacement, processUpdateResponse(legacy, replacement))
        val earlierWindow = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = firstDelete, limit = 1u, orderedKeys = listOf(deletedEarlyKey, old.key),
        ))
        assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(earlierWindow.updates.first()).keys)
        assertEquals(new.version, earlierWindow.updates.first().version)
        assertEquals(listOf(
            RemovalUpdate(deletedEarlyKey, firstDelete, HardDelete),
            RemovalUpdate(old.key, new.version, NotInRange),
        ), earlierWindow.updates.drop(1))

        val select = HistoryBoundsModel.graph { listOf(first) }
        val expectedView = store.execute(HistoryBoundsModel.scan(select = select, limit = 1u)).values
        assertEquals(listOf(new.key), expectedView.map { it.key })
        val rebuilt = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = firstDelete, limit = 1u, orderedKeys = emptyList(), select = select,
        ))
        assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(rebuilt.updates.first()).keys)
        assertEquals(listOf(RemovalUpdate(deletedEarlyKey, firstDelete, HardDelete)), rebuilt.updates.drop(1))
        assertEquals(expectedView, processUpdateResponse(rebuilt, emptyList()))

        withStore("scan-updates-delete-replica") { replica ->
            replica.processUpdate(UpdateResponse(HistoryBoundsModel, AdditionUpdate(
                old.key, old.version, old.version, 0, false, HistoryBoundsModel.create {
                    first with "before reuse"; second with "before reuse"
                },
            )))
            for (update in response.updates.drop(1)) replica.processUpdate(UpdateResponse(HistoryBoundsModel, update))
            val current = replica.execute(HistoryBoundsModel.get(old.key)).values.single()
            assertEquals(new.version, current.firstVersion)
            assertEquals("recreated", current.values[HistoryBoundsModel.ref { first }])
        }

        suspend fun deletePruningKey(id: Int): RemovalUpdate<HistoryBoundsModel> {
            val key = add(0, "pruning $id", suffix = id).key
            val revision = assertIs<DeleteSuccess<HistoryBoundsModel>>(
                store.execute(HistoryBoundsModel.delete(key, hardDelete = true)).statuses.single(),
            ).version
            return RemovalUpdate(key, revision, HardDelete)
        }
        val prunedDeletes = (0..5).map { deletePruningKey(it) }
        val latestFirstKeyDelete = deletePruningKey(0)
        val pruned = store.execute(HistoryBoundsModel.scanUpdates(
            fromVersion = prunedDeletes.first().version, limit = 2u, orderedKeys = emptyList(),
        ))
        assertEquals(emptyList(), assertIs<OrderedKeysUpdate<HistoryBoundsModel>>(pruned.updates.first()).keys)
        assertEquals(listOf(prunedDeletes[1], latestFirstKeyDelete), pruned.updates.drop(1))
        val live = store.execute(HistoryBoundsModel.scan(limit = 2u)).values
        assertEquals(live, processUpdateResponse(pruned, emptyList()))
    }

    suspend fun transactionHistoryPreservesOrderedDurableRevisions() = withStore("history-transaction-revision") { store ->
        val added = store.addRecord()
        val tx = store.beginTransaction()
        tx.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { first } with "intermediate"))))
        tx.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { second } with "second final"))))
        tx.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { first } with "first final"))))
        val commit = tx.commit()
        assertEquals(TransactionStatus.Committed, commit.status)
        val versions = commit.responses.map { response ->
            assertIs<ChangeSuccess<HistoryBoundsModel>>(assertIs<ChangeResponse<HistoryBoundsModel>>(response).statuses.single()).version
        }
        assertEquals(3, versions.distinct().size)
        assertEquals(versions.last(), commit.version)
        for (page in listOf(
            store.execute(HistoryBoundsModel.getUpdateHistory(added.key, fromVersion = versions.first(), toVersion = versions.last())),
            store.execute(HistoryBoundsModel.scanUpdateHistory(fromVersion = versions.first(), toVersion = versions.last()))
        )) {
            assertEquals(versions.reversed(), page.updates.map { it.version })
            val pairs = page.updates.map { update ->
                assertIs<ChangeUpdate<HistoryBoundsModel>>(update).changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }.single()
            }
            assertEquals(listOf("first final", "second final", "intermediate"), pairs.map { it.value })
            assertEquals(listOf("first", "second", "first"), pairs.map { it.reference.completeName })
            assertNull(page.nextCursor)
        }
    }

    suspend fun repeatedBatchKeyProducesCompleteHistory() = withStore("batch-repeated-key") { store ->
        val added = store.addRecord()
        val model = HistoryBoundsModel
        val first = model.ref { first }
        val second = model.ref { second }
        val statuses = store.execute(model.change(
            added.key.change(Change(first with "batch first")),
            added.key.change(Change(second with "batch second")),
            added.key.change(Change(first with "batch final")),
        )).statuses.map { assertIs<ChangeSuccess<HistoryBoundsModel>>(it) }
        val versions = statuses.map { it.version }.distinct().reversed()
        for (pointRead in listOf(true, false)) {
            val events = mutableListOf<ChangeUpdate<HistoryBoundsModel>>()
            var cursor: UpdateHistoryCursor? = null
            for (version in versions) {
                val response = if (pointRead) {
                    store.execute(model.getUpdateHistory(added.key, fromVersion = versions.last(), limit = 1u, cursor = cursor))
                } else {
                    store.execute(model.scanUpdateHistory(fromVersion = versions.last(), limit = 1u, cursor = cursor))
                }
                val event = assertIs<ChangeUpdate<HistoryBoundsModel>>(response.updates.single())
                assertEquals(version, event.version)
                events += event
                cursor = response.nextCursor
                if (version != versions.last()) assertNotNull(cursor)
            }
            assertNull(cursor)
            val pairs = events.flatMap { event -> event.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs } }
            assertEquals("batch second", pairs.single { it.reference == second }.value)
            val initial = store.execute(model.get(added.key, toVersion = added.version)).values.single()
            val replayed = events.asReversed().fold(initial.values) { values, event -> values.change(event.changes) }
            assertEquals("batch final", replayed[first])
            assertEquals(store.execute(model.get(added.key)).values.single().values, replayed)
        }
    }

    suspend fun atomicRevisionKeepsAllSelectedChangesAndFiltersBeforeLimit() = withStore("history-atomic-payload") { store ->
        val added = store.addRecord()
        val mutation = HistoryBoundsModel.change(added.key.change(Change(
            HistoryBoundsModel.ref { first } with "atomic first",
            HistoryBoundsModel.ref { second } with "included",
        )))
        val committed = store.executeAtomic(AtomicRequest("history-payload", mutation))
        assertEquals(AtomicStatus.Committed, committed.status)
        val version = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            assertIs<ChangeResponse<HistoryBoundsModel>>(committed.responses.single()).statuses.single()
        ).version
        store.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { second } with "excluded"))))
        val filter = Equals(HistoryBoundsModel.ref { second } with "included")
        for (select in listOf(null, HistoryBoundsModel.graph { listOf(first) })) {
            for (page in listOf(
                store.execute(HistoryBoundsModel.getUpdateHistory(added.key, where = filter, limit = 1u, select = select)),
                store.execute(HistoryBoundsModel.scanUpdateHistory(where = filter, limit = 1u, select = select)),
            )) {
                val event = assertIs<ChangeUpdate<HistoryBoundsModel>>(page.updates.single())
                assertEquals(version, event.version)
                val pairs = event.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }
                assertEquals(if (select == null) listOf("atomic first", "included") else listOf("atomic first"), pairs.map { it.value })
                assertNull(page.nextCursor, "Excluded events must not create a lookahead cursor")
            }
        }
    }

    suspend fun rollbackAndSavepointsKeepDurableHistoryAndHistoricalReads() = withStore("history-savepoint") { store ->
        val added = store.addRecord()
        val rolledBack = store.beginTransaction()
        rolledBack.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { first } with "rolled back"))))
        rolledBack.rollback()
        assertEquals(listOf(added.version), store.execute(HistoryBoundsModel.getUpdateHistory(added.key)).updates.map { it.version })

        val tx = store.beginTransaction()
        tx.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { first } with "kept"))))
        val point = tx.savepoint()
        val original = IllegalStateException("scoped work failed after its outer rollback")
        val actual = assertFailsWith<IllegalStateException> {
            tx.savepoint<Unit> { scoped ->
                scoped.execute(HistoryBoundsModel.change(added.key.change(Change(HistoryBoundsModel.ref { second } with "discarded"))))
                scoped.rollbackTo(point)
                throw original
            }
        }
        assertSame(original, actual)
        assertEquals(1, tx.operationCount)
        val historical = tx.execute(HistoryBoundsModel.get(added.key, toVersion = added.version)).response.values.single()
        assertEquals("initial", historical.values[HistoryBoundsModel.ref { first }])
        assertEquals("initial", historical.values[HistoryBoundsModel.ref { second }])
        assertTrue(historical.lastVersion <= added.version)
        val commit = tx.commit()
        assertEquals(TransactionStatus.Committed, commit.status)
        val version = assertIs<ChangeSuccess<HistoryBoundsModel>>(
            assertIs<ChangeResponse<HistoryBoundsModel>>(commit.responses.single()).statuses.single()
        ).version
        val history = store.execute(HistoryBoundsModel.getUpdateHistory(added.key, fromVersion = added.version + 1uL))
        val event = assertIs<ChangeUpdate<HistoryBoundsModel>>(history.updates.single())
        assertEquals(version, event.version)
        assertEquals(listOf("kept"), event.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }.map { it.value })
        assertNull(history.nextCursor)
        val current = store.execute(HistoryBoundsModel.get(added.key)).values.single()
        assertEquals("initial", current.values[HistoryBoundsModel.ref { second }])
        val empty = store.execute(HistoryBoundsModel.getUpdateHistory(added.key, fromVersion = version + 1uL))
        assertTrue(empty.updates.isEmpty())
        assertNull(empty.nextCursor)
    }

    private suspend fun assertPages(
        expected: List<ULong>,
        first: UpdatesResponse<HistoryBoundsModel>,
        fetch: suspend (UpdateHistoryCursor) -> UpdatesResponse<HistoryBoundsModel>,
    ) {
        var page = first
        val versions = mutableListOf<ULong>()
        for (pageIndex in expected.indices) {
            assertTrue(page.updates.isNotEmpty())
            versions += page.updates.map { it.version }
            val cursor = page.nextCursor ?: break
            page = fetch(cursor)
        }
        assertEquals(expected, versions)
        assertNull(page.nextCursor)
    }

    private suspend fun IsDataStore.addRecord() = assertIs<AddSuccess<HistoryBoundsModel>>(
        execute(HistoryBoundsModel.add(HistoryBoundsModel.create { first with "initial"; second with "initial" })).statuses.single()
    )

    private suspend fun withStore(name: String, block: suspend (IsDataStore) -> Unit) {
        val store = createStore(name)
        try { block(store) } finally { store.close() }
    }
}

object HistoryBoundsModel : RootDataModel<HistoryBoundsModel>(
    minimumKeyScanByteRange = 0u,
    indexes = { listOf(Multiple(HistoryBoundsModel.second.ref(), HistoryBoundsModel.first.ref())) },
) {
    val first by string(1u)
    val second by string(2u)
    val uniqueLabel by string(3u, required = false, unique = true)
    val body by string(4u, required = false)
    val replayItems by list(5u, valueDefinition = StringDefinition(), required = false)
}

val historyBoundsModels = mapOf(1u to HistoryBoundsModel)
