package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.reference
import maryk.core.properties.enum.invoke
import maryk.core.properties.references.dsl.atType
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.types.invoke
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.values.Values
import maryk.datastore.indexeddb.processors.matchQualifierOnRows
import maryk.datastore.indexeddb.processors.readStorageRows
import maryk.datastore.test.StructuralFilterSource
import maryk.datastore.test.assertDecodedWildcardTracksReferencedModelChanges
import maryk.datastore.test.assertReferencedScalarDiscriminatorUsesTheSelectedRevision
import maryk.datastore.test.assertStructuralFilterEquivalence
import maryk.datastore.test.referencedWildcardModels
import maryk.test.models.ComplexModel
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.MarykTypeEnum.T1
import maryk.test.models.MarykTypeEnum.T3
import maryk.test.models.MarykTypeEnum.T4
import maryk.lib.extensions.compare.matchesRangePart
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private object LocalWildcardItem : DataModel<LocalWildcardItem>() {
    val tags by list(1u, required = false, valueDefinition = StringDefinition())
}

private object LocalWildcardRecord : RootDataModel<LocalWildcardRecord>() {
    val items by list(1u, valueDefinition = EmbeddedValuesDefinition(dataModel = { LocalWildcardItem }))
    val target by reference(2u, dataModel = { ComplexModel })
}

class StructuralFilterTest {
    @Test
    fun decodedWildcardMatchesCompleteNamedListsInLocalAndMixedFilters() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "named-lists-${Random.nextInt()}",
            dataModelsById = mapOf(1u to LocalWildcardRecord, 2u to ComplexModel),
            keepAllVersions = true,
        )
        try {
            val embedded = EmbeddedMarykModel.create { value with "matched" }
            val targetKey = assertIs<AddSuccess<ComplexModel>>(store.execute(ComplexModel.add(ComplexModel.create {
                mapIntObject with mapOf(1u to embedded)
            })).statuses.single()).key
            val absent = LocalWildcardItem.create(setDefaults = false) {}
            val empty = LocalWildcardItem.create { tags with emptyList() }
            val first = LocalWildcardItem.create { tags with listOf("first") }
            val second = LocalWildcardItem.create { tags with listOf("second") }
            val both = LocalWildcardItem.create { tags with listOf("first", "second") }
            val records = listOf(
                listOf(absent), listOf(absent, empty), listOf(first, second), listOf(first, both),
            ).map { candidates ->
                LocalWildcardRecord.create {
                    items with candidates
                    target with targetKey
                }
            }
            val added = store.execute(LocalWildcardRecord.add(*records.toTypedArray())).statuses
                .map { assertIs<AddSuccess<LocalWildcardRecord>>(it) }
            val keys = added.map { it.key }.toTypedArray()
            val wildcard = LocalWildcardItem.ref(LocalWildcardRecord.ref { items.any() }) { tags }
            val referenced = LocalWildcardRecord.ref { target { mapIntObject at 1u } }
            val presenceFilters = listOf(Exists(wildcard), Exists(wildcard, referenced))
            val comparison = wildcard with listOf("first", "second")
            val equalityFilters = listOf(Equals(comparison), Equals(comparison, referenced with embedded))

            for (version in listOf(null, added.maxOf { it.version })) {
                for (filter in presenceFilters) {
                    val actual = store.execute(LocalWildcardRecord.get(*keys, where = filter, toVersion = version))
                    assertEquals(keys.drop(1).toSet(), actual.values.map { it.key }.toSet(), "$filter at $version")
                }
                for (filter in equalityFilters) {
                    val actual = store.execute(LocalWildcardRecord.get(*keys, where = filter, toVersion = version))
                    assertEquals(listOf(keys.last()), actual.values.map { it.key }, "$filter at $version")
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun decodedWildcardTracksReferencedModelChanges() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "referenced-wildcard-${Random.nextInt()}",
            dataModelsById = referencedWildcardModels,
        )
        try { assertDecodedWildcardTracksReferencedModelChanges(store) } finally { store.close() }
    }

    @Test
    fun referencedScalarDiscriminatorUsesTheSelectedRevision() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "referenced-discriminator-${Random.nextInt()}",
            dataModelsById = referencedWildcardModels,
            keepAllVersions = true,
        )
        try { assertReferencedScalarDiscriminatorUsesTheSelectedRevision(store) } finally { store.close() }
    }

    @Test
    fun wildcardStructureComparisonMatchesExactAndReferencedPaths() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(databaseName = "structural-filter-${Random.nextInt()}",
            dataModelsById = mapOf(1u to ComplexModel, 2u to StructuralFilterSource), keepAllVersions = true)
        try { assertStructuralFilterEquivalence(store) } finally { store.close() }
    }
    @Test
    fun referencedRowMatchingIgnoresRetainedInactiveTypedChildren() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(databaseName = "retained-typed-filter-${Random.nextInt()}",
            dataModelsById = mapOf(1u to ComplexModel), keepAllVersions = true)
        try {
            val cases: List<Pair<Values<ComplexModel>, AnyPropertyReference>> = listOf(
                ComplexModel.create { multi with T3 { value with "old" } } to ComplexModel.ref { multi.atType(T3) { value } },
                ComplexModel.create { multi with T4(listOf("old")) } to ComplexModel.ref { multi.atType(T4) { ::anyItemRef } },
            )
            for ((values, reference) in cases) {
                val added = assertIs<AddSuccess<ComplexModel>>(store.execute(ComplexModel.add(values)).statuses.single())
                val oldRows = assertNotNull(store.readStorageRows(ComplexModel, added.key.bytes, null))
                assertIs<ChangeSuccess<ComplexModel>>(store.execute(ComplexModel.change(added.key.change(
                    Change(ComplexModel.ref { multi } with T1("new")),
                ))).statuses.single())
                val root = ComplexModel.ref { multi }.toStorageByteArray()
                val current = assertNotNull(store.readStorageRows(ComplexModel, added.key.bytes, null))
                val retained = current + oldRows.filter { it.first.size > root.size && it.first.matchesRangePart(0, root) }
                assertTrue(store.matchQualifierOnRows(1u, added.key.bytes, oldRows, reference.toQualifierMatcher()) { it == "old" })
                assertFalse(store.matchQualifierOnRows(1u, added.key.bytes, retained, reference.toQualifierMatcher()) { it != null })
            }
        } finally { store.close() }
    }

}
