package maryk.datastore.test

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.extensions.bytes.toULong
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Order
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.values.Values
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.backupState
import maryk.datastore.shared.restoreState
import maryk.datastore.shared.updates.FlowUpdate
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.UpdateListener
import maryk.datastore.shared.updates.UpdateListenerForGet
import maryk.datastore.shared.updates.UpdateListenerForScan
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.lib.extensions.compare.compareTo
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

object LaggedSnapshotRecord : RootDataModel<LaggedSnapshotRecord>(
    indexes = { listOf(LaggedSnapshotRecord.rank.ref()) }, minimumKeyScanByteRange = 0u,
) {
    val enabled by string(1u)
    val items by list(2u, valueDefinition = StringDefinition())
    val rank by string(3u)
}

enum class LaggedSnapshotQuery { Get, Table, Index }
enum class LaggedSnapshotScenario {
    Enter, Reincarnate, OpenAfterReuse, ReplaceWhileVisible, ExitAndReturn, RefillExisting, RefillPendingAdd, AddThenChange,
    ReplacementArrivesBeforeDelete,
}

/** An accepted replay that only advances the row revision still updates a live view. */
suspend fun assertLiveReplayWatermark(store: IsDataStore, listenerStore: IsDataStore = store) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        val key = model.key(ByteArray(model.Meta.keyByteSize) { 8 })
        val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
            enabled with "yes"
            rank with "stable"
            items with listOf("initial")
        })).statuses.single())
        val request = model.get(key)
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(2)
        val collector = launch { listenerStore.executeFlow(request).collect(events::send) }
        try {
            val initial = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(
                withTimeout(5.seconds) { events.receive() },
            ).values
            val replayed = added.version + 1uL
            store.processUpdate(UpdateResponse(model, ChangeUpdate(
                key, replayed, 0, listOf(Change(model.ref { rank } with "stable")),
            )))
            val primary = store.execute(request).values
            assertEquals(initial.single().values, primary.single().values)
            assertEquals(replayed, primary.single().lastVersion)
            val notice = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(withTimeout(5.seconds) { events.receive() })
            assertEquals(emptyList(), notice.changes)
            assertEquals(primary, processUpdateResponse(notice, initial))
        } finally {
            collector.cancelAndJoin()
            events.cancel()
            store.execute(model.delete(key, hardDelete = true))
        }
    }

/** Repeated get keys are independent result occurrences in their requested positions. */
suspend fun assertRepeatedGetOccurrences(store: IsDataStore, filtered: Boolean, projected: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val subject = key(1)
        val other = key(2)
        val barrierKey = key(3)
        val initiallyAbsent = key(4)
        fun values(item: String) = model.create {
            enabled with "yes"
            items with listOf(item)
            rank with item
        }
        suspend fun add(key: Key<LaggedSnapshotRecord>, item: String): Update.Addition<LaggedSnapshotRecord> {
            val row = values(item)
            val result = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to row)).statuses.single())
            return Update.Addition(model, key, result.version, row)
        }
        val firstAddition = add(subject, "subject")
        add(other, "other")
        add(barrierKey, "barrier")
        val where = Equals(model.ref { enabled } with "yes").takeIf { filtered }
        val select = model.graph { listOf(items) }.takeIf { projected }
        val request = model.get(subject, other, subject, barrierKey, subject, initiallyAbsent, where = where, select = select)
        val fullRequest = model.get(subject, other, subject, barrierKey, subject, initiallyAbsent, where = where)
        if (projected) {
            val projectedRequests = listOf(request, model.scan(where = where, select = select),
                model.scan(where = where, select = select, order = model.rank.ref().ascending()))
            for ((number, projectedRequest) in projectedRequests.withIndex()) {
                var projectedCache = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
                var barrierVersion: ULong? = null
                withTimeout(10.seconds) {
                    store.executeFlow(projectedRequest).first { event ->
                        projectedCache = processUpdateResponse(event, projectedCache)
                        if (event is InitialValuesUpdate) {
                            assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(subject.change(
                                Change(model.ref { rank } with "unselected edit $number"),
                            ))).statuses.single())
                            barrierVersion = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(barrierKey.change(
                                ListChange(model.ref { items }.change(addValuesToEnd = listOf("revision barrier"))),
                            ))).statuses.single()).version
                            false
                        } else event.version == barrierVersion
                    }
                }
                assertEquals(store.execute(projectedRequest).values, projectedCache,
                    "An unselected edit must advance every occurrence's cached revision")
            }
        }
        val listener = UpdateListenerForGet(request, store.execute(fullRequest))
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        suspend fun change(key: Key<LaggedSnapshotRecord>, vararg changes: IsChange): Update.Change<LaggedSnapshotRecord> {
            val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key.change(*changes))).statuses.single())
            return Update.Change(model, key, result.version, changes.toList() + result.changes.orEmpty())
        }
        fun append(item: String) = ListChange(model.ref { items }.change(addValuesToEnd = listOf(item)))
        try {
            var image = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() }).values
            assertEquals(listOf(subject, other, subject, barrierKey, subject), image.map { it.key })
            suspend fun assertCurrent() {
                val barrier = change(barrierKey, append("barrier"))
                listener.process(barrier, store)
                withTimeout(10.seconds) {
                    do {
                        val event = events.receive()
                        image = processUpdateResponse(event, image)
                    } while (event.version != barrier.version)
                }
                val expected = store.execute(fullRequest).values.map { it.copy(values = it.values.filterWithSelect(select)) }
                assertEquals(expected.map { it.key }, listener.matchingKeys.value)
                assertEquals(expected, image, "filtered=$filtered/projected=$projected/history=${store.keepAllVersions}")
            }
            listener.process(change(subject, append("changed")), store)
            assertCurrent()
            listener.process(change(subject, ObjectSoftDeleteChange(true)), store)
            assertCurrent()
            listener.process(change(subject, ObjectSoftDeleteChange(false)), store)
            assertCurrent()
            if (filtered) {
                listener.process(change(subject, Change(model.ref { enabled } with "no")), store)
                assertCurrent()
                listener.process(change(subject, Change(model.ref { enabled } with "yes")), store)
                assertCurrent()
            }
            val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(subject, hardDelete = true)).statuses.single())
            listener.process(Update.Deletion(model, subject, deletion.version, true), store)
            assertCurrent()
            listener.process(firstAddition, store)
            assertCurrent()

            val neverDelivered = add(initiallyAbsent, "never delivered")
            val absentDeletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
                store.execute(model.delete(initiallyAbsent, hardDelete = true)).statuses.single(),
            )
            listener.process(Update.Deletion(model, initiallyAbsent, absentDeletion.version, true), store)
            listener.process(neverDelivered, store)
            assertCurrent()

            val recreated = values("recreated")
            val addition = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(subject to recreated)).statuses.single())
            listener.process(Update.Addition(model, subject, addition.version, recreated), store)
            assertCurrent()
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
        }
    }

/** A refill of the removed key still has to publish every intervening edit. */
suspend fun assertSameKeyRefillPreservesChanges(
    store: IsDataStore,
    indexed: Boolean,
    historyOrder: Boolean,
    projected: Boolean,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = LaggedSnapshotRecord
    val key = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = 1 })
    assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
        enabled with "yes"
        items with listOf("first")
        rank with "candidate"
    })).statuses.single())
    val select = model.graph { listOf(items) }.takeIf { projected }
    val listener = if (historyOrder) {
        val request = model.scanUpdates(limit = 1u, select = select)
        UpdateListenerForScan(request, model.createScanRange(null, null), store.execute(model.scanUpdates(limit = 1u)))
    } else {
        val order = model.ref { rank }.ascending().takeIf { indexed }
        val request = model.scan(limit = 1u, select = select, order = order, allowTableScan = true)
        UpdateListenerForScan(request, model.createScanRange(null, null),
            store.execute(model.scan(limit = 1u, order = order, allowTableScan = true)))
    }
    fun append(value: String) = ListChange(model.ref { items }.change(addValuesToEnd = listOf(value)))
    suspend fun change(vararg changes: IsChange): Update.Change<LaggedSnapshotRecord> {
        val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key.change(*changes))).statuses.single())
        return Update.Change(model, key, result.version, changes.toList() + result.changes.orEmpty())
    }
    val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
    val collector = launch { listener.getFlow().collect { events.send(it) } }
    try {
        var image = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
        val queued = listOf(
            change(ObjectSoftDeleteChange(true), append("while-deleting")),
            change(ObjectSoftDeleteChange(false)),
            change(append("after-restore")),
        )
        for (update in queued) listener.process(update, store)
        val barrier = change(append("barrier"))
        listener.process(barrier, store)
        withTimeout(10.seconds) {
            do {
                val event = events.receive()
                image = processUpdateResponse(event, image)
            } while (event.version != barrier.version)
        }
        val expected = store.execute(model.get(key)).values.map { it.copy(values = it.values.filterWithSelect(select)) }
        assertEquals(expected, image, "Same-key refill indexed=$indexed historyOrder=$historyOrder projected=$projected history=${store.keepAllVersions}")
        assertEquals(listOf(key), listener.matchingKeys.value)
    } finally {
        collector.cancelAndJoin()
        listener.close()
        events.close()
    }
}

/** Read all snapshot rows, including point openings that carry retained deletions before the reset. */
private suspend fun Flow<IsUpdateResponse<LaggedSnapshotRecord>>.takeMaterializedOpening(
    requiresPointReset: Boolean,
): List<IsUpdateResponse<LaggedSnapshotRecord>> = withTimeout(10.seconds) {
    var expectedRows: Int? = null
    var resetSeen = !requiresPointReset
    var rows = 0
    transformWhile { update ->
        emit(update)
        when (update) {
            is OrderedKeysUpdate -> expectedRows = update.keys.size
            is InitialValuesUpdate -> {
                resetSeen = true
                rows = update.values.size
            }
            is AdditionUpdate -> if (resetSeen) rows++
            else -> Unit
        }
        !resetSeen || rows != expectedRows
    }.toList()
}

/** Commit several real writes before delivering their notifications to the listener. */
suspend fun assertLaggedSnapshotFlow(
    store: IsDataStore,
    query: LaggedSnapshotQuery,
    scenario: LaggedSnapshotScenario,
    projected: Boolean,
    updateOpening: Boolean = false,
) = assertLaggedSnapshotFlow(store, query, scenario, projected, updateOpening, expectGapOnOrderedReplacement = false)

suspend fun assertLaggedSnapshotFlow(
    store: IsDataStore,
    query: LaggedSnapshotQuery,
    scenario: LaggedSnapshotScenario,
    projected: Boolean,
    updateOpening: Boolean = false,
    expectGapOnOrderedReplacement: Boolean,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = LaggedSnapshotRecord
    fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
    val anchor = key(1)
    val subject = key(2)
    fun values(enabled: String, item: String, rank: String) = model.create {
        this.enabled with enabled
        items with listOf(item)
        this.rank with rank
    }
    suspend fun add(key: Key<LaggedSnapshotRecord>, values: Values<LaggedSnapshotRecord>): Update.Addition<LaggedSnapshotRecord> {
        val result = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to values)).statuses.single())
        return Update.Addition(model, key, result.version, values)
    }
    suspend fun change(key: Key<LaggedSnapshotRecord>, vararg changes: IsChange): Update.Change<LaggedSnapshotRecord> {
        val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key.change(*changes))).statuses.single())
        return Update.Change(model, key, result.version, changes.toList() + result.changes.orEmpty())
    }
    suspend fun remove(key: Key<LaggedSnapshotRecord>): Update.Deletion<LaggedSnapshotRecord> {
        val result = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(key, hardDelete = true)).statuses.single())
        return Update.Deletion(model, key, result.version, true)
    }
    fun append(item: String) = ListChange(model.ref { items }.change(addValuesToEnd = listOf(item)))
    fun enabled(value: String) = Change(model.ref { enabled } with value)
    val refill = scenario == LaggedSnapshotScenario.RefillExisting || scenario == LaggedSnapshotScenario.RefillPendingAdd
    require(!refill || query != LaggedSnapshotQuery.Get)
    val retiredEvents = if (scenario == LaggedSnapshotScenario.OpenAfterReuse) {
        listOf(add(subject, values("yes", "retired", "a")), change(subject, append("old edit")), remove(subject))
    } else emptyList()
    val replacesVisible = scenario == LaggedSnapshotScenario.ReplaceWhileVisible ||
        scenario == LaggedSnapshotScenario.ReplacementArrivesBeforeDelete
    val replacementLeavesWindow = replacesVisible && query == LaggedSnapshotQuery.Index && projected
    if (scenario == LaggedSnapshotScenario.OpenAfterReuse) {
        add(subject, values("yes", "replacement", "b"))
    } else if (replacesVisible) {
        if (replacementLeavesWindow) add(anchor, values("yes", "next ranked", "m"))
        add(subject, values("yes", "retired", "a"))
    } else if (refill) {
        add(anchor, values("yes", "anchor", "a"))
        if (scenario == LaggedSnapshotScenario.RefillExisting) add(subject, values("yes", "a", "b"))
    } else if (scenario != LaggedSnapshotScenario.AddThenChange) add(subject, values("no", "a", "b"))

    val select = model.graph { listOf(items) }.takeIf { projected }
    val enabledRef = model.ref { enabled }
    val rankRef = model.ref { rank }
    val where = Equals(enabledRef with "yes")
    val pointKeys = if (query == LaggedSnapshotQuery.Get && replacesVisible && projected) {
        arrayOf(subject, subject)
    } else arrayOf(subject)
    val resultLimit = if (query == LaggedSnapshotQuery.Get) pointKeys.size else 1
    suspend fun expected(): List<ValuesWithMetaData<LaggedSnapshotRecord>> {
        val keys = if (query == LaggedSnapshotQuery.Get) pointKeys else arrayOf(anchor, subject)
        val rows = store.execute(model.get(*keys, filterSoftDeleted = false)).values
            .filter { !it.isDeleted && it.values[enabledRef] == "yes" }
        val ordered = if (query == LaggedSnapshotQuery.Index) {
            rows.sortedWith(compareBy<ValuesWithMetaData<LaggedSnapshotRecord>> { it.values[rankRef] }.thenBy { it.key })
        } else rows
        return ordered.take(resultLimit).map { it.copy(values = it.values.filterWithSelect(select)) }
    }
    val listener: UpdateListener<LaggedSnapshotRecord, *>
    var openingCount = 1
    if (query == LaggedSnapshotQuery.Get) {
        listener = if (updateOpening) {
            val request = model.getUpdates(*pointKeys, where = where, select = select)
            val opening = store.executeFlow(request).takeMaterializedOpening(requiresPointReset = true)
            openingCount = opening.size
            UpdateListenerForGet(request, UpdatesResponse(model, opening))
        } else {
            val request = model.get(*pointKeys, where = where, select = select)
            UpdateListenerForGet(request, store.execute(model.get(*pointKeys, where = where)))
        }
    } else {
        val order = rankRef.ascending().takeIf { query == LaggedSnapshotQuery.Index }
        val range = model.createScanRange(where, null)
        listener = if (updateOpening) {
            val request = model.scanUpdates(where = where, select = select, order = order, limit = 1u, orderedKeys = emptyList())
            val opening = store.executeFlow(request).takeMaterializedOpening(requiresPointReset = false)
            openingCount = opening.size
            val fetchType = store.execute(request).dataFetchType
            UpdateListenerForScan(request, range, UpdatesResponse(model, opening, fetchType))
        } else {
            val request = model.scan(where = where, select = select, order = order, limit = 1u, allowTableScan = true)
            UpdateListenerForScan(request, range,
                store.execute(model.scan(where = where, order = order, limit = 1u, allowTableScan = true)))
        }
    }
    val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
    val collector = launch { listener.getFlow().collect { events.send(it) } }
    try {
        var image = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
        repeat(openingCount) {
            image = processUpdateResponse(withTimeout(10.seconds) { events.receive() }, image)
        }
        if (updateOpening) assertEquals(expected(), image, "$query/$scenario opening")
        val queued = mutableListOf<Update<LaggedSnapshotRecord>>()
        when (scenario) {
            LaggedSnapshotScenario.AddThenChange -> {
                queued += add(subject, values("yes", "a", "b"))
                queued += change(subject, append("b"))
            }
            LaggedSnapshotScenario.Enter -> {
                queued += change(subject, enabled("yes"))
                queued += change(subject, append("b"))
            }
            LaggedSnapshotScenario.Reincarnate -> {
                queued += change(subject, enabled("yes"))
                queued += remove(subject)
                queued += add(subject, values("yes", "new", "b"))
                queued += change(subject, append("b"))
            }
            LaggedSnapshotScenario.OpenAfterReuse -> queued += retiredEvents
            LaggedSnapshotScenario.ReplaceWhileVisible, LaggedSnapshotScenario.ReplacementArrivesBeforeDelete -> {
                queued += change(subject, append("retired append"))
                queued += remove(subject)
                queued += add(subject, values("yes", "replacement", "z"))
                queued += change(subject, append("replacement append"))
            }
            LaggedSnapshotScenario.ExitAndReturn -> {
                queued += change(subject, enabled("yes"))
                queued += change(subject, enabled("no"), append("b"))
            }
            LaggedSnapshotScenario.RefillExisting -> {
                queued += remove(anchor)
                queued += change(subject, append("b"))
            }
            LaggedSnapshotScenario.RefillPendingAdd -> {
                queued += remove(anchor)
                queued += add(subject, values("yes", "a", "b"))
                queued += change(subject, append("b"))
            }
        }
        if (replacesVisible) {
            if (scenario == LaggedSnapshotScenario.ReplacementArrivesBeforeDelete || expectGapOnOrderedReplacement) {
                val unproven = queued[if (scenario == LaggedSnapshotScenario.ReplacementArrivesBeforeDelete) 2 else 0]
                assertFailsWith<UpdateStreamGapException> { listener.process(unproven, store) }
                assertTrue(events.tryReceive().isFailure)
                listener.close()
                val reopenedEvents = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
                val reopened = launch(start = CoroutineStart.UNDISPATCHED) {
                    val order = rankRef.ascending().takeIf { query == LaggedSnapshotQuery.Index }
                    val flow = if (query == LaggedSnapshotQuery.Get) {
                        store.executeFlow(model.get(*pointKeys, where = where, select = select))
                    } else {
                        store.executeFlow(model.scan(where = where, select = select, order = order, limit = 1u, allowTableScan = true))
                    }
                    flow.collect(reopenedEvents::send)
                }
                try {
                    withTimeout(10.seconds) {
                        image = processUpdateResponse(reopenedEvents.receive(), emptyList())
                        assertEquals(expected(), image)
                        val target = if (replacementLeavesWindow) anchor else subject
                        repeat(2) {
                            val later = change(target, append("after reopening $it"))
                            repeat(resultLimit) { index ->
                                val event = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(reopenedEvents.receive())
                                assertEquals(later.version, event.version)
                                assertEquals(index, event.index)
                                image = processUpdateResponse(event, image)
                            }
                            assertEquals(expected(), image)
                        }
                    }
                } finally {
                    reopened.cancelAndJoin()
                    reopenedEvents.close()
                }
                return@withContext
            }
            listener.process(queued.removeFirst(), store)
            val deletion = assertIs<Update.Deletion<LaggedSnapshotRecord>>(queued.removeFirst())
            listener.process(deletion, store)
            listener.process(queued.removeFirst(), store)
            val removal = assertIs<RemovalUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(subject, removal.key)
            assertEquals(deletion.version, removal.version)
            assertEquals(HardDelete, removal.reason)
            image = processUpdateResponse(removal, image)
            repeat(resultLimit) { index ->
                val addition = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
                assertEquals(index, addition.insertionIndex)
                image = processUpdateResponse(addition, image)
            }
            assertEquals(expected(), image)
        }
        val coveredAppend = when (scenario) {
            LaggedSnapshotScenario.AddThenChange, LaggedSnapshotScenario.Enter,
            LaggedSnapshotScenario.Reincarnate, LaggedSnapshotScenario.RefillExisting,
            LaggedSnapshotScenario.RefillPendingAdd -> queued.removeLast()
            else -> null
        }
        for (update in queued) listener.process(update, store)
        if (scenario == LaggedSnapshotScenario.ExitAndReturn) listener.process(change(subject, enabled("yes")), store)
        // This later, non-idempotent delta is also a deterministic barrier for all queued output.
        val barrierKey = if (replacementLeavesWindow) anchor else subject
        val barrier = change(barrierKey, append("after-snapshot"))
        listener.process(barrier, store)
        withTimeout(10.seconds) {
            var barrierCount = 0
            do {
                val event = events.receive()
                if (scenario == LaggedSnapshotScenario.OpenAfterReuse) {
                    assertEquals(barrier.version, event.version, "$query replayed a retired lifetime")
                }
                image = processUpdateResponse(event, image)
                if (event.version == barrier.version) barrierCount++
            } while (barrierCount < resultLimit)
        }
        assertEquals(expected(), image, "$query/$scenario/projected=$projected/history=${store.keepAllVersions}")
        assertEquals(List(resultLimit) { barrierKey }, listener.matchingKeys.value)
        val delayed = when (scenario) {
            LaggedSnapshotScenario.Reincarnate -> queued.take(2)
            LaggedSnapshotScenario.OpenAfterReuse -> retiredEvents
            else -> emptyList()
        } + listOfNotNull(coveredAppend)
        if (delayed.isNotEmpty()) {
            for (update in delayed) {
                listener.process(update, store)
                assertEquals(listOf(subject), listener.matchingKeys.value)
            }
            val later = change(subject, append("after delayed notification"))
            listener.process(later, store)
            val event = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(later.version, event.version)
            assertEquals(expected(), processUpdateResponse(event, image))
        }
    } finally {
        collector.cancelAndJoin()
        listener.close()
        events.close()
        store.execute(model.delete(anchor, subject, hardDelete = true))
    }
}

/** Exercise full and projected rows across every supported listener access path. */
suspend fun assertLaggedSnapshotFlowMatrix(store: IsDataStore) =
    assertLaggedSnapshotFlowMatrix(store, indexDeltaStore = store)

/** The index-order cases can use a separate store that emits raw committed notices. */
suspend fun assertLaggedSnapshotFlowMatrix(store: IsDataStore, indexDeltaStore: IsDataStore) {
    for (departure in LocalDeparture.entries) assertLaggedLocalDeparture(store, departure)
    for (query in LaggedSnapshotQuery.entries) for (scenario in LaggedSnapshotScenario.entries) {
        if (query == LaggedSnapshotQuery.Get && scenario in listOf(
                LaggedSnapshotScenario.RefillExisting, LaggedSnapshotScenario.RefillPendingAdd)) continue
        for (projected in listOf(false, true)) assertLaggedSnapshotFlow(store, query, scenario, projected)
        if (scenario == LaggedSnapshotScenario.OpenAfterReuse) {
            assertLaggedSnapshotFlow(store, query, scenario, projected = true, updateOpening = true)
        }
    }
    for (projected in listOf(false, true)) for (leavesWindow in listOf(false, true)) {
        assertLaggedIndexSnapshotOrder(indexDeltaStore, projected, leavesWindow)
    }
    for (projected in listOf(false, true)) for (softDelete in listOf(false, true)) {
        assertVisibleIndexReadAheadUsesOneRevision(store, projected, softDelete)
    }
}

/** A live read-ahead must use the payload and deletion status of the observed revision. */
suspend fun assertVisibleIndexReadAheadUsesOneRevision(store: IsDataStore, projected: Boolean, softDelete: Boolean = false) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        val keys = (1..3).map { id -> model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() }) }
        val subject = keys[1]
        val rankRef = model.ref { rank }
        val select = model.graph { listOf(items) }.takeIf { projected }
        for ((key, label) in keys.zip(listOf("a", "b", "c"))) {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
                enabled with "yes"
                items with listOf(label)
                rank with label
            })).statuses.single())
        }
        val filter = Equals(model.ref { enabled } with "yes").takeIf { softDelete }
        val order = rankRef.ascending().takeUnless { softDelete }
        suspend fun expected(): List<ValuesWithMetaData<LaggedSnapshotRecord>> {
            val primary = store.execute(model.get(*keys.toTypedArray(), filterSoftDeleted = !softDelete, where = filter)).values
            val ordered = if (softDelete) primary.sortedBy { it.key }
                else primary.sortedWith(compareBy<ValuesWithMetaData<LaggedSnapshotRecord>> { it.values[rankRef] }.thenBy { it.key })
            return ordered.take(2).map { it.copy(values = it.values.filterWithSelect(select)) }
        }
        suspend fun write(vararg changes: IsChange): Update.Change<LaggedSnapshotRecord> {
            val status = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(
                store.execute(model.change(subject.change(*changes))).statuses.single(),
            )
            return Update.Change(model, subject, status.version, changes.toList() + status.changes.orEmpty())
        }
        fun append(item: String) = ListChange(model.ref { items }.change(addValuesToEnd = listOf(item)))
        val request = model.scan(order = order, where = filter, limit = 2u, select = select,
            filterSoftDeleted = !softDelete, allowTableScan = softDelete)
        val listener = UpdateListenerForScan(request, model.createScanRange(null, null),
            store.execute(model.scan(order = order, where = filter, limit = 2u,
                filterSoftDeleted = !softDelete, allowTableScan = softDelete)))
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        try {
            var image = processUpdateResponse(withTimeout(10.seconds) { events.receive() }, emptyList())
            val earlier: Update<LaggedSnapshotRecord>
            val later: Update.Change<LaggedSnapshotRecord>
            if (softDelete) {
                val deleted = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(subject)).statuses.single())
                earlier = Update.Deletion(model, subject, deleted.version, false)
                later = write(ObjectSoftDeleteChange(false), Change(rankRef with "0"), append("later"))
            } else {
                earlier = write(Change(rankRef with "z"), append("earlier"))
                later = write(Change(rankRef with "0"), append("later"))
            }
            listener.process(earlier, store)
            val first = withTimeout(10.seconds) { events.receive() }
            image = processUpdateResponse(first, image)
            if (first is RemovalUpdate) {
                val snapshot = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
                assertEquals(later.version, snapshot.version)
                image = processUpdateResponse(snapshot, image)
            }
            assertEquals(expected(), image)

            listener.process(later, store)
            val barrier = write(append("after snapshot"))
            listener.process(barrier, store)
            val change = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(barrier.version, change.version)
            assertEquals(expected(), processUpdateResponse(change, image))
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(*keys.toTypedArray(), hardDelete = true))
        }
    }

/** An old index delta cannot determine the position of a newer fetched snapshot. */
suspend fun assertLaggedIndexSnapshotOrder(store: IsDataStore, projected: Boolean, leavesWindow: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val anchor = key(1)
        val tail = key(2)
        val candidate = key(3)
        for ((key, rank) in listOf(anchor to "m", tail to "n", candidate to "z")) {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
                enabled with "yes"
                items with listOf(rank)
                this.rank with rank
            })).statuses.single())
        }
        val select = model.graph { listOf(items) }.takeIf { projected }
        val request = model.scan(order = model.ref { rank }.ascending(), limit = 2u, select = select)
        val listener = UpdateListenerForScan(request, model.createScanRange(null, null),
            store.execute(model.scan(order = model.ref { rank }.ascending(), limit = 2u)))
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        // Capture committed notifications: ChangeSuccess need not contain generated index deltas.
        val committedChanges = Channel<Update.Change<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val notificationCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            assertIs<AbstractDataStore>(store).updateSharedFlow.collect { action ->
                val update = (action as? FlowUpdate)?.update ?: return@collect
                if (update is Update.Change<*> && update.dataModel == model) {
                    @Suppress("UNCHECKED_CAST")
                    committedChanges.send(update as Update.Change<LaggedSnapshotRecord>)
                }
            }
        }
        suspend fun change(key: Key<LaggedSnapshotRecord>, change: IsChange): Update.Change<LaggedSnapshotRecord> {
            val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key.change(change))).statuses.single())
            return withTimeout(10.seconds) { committedChanges.receive() }.also {
                assertEquals(key, it.key)
                assertEquals(result.version, it.version)
            }
        }
        try {
            var image = processUpdateResponse(withTimeout(10.seconds) { events.receive() }, emptyList())
            val queued = listOf(
                change(candidate, Change(model.ref { rank } with "a")),
                change(candidate, Change(model.ref { rank } with if (leavesWindow) "zz" else "l")),
                change(tail, Change(model.ref { rank } with "b")),
            )
            for (update in queued) listener.process(update, store)
            assertEquals(store.execute(request).values.map { it.key }, listener.matchingKeys.value,
                "Delayed indexed snapshot leavesWindow=$leavesWindow projected=$projected")
            val barrier = change(tail, ListChange(model.ref { items }.change(addValuesToEnd = listOf("after-snapshot"))))
            listener.process(barrier, store)
            withTimeout(10.seconds) {
                do {
                    val event = events.receive()
                    image = processUpdateResponse(event, image)
                } while (event.version != barrier.version)
            }
            val current = store.execute(model.scan(order = model.ref { rank }.ascending(), limit = 2u)).values
                .map { it.copy(values = it.values.filterWithSelect(select)) }
            assertEquals(current, image,
                "Delayed indexed values/metadata leavesWindow=$leavesWindow projected=$projected")
        } finally {
            notificationCollector.cancelAndJoin()
            committedChanges.close()
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(anchor, tail, candidate, hardDelete = true))
        }
    }

/** Snapshot versions also determine newest-first membership, independently of delivery order. */
suspend fun assertLaggedUpdateHistorySnapshotOrder(store: IsDataStore, projected: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val anchor = key(1)
        val newer = key(2)
        val older = key(3)
        val secondAnchor = key(4)
        for ((key, enabled) in listOf(anchor to "yes", secondAnchor to "yes", newer to "no", older to "no")) {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to model.create {
                this.enabled with enabled
                items with listOf("initial")
                rank with "rank"
            })).statuses.single())
        }
        // The newest initial revision changes an unselected field. Sorting metadata must still use it.
        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
            anchor.change(Change(model.ref { rank } with "unselected latest revision")),
        )).statuses.single())
        val where = Equals(model.ref { enabled } with "yes")
        val select = model.graph { listOf(items) }.takeIf { projected }
        val request = model.scanUpdates(where = where, limit = 2u, select = select)
        val initial = store.execute(request)
        assertIs<FetchByUpdateHistoryIndex>(initial.dataFetchType)
        val ordered = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(initial.updates.first())
        val sortingKeys = assertNotNull(ordered.sortingKeys)
        assertEquals(ordered.keys.size, sortingKeys.size)
        val initialRows = store.execute(model.get(*ordered.keys.toTypedArray())).values.associateBy { it.key }
        ordered.keys.forEachIndexed { index, key ->
            assertEquals(8, sortingKeys[index].bytes.size)
            assertEquals(initialRows.getValue(key).lastVersion, sortingKeys[index].bytes.toULong(),
                "Initial history revision must include unselected changes")
        }
        val listener = UpdateListenerForScan(request, model.createScanRange(where, null), initial)
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        suspend fun change(key: Key<LaggedSnapshotRecord>, change: IsChange): Update.Change<LaggedSnapshotRecord> {
            val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key.change(change))).statuses.single())
            return Update.Change(model, key, result.version, listOf(change) + result.changes.orEmpty())
        }
        try {
            val keys = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() }).keys
            var image = store.execute(model.get(*keys.toTypedArray())).values
                .map { it.copy(values = it.values.filterWithSelect(select)) }
            val queued = listOf(
                change(newer, Change(model.ref { enabled } with "yes")),
                change(older, Change(model.ref { enabled } with "yes")),
                change(newer, ListChange(model.ref { items }.change(addValuesToEnd = listOf("newer")))),
            )
            for (update in queued) listener.process(update, store)
            val expectedKeys = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(store.execute(request).updates.first()).keys
            assertEquals(listOf(newer, older), expectedKeys)
            assertEquals(expectedKeys, listener.matchingKeys.value, "Snapshots must be ordered by represented revision")
            val barrier = change(newer, ListChange(model.ref { items }.change(addValuesToEnd = listOf("after-snapshot"))))
            listener.process(barrier, store)
            withTimeout(10.seconds) {
                do {
                    val event = events.receive()
                    image = processUpdateResponse(event, image)
                } while (event.version != barrier.version)
            }
            val currentByKey = store.execute(model.get(*expectedKeys.toTypedArray())).values.associateBy { it.key }
            val expected = expectedKeys.map { currentByKey.getValue(it).let { row -> row.copy(values = row.values.filterWithSelect(select)) } }
            assertEquals(expected, image, "Newest-first full row snapshots projected=$projected")
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(anchor, secondAnchor, newer, older, hardDelete = true))
        }
    }

/** A chronological history response can contain an old creation before its complete current snapshot. */
suspend fun assertUpdateHistoryRefillUsesCurrentSnapshot(store: IsDataStore, projected: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val candidate = key(1)
        val anchor = key(2)
        assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(candidate to model.create {
            enabled with "yes"
            items with listOf("first")
            rank with "candidate"
        })).statuses.single())
        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(candidate.change(
            ListChange(model.ref { items }.change(addValuesToEnd = listOf("second"))),
        ))).statuses.single())
        assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(anchor to model.create {
            enabled with "yes"
            items with listOf("anchor")
            rank with "anchor"
        })).statuses.single())
        val select = model.graph { listOf(items) }.takeIf { projected }
        val request = model.scanUpdates(limit = 1u, select = select)
        val listener = UpdateListenerForScan(request, model.createScanRange(null, null), store.execute(request))
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        try {
            assertEquals(listOf(anchor), assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(
                withTimeout(10.seconds) { events.receive() },
            ).keys)
            val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(anchor, hardDelete = true)).statuses.single())
            listener.process(Update.Deletion(model, anchor, deletion.version, true), store)
            assertEquals(anchor, assertIs<RemovalUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() }).key)
            val addition = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() })
            val expected = store.execute(model.get(candidate)).values.single().let { it.copy(values = it.values.filterWithSelect(select)) }
            assertEquals(listOf(expected), processUpdateResponse(addition, emptyList()),
                "Refill must use current values and their actual metadata, projected=$projected")
            assertEquals(listOf(candidate), listener.matchingKeys.value)
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(anchor, candidate, hardDelete = true))
        }
    }

/** Read-ahead can refill with a row before the surviving window, including a queued addition. */
suspend fun assertLaggedRefillPosition(store: IsDataStore, indexed: Boolean, projected: Boolean) {
    assertLaggedRefillPositionForRequest(store, indexed, projected, scanUpdates = !indexed)
    if (!indexed) assertLaggedRefillPositionForRequest(store, indexed = false, projected = projected, scanUpdates = false)
}

private suspend fun assertLaggedRefillPositionForRequest(
    store: IsDataStore, indexed: Boolean, projected: Boolean, scanUpdates: Boolean,
) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val candidate = key(1)
        val anchor = key(2)
        val tail = key(3)
        val fallback = key(4)
        fun values(rank: String) = model.create {
            enabled with "yes"
            items with listOf(rank)
            this.rank with rank
        }
        store.execute(model.add(anchor to values("m"), tail to values("n"))).statuses.forEach {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(it)
        }
        if (indexed) assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(candidate to values("z"))).statuses.single())
        if (!indexed && !scanUpdates) {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(fallback to values("z"))).statuses.single())
        }
        val select = model.graph { listOf(items) }.takeIf { projected }
        val order = if (indexed) model.ref { rank }.ascending() else Order.ascending
        val listener: UpdateListener<LaggedSnapshotRecord, *>
        val initialEventCount: Int
        if (!scanUpdates) {
            val request = model.scan(order = order, limit = 2u, select = select)
            listener = UpdateListenerForScan(request, model.createScanRange(null, null),
                store.execute(model.scan(order = order, limit = 2u)))
            initialEventCount = 1
        } else {
            val request = model.scanUpdates(order = order, limit = 2u, select = select)
            val response = store.execute(request)
            listener = UpdateListenerForScan(request, model.createScanRange(null, null), response)
            initialEventCount = response.updates.size
        }
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect { events.send(it) } }
        try {
            var image = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
            repeat(initialEventCount) {
                image = processUpdateResponse(withTimeout(10.seconds) { events.receive() }, image)
            }
            val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(anchor, hardDelete = true)).statuses.single())
            val pending: Update<LaggedSnapshotRecord> = if (indexed) {
                val change = Change(model.ref { rank } with "a")
                val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(candidate.change(change))).statuses.single())
                Update.Change(model, candidate, result.version, listOf(change) + result.changes.orEmpty())
            } else {
                val value = values("a")
                val result = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(candidate to value)).statuses.single())
                Update.Addition(model, candidate, result.version, value)
            }
            listener.process(Update.Deletion(model, anchor, deletion.version, true), store)
            image = processUpdateResponse(assertIs<RemovalUpdate<LaggedSnapshotRecord>>(
                withTimeout(10.seconds) { events.receive() },
            ), image)
            image = processUpdateResponse(assertIs<AdditionUpdate<LaggedSnapshotRecord>>(
                withTimeout(10.seconds) { events.receive() },
            ), image)
            val refillExpected = store.execute(model.get(candidate, tail)).values
                .map { it.copy(values = it.values.filterWithSelect(select)) }
            assertEquals(refillExpected, image, "Refill snapshot before the queued notice, indexed=$indexed scanUpdates=$scanUpdates")
            listener.process(pending, store)
            assertEquals(listOf(candidate, tail), listener.matchingKeys.value,
                "Refill position indexed=$indexed projected=$projected")
            val append = ListChange(model.ref { items }.change(addValuesToEnd = listOf("after-refill")))
            val barrier = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(tail.change(append))).statuses.single())
            listener.process(Update.Change(model, tail, barrier.version, listOf(append) + barrier.changes.orEmpty()), store)
            withTimeout(10.seconds) {
                do {
                    val event = events.receive()
                    image = processUpdateResponse(event, image)
                } while (event.version != barrier.version)
            }
            val expected = store.execute(model.scan(order = order, limit = 2u, allowTableScan = true)).values
                .map { it.copy(values = it.values.filterWithSelect(select)) }
            assertEquals(expected, image, "Refill image indexed=$indexed projected=$projected history=${store.keepAllVersions}")
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(candidate, anchor, tail, fallback, hardDelete = true))
        }
    }

/** Batch members share one revision, so their input order cannot define history-window ties. */
suspend fun assertUpdateHistoryRevisionTies(
    store: IsDataStore,
    descendingInput: Boolean,
    projected: Boolean,
    limit: UInt,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = LaggedSnapshotRecord
    fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
    val ids = if (descendingInput) listOf(3, 2, 1) else listOf(1, 2, 3)
    val select = model.graph { listOf(items) }.takeIf { projected }
    val request = model.scanUpdates(limit = limit, select = select)
    val listener = UpdateListenerForScan(request, model.createScanRange(null, null), store.execute(request))
    val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
    val collector = launch { listener.getFlow().collect { events.send(it) } }
    try {
        assertEquals(emptyList(), assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(
            withTimeout(10.seconds) { events.receive() },
        ).keys)
        val inputs = ids.map { id -> key(id) to model.create {
            enabled with "yes"
            items with listOf("row$id")
            rank with "row$id"
        } }
        val added = store.execute(model.add(*inputs.toTypedArray())).statuses.map { assertIs<AddSuccess<LaggedSnapshotRecord>>(it) }
        assertEquals(1, added.map { it.version }.distinct().size)
        for ((index, result) in added.withIndex()) {
            listener.process(Update.Addition(model, result.key, result.version, inputs[index].second), store)
        }
        val expectedKeys = listOf(key(3), key(2), key(1)).take(limit.toInt())
        assertEquals(expectedKeys, assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(store.execute(request).updates.first()).keys,
            "Batch additions use descending key ties, descendingInput=$descendingInput")
        assertEquals(expectedKeys, listener.matchingKeys.value)

        val append = ListChange(model.ref { items }.change(addValuesToEnd = listOf("tied-change")))
        val changed = store.execute(model.change(*ids.map { key(it).change(append) }.toTypedArray())).statuses
            .map { assertIs<ChangeSuccess<LaggedSnapshotRecord>>(it) }
        assertEquals(1, changed.map { it.version }.distinct().size)
        for ((index, result) in changed.withIndex()) {
            listener.process(Update.Change(model, key(ids[index]), result.version, listOf(append) + result.changes.orEmpty()), store)
        }
        assertEquals(expectedKeys, assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(store.execute(request).updates.first()).keys,
            "Batch changes use descending key ties, descendingInput=$descendingInput")
        assertEquals(expectedKeys, listener.matchingKeys.value)
        val barrierChange = ListChange(model.ref { items }.change(addValuesToEnd = listOf("after-ties")))
        val barrier = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(key(3).change(barrierChange))).statuses.single())
        listener.process(Update.Change(model, key(3), barrier.version, listOf(barrierChange) + barrier.changes.orEmpty()), store)
        var image = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
        withTimeout(10.seconds) {
            do {
                val event = events.receive()
                image = processUpdateResponse(event, image)
            } while (event.version != barrier.version)
        }
        val currentByKey = store.execute(model.get(*expectedKeys.toTypedArray())).values.associateBy { it.key }
        val expected = expectedKeys.map { currentByKey.getValue(it).let { row -> row.copy(values = row.values.filterWithSelect(select)) } }
        assertEquals(expected, image, "Batch history image descendingInput=$descendingInput projected=$projected limit=$limit")
    } finally {
        collector.cancelAndJoin()
        listener.close()
        events.close()
        store.execute(model.delete(key(1), key(2), key(3), hardDelete = true))
    }
}

/** Both positional replay and the resulting row revisions must agree with a primary scan. */
suspend fun assertOrderedReconnectMatchesPrimary(store: IsDataStore) {
    val model = LaggedSnapshotRecord
    val keys = store.execute(model.add(*listOf("a", "b", "c", "d", "e").map { rank ->
        model.create {
            enabled with "yes"
            items with listOf(rank, "stale")
            this.rank with rank
        }
    }.toTypedArray())).statuses.map { assertIs<AddSuccess<LaggedSnapshotRecord>>(it).key }
    val rowIds = keys.withIndex().associate { (index, key) -> key to index }
    val order = model.ref { rank }.ascending()
    val select = model.graph { listOf(items) }
    val query = model.scan(order = order, select = select, limit = 4u)
    val cache = store.execute(query).values.filter { it.key != keys[2] }
    val fromVersion = cache.maxOf { it.lastVersion } + 1uL
    for ((index, rank) in listOf(0 to "f", 1 to "z", 3 to "0")) {
        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(keys[index].change(
            Change(model.ref { this.rank } with rank, model.ref { items } with listOf(rank)),
        ))).statuses.single())
    }
    val primary = store.execute(model.scan(order = Order.ascending, limit = 5u, allowTableScan = true)).values
    val expected = primary
        .sortedBy { it.values { rank } }
        .take(4)
        .map { it.copy(values = it.values.filterWithSelect(select)) }
    assertEquals(listOf(keys[3], keys[2], keys[4], keys[0]), expected.map { it.key })
    suspend fun reconnect(
        cached: List<ValuesWithMetaData<LaggedSnapshotRecord>>,
        from: ULong,
        expectedRows: List<ValuesWithMetaData<LaggedSnapshotRecord>> = expected,
        defaultOrder: Boolean = false,
        leanPrefixes: List<List<Int>>? = null,
    ) {
        val stream = store.executeFlow(model.scanUpdates(
            order = order.takeUnless { defaultOrder }, select = select, limit = expectedRows.size.toUInt(),
            fromVersion = from, orderedKeys = cached.map { it.key },
        ))
        // Each declared row leaves or refreshes, then the final snapshots arrive.
        var replayed = cached
        var received = 0
        val rowImages = if (leanPrefixes == null) emptyMap() else buildMap {
            for (row in cached) put(rowIds.getValue(row.key) * 2, row)
            for (row in expectedRows) put(rowIds.getValue(row.key) * 2 + 1, row)
        }
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(10.seconds) {
                val checkpoint = maxOf(expectedRows.maxOf { it.lastVersion }, if (from == 0uL) 0uL else from - 1uL)
                stream.take(1 + cached.size + expectedRows.size).collect { event ->
                    assertEquals(checkpoint, event.version)
                    replayed = processUpdateResponse(event, replayed)
                    leanPrefixes?.let {
                        assertEquals(it[received].map(rowImages::getValue), replayed, "Replay prefix ${received + 1}")
                    }
                    received++
                }
            }
        }
        leanPrefixes?.let { assertEquals(it.size, received, "Complete Lean event trace") }
        assertEquals(expectedRows, replayed)
    }
    reconnect(cache, fromVersion, leanPrefixes = leanOrderedReconnectPrefixes[0])
    // This is the empty declaration Remote sends when it restarts ordered replay.
    val afterLatest = expected.maxOf { it.lastVersion } + 1uL
    reconnect(emptyList(), afterLatest, leanPrefixes = leanOrderedReconnectPrefixes[1])
    val tableOrder = primary.take(4).map { it.copy(values = it.values.filterWithSelect(select)) }
    reconnect(emptyList(), afterLatest, tableOrder, defaultOrder = true)
    // Surviving keys alone do not establish their relative order in a partial cache.
    reconnect(listOf(expected[2], expected[0]), afterLatest, leanPrefixes = leanOrderedReconnectPrefixes[2])
    reconnect(listOf(expected[2], expected[0]), 0uL)
    if (store.keepUpdateHistoryIndex) {
        val newest = primary.sortedWith { a, b ->
            val versionOrder = b.lastVersion.compareTo(a.lastVersion)
            if (versionOrder != 0) versionOrder else b.key.bytes compareTo a.key.bytes
        }.take(4).map { it.copy(values = it.values.filterWithSelect(select)) }
        reconnect(emptyList(), 0uL, newest, defaultOrder = true)
        reconnect(listOf(expected[2], expected[0]), 0uL, newest, defaultOrder = true)
    }

    val tableQuery = model.scan(order = Order.ascending, limit = 2u, allowTableScan = true)
    val beforeDelete = store.execute(tableQuery).values
    val deletedKey = beforeDelete.first().key
    val deleted = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
        store.execute(model.delete(deletedKey, hardDelete = true)).statuses.single(),
    )
    val enteringKey = store.execute(tableQuery).values.last().key
    val entering = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(enteringKey.change(
        Change(model.ref { items } with listOf("refilled")),
    ))).statuses.single())
    val afterDelete = store.execute(tableQuery).values
    var replayed = beforeDelete
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            var eventIndex = 0
            store.executeFlow(model.scanUpdates(
                order = Order.ascending, limit = 2u, fromVersion = beforeDelete.maxOf { it.lastVersion } + 1uL,
                orderedKeys = beforeDelete.map { it.key },
            )).take(2 + beforeDelete.size + afterDelete.size).collect { event ->
                when (eventIndex++) {
                    0 -> assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(event).let {
                        assertEquals(afterDelete.map { it.key }, it.keys)
                        assertEquals(entering.version, it.version)
                    }
                    1 -> assertEquals(RemovalUpdate(deletedKey, deleted.version, HardDelete), event)
                }
                replayed = processUpdateResponse(event, replayed)
            }
        }
    }
    assertEquals(afterDelete, replayed)

    // A live deletion also needs a refill when its tombstone occupies the finite chronological window.
    val liveFrom = afterDelete.maxOf { it.lastVersion } + 1uL
    val liveRequest = model.scanUpdates(order = Order.ascending, limit = 2u, fromVersion = liveFrom,
        select = select, orderedKeys = emptyList())
    var liveCache = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
    var deletedAt: ULong? = null
    var barrierVersion: ULong? = null
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            store.executeFlow(liveRequest).first { event ->
                liveCache = processUpdateResponse(event, liveCache)
                if (event is AdditionUpdate && liveCache.size == 2 && deletedAt == null) {
                    deletedAt = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(
                        model.delete(afterDelete.first().key, hardDelete = true),
                    ).statuses.single()).version
                }
                if (event is RemovalUpdate && event.version == deletedAt) {
                    assertEquals(HardDelete, event.reason)
                    val survivor = afterDelete.last().key
                    barrierVersion = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(survivor.change(
                        ListChange(model.ref { items }.change(addValuesToEnd = listOf("after live refill"))),
                    ))).statuses.single()).version
                }
                event is ChangeUpdate && event.version == barrierVersion
            }
        }
    }
    val expectedRefill = store.execute(tableQuery).values.map { it.copy(values = it.values.filterWithSelect(select)) }
    assertEquals(expectedRefill, liveCache, "The chronological tombstone must leave the live refill slot available")
}

/** A store recovered from an older state backup can exclude a client's newer lifetime. */
suspend fun assertOrderedReconnectAfterOlderRestore(source: IsDataStore, recovered: IsDataStore) {
    val model = LaggedSnapshotRecord
    fun row(label: String) = model.create { enabled with "yes"; rank with label; items with listOf(label) }
    val key = assertIs<AddSuccess<LaggedSnapshotRecord>>(source.execute(model.add(row("old"))).statuses.single()).key
    val survivor = assertIs<AddSuccess<LaggedSnapshotRecord>>(source.execute(model.add(row("survivor"))).statuses.single()).key
    val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(source.execute(model.delete(key)).statuses.single()).version
    val archive = SerializedStateBackup(source)
    source.backupState(archive)
    assertIs<DeleteSuccess<LaggedSnapshotRecord>>(source.execute(model.delete(key, hardDelete = true)).statuses.single())
    assertIs<AddSuccess<LaggedSnapshotRecord>>(source.execute(model.add(key to row("later"))).statuses.single())

    val order = model.ref { rank }.ascending()
    val scan = model.scan(order = order)
    val cache = source.execute(scan).values
    assertEquals(listOf(key, survivor), cache.map { it.key })
    val stale = cache.first()
    assertTrue(stale.firstVersion > deletion)

    assertEquals(2uL, recovered.restoreState(archive).records)
    val primary = recovered.execute(scan).values
    assertEquals(listOf(survivor), primary.map { it.key })
    val request = model.scanUpdates(order = order, fromVersion = 0uL, orderedKeys = cache.map { it.key })
    assertEquals(primary, processUpdateResponse(recovered.execute(request), cache))

    val events = mutableListOf<IsUpdateResponse<LaggedSnapshotRecord>>()
    withContext(Dispatchers.Default) {
        withTimeout(10.seconds) {
            recovered.executeFlow(request).first { event ->
                events += event
                event is AdditionUpdate
            }
        }
    }
    assertEquals(primary.map { it.key }, assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(events.first()).keys)
    assertEquals(listOf<IsUpdateResponse<LaggedSnapshotRecord>>(
        RemovalUpdate(key, deletion, SoftDelete),
        RemovalUpdate(survivor, deletion, NotInRange),
        RemovalUpdate(key, deletion, NotInRange),
    ), events.subList(1, events.lastIndex))
    assertEquals(listOf(cache, cache, listOf(stale), emptyList(), primary),
        events.runningFold(cache) { current, event -> processUpdateResponse(event, current) }.drop(1))
}

/** A state import can install a different lifetime with the same source revisions. */
suspend fun assertOrderedReconnectAfterSameRevisionRestore(
    store: IsDataStore,
    compactor: ReplicationTombstoneCompactor = assertIs<ReplicationTombstoneCompactor>(store),
    listenerStore: IsDataStore = store,
) {
    val model = LaggedSnapshotRecord
    val key = model.key(ByteArray(model.Meta.keyByteSize) { 7 })
    val revision = 10uL
    val creation = 8uL
    val archiveTarget = assertIs<StateBackupDataStore>(store)
    suspend fun importState(item: String) {
        val record = ValuesWithMetaData(key = key, firstVersion = creation, lastVersion = revision, isDeleted = false,
            values = model.create { enabled with "yes"; rank with "one"; items with listOf(item) })
        @Suppress("UNCHECKED_CAST")
        archiveTarget.restoreStateVersion(model, listOf(record as ValuesWithMetaData<IsRootDataModel>), emptyMap())
    }
    var restoredCache = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            listenerStore.executeFlow(model.get(key)).take(2).collect { event ->
                restoredCache = processUpdateResponse(event, restoredCache)
                if (event is InitialValuesUpdate) importState("old lifetime")
            }
        }
    }
    val declared = store.execute(model.get(key)).values
    assertEquals(declared, restoredCache, "A restored live addition must retain the original creation revision")
    assertEquals(creation, declared.single().firstVersion)
    val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
        store.execute(model.delete(key, hardDelete = true)).statuses.single(),
    ).version
    compactor.compactReplicationTombstones(deletion)
    importState("replacement lifetime")
    val primary = store.execute(model.get(key)).values
    assertEquals(listOf("replacement lifetime"), primary.single().values { items })
    assertEquals(declared.single().firstVersion, primary.single().firstVersion)
    assertEquals(declared.single().lastVersion, primary.single().lastVersion)
    val request = model.scanUpdates(
        order = model.ref { rank }.ascending(), orderedKeys = listOf(key), fromVersion = revision + 1uL,
    )
    val finite = store.execute(request)
    val header = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(finite.updates.single())
    assertEquals(listOf(key), header.keys)
    assertEquals(revision, header.version)
    assertEquals(primary, processUpdateResponse(finite, declared))
    val point = store.execute(model.getUpdates(key, key, fromVersion = revision + 1uL))
    assertEquals(listOf(OrderedKeysUpdate(listOf(key, key), revision)), point.updates)
    assertEquals(primary + primary, processUpdateResponse(point, declared))
    val empty = store.execute(model.scanUpdates(
        where = Equals(model.ref { enabled } with "absent"), order = model.ref { rank }.ascending(),
        orderedKeys = listOf(key), fromVersion = revision + 1uL,
    ))
    assertEquals(InitialValuesUpdate<LaggedSnapshotRecord>(revision, emptyList()), empty.orderedView)
    assertEquals(emptyList(), processUpdateResponse(empty, declared))
    var cache = declared
    var barrier: ULong? = null
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            store.executeFlow(request).first { event ->
                cache = processUpdateResponse(event, cache)
                if (event is OrderedKeysUpdate) {
                    assertEquals(revision, event.version)
                    barrier = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                        key.change(Change(model.ref { enabled } with "barrier")),
                    )).statuses.single()).version
                }
                event.version == barrier
            }
        }
    }
    assertEquals(store.execute(model.get(key)).values, cache)
}

/** Each requested occurrence keeps its position as keys enter and leave the live result. */
suspend fun assertGetUpdatesKeepsRepeatedPositions(store: IsDataStore) {
    val model = LaggedSnapshotRecord
    fun key(id: Byte) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id })
    fun values(item: String) = model.create { enabled with "yes"; items with listOf(item); rank with item }
    val a = key(1)
    val b = key(2)
    val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(a to values("a"))).statuses.single())
    var cache = store.execute(model.get(a)).values
    var barrier: ULong? = null
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            store.executeFlow(model.getUpdates(a, b, a, fromVersion = added.version + 1uL)).first { event ->
                cache = processUpdateResponse(event, cache)
                when (event) {
                    is OrderedKeysUpdate -> {
                        assertEquals(listOf(a, a), event.keys)
                        assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(b to values("b"))).statuses.single())
                    }
                    is AdditionUpdate -> if (event.key == b) {
                        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(a.change(
                            ListChange(model.ref { items }.change(addValuesToEnd = listOf("once"))),
                        ))).statuses.single())
                        barrier = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(b.change(
                            Change(model.ref { items } with listOf("barrier")),
                        ))).statuses.single()).version
                    }
                    else -> Unit
                }
                event.version == barrier
            }
        }
    }
    assertEquals(store.execute(model.get(a, b, a)).values, cache)

    val older = key(3)
    val newer = key(4)
    val olderVersion = assertIs<AddSuccess<LaggedSnapshotRecord>>(
        store.execute(model.add(older to values("older"))).statuses.single(),
    ).version
    val newerVersion = assertIs<AddSuccess<LaggedSnapshotRecord>>(
        store.execute(model.add(newer to values("newer"))).statuses.single(),
    ).version
    for (change in listOf(
        Change(model.ref { items } with listOf("changed before opening")),
        Change(model.ref { rank } with "new rank"),
    )) {
        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(older.change(change))).statuses.single())
    }
    val requested = model.getUpdates(newer, older, newer)
    val initial = store.execute(model.get(newer, older, newer)).values
    if (store.keepAllVersions) {
        val projection = model.graph { listOf(items) }
        val historic = store.execute(model.get(newer, older, newer, select = projection, toVersion = newerVersion)).values
        val finite = store.execute(model.getUpdates(
            newer, key(5), older, newer, select = projection, toVersion = newerVersion,
        ))
        assertEquals(historic, processUpdateResponse(finite, initial))
    }
    var image = cache
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            var index = 0
            store.executeFlow(requested).take(5).collect { event ->
                when (index++) {
                    0 -> assertEquals(initial.map { it.key }, assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(event).keys)
                    1 -> assertEquals(emptyList(), assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(event).values)
                    else -> assertIs<AdditionUpdate<LaggedSnapshotRecord>>(event)
                }
                assertEquals(initial.maxOf { it.lastVersion }, event.version)
                image = processUpdateResponse(event, image)
            }
        }
    }
    assertEquals(initial, image)
    assertEquals(listOf(newerVersion, olderVersion, newerVersion), image.map { it.firstVersion })

    val select = model.graph { listOf(items) }
    val previous = store.execute(model.get(a, b, older, select = select)).values
    var partial = previous.filter { it.key != b }
    val from = previous.maxOf { it.lastVersion } + 1uL
    val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
        store.execute(model.delete(older, hardDelete = true)).statuses.single(),
    )
    for (change in listOf(
        Change(model.ref { items } with listOf("replacement")),
        Change(model.ref { rank } with "unselected edit"),
    )) {
        assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(a.change(change))).statuses.single())
    }
    val expected = store.execute(model.get(b, a, b, select = select)).values
    var liveVersion: ULong? = null
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            var index = 0
            store.executeFlow(model.getUpdates(b, a, b, older, fromVersion = from, select = select))
                .take(7).collect { event ->
                    when (index) {
                        0 -> {
                            val header = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(event)
                            assertEquals(expected.map { it.key }, header.keys)
                            assertEquals(expected.maxOf { it.lastVersion }, header.version)
                            liveVersion = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(a.change(
                                ListChange(model.ref { items }.change(addValuesToEnd = listOf("after opening"))),
                            ))).statuses.single()).version
                        }
                        1 -> assertEquals(RemovalUpdate(older, deletion.version, HardDelete), event)
                        2 -> assertEquals(emptyList(), assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(event).values)
                        6 -> assertEquals(liveVersion, event.version)
                    }
                    partial = processUpdateResponse(event, partial)
                    if (index++ == 5) assertEquals(expected, partial)
                }
        }
    }
    assertEquals(store.execute(model.get(b, a, b, select = select)).values, partial)

    val emptyFrom = requireNotNull(liveVersion) + 1uL
    val emptyOpening = withContext(Dispatchers.Default.limitedParallelism(1)) {
        withTimeout(10.seconds) {
            store.executeFlow(model.getUpdates(older, fromVersion = emptyFrom, select = select)).take(2).toList()
        }
    }
    assertEquals(emptyList(), assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(emptyOpening[0]).keys)
    assertEquals(emptyFrom - 1uL, emptyOpening[0].version)
    val emptyReset = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(emptyOpening[1])
    assertEquals(emptyFrom - 1uL, emptyReset.version)
    assertEquals(emptyList(), processUpdateResponse(emptyReset, previous))

    val future = ULong.MAX_VALUE
    val futureRequests = listOf(
        model.getUpdates(a, b, fromVersion = future, select = select),
        model.scanUpdates(fromVersion = future, orderedKeys = emptyList(), limit = 2u, select = select),
    )
    for ((position, request) in futureRequests.withIndex()) {
        var current = emptyList<ValuesWithMetaData<LaggedSnapshotRecord>>()
        var appendedAt: ULong? = null
        var hiddenRevision: ULong? = null
        var deliveredHiddenRevision = false
        val rowsAtOpening = store.execute(model.get(a, b, select = select)).values
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(10.seconds) {
                store.executeFlow(request).first { event ->
                    current = processUpdateResponse(event, current)
                    if (event is OrderedKeysUpdate) assertEquals(future - 1uL, event.version)
                    if (event is AdditionUpdate && current.size == rowsAtOpening.size && appendedAt == null) {
                        assertEquals(rowsAtOpening, current)
                        hiddenRevision = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(b.change(
                            Change(model.ref { rank } with "unselected live edit $position"),
                        ))).statuses.single()).version
                        val appended = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(a.change(
                            ListChange(model.ref { items }.change(addValuesToEnd = listOf("after future checkpoint"))),
                        ))).statuses.single())
                        assertTrue(appended.version < future - 1uL)
                        appendedAt = appended.version
                    }
                    if (event is ChangeUpdate && event.version == hiddenRevision) {
                        assertEquals(b, event.key)
                        assertEquals(emptyList(), event.changes)
                        deliveredHiddenRevision = true
                    }
                    event is ChangeUpdate && event.version == appendedAt
                }
            }
        }
        assertEquals(store.execute(model.get(a, b, select = select)).values, current)
        assertTrue(deliveredHiddenRevision)
    }
}
