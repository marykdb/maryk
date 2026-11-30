package maryk.datastore.test

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.RootDataModel
import maryk.core.models.DataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.properties.types.GeoPoint
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.filters.Not
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.ValueIn
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

object LiveReferencedRecord : RootDataModel<LiveReferencedRecord>(
    minimumKeyScanByteRange = 0u,
    indexes = { listOf(AnyOf("names", LiveReferencedRecord.name.ref())) },
) {
    val name by string(1u)
    val linked by reference(2u, required = false, dataModel = { LiveReferencedRecord })
    val details by embed(3u, required = false, dataModel = { LiveFilterPlace })
}

object LiveFilterPlace : DataModel<LiveFilterPlace>() {
    val location by geoPoint(1u, required = true, final = true)
}

enum class LiveGeoFilter { Box, Radius, Polygon }

/** A final location may disappear or return with its optional enclosing object. */
suspend fun assertGeoParentFilterChanges(store: IsDataStore, kind: LiveGeoFilter, getQuery: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LiveReferencedRecord
        val details = LiveFilterPlace.create { location with GeoPoint(0.0, 0.0) }
        val key = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
            name with "place"
            this.details with details
        })).statuses.single()).key
        val reference = model.ref { this.details { location } }
        val filter = when (kind) {
            LiveGeoFilter.Box -> GeoWithinBox(reference, -1.0, -1.0, 1.0, 1.0)
            LiveGeoFilter.Radius -> GeoWithinRadius(reference, GeoPoint(0.0, 0.0), 1000.0)
            LiveGeoFilter.Polygon -> GeoWithinPolygon(reference,
                GeoPoint(-1.0, -1.0), GeoPoint(-1.0, 1.0), GeoPoint(1.0, 0.0))
        }
        val events = Channel<IsUpdateResponse<LiveReferencedRecord>>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            val flow = if (getQuery) store.executeFlow(model.get(key, where = filter))
            else store.executeFlow(model.scan(where = filter, allowTableScan = true))
            flow.collect { events.send(it) }
        }
        try {
            val initial = assertIs<InitialValuesUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(listOf(key), initial.values.map { it.key })
            assertIs<ChangeSuccess<LiveReferencedRecord>>(store.execute(model.change(
                key.change(Change(model.ref { this.details } with null)),
            )).statuses.single())
            val removal = assertIs<RemovalUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(key, removal.key)
            assertEquals(emptyList(), store.execute(model.get(key, where = filter)).values)
            assertIs<ChangeSuccess<LiveReferencedRecord>>(store.execute(model.change(
                key.change(Change(model.ref { this.details } with details)),
            )).statuses.single())
            val addition = assertIs<AdditionUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(key, addition.key)
        } finally {
            collector.cancelAndJoin()
            events.close()
        }
    }

enum class LiveSearchFilter { Exact, Prefix, RegEx }

/** Named predicates inside logical filters must re-evaluate mutable membership. */
suspend fun assertNamedFilterChanges(
    store: IsDataStore,
    filterKind: LiveSearchFilter,
    negated: Boolean,
    getQuery: Boolean,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = LiveReferencedRecord
    val matchingName = if (negated) "other" else "match"
    val excludedName = if (negated) "match" else "other"
    val key = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
        name with matchingName
    })).statuses.single()).key
    val named = when (filterKind) {
        LiveSearchFilter.Exact -> Matches("names" with "match")
        LiveSearchFilter.Prefix -> MatchesPrefix("names" with "ma")
        LiveSearchFilter.RegEx -> MatchesRegEx("names" with Regex("^ma.*$"))
    }
    val filter = if (negated) Not(named) else named
    val events = Channel<IsUpdateResponse<LiveReferencedRecord>>(Channel.UNLIMITED)
    val collector = launch(start = CoroutineStart.UNDISPATCHED) {
        val flow = if (getQuery) store.executeFlow(model.get(key, where = filter))
        else store.executeFlow(model.scan(where = filter, allowTableScan = true))
        flow.collect { events.send(it) }
    }
    try {
        val initial = assertIs<InitialValuesUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(listOf(key), initial.values.map { it.key })
        assertIs<ChangeSuccess<LiveReferencedRecord>>(store.execute(model.change(
            key.change(Change(model.ref { name } with excludedName)),
        )).statuses.single())
        assertEquals(emptyList(), store.execute(model.get(key, where = filter)).values)
        val removal = assertIs<RemovalUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(key, removal.key)
        assertIs<ChangeSuccess<LiveReferencedRecord>>(store.execute(model.change(
            key.change(Change(model.ref { name } with matchingName)),
        )).statuses.single())
        val addition = assertIs<AdditionUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(key, addition.key)
        assertEquals(matchingName, addition.values { name })
    } finally {
        collector.cancelAndJoin()
        events.close()
    }
}

/** An addition must use the same referenced filter semantics as its initial read. */
suspend fun assertReferencedFilterAddition(store: IsDataStore, getQuery: Boolean) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = LiveReferencedRecord
    val target = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
        name with "matching target"
    })).statuses.single()).key
    val otherTarget = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
        name with "different target"
    })).statuses.single()).key
    val source = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
    val excluded = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
    val filter = Equals(model.ref { linked { name } } with "matching target")
    val updates = Channel<IsUpdateResponse<LiveReferencedRecord>>(Channel.UNLIMITED)
    val collector = launch(start = CoroutineStart.UNDISPATCHED) {
        val flow = if (getQuery) store.executeFlow(model.get(source, excluded, where = filter))
        else store.executeFlow(model.scan(where = filter, allowTableScan = true))
        flow.collect { updates.send(it) }
    }
    try {
        val initial = assertIs<InitialValuesUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { updates.receive() })
        assertEquals(emptyList(), initial.values)
        assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(excluded to model.create {
            name with "excluded source"
            linked with otherTarget
        })).statuses.single())
        val values = model.create {
            name with "source"
            linked with target
        }
        assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(source to values)).statuses.single())
        assertEquals(listOf(source), store.execute(model.get(source, where = filter)).values.map { it.key })
        val addition = assertIs<AdditionUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { updates.receive() })
        assertEquals(source, addition.key)
        assertEquals(values, addition.values)
    } finally {
        collector.cancelAndJoin()
        updates.close()
    }
}

object LiveRouteOwner : RootDataModel<LiveRouteOwner>() {
    val route by reference(1u, dataModel = { HistoryFilterOwner })
}

val liveReferenceModels = mapOf(1u to LiveReferencedRecord, 2u to HistoryFilterOwner, 3u to LiveRouteOwner)

/** Either the intermediate key or the destination value can change membership without an owner write. */
suspend fun assertReferencedTargetChangesLiveView(
    store: IsDataStore,
    writer: IsDataStore = store,
    updatesRequest: Boolean = false,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val destinations = writer.execute(LiveReferencedRecord.add(
        LiveReferencedRecord.create { name with "matched" },
        LiveReferencedRecord.create { name with "excluded" },
    )).statuses.map { assertIs<AddSuccess<LiveReferencedRecord>>(it).key }
    val route = assertIs<AddSuccess<HistoryFilterOwner>>(writer.execute(
        HistoryFilterOwner.add(HistoryFilterOwner.create { name with "route"; target with destinations.first() }),
    ).statuses.single()).key
    val owner = assertIs<AddSuccess<LiveRouteOwner>>(writer.execute(
        LiveRouteOwner.add(LiveRouteOwner.create { this.route with route }),
    ).statuses.single()).key
    val where = Equals(LiveRouteOwner.ref { this.route { target { name } } } with "matched")
    val query = LiveRouteOwner.get(owner, owner, where = where)
    val events = Channel<IsUpdateResponse<LiveRouteOwner>>(8)
    val collector = launch {
        val flow = if (updatesRequest) store.executeFlow(LiveRouteOwner.getUpdates(owner, owner, where = where))
            else store.executeFlow(query)
        flow.collect(events::send)
    }
    try {
        var cache = emptyList<ValuesWithMetaData<LiveRouteOwner>>()
        val opening = store.execute(query).values
        assertEquals(listOf(owner, owner), opening.map { it.key })

        suspend fun expect(expected: List<ValuesWithMetaData<LiveRouteOwner>>) {
            assertEquals(expected, store.execute(query).values)
            withTimeout(10.seconds) {
                while (cache != expected) cache = processUpdateResponse(events.receive(), cache)
            }
        }

        expect(opening)
        // Only the intermediate record changes. The old destination still matches.
        assertIs<ChangeSuccess<HistoryFilterOwner>>(writer.execute(HistoryFilterOwner.change(
            route.change(Change(HistoryFilterOwner.ref { target } with destinations.last())),
        )).statuses.single())
        expect(emptyList())
        // Only the new destination changes. Both occurrences of the original owner return.
        assertIs<ChangeSuccess<LiveReferencedRecord>>(writer.execute(LiveReferencedRecord.change(
            destinations.last().change(Change(LiveReferencedRecord.ref { name } with "matched")),
        )).statuses.single())
        expect(opening)

        val hidden = assertIs<ChangeSuccess<LiveRouteOwner>>(writer.execute(
            LiveRouteOwner.change(owner.change(ObjectSoftDeleteChange(true))),
        ).statuses.single())
        val softRemoval = assertIs<RemovalUpdate<LiveRouteOwner>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(SoftDelete, softRemoval.reason)
        assertEquals(hidden.version, softRemoval.version)
        cache = processUpdateResponse(softRemoval, cache)
        expect(emptyList())
        assertIs<ChangeSuccess<LiveRouteOwner>>(writer.execute(
            LiveRouteOwner.change(owner.change(ObjectSoftDeleteChange(false))),
        ).statuses.single())
        val restored = store.execute(query).values
        assertEquals(listOf(owner, owner), restored.map { it.key })
        expect(restored)

        val deletion = assertIs<DeleteSuccess<LiveRouteOwner>>(writer.execute(
            LiveRouteOwner.delete(owner, hardDelete = true),
        ).statuses.single())
        val removal = assertIs<RemovalUpdate<LiveRouteOwner>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(HardDelete, removal.reason)
        assertEquals(deletion.version, removal.version)
        assertEquals(emptyList(), processUpdateResponse(removal, cache))
    } finally {
        collector.cancelAndJoin()
        events.close()
    }
}

/** The soft-deleted row still exists. Its target stops matching in the same commit. */
suspend fun assertIncludedSoftDeletionIsMembershipOnly(store: IsDataStore) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val target = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(
        LiveReferencedRecord.add(LiveReferencedRecord.create { name with "matched" }),
    ).statuses.single()).key
    val owner = assertIs<AddSuccess<HistoryFilterOwner>>(store.execute(
        HistoryFilterOwner.add(HistoryFilterOwner.create { name with "included"; this.target with target }),
    ).statuses.single()).key
    val query = HistoryFilterOwner.get(
        owner, where = Equals(HistoryFilterOwner.ref { this.target { name } } with "matched"), filterSoftDeleted = false,
    )
    val events = Channel<IsUpdateResponse<HistoryFilterOwner>>(8)
    val collector = launch { store.executeFlow(query).collect(events::send) }
    try {
        val opening = assertIs<InitialValuesUpdate<HistoryFilterOwner>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(listOf(owner), opening.values.map { it.key })
        val committed = store.executeAtomic(AtomicRequest(
            "included-soft-departure", HistoryFilterOwner.delete(owner),
            LiveReferencedRecord.change(target.change(Change(LiveReferencedRecord.ref { name } with "excluded"))),
        ))
        assertEquals(AtomicStatus.Committed, committed.status)
        assertEquals(true, store.execute(HistoryFilterOwner.get(owner, filterSoftDeleted = false)).values.single().isDeleted)
        val removal = assertIs<RemovalUpdate<HistoryFilterOwner>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(NotInRange, removal.reason)
        assertEquals(store.execute(query).values, processUpdateResponse(removal, opening.values))
    } finally {
        collector.cancelAndJoin()
        events.close()
    }
}

/** A refresh observing an entire commit still reports each owner's committed deletion. */
suspend fun assertReferencedOwnerBatchDeletions(store: IsDataStore, hardDelete: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val targetModel = LiveReferencedRecord
        val model = HistoryFilterOwner
        val target = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(
            targetModel.add(targetModel.create { name with "batch-target" }),
        ).statuses.single()).key
        val owners = store.execute(model.add(
            model.create { name with "first"; this.target with target },
            model.create { name with "second"; this.target with target },
        )).statuses.map { assertIs<AddSuccess<HistoryFilterOwner>>(it).key }
        val query = model.get(
            *owners.toTypedArray(), where = Equals(model.ref { this.target { name } } with "batch-target"),
        )
        val events = Channel<IsUpdateResponse<HistoryFilterOwner>>(8)
        val collector = launch { store.executeFlow(query).collect(events::send) }
        try {
            val opening = assertIs<InitialValuesUpdate<HistoryFilterOwner>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(owners, opening.values.map { it.key })
            val versions = if (hardDelete) {
                store.execute(model.delete(*owners.toTypedArray(), hardDelete = true)).statuses
            } else {
                val committed = store.executeAtomic(AtomicRequest(
                    "batch-soft-$target",
                    targetModel.change(target.change(Change(targetModel.ref { name } with "target-excluded"))),
                    model.delete(owners[0]), model.delete(owners[1]),
                ))
                assertEquals(AtomicStatus.Committed, committed.status)
                committed.responses.drop(1).flatMap { assertIs<DeleteResponse<*>>(it).statuses }
            }.map { assertIs<DeleteSuccess<*>>(it).version }
            val removals = withTimeout(10.seconds) {
                List(owners.size) { assertIs<RemovalUpdate<HistoryFilterOwner>>(events.receive()) }
            }
            val reason = if (hardDelete) HardDelete else SoftDelete
            assertEquals(owners.zip(versions).toMap(), removals.associate { it.key to it.version })
            assertEquals(listOf(reason, reason), removals.map { it.reason })
            assertEquals(emptyList(), removals.fold(opening.values) { view, event -> processUpdateResponse(event, view) })
        } finally {
            collector.cancelAndJoin()
            events.close()
        }
    }

/** Target-only writes can evict a member and refill a limited projected scan. */
suspend fun assertReferencedTargetRefillsLiveWindow(
    store: IsDataStore, newestFirst: Boolean = false, writer: IsDataStore = store,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = HistoryFilterOwner
    val targetModel = LiveReferencedRecord
    val targets = (1..3).map { slot ->
        val target = assertIs<AddSuccess<LiveReferencedRecord>>(writer.execute(
            targetModel.add(targetModel.create { name with "matched" }),
        ).statuses.single()).key
        val key = model.key(ByteArray(model.Meta.keyByteSize) { slot.toByte() })
        assertIs<AddSuccess<HistoryFilterOwner>>(writer.execute(
            model.add(key to model.create { name with "owner $slot"; this.target with target }),
        ).statuses.single())
        target
    }
    val where = And(Prefix(model.ref { name } with "owner "), Equals(model.ref { target { name } } with "matched"))
    val select = model.graph { listOf(name) }
    val updates = model.scanUpdates(where = where, select = select, limit = 2u, orderedKeys = emptyList())
    val keys = (1..3).map { slot -> model.key(ByteArray(model.Meta.keyByteSize) { slot.toByte() }) }
    val events = Channel<IsUpdateResponse<HistoryFilterOwner>>(8)
    val collector = launch { store.executeFlow(updates).collect(events::send) }
    try {
        var cache = emptyList<ValuesWithMetaData<HistoryFilterOwner>>()
        suspend fun expect(vararg names: String) {
            // Read every seeded primary row by key. Apply membership, ordering and limit independently.
            val matched = store.execute(targetModel.get(*targets.toTypedArray())).values
                .filter { it.values { name } == "matched" }.map { it.key }.toSet()
            val owners = store.execute(model.get(*keys.toTypedArray())).values.filter { it.values { target } in matched }
            val ordered = if (newestFirst) owners.sortedWith(
                compareByDescending<ValuesWithMetaData<HistoryFilterOwner>> { it.lastVersion }.thenByDescending { it.key }
            ) else owners.sortedBy { it.key }
            val primary = ordered.take(2).map { it.copy(values = it.values.filterWithSelect(select)) }
            assertEquals(names.toList(), primary.map { row -> row.values { name } })
            withTimeout(10.seconds) {
                while (cache != primary) cache = processUpdateResponse(events.receive(), cache)
            }
        }
        suspend fun rename(value: String) {
            assertIs<ChangeSuccess<LiveReferencedRecord>>(writer.execute(targetModel.change(
                (if (newestFirst) targets.last() else targets.first()).change(Change(targetModel.ref { name } with value)),
            )).statuses.single())
        }

        val first = if (newestFirst) "owner 3" else "owner 1"
        val last = if (newestFirst) "owner 1" else "owner 3"
        expect(first, "owner 2")
        rename("excluded")
        expect("owner 2", last)
        rename("matched")
        expect(first, "owner 2")
    } finally {
        collector.cancelAndJoin()
        events.close()
    }
}

/** The caller may reuse its collections after submitting a subscription. */
suspend fun assertSubmittedFilterMembership(store: IsDataStore, getQuery: Boolean) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LiveReferencedRecord
        val active = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
            name with "active"
        })).statuses.single()).key
        val excluded = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(model.add(model.create {
            name with "excluded"
        })).statuses.single()).key
        val allowedNames = mutableSetOf("active", "continued")
        val reference = model.ref { name }
        val predicates = mutableListOf<IsFilter>(ValueIn(reference with allowedNames))
        val filter = And(predicates)
        val flow = if (getQuery) store.executeFlow(model.get(active, excluded, where = filter))
        else store.executeFlow(model.scan(where = filter, allowTableScan = true))

        predicates[0] = Equals(reference with "excluded")
        val events = Channel<IsUpdateResponse<LiveReferencedRecord>>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { events.send(it) } }
        try {
            val opening = assertIs<InitialValuesUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(listOf(active), opening.values.map { it.key })

            allowedNames.remove("continued")
            val changed = assertIs<ChangeSuccess<LiveReferencedRecord>>(store.execute(model.change(
                active.change(Change(reference with "continued")),
            )).statuses.single())
            val update = assertIs<ChangeUpdate<LiveReferencedRecord>>(withTimeout(10.seconds) { events.receive() })
            assertEquals(active, update.key)
            assertEquals(changed.version, update.version)
        } finally {
            collector.cancelAndJoin()
            events.close()
        }
    }
