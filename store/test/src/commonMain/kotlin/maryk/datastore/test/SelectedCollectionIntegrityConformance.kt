package maryk.datastore.test

import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.map
import maryk.core.properties.graph.get
import maryk.core.properties.references.dsl.at
import maryk.core.properties.types.Key
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.EmbeddedMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

object SelectedCollectionRecord : RootDataModel<SelectedCollectionRecord>() {
    val lists by map(1u, keyDefinition = StringDefinition(), valueDefinition = ListDefinition(valueDefinition = StringDefinition()))
    val embedded by embed(2u, dataModel = { EmbeddedMarykModel }, required = false)
}

suspend fun assertSelectedEmbeddedMarkerIntegrity(
    store: IsDataStore,
    remove: suspend (Key<SelectedCollectionRecord>, ByteArray) -> Unit,
) {
    val model = SelectedCollectionRecord
    val primary = model.create {
        lists with mapOf("visible" to listOf("item"))
        embedded with { value with "nested value" }
    }
    val added = assertIs<AddSuccess<SelectedCollectionRecord>>(store.execute(model.add(primary)).statuses.single())
    val embeddedOnly = model.graph { listOf(embedded) }
    val listsOnly = model.graph { listOf(lists) }
    assertEquals(primary, store.execute(model.get(added.key)).values.single().values)

    remove(added.key, model.embedded.ref().toStorageByteArray())
    assertFailsWith<StorageException> { store.execute(model.get(added.key)) }
    assertFailsWith<StorageException> { store.execute(model.get(added.key, select = embeddedOnly)) }
    val remaining = store.execute(model.get(added.key, select = listsOnly)).values.single().values
    assertEquals(mapOf("visible" to listOf("item")), remaining { lists })
}

suspend fun assertSelectedCollectionCountIntegrity(
    store: IsDataStore,
    remove: suspend (Key<SelectedCollectionRecord>, ByteArray) -> Unit,
) {
    val model = SelectedCollectionRecord
    val primary = model.create {
        lists with mapOf("affected" to listOf("keep", "remove"), "intact" to listOf("visible"))
    }
    val added = assertIs<AddSuccess<SelectedCollectionRecord>>(store.execute(model.add(primary)).statuses.single())
    val whole = model.graph { listOf(lists) }
    val affected = model.graph { listOf(lists["affected"]) }
    val intact = model.graph { listOf(lists["intact"]) }
    assertEquals(primary, store.execute(model.get(added.key, select = whole)).values.single().values)

    val missing = model.ref { lists.at("affected") { this at 1u } }
    remove(added.key, missing.toStorageByteArray())
    assertFailsWith<StorageException> { store.execute(model.get(added.key, select = whole)) }
    assertFailsWith<StorageException> { store.execute(model.get(added.key, select = affected)) }
    val remaining = store.execute(model.get(added.key, select = intact)).values.single().values
    assertEquals(mapOf("intact" to listOf("visible")), remaining { lists })
}
