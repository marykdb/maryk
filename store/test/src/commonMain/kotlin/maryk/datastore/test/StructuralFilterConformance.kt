package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.reference
import maryk.core.properties.references.dsl.any
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.Or
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.ComplexModel
import maryk.test.models.EmbeddedMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertIs

object StructuralFilterSource : RootDataModel<StructuralFilterSource>(
    indexes = { listOf(StructuralFilterSource.ref { buckets.anyKey() }) }
) {
    val buckets by map(2u, required = false, keyDefinition = StringDefinition(), valueDefinition = ListDefinition(valueDefinition = StringDefinition()))
    val target by reference(1u, dataModel = { ComplexModel })
}

/** Exact, wildcard and object-reference paths must compare reconstructed structures. */
suspend fun assertStructuralFilterEquivalence(store: IsDataStore) {
    val value = EmbeddedMarykModel.create { value with "embedded" }
    val target = assertIs<AddSuccess<ComplexModel>>(store.execute(ComplexModel.add(ComplexModel.create {
        mapIntObject with mapOf(1u to value)
        mapWithList with mapOf("list" to listOf("first", "second"))
        mapWithSet with mapOf("set" to setOf("first", "second"))
        mapWithMap with mapOf("map" to mapOf("key" to "value"))
    })).statuses.single()).key
    val source = assertIs<AddSuccess<StructuralFilterSource>>(store.execute(StructuralFilterSource.add(StructuralFilterSource.create {
        this.target with target
    })).statuses.single())
    val direct = listOf<IsFilter>(
        Equals(ComplexModel.ref { mapIntObject at 1u } with value),
        Equals(ComplexModel.ref { mapIntObject.anyValue() } with value),
        Equals(ComplexModel.ref { mapIntObject.any { this.value } } with "embedded"),
        Equals(ComplexModel.ref { mapWithList.anyKey() } with "list"),
        Equals(ComplexModel.ref { mapWithList at "list" } with listOf("first")),
        Equals(ComplexModel.ref { mapWithSet at "set" } with setOf("first")),
        Equals(ComplexModel.ref { mapWithMap at "map" } with mapOf("key" to "value")),
    )
    for (version in listOf(null, source.version)) for (filter in direct) {
        assertEquals(listOf(target), store.execute(ComplexModel.scan(where = Or(filter), allowTableScan = true, toVersion = version))
            .values.map { it.key }, "direct structure filter=$filter version=$version")
    }
    val referenced = listOf<IsFilter>(
        Equals(StructuralFilterSource.ref { this.target { mapIntObject at 1u } } with value),
        Equals(StructuralFilterSource.ref { this.target { mapIntObject.anyValue() } } with value),
        Equals(StructuralFilterSource.ref { this.target { mapIntObject.any { this.value } } } with "embedded"),
        Equals(StructuralFilterSource.ref { this.target { mapWithList.anyKey() } } with "list"),
        Equals(StructuralFilterSource.ref { this.target { mapWithList at "list" } } with listOf("first")),
        Equals(StructuralFilterSource.ref { this.target { mapWithSet at "set" } } with setOf("first")),
        Equals(StructuralFilterSource.ref { this.target { mapWithMap at "map" } } with mapOf("key" to "value")),
    )
    for (version in listOf(null, source.version)) for (filter in referenced) {
        assertEquals(listOf(source.key), store.execute(StructuralFilterSource.scan(where = Or(filter), allowTableScan = true, toVersion = version))
            .values.map { it.key }, "referenced structure filter=$filter version=$version")
    }

    val changed = assertIs<ChangeSuccess<StructuralFilterSource>>(store.execute(StructuralFilterSource.change(
        source.key.change(Change(StructuralFilterSource.ref { buckets } with mapOf("new" to listOf("a", "b"))))
    )).statuses.single())
    val keyRef = StructuralFilterSource.ref { buckets.anyKey() }
    for (version in listOf(null, changed.version)) {
        val keys = store.execute(StructuralFilterSource.scan(order = keyRef.ascending(), toVersion = version)).values.map { it.key }
        assertEquals(listOf(source.key), keys, "index on collection-valued map keys after change at version=$version")
    }
}
