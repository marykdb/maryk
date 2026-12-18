package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.embed
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scanChanges
import maryk.core.models.graph
import maryk.core.properties.graph.graph
import maryk.core.properties.references.dsl.at
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.requests.delete
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.getIfUnchanged
import maryk.datastore.shared.getOrThrow
import maryk.datastore.shared.hasChanges
import maryk.datastore.shared.hasDifferences
import maryk.test.models.SelectionIntegrityLeaf
import maryk.test.models.SelectionIntegrityModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object ChangeProjectionModel : RootDataModel<ChangeProjectionModel>(minimumKeyScanByteRange = 0u) {
    val details by embed(1u, required = false, dataModel = { SelectionIntegrityLeaf })
}

val revisionComparisonModels = scanPageModels + (3u to ChangeProjectionModel)

suspend fun assertRevisionComparison(store: IsDataStore) {
    assertIncrementalRemovals(store)
    val model = SelectionIntegrityModel
    val leaf = SelectionIntegrityLeaf.create { first with "original"; second with "keep" }
    val entries = mapOf("a" to leaf)
    val added = assertIs<AddSuccess<SelectionIntegrityModel>>(
        store.execute(model.add(model.create { records with entries })).statuses.single()
    )
    val key = added.key
    val field = model.ref { records.at("a") { first } }
    val selection = model.graph { listOf(records.graph("a") { listOf(first) }) }
    suspend fun write(change: Change) {
        assertIs<ChangeSuccess<*>>(store.execute(model.change(key.change(change))).statuses.single())
    }

    assertFalse(store.hasChanges(model, key, added.version, selection))
    assertNull(store.getIfUnchanged(model, key, added.version + 1uL, selection))
    write(Change(model.ref { records } with (entries + ("b" to leaf))))
    assertTrue(store.hasDifferences(model, key, added.version))
    write(Change(model.ref { records } with entries))
    write(Change(model.ref { records.at("a") { second } } with "winner"))
    assertFalse(store.hasChanges(model, key, added.version, selection))
    val checked = assertNotNull(store.getIfUnchanged(model, key, added.version, selection))
    assertEquals(store.getOrThrow(model, key).lastVersion, checked.lastVersion)

    write(Change(field with null))
    assertIs<ValidationFail<*>>(store.execute(checked.changeIfCurrent(Change(field with "stale"))).statuses.single())
    assertTrue(store.hasDifferences(model, key, added.version, selection))
    write(Change(field with "original"))
    assertFalse(store.hasDifferences(model, key, added.version, selection))
    assertTrue(store.hasChanges(model, key, added.version, selection))
    val safe = assertNotNull(store.getIfUnchanged(model, key, added.version, selection))
    assertIs<ChangeSuccess<*>>(store.execute(safe.changeIfCurrent(Change(field with "mine"))).statuses.single())
    assertEquals("winner", store.getOrThrow(model, key).values { records }?.get("a")?.invoke { second })

    write(Change(model.ref { records } with null))
    assertTrue(store.hasDifferences(model, key, added.version, selection))
    val live = store.getOrThrow(model, key)
    store.execute(model.delete(key))
    assertNull(store.getIfUnchanged(model, key, live.lastVersion, selection))
}

private suspend fun assertIncrementalRemovals(store: IsDataStore) {
    val model = ChangeProjectionModel
    val leaf = SelectionIntegrityLeaf.create {
        first with "selected"
        second with "sibling"
    }
    val added = assertIs<AddSuccess<ChangeProjectionModel>>(
        store.execute(model.add(model.create { details with leaf })).statuses.single()
    )
    val select = model.graph { listOf(graph(details) { listOf(first) }) }
    suspend fun verify(removal: Change, previous: ULong): ULong {
        val changed = assertIs<ChangeSuccess<*>>(
            store.execute(model.change(added.key.change(removal))).statuses.single()
        )
        val start = previous + 1uL
        val expected = store.execute(model.getChanges(
            added.key, fromVersion = start, select = select, toVersion = changed.version
        )).changes.single().changes
        assertEquals(changed.version, expected.single().version)
        assertEquals(expected, store.execute(model.getChanges(
            added.key, fromVersion = start, select = select
        )).changes.single().changes)
        assertEquals(expected, store.execute(model.scanChanges(
            fromVersion = start, select = select
        )).changes.single().changes)
        return changed.version
    }
    val cleared = verify(Change(model.ref { details { first } } with null), added.version)
    verify(Change(model.ref { details } with null), cleared)
}
