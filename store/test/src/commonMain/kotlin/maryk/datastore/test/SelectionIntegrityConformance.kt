package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.fromChanges
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.graph.get
import maryk.core.properties.graph.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.UpdateListenerForGet
import maryk.test.models.SelectionIntegrityCase
import maryk.test.models.SelectionIntegrityLeaf
import maryk.test.models.SelectionIntegrityModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

suspend fun assertSelectionIntegrity(store: IsDataStore, indexedHistory: Boolean = false) = coroutineScope {
    val model = SelectionIntegrityModel
    val leaf = SelectionIntegrityLeaf.create {
        first with "first-visible"
        second with "second-visible"
    }
    val pointKey = GeoPoint(1.234567891, -2.500000019)
    val storedPointKey = GeoPoint(pointKey.latitudeAsInt(), pointKey.longitudeAsInt())
    val otherPoint = GeoPoint(0, 0)
    val original = model.create {
        records with mapOf("a" to leaf, "b" to leaf, "unselected" to leaf)
        points with mapOf(storedPointKey to "selected-point", otherPoint to "other-point")
        pointSet with setOf(storedPointKey, otherPoint)
        details with leaf
        allocated with mapOf(1u to leaf, 2u to leaf)
        typed with SelectionIntegrityCase.B(leaf)
    }
    val added = assertIs<AddSuccess<SelectionIntegrityModel>>(store.execute(model.add(original)).statuses.single())
    val select = model.graph {
        listOf(records.graph("a") { listOf(first) }, records.graph("b") { listOf(second) },
            graph(details) { listOf(first, markers) }, graph(details) { listOf(second) },
            allocated.graph(1u) { listOf(first) }, points[pointKey], pointSet, location, route,
            typed.withTypeGraph(SelectionIntegrityCase.A) { listOf(first) },
            typed.withTypeGraph(SelectionIntegrityCase.B) { listOf(second) })
    }
    val firstOnly = SelectionIntegrityLeaf.create { first with "first-visible" }
    val secondOnly = SelectionIntegrityLeaf.create { second with "second-visible" }
    val expected = model.create {
        records with mapOf("a" to firstOnly, "b" to secondOnly)
        details with leaf
        allocated with mapOf(1u to firstOnly)
        points with mapOf(storedPointKey to "selected-point")
        pointSet with setOf(storedPointKey, otherPoint)
        typed with SelectionIntegrityCase.B(secondOnly)
    }
    for (version in listOf(null, added.version)) {
        val result = store.execute(model.get(added.key, select = select, toVersion = version)).values.single().values
        assertEquals(expected, result, "get projection, version=$version")
    }
    val full = store.execute(model.get(added.key))
    val listener = UpdateListenerForGet(model.get(added.key, select = select), full)
    val events = Channel<IsUpdateResponse<SelectionIntegrityModel>>(Channel.UNLIMITED)
    val collector = launch { listener.getFlow().collect { events.send(it) } }
    try {
        val initial = assertIs<InitialValuesUpdate<SelectionIntegrityModel>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(expected, initial.values.single().values, "live initial snapshot must match the literal projection")
        assertEquals(original, store.execute(model.get(added.key)).values.single().values)
        val newLeaf = SelectionIntegrityLeaf.create {
            first with "new-first"
            second with "new-second"
        }
        val replacements = listOf(Check(model.ref { typed } with SelectionIntegrityCase.B(leaf)), Change(
            model.ref { records } with mapOf("a" to newLeaf, "b" to newLeaf, "extra" to newLeaf),
            model.ref { details } with newLeaf,
            model.ref { typed } with SelectionIntegrityCase.B(newLeaf),
        ))
        val changed = assertIs<ChangeSuccess<SelectionIntegrityModel>>(
            store.execute(model.change(added.key.change(*replacements.toTypedArray()))).statuses.single())
        listener.process(Update.Change(model, added.key, changed.version, replacements + changed.changes.orEmpty()), store)
        val event = assertIs<ChangeUpdate<SelectionIntegrityModel>>(withTimeout(10.seconds) { events.receive() })
        assertEquals(listOf(Check(model.ref { typed } with SelectionIntegrityCase.B(secondOnly))),
            event.changes.filterIsInstance<Check>(), "check operands in notifications follow the selection")
        val newExpected = model.create {
            records with mapOf("a" to SelectionIntegrityLeaf.create { first with "new-first" },
                "b" to SelectionIntegrityLeaf.create { second with "new-second" })
            details with newLeaf
            allocated with mapOf(1u to firstOnly)
            points with mapOf(storedPointKey to "selected-point")
            pointSet with setOf(storedPointKey, otherPoint)
            typed with SelectionIntegrityCase.B(SelectionIntegrityLeaf.create { second with "new-second" })
        }
        assertEquals(newExpected, processUpdateResponse(event, initial.values).single().values, "live replacement")
        for (version in listOf(null, changed.version)) {
            assertEquals(newExpected, store.execute(model.get(added.key, select = select, toVersion = version)).values.single().values)
        }
        val history = store.execute(model.getChanges(added.key, select = select)).changes.single().changes
        assertEquals(newExpected, model.fromChanges(null, history.flatMap { it.changes }), "selected history replay")

        suspend fun replayEdit(
            vararg edits: IsChange, projection: RootPropRefGraph<SelectionIntegrityModel> = select,
            repeated: Boolean = false,
        ): ValuesWithMetaData<SelectionIntegrityModel> {
            val requested = if (repeated) arrayOf(added.key, added.key) else arrayOf(added.key)
            val active = model.get(*requested, select = projection)
            var replayed = emptyList<ValuesWithMetaData<SelectionIntegrityModel>>()
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(10.seconds) {
                    store.executeFlow(active).first { update ->
                        replayed = processUpdateResponse(update, replayed)
                        if (update is InitialValuesUpdate) {
                            val result = assertIs<ChangeSuccess<SelectionIntegrityModel>>(store.execute(model.change(
                                added.key.change(*edits),
                            )).statuses.single())
                            assertTrue(result.version > update.values.first().lastVersion,
                                "Expected a new revision for ${edits.toList()}")
                        }
                        when (update) {
                            is ChangeUpdate -> update.index == requested.lastIndex
                            is AdditionUpdate -> update.insertionIndex == requested.lastIndex
                            else -> false
                        }
                    }
                }
            }
            val primary = store.execute(active).values
            assertEquals(primary, replayed, "Live replay must match the projected primary record")
            return replayed.first()
        }
        val hiddenInExistingMap = replayEdit(IncMapChange(model.ref { allocated }.change(addValues = listOf(newLeaf))))
        assertEquals(mapOf(1u to firstOnly), hiddenInExistingMap.values { allocated })
        for (newValue in listOf("updated point", null, "inserted again")) {
            val row = replayEdit(Change(model.ref { points.at(pointKey) } with newValue))
            assertEquals(if (newValue == null) emptyMap() else mapOf(storedPointKey to newValue),
                row.values { points })
        }
        val removed = replayEdit(Change(model.ref { pointSet.item(pointKey) } with null))
        assertEquals(setOf(otherPoint), removed.values { pointSet })
        val restored = replayEdit(SetChange(model.ref { pointSet }.change(addValues = setOf(pointKey))))
        assertEquals(setOf(storedPointKey, otherPoint), restored.values { pointSet })
        val replacement = replayEdit(Change(
            model.ref { points } with mapOf(pointKey to "replaced point"),
            model.ref { pointSet } with setOf(pointKey),
            model.ref { details } with SelectionIntegrityLeaf.create { markers with setOf(pointKey) },
        ))
        assertEquals(mapOf(storedPointKey to "replaced point"), replacement.values { points })
        assertEquals(setOf(storedPointKey), replacement.values { pointSet })
        assertEquals(setOf(storedPointKey), replacement.values { details }?.get { markers })

        val positioned = replayEdit(Change(model.ref { location } with pointKey, model.ref { route } with listOf(pointKey)))
        assertEquals(storedPointKey, positioned.values { location })
        assertEquals(listOf(storedPointKey), positioned.values { route })
        val appended = replayEdit(ListChange(model.ref { route }.change(
            addValuesAtIndex = mapOf(0u to pointKey), addValuesToEnd = listOf(pointKey),
        )))
        assertEquals(List(3) { storedPointKey }, appended.values { route })

        val recreatedCollections = replayEdit(
            Change(model.ref { route } with null, model.ref { pointSet } with null),
            ListChange(model.ref { route }.change(addValuesToEnd = listOf(pointKey, pointKey))),
            SetChange(model.ref { pointSet }.change(addValues = setOf(otherPoint))),
            repeated = true,
        )
        assertEquals(listOf(storedPointKey, storedPointKey), recreatedCollections.values { route })
        assertEquals(setOf(otherPoint), recreatedCollections.values { pointSet })

        val fullMap = model.graph { listOf(allocated) }
        replayEdit(Change(model.ref { allocated } with mapOf(1u to leaf)), projection = fullMap)
        val mapAppend = replayEdit(IncMapChange(model.ref { allocated }.change(addValues = listOf(
            SelectionIntegrityLeaf.create { markers with setOf(pointKey) },
        ))), projection = fullMap)
        val storedMarker = SelectionIntegrityLeaf.create { markers with setOf(storedPointKey) }
        assertEquals(mapOf(1u to leaf, 4u to storedMarker), mapAppend.values { allocated })
        val orderedMapEdit = replayEdit(
            IncMapChange(model.ref { allocated }.change(addValues = listOf(leaf))),
            Change(model.ref { allocated.at(5u) } with null),
            IncMapChange(model.ref { allocated }.change(addValues = listOf(newLeaf))),
            projection = fullMap,
        )
        assertEquals(mapOf(1u to leaf, 4u to storedMarker, 6u to newLeaf), orderedMapEdit.values { allocated })

        val firstCase = model.graph { listOf(typed.withTypeGraph(SelectionIntegrityCase.A) { listOf(first) }) }
        val entering = replayEdit(Change(model.ref { typed } with SelectionIntegrityCase.A(newLeaf)), projection = firstCase)
        assertEquals(SelectionIntegrityCase.A(SelectionIntegrityLeaf.create { first with "new-first" }), entering.values { typed })
        val leaving = replayEdit(Change(model.ref { typed } with SelectionIntegrityCase.B(newLeaf)), projection = firstCase)
        assertEquals(SelectionIntegrityCase.B(SelectionIntegrityLeaf.create {}), leaving.values { typed })
        for (version in listOf(null, leaving.lastVersion)) {
            assertEquals(listOf(leaving, leaving), store.execute(model.get(added.key, added.key,
                select = firstCase, toVersion = version,
            )).values)
        }
        replayEdit(Change(model.ref { records } with null))
        val recreatedMap = replayEdit(Change(model.ref { records.at("a") } with newLeaf))
        assertEquals(mapOf("a" to SelectionIntegrityLeaf.create { first with "new-first" }), recreatedMap.values { records })
        val recreatedInOneEdit = replayEdit(Change(model.ref { records } with null, model.ref { records.at("b") } with newLeaf))
        assertEquals(mapOf("b" to SelectionIntegrityLeaf.create { second with "new-second" }), recreatedInOneEdit.values { records })
        val nestedProjection = model.graph { listOf(graph(details) { listOf(children.graph("visible") { listOf(first) }) }) }
        val recreatedNestedMap = replayEdit(Change(model.ref { details { children.at("visible") } } with newLeaf),
            projection = nestedProjection)
        assertEquals(mapOf("visible" to SelectionIntegrityLeaf.create { first with "new-first" }),
            recreatedNestedMap.values { details }?.get { children })

        val hiddenAlongsideVisible = replayEdit(Change(model.ref { records.at("hidden") } with newLeaf))
        assertEquals(recreatedInOneEdit.values { records }, hiddenAlongsideVisible.values { records })
        replayEdit(Change(model.ref { records } with null))
        val hiddenOnly = replayEdit(Change(model.ref { records.at("hidden") } with newLeaf), repeated = true)
        assertEquals(emptyMap(), hiddenOnly.values { records })
        replayEdit(Change(model.ref { allocated } with null))
        val hiddenAllocation = replayEdit(IncMapChange(model.ref { allocated }.change(addValues = listOf(newLeaf))))
        assertEquals(emptyMap(), hiddenAllocation.values { allocated })

        val typedRoutes = model.graph {
            listOf(typed.withTypeGraph(SelectionIntegrityCase.A) {
                listOf(children.graph("visible") { listOf(route) })
            })
        }
        val visibleChild = model.ref { typed.withType(SelectionIntegrityCase.A) { children.at("visible") } }
        val hiddenChild = model.ref { typed.withType(SelectionIntegrityCase.A) { children.at("hidden") } }
        val nestedRoute = SelectionIntegrityLeaf.route.ref(visibleChild)
        val erasePoint = ListChange(nestedRoute.change(deleteValues = listOf(pointKey)))
        val rawValue = model.create {
            typed with SelectionIntegrityCase.A(SelectionIntegrityLeaf.create {
                children with mapOf("visible" to SelectionIntegrityLeaf.create {
                    route with listOf(pointKey, otherPoint, storedPointKey)
                })
            })
        }
        assertEquals(listOf(otherPoint, storedPointKey), rawValue.change(erasePoint)[nestedRoute])

        suspend fun nestedEdit(expected: TypedValue<SelectionIntegrityCase, Values<SelectionIntegrityLeaf>>, vararg edits: IsChange) {
            val live = replayEdit(*edits, projection = typedRoutes, repeated = true)
            assertEquals(expected, live.values { typed })
            val versions = store.execute(model.getChanges(
                added.key, select = typedRoutes, toVersion = live.lastVersion, maxVersions = 100u,
            )).changes.single().changes
            assertEquals(live.values, model.fromChanges(null, versions.flatMap { it.changes }),
                "Selected history must replay the same nested view at ${live.lastVersion} after ${edits.toList()}")
            assertEquals(live, store.execute(model.get(
                added.key, select = typedRoutes, toVersion = live.lastVersion,
            )).values.single())
            if (indexedHistory) {
                val updates = store.execute(model.scanUpdateHistory(
                    fromVersion = added.version, toVersion = live.lastVersion, select = typedRoutes,
                )).updates.asReversed()
                val creation = assertIs<AdditionUpdate<SelectionIntegrityModel>>(updates.first())
                val changes = updates.drop(1).flatMap { assertIs<ChangeUpdate<SelectionIntegrityModel>>(it).changes }
                assertEquals(live.values, creation.values.change(changes),
                    "Indexed history must replay the same nested view at ${live.lastVersion}")
            }
        }
        fun visibleRoute(points: List<GeoPoint>?) = SelectionIntegrityCase.A(SelectionIntegrityLeaf.create {
            children with mapOf("visible" to SelectionIntegrityLeaf.create {
                points?.let { route with it }
            })
        })
        nestedEdit(SelectionIntegrityCase.A(SelectionIntegrityLeaf.create {}),
            Change(model.ref { typed } with SelectionIntegrityCase.A(newLeaf)))
        nestedEdit(SelectionIntegrityCase.A(SelectionIntegrityLeaf.create {
            children with emptyMap()
        }), Change(hiddenChild with newLeaf))
        nestedEdit(visibleRoute(emptyList()), Change(visibleChild with SelectionIntegrityLeaf.create {
            second with "not selected"
            route with emptyList()
        }))
        nestedEdit(visibleRoute(listOf(storedPointKey, otherPoint, storedPointKey)),
            ListChange(nestedRoute.change(addValuesToEnd = listOf(pointKey, otherPoint, pointKey))))
        nestedEdit(visibleRoute(listOf(otherPoint, storedPointKey)), erasePoint)
        nestedEdit(visibleRoute(emptyList()),
            ListChange(nestedRoute.change(deleteValues = listOf(otherPoint, storedPointKey))))
        nestedEdit(visibleRoute(null), Change(nestedRoute with null))
        nestedEdit(SelectionIntegrityCase.B(SelectionIntegrityLeaf.create {}),
            Change(model.ref { typed } with SelectionIntegrityCase.B(newLeaf)))

        val newKey = model.key(ByteArray(model.Meta.keyByteSize) { 7 })
        val request = model.get(newKey, newKey, select = select)
        var inserted = emptyList<ValuesWithMetaData<SelectionIntegrityModel>>()
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(10.seconds) {
                store.executeFlow(request).take(3).collect { update ->
                    inserted = processUpdateResponse(update, inserted)
                    if (update is InitialValuesUpdate) {
                        assertEquals(emptyList(), inserted)
                        val input = model.create {
                            points with mapOf(pointKey to "new row")
                            pointSet with setOf(pointKey)
                            location with pointKey
                            route with listOf(pointKey)
                            details with SelectionIntegrityLeaf.create { markers with setOf(pointKey) }
                        }
                        assertIs<AddSuccess<SelectionIntegrityModel>>(store.execute(model.add(newKey to input)).statuses.single())
                    } else {
                        val event = assertIs<AdditionUpdate<SelectionIntegrityModel>>(update)
                        assertEquals(inserted.lastIndex, event.insertionIndex)
                        assertEquals(store.execute(request).values.first().values, event.values)
                    }
                }
            }
        }
        assertEquals(store.execute(request).values, inserted)
    } finally {
        listener.close()
        collector.cancelAndJoin()
        events.close()
    }
    assertReplacementRevisions(store)
    assertMapReplacementOrder(store)
}

private suspend fun assertMapReplacementOrder(store: IsDataStore) {
    val model = SelectionIntegrityModel
    val keys = listOf("z", "a", "", "a\u0000", "é", "x".repeat(128), "aa")
    val entries = keys.associateWith { name ->
        SelectionIntegrityLeaf.create { first with name; child with SelectionIntegrityLeaf.create { second with name } }
    }
    val added = assertIs<AddSuccess<SelectionIntegrityModel>>(
        store.execute(model.add(model.create { records with entries })).statuses.single()
    )
    suspend fun replace(next: Map<String, Values<SelectionIntegrityLeaf>>): ULong {
        val request = model.change(added.key.change(Change(model.ref { records } with next)))
        val version = assertIs<ChangeSuccess<*>>(store.execute(request).statuses.single()).version
        val row = store.execute(model.get(added.key)).values.single()
        assertEquals(next, row.values { records })
        assertEquals(version, row.lastVersion)
        return version
    }
    assertEquals(added.version, replace(entries.toList().reversed().toMap()))
    val smaller = entries - listOf("a", "z", "é") + ("b" to SelectionIntegrityLeaf.create {})
    val reduced = replace(smaller)
    assertTrue(reduced > added.version)
    assertEquals(reduced, replace(smaller.toList().reversed().toMap()))
    assertTrue(replace(entries) > reduced)
    assertEquals(smaller, store.execute(model.get(added.key, toVersion = reduced)).values.single().values { records })
}

/** Repeated local replacements are no-ops. Replay must still preserve the source revision. */
private suspend fun assertReplacementRevisions(store: IsDataStore) {
    val model = SelectionIntegrityModel
    val blank = SelectionIntegrityLeaf.create {}
    val leaf = SelectionIntegrityLeaf.create { first with "same"; child with blank }
    val original = model.create {
        details with blank
        typed with SelectionIntegrityCase.A(leaf)
        records with mapOf("k" to leaf)
    }
    val added = assertIs<AddSuccess<SelectionIntegrityModel>>(store.execute(model.add(original)).statuses.single())
    val key = added.key
    val edits = listOf(
        Change(model.ref { details } with blank),
        Change(model.ref { typed } with SelectionIntegrityCase.A(leaf)),
        Change(model.ref { records.at("k") } with leaf),
    )
    for (edit in edits) {
        val local = assertIs<ChangeSuccess<*>>(store.execute(model.change(key.change(edit))).statuses.single())
        assertEquals(added.version, local.version, "Local replacement $edit")
    }
    val revisions = edits.mapIndexed { index, edit ->
        VersionedChanges(added.version + index.toULong() + 1uL, listOf(edit))
    }
    val result = store.processUpdate(UpdateResponse(model, InitialChangesUpdate(
        revisions.last().version + 1uL, listOf(DataObjectVersionedChange(key, changes = revisions)),
    )))
    val statuses = assertIs<AddOrChangeResponse<*>>(result.result).statuses
    assertEquals(revisions.map { it.version }, statuses.map { assertIs<ChangeSuccess<*>>(it).version })
    val replacement = SelectionIntegrityLeaf.create { second with "different" }
    val updated = assertIs<ChangeSuccess<*>>(store.execute(model.change(key.change(Change(
        model.ref { details } with leaf,
        model.ref { typed } with SelectionIntegrityCase.B(replacement),
        model.ref { records.at("k") } with replacement,
    )))).statuses.single())
    assertTrue(updated.version > revisions.last().version)
    for (version in listOf(added.version) + revisions.map { it.version }) {
        val record = store.execute(model.get(key, toVersion = version)).values.single()
        assertEquals(original, record.values)
        assertEquals(version, record.lastVersion)
    }
    val current = store.execute(model.get(key)).values.single()
    assertEquals(updated.version, current.lastVersion)
    assertEquals(model.create {
        details with leaf
        typed with SelectionIntegrityCase.B(replacement)
        records with mapOf("k" to replacement)
    }, current.values)
}
