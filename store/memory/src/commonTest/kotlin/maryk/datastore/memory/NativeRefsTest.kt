package maryk.datastore.memory

import maryk.core.query.*
import maryk.datastore.shared.execute

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.graph.graph
import maryk.core.properties.graph.eachValueGraph
import maryk.core.query.dsl.select
import maryk.core.query.dsl.selectKeys
import maryk.core.query.dsl.unaryPlus
import maryk.core.models.key
import maryk.core.properties.definitions.*
import maryk.core.properties.definitions.string as coreString
import maryk.core.properties.enum.*
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.pairs.with
import maryk.core.query.dsl.required
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.values.Values
import maryk.datastore.memory.InMemoryDataStore
import maryk.refs.*
import maryk.refs.dsl.*

private class ModelInstance : DataModel<ModelInstance>() {
    val name by string(1u)
}

private object Detail : DataModel<Detail>() {
    val label by string(1u)
    val other by coreString(2u, required = false)
    val rank by coreString(3u, required = true, default = "primary").required()
    val note by string(4u, maxSize = 12u).optional()
}

private enum class Kind(override val index: UInt) :
    IndexedEnumComparable<Kind>, MultiTypeEnum<Values<Detail>> {
    First(3u), Second(9u);
    override val alternativeNames: Set<String>? = null
    override val definition = EmbeddedValuesDefinition(dataModel = { Detail })
    companion object : MultiTypeEnumDefinition<Kind>(Kind::class, { entries })
}

private enum class OtherKind(override val index: UInt) : TypeEnum<Values<Detail>> {
    First(3u);
    override val alternativeNames: Set<String>? = null
}

private object Catalog : RootDataModel<Catalog>(indexes = { listOf(Catalog.name.ref()) }) {
    val name by string(1u)
    val items by incrementingMap(2u, keyNumberDescriptor = UInt32,
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Detail }))
        .optional()
    val attributes by map(3u, keyDefinition = StringDefinition(),
        valueDefinition = ListDefinition(valueDefinition = StringDefinition()))
    val choice by multiType(4u, typeEnum = Kind, typeIsFinal = false)
    val tags by set(5u, valueDefinition = StringDefinition())
    val entries by map(6u, keyDefinition = StringDefinition(),
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Detail }))
}

private object Warehouse : RootDataModel<Warehouse>() {
    val catalog by embed(1u, { Catalog }).optional()
}

private data class CatalogSummary(val name: String, val labels: Map<UInt, String>)
private class DisplayName(val text: String)

class NativeRefsTest {
    private val first = Detail.create { label with "one"; other with "secret" }
    private val second = Detail.create { label with "two" }
    private val row = Catalog.create {
        name with "catalog"
        items with mapOf(7u to first, 31u to second)
        choice with Kind.First(first)
        tags with setOf("blue")
        attributes with mapOf("*" to listOf("a", "b"))
        entries with mapOf("*" to second, "x" to first)
    }

    @Test fun nativeBranchesAndStoredProjectionAgree() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Catalog))
        try {
            val key = Catalog.key(row)
            assertIs<AddSuccess<*>>(store.execute(Catalog.add(key to row)).statuses.single())
            val nameQuery = Catalog.scan(select = Catalog.name, where = Catalog.name eq "catalog",
                order = Catalog.name.ascending(), allowTableScan = true)
            val actual: String = store.execute(nameQuery).rows.single().value
            assertEquals("catalog", actual)
            val items = Catalog.items
            val labels: Ref<Values<Catalog>, Map<UInt, String>> = items.each { label }
            val summary = project(Catalog.name, labels, ::CatalogSummary)
            val page = store.execute(Catalog.get(key, select = summary))
            val summaries: List<CatalogSummary> = page.values
            assertEquals(CatalogSummary("catalog", mapOf(7u to "one", 31u to "two")), summaries.single())
            assertSame(summaries.single(), page.rows.single().value)
            val original = page.response.values.single()
            assertEquals(key, page.rows.single().key)
            assertEquals(original.firstVersion, page.rows.single().firstVersion)
            assertEquals(original.lastVersion, page.rows.single().lastVersion)
            assertEquals(original.isDeleted, page.rows.single().isDeleted)
            assertEquals(setOf(1u, 2u), original.values.map { it.index }.toSet())
            val names: List<DisplayName> = store.execute(
                Catalog.scan(select = project(Catalog.name, ::DisplayName), allowTableScan = true)
            ).values
            assertEquals("catalog", names.single().text)
            val single = items.atKey(7u).child { label }
            val missing = items.atKey(15u).child { ref(label) }
            val item = Catalog.ref(Catalog.attributes).atKey("*").atIndex(1u)
            val tag = Catalog.tags.member("blue")
            val choice = Catalog.choice
            val found = choice.case(Kind.First).child { ref(label) }
            val absent = choice.case(Kind.Second).child { ref(label) }
            val all = Catalog.entries.each { label }
            val literal = Catalog.ref(Catalog.entries).atKey("*").child { ref(label) }
            val selection: RootPropRefGraph<Catalog> = Catalog.select { +labels; +item; +tag; +found; +absent; +all; +literal }
            val query = Catalog.get(key, select = selection, where = single eq "one")
            assertSame(selection, query.request.select)
            assertSame(selection.asSelection(), selection.asSelection())
            val oldGraph = Catalog.graph { listOf(name.property) }
            val legacyQuery = Catalog.get(key, select = oldGraph)
            assertSame(oldGraph, legacyQuery.request.select)
            val legacyResult = store.execute(legacyQuery).rows.single().value
            assertEquals("catalog", legacyResult { name })
            assertEquals(FieldValue.NotSelected, legacyResult.read { tags })
            val noPredicate = Catalog.get(key, select = selection)
            assertSame(selection, noPredicate.request.select)
            val projected = store.execute(query).rows.single().value
            assertEquals(FieldValue.NotSelected, projected.read { attributes["*"][0u] })
            assertEquals(FieldValue.NotSelected, projected.read { tags })
            assertEquals(mapOf(7u to "one", 31u to "two"), projected[labels])
            assertEquals(mapOf("*" to "two", "x" to "one"), projected[all])
            assertEquals("two", projected[literal])
            assertEquals("one", projected[found])
            assertNull(projected[absent])
            assertEquals("blue", projected[tag])
            assertEquals("b", projected[item])
            assertEquals(FieldValue.NotSelected, projected.read(missing))
            assertEquals(selection.from(row)[labels], projected[labels])
            val scan = Catalog.scan(select = Catalog.select { +single; +missing }, where = found eq "one",
                order = Catalog.name.descending(), allowTableScan = true)
            val result = store.execute(scan).rows.single().value
            assertEquals(FieldValue.Present(null), result.read(missing))
            assertEquals("one", result[single])
            assertEquals("one", result { items[7u] { label } })
            assertEquals(FieldValue.Present(null), result.read { items[15u] { label } })
            assertEquals(FieldValue.NotSelected, result.read { name })
            val narrow = Catalog.get(key, select = single)
            val raw = store.execute(narrow.request).values.single().values
            assertEquals(listOf(2u), raw.map { it.index })
            assertEquals(listOf(1u), raw.get { Catalog.items.property }!!.getValue(7u).map { it.index })
        } finally {
            store.close()
        }
    }

    @Test fun nativeProjectionUsesModelReceiver() {
        val fields = Catalog.select {
            +name
            +items[7u] { label }
            +items[7u] { note }
            +items.each { label }
            +choice[Kind.First] { label }
        }
        val values = fields.from(row)
        fun titleOf(source: RowValues<Catalog>): String = source { name }
        fun labelOf(source: RowValues<Catalog>): String? = source[Catalog.items[7u] { label }]
        assertEquals(titleOf(row), titleOf(values))
        assertEquals(labelOf(row), labelOf(values))
        val title: String = values { name }
        val item: String? = values { items[7u] { label } }
        val note: String? = values { items[7u] { note } }
        val labels: Map<UInt, String> = values { items.each { label } }
        assertEquals(row { name }, title)
        assertEquals("one", item)
        assertNull(note)
        assertEquals(mapOf(7u to "one", 31u to "two"), labels)
        assertEquals(item, values { choice[Kind.First] { label } })
        assertEquals(FieldValue.Present(null), values.read { items[7u] { this.note } })
        assertEquals(FieldValue.NotSelected, values.read { items[31u] { label } })
        assertFailsWith<IllegalStateException> { values { tags } }
        val group = Catalog.select { +fields; +tags }
        assertEquals(row { tags }, group.from(row).invoke { tags })
    }

    @Test fun classicDelegatesKeepTheirOriginalNullability() {
        val fields = select(Detail.field { other }, Detail.field { rank })
        val values = fields.from(second)
        val legacy: String? = values { other }
        val required: String = values { rank }
        assertNull(legacy)
        assertEquals("primary", required)
        assertEquals(FieldValue.Present(null), values.read { other })
        assertEquals(FieldValue.Present("primary"), values.read { rank })
        assertEquals(FieldValue.NotSelected, values.read { note })
    }

    @Test fun identicalPathsDoNotCrossModelInstances() {
        val first = ModelInstance()
        val second = ModelInstance()
        val row = first.create { name with "first" }
        val empty = select<Values<ModelInstance>>().from(row)
        assertEquals(FieldValue.NotSelected, empty.read { name })
        assertFailsWith<IllegalStateException> { empty { name } }
        val projection = select(first.name).from(row)
        assertEquals("first", projection { name })
        assertFailsWith<IllegalArgumentException> { select(first.name, second.name) }
        assertFailsWith<IllegalArgumentException> { select(first.name).from(second.create { name with "second" }) }
        assertFailsWith<IllegalArgumentException> { projection { second.name } }
        assertFailsWith<IllegalArgumentException> { projection.read(second.name) }
        assertFailsWith<IllegalArgumentException> { row[second.name] }
    }

    @Test fun ownerAndBoundsAreChecked() {
        val title: Ref<Values<Catalog>, String> = Catalog.field { name }
        assertEquals("catalog", title.read(row))
        assertSame(Catalog.name, title)
        assertSame<Any?>(Catalog.name.property, Catalog[1u])
        assertSame(Catalog.name.property.ref(), Catalog.ref { name })
        assertSame(Catalog.items.property.ref(), Catalog.ref { items })
        assertSame(Catalog.items, Catalog.ref(Catalog.items))
        assertFails { Catalog.items.each { Catalog.attributes.property } }
        assertFails { Catalog.ref(Detail.other) }
        assertFails { Catalog.field { choice }.case(OtherKind.First) }
        val nested = Catalog.field { attributes }.atKey("*").atIndex(0u)
        assertEquals("a", nested.read(row))
        assertEquals(0u, nested.path.last().index)
        assertEquals(Branch.Key("*"), nested.path.first().branch)
        assertEquals(Branch.Item(0u), nested.path.last().branch)
        assertFails { Catalog.ref(Catalog.attributes).atKey("*").atIndex(UInt.MAX_VALUE) }
        val ranks: Ref<Values<Catalog>, Map<UInt, String>> = Catalog.items.each { rank }
        assertEquals(mapOf(7u to "primary", 31u to "primary"), ranks.read(row))
        assertNull(Catalog.items.atKey(7u).child { note }.read(row))
        assertNull(Catalog.ref(Catalog.tags).member("unknown").read(row))
        assertNull(Catalog.ref(Catalog.choice).case(Kind.Second).read(row))
        assertNull(Catalog.ref(Catalog.items).atKey(99u).read(row))
    }

    @Test fun nestedBlocksKeepExactTypedPaths() {
        val includeNote = true
        val selection = Warehouse.select {
            catalog {
                items[7u] {
                    +label
                    if (includeNote) +note
                }
                choice[Kind.First] { +label; +other }
                entries.each { +label; +note }
            }
        }
        val paths = Warehouse.select {
            +catalog { items[7u] { label } }
            +catalog { items[7u] { note } }
            +catalog { choice[Kind.First] { label } }
            +catalog { choice[Kind.First] { other } }
            +catalog { entries.each { label } }
            +catalog { entries.each { note } }
        }
        assertEquals(paths, selection)
        val result = selection.from(Warehouse.create { catalog with row })
        val title: String? = result { catalog { items[7u] { label } } }
        val labels: Map<String, String>? = result { catalog { entries.each { label } } }
        assertEquals("one", title)
        assertEquals(mapOf("*" to "two", "x" to "one"), labels)
        assertEquals("secret", result { catalog { choice[Kind.First] { other } } })
        assertEquals(FieldValue.Present(null), result.read { catalog { items[7u] { note } } })
        assertEquals(FieldValue.NotSelected, result.read { catalog { items[31u] { label } } })
        assertFailsWith<IllegalArgumentException> { Catalog.select { items[7u] {} } }
        assertFailsWith<IllegalArgumentException> { Catalog.select { +items[7u] { +label; note } } }
    }

    @Test fun selectBlocksMatchNativeGraphs() {
        val expected = Catalog.graph {
            listOf(
                choice.property.withTypeGraph(Kind.First) { listOf(label.property, other) },
                items.property.graph(7u) { listOf(label.property, note.property) },
                entries.property.eachValueGraph { listOf(label.property) },
                name.property
            )
        }
        val selection = Catalog.select {
            +name
            items[7u] { +label; +note }
            choice[Kind.First] { +label; +other }
            +entries.each { label }
        }
        assertEquals(expected, selection)
        val snapshot = selection.from(row)
        val raw = expected.from(row)
        assertEquals(expected, Catalog.select { +expected })
        assertEquals(FieldValue.NotSelected, Catalog.selectKeys().from(row).read { name })
        val included = Catalog.select { +expected.properties }.from(row)
        assertEquals("one", included { items[7u] { label } })
        assertEquals("one", raw { items[7u] { label } })
        assertEquals("secret", raw { choice[Kind.First] { other } })
        assertEquals(mapOf("*" to "two", "x" to "one"), raw { entries.each { label } })
        assertEquals("one", snapshot { items[7u] { label } })
        assertEquals(FieldValue.Present(null), snapshot.read { items[7u] { note } })
        assertEquals(FieldValue.NotSelected, snapshot.read { items[7u] { other } })
        assertEquals("secret", snapshot { choice[Kind.First] { other } })
        assertEquals(mapOf("*" to "two", "x" to "one"), snapshot { entries.each { label } })
        assertEquals(row.filterWithSelect(expected), row.filterWithSelect(selection))
        assertEquals(Catalog.graph { emptyList() }, Catalog.selectKeys())
        assertFails { Catalog.select {} }
        assertFails { Catalog.select { +Detail.other } }
        val pathsOnly = Catalog.select {
            +items[7u] { label }
            +items[7u] { note }
            +choice[Kind.First] { label }
            +choice[Kind.First] { other }
            +entries.each { label }
            +name
        }
        assertEquals(expected, pathsOnly)
        assertEquals(row.filterWithSelect(expected), row.filterWithSelect(pathsOnly))
        assertEquals(
            Catalog.select { +entries.each { label }; +entries.each { note } },
            Catalog.select { +select(Catalog.entries.each { label }, Catalog.entries.each { note }) }
        )
        val grouped = select(Catalog.items[7u] { label }, Catalog.items[7u] { note })
        val paths = Catalog.select { +items[7u] { label }; +items[7u] { note } }
        assertEquals(Catalog.select { +grouped }, paths)
        assertEquals(Catalog.select { +items[7u] }, Catalog.select { +items[7u] { label }; +items[7u] })
        assertEquals(2, Catalog.select { +items[7u] { label }; +items[31u] { note } }.properties.size)
        assertEquals(Catalog.select { items[7u] { +label; +note } }, Catalog.select { +grouped })
    }

    @Test fun concisePathsKeepTheValueAndKeyTypes() {
        val required: String = row { name }
        val present: String? = row { items[7u] { label } }
        val absent: String? = row[Catalog.items[999u] { label }]
        val nested: String? = row[Catalog.attributes["*"][1u]]
        assertEquals("catalog", required)
        assertEquals("one", present)
        assertNull(absent)
        assertEquals("b", nested)
        assertEquals("secret", row { items[7u] { other } })
    }

    @Test fun typedSelectionBlocksCanBeReusedAndComposed() {
        val label = Catalog.items[7u] { label }
        val fields = Catalog.select { +name; +label }
        val note = Catalog.items[7u] { note }
        val expanded = Catalog.select { +fields; +note; +label }
        val result = expanded.from(row)
        assertEquals(3, expanded.asSelection().refs.size)
        assertEquals("catalog", result[Catalog.name])
        assertEquals("one", result[label])
        assertEquals(FieldValue.Present(null), result.read(note))
        assertEquals(FieldValue.NotSelected, fields.from(row).read(note))
        assertFails { fields.from(row)[note] }
        assertEquals(Catalog.select { +name; items[7u] { +this.label; +this.note } },
            Catalog.select { +expanded })
    }
}
