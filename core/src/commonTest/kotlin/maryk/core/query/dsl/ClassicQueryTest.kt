package maryk.core.query.dsl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.graph.graph
import maryk.core.properties.types.numeric.Float64
import maryk.core.query.filters.GreaterThan
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.scan

class ClassicQueryTest {
    private object Details : DataModel<Details>() {
        val label by string(1u)
    }

    private object Product : RootDataModel<Product>() {
        val name by string(1u).required()
        val price by number(2u, type = Float64, required = false)
        val details by embed(3u, dataModel = { Details })
    }

    @Test
    fun shortAndExplicitQueriesMatch() {
        val query = Product.scan(
            select = Product.select {
                +name
                +price
                details.select { +label }
            },
            where = Product.price gt 2.0,
            order = Product.name.ascending()
        )
        val explicit = Product.scan(
            select = Product.graph { listOf(name.property, price, graph(details) { listOf(label) }) },
            where = GreaterThan(Product.price.ref() with 2.0),
            order = Product.name.ref().ascending()
        )
        assertEquals(explicit, query)
        val row = Product.create { name with "Box"; details with Details.create { label with "Blue" } }
        val amount: Double? = row[Product.price]
        assertNull(amount)
        assertEquals("Box", row[Product.name])
        assertFailsWith<IllegalArgumentException> { row[Details.label] }
        assertFailsWith<IllegalArgumentException> { Product.select {} }
    }

    private object Other : RootDataModel<Other>() {
        val price by number(2u, type = Float64)
    }

    @Test
    fun bindOnceForReadsPredicatesOrdersAndProjections() {
        val cost: ModelRef<Product, Double> = Product.path { price }
        val labelPath: ModelRef<Product, String> = Product.path { details.path { label } }
        val projection = Product.select { +cost; +labelPath }
        val request = Product.scan(
            select = projection,
            where = cost gt 2.0,
            order = labelPath.ascending(),
            limit = 7u
        )
        assertEquals(Product.graph { listOf(price, graph(details) { listOf(label) }) }, request.select)
        assertEquals(GreaterThan(Product.price.ref() with 2.0), request.where)
        assertEquals(Product.ref { details { label } }.ascending(), request.order)
        assertEquals(Product.select { +price }, Product.scan(select = cost).select)
        val row = Product.create { name with "Box"; details with Details.create { label with "Blue" } }
        assertEquals("Blue", row[labelPath])
        assertNull(row[cost])
        assertFailsWith<IllegalArgumentException> { Product.path { Other.price } }
        assertFailsWith<IllegalArgumentException> { Product.path { details.path { Product.name } } }
    }

    @Test
    fun requiredPathsCheckTheSchemaOnceAndReadNonNullValues() {
        val title = Product.name.path()
        val nested = Product.path { details.path { label } }.required()
        val cost = Product.path { price }
        val row = Product.create { name with "Box"; details with Details.create { label with "Blue" } }
        val request = Product.scan(
            select = Product.select { +title; +cost },
            where = title eq "Box",
            order = nested.ascending()
        )
        val result = request.project(row.filterWithSelect(request.select))
        val nameValue: String = result[title]
        val direct: String = row[Product.name]
        val shortName: String = row { name }
        val shortPrice: Double? = row { price }
        assertEquals(direct, shortName)
        assertNull(shortPrice)
        val projected: String = result[Product.project { name }]
        val selected: String = result[Product.name]
        assertEquals(nameValue, selected)
        assertEquals(FieldValue.NotSelected, Product.scan(select = cost).project(row).read(Product.name))
        assertEquals(nameValue, direct)
        assertEquals(nameValue, projected)
        val labelValue: String = row[nested]
        assertEquals("Box", nameValue)
        assertEquals("Blue", labelValue)
        assertEquals(FieldValue.NotSelected, result.read(nested))
        assertEquals(FieldValue.Present(null), result.read(cost))
        assertFailsWith<IllegalArgumentException> { Product.required { price } }
        assertFailsWith<IllegalArgumentException> { Product.project { price.required() } }
        assertFailsWith<IllegalStateException> { request.project(Product.create {}).read(title) }
        assertFailsWith<IllegalStateException> { Product.create {}[nested] }
    }

    private object Flags : RootDataModel<Flags>() {
        val active by boolean(1u, default = true).required()
    }

    @Test
    fun requiredDefaultsAreAppliedOnlyByCreation() {
        val value: Boolean = Flags.create { }[Flags.active]
        assertEquals(true, value)
        val partial = Flags.create(setDefaults = false) { }
        assertFailsWith<IllegalStateException> { partial[Flags.active] }
        assertFailsWith<IllegalStateException> { partial[Flags.active.path()] }
        assertFailsWith<IllegalStateException> { partial[Flags.project { active }] }
    }

    private data class Tag(val title: String, val cost: Double?)

    @Test
    fun projectSelectedInputsAndGuardTheWholeConstructor() {
        val title = Product.name.path().bindRecord(Tag::title)
        val amount = Product.path { price }.bindRecord(Tag::cost)
        val tag = project(title, amount, ::Tag)
        val row = Product.create { name with "Box" }
        val request = Product.scan(select = tag, where = title startsWith "Bo", order = amount.descending())
        assertEquals(Product.select { +name; +price }, request.select)
        val selected = request.project(row.filterWithSelect(request.select))
        val value: Tag = selected[tag]
        assertEquals(Tag("Box", null), value)
        assertEquals("Box", title.read(value))
        assertNull(amount.read(value))
        assertEquals(FieldValue.NotSelected, Product.scan(select = title).project(row).read(tag))
        assertFailsWith<IllegalStateException> {
            Product.scan(select = title).project(maryk.core.query.responses.ValuesResponse(Product, emptyList()), tag)
        }
        val summary = project(tag, title, amount) { item, text, cost -> item == Tag(text, cost) }
        assertEquals(true, selected[summary])
        assertEquals(request.select, Product.scan(select = summary).select)
        assertEquals("BOX", selected[project(title) { it.uppercase() }])
        val four = project(title, title, title, title) { a, b, c, d -> a + b + c + d }
        assertEquals("BoxBoxBoxBox", selected[four])
        assertEquals(Product.select { +name }, Product.scan(select = four).select)
    }

    @Test
    fun scalarPredicatesKeepTheNativeFilterAndSnapshotTheirInputs() {
        val amount = Product.path { price }
        val names = mutableSetOf("X", "Y")
        val title = Product.name.path()
        val accepted = title oneOf names
        names.clear()
        assertEquals(maryk.core.query.filters.ValueIn(Product.name.ref() with setOf("X", "Y")), accepted.filter)
        assertEquals(maryk.core.query.filters.Prefix(Product.name.ref() with "X"), (title startsWith "X").filter)
        assertEquals((amount inRange 1.0..2.0).filter,
            (amount inRange maryk.core.query.ValueRange(1.0, 2.0)).filter)
    }

    private object Line : DataModel<Line>() {
        val label by string(1u).required()
    }

    private object Box : RootDataModel<Box>() {
        val details by embed(1u, dataModel = { Line }).required()
    }

    @Test
    fun inferRequiredNestedReads() {
        val item = Box.create { details with Line.create { label with "Tea" } }
        val text: String = item { details { label } }
        val ref: RequiredRef<Box, String> = Box.details.path { label }
        assertEquals("Tea", text)
        assertEquals(text, item[ref])
        assertEquals(text, Box.scan(select = ref).project(item)[ref])
    }
}
