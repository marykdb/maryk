package maryk.datastore.test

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

suspend fun assertRevisionComparison(store: IsDataStore) {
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
