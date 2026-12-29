package maryk.unified

import kotlin.test.*
import maryk.core.query.ascending
import maryk.core.query.eq
import maryk.core.query.scan
import maryk.core.query.dsl.select
import maryk.core.query.responses.ValuesResponse
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.properties.definitions.*
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.Values
import maryk.refs.*
import maryk.refs.dsl.*

class ClassicDeclarationsTest {
    private object Details : DataModel<Details>() {
        val label by string(1u)
    }

    @Suppress("DEPRECATION")
    private object Product : RootDataModel<Product>(indexes = { listOf(Product.ref { name }) }) {
        val name by string(1u, minSize = 1u, maxSize = 8u, final = true)
        val price by number(2u, Float64, minValue = 0.0)
        val note by string(3u, maxSize = 12u).optional()
        val active by boolean(4u, default = true)
        val details by embed(5u, { Details }).optional()
        val aliases by list(6u, valueDefinition = StringDefinition()).optional()
        val legacy by string(7u, required = false)
        val positional by string(8u, "old", false)
    }

    private class Catalog : RootDataModel<Catalog>() {
        val title by string(1u)
    }

    @Test fun typedQueryRejectsAnotherInstanceEvenForAnEmptyResponse() {
        val catalog = Catalog()
        val query = catalog.scan(
            select = catalog.select { +title },
            where = catalog.title eq "tea",
            order = catalog.title.ascending()
        )
        assertTrue(query.project(ValuesResponse(catalog, emptyList())).rows.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            query.project(ValuesResponse(Catalog(), emptyList()))
        }
    }

    @Test fun inferredReadTypesMatchStorage() {
        val row = Product.create {
            name with "tea"
            price with 2.5
            note with null
            aliases with listOf("earl grey")
        }
        val actualName: String = row[Product.name]
        val actualPrice: Double = row[Product.price]
        val note: String? = row[Product.note]
        val active: Boolean = row[Product.active]
        assertEquals("tea", actualName)
        assertEquals(2.5, actualPrice)
        assertNull(note)
        assertTrue(active)
        assertTrue(Product.name.definition.required)
        assertFalse(Product.note.definition.required)
        val legacy: String? = row[Product.legacy]
        val positional: String? = row[Product.positional]
        assertNull(legacy)
        assertNull(positional)
        assertSame(Product.legacy.ref(), Product.ref { this.legacy })
        val populated = Product.create { Product.legacy with "old" }
        assertEquals("old", populated[Product.legacy])
        assertEquals("old", select(Product.legacy).from(populated)[Product.legacy])
        assertFalse(Product.legacy.required)
        assertFalse(Product.positional.required)
        assertEquals("old", Product.positional.name)
        assertEquals(8, Product.size)
        assertSame(Product.name.ref(), Product.ref { name })
        val alias: String? = row[Product.aliases.atIndex(0u)]
        assertEquals("earl grey", alias)
        val child: Ref<Values<Product>, String?> = Product.details.child { label }
        assertNull(row[child])
        val full = Product.create {
            Product.name with "tea"
            Product.price with 2.5
            details with Details.create { label with "green" }
        }
        assertEquals("green", full[child])
        val requiredName: String = full { this.name }
        val missing: String? = full { this.note }
        val nested: String? = full { details { label } }
        assertEquals("tea", requiredName)
        assertNull(missing)
        assertEquals("green", nested)
        assertNull(row[Product.details { label }])
        val selected = select(Product.note).from(row)
        assertEquals(FieldValue.Present(null), selected.read(Product.note))
        assertEquals(FieldValue.NotSelected, selected.read(Product.name))
    }

    @Test fun missingRequiredFieldsAndConstraintsStillFail() {
        val empty = Product.create(setDefaults = false) {}
        assertFails { empty[Product.name] }
        assertNull(empty.readOrNull { name })
        assertNull((null as Values<Product>?).readOrNull { name })
        val partial = Product.create { name with "tea"; price with 2.5 }
            .filterWithSelect(Product.fieldGraph { listOf(name) })
        assertEquals("tea", partial.readOrNull { name })
        assertNull(partial.readOrNull { price })
        assertFails { partial[Product.price] }
        assertNull(empty[Product.note])
        assertFails { Product.validate(Product.create { name with "excessive"; price with 1.0 }) }
        assertFails { Product.validate(Product.create { name with "tea"; price with -1.0 }) }
        Product.validate(Product.create { name with "tea"; price with 0.0 })
    }

    @Suppress("DEPRECATION")
    private class Flags(flag: Boolean) : RootDataModel<Flags>() {
        val label by string(1u, required = flag, minSize = 2u)
        val count by number(2u, Float64, required = true, default = 1.0)
        val nested by embed(3u, { Details }, required = false)
        val rank by string(4u, required = true, default = "primary").required()
    }

    @Test fun booleanFlagsKeepValidationAndNullableReads() {
        for (flag in listOf(false, true)) {
            val model = Flags(flag)
            val row = model.create {}
            val label: String? = row[model.label]
            val count: Double? = row[model.count]
            val rank: String = row[model.rank]
            assertEquals("primary", rank)
            val nested: String? = row[model.nested.child { this.label }]
            assertNull(label)
            assertNull(nested)
            assertEquals(1.0, count)
            assertEquals(flag, model.label.required)
            assertTrue(model.count.required)
            if (flag) assertFails { model.validate(row) } else model.validate(row)
            assertFails { model.validate(model.create { model.label with "x" }) }
            model.validate(model.create { model.label with "ok" })
        }
    }

    @Suppress("DEPRECATION")
    private class Previous(flag: Boolean) : RootDataModel<Previous>(name = "Inventory") {
        val name by string(1u, "name", flag, true, maxSize = 12u, alternativeNames = setOf("label"))
        val active by boolean(2u, required = false, default = true)
        val items by incrementingMap(3u, required = flag, keyNumberDescriptor = UInt32,
            valueDefinition = EmbeddedValuesDefinition(dataModel = { Details }))
    }

    private class Current(flag: Boolean) : RootDataModel<Current>(name = "Inventory") {
        val name by string(1u, "name", setOf("label"), final = true, maxSize = 12u).requiredIf(flag)
        val active by boolean(2u, default = true).optional()
        val items by incrementingMap(3u, keyNumberDescriptor = UInt32,
            valueDefinition = EmbeddedValuesDefinition(dataModel = { Details })).requiredIf(flag)
    }

    @Test fun flagReplacementKeepsTheSchemaAndNestedReferences() {
        for (flag in listOf(false, true)) {
            val previous = Previous(flag)
            val current = Current(flag)
            assertSame(UpToDate, current.isMigrationNeeded(previous))
            assertSame(UpToDate, previous.isMigrationNeeded(current))
            val row = current.create {
                name with "tea"
                items with mapOf(7u to Details.create { label with "green" })
            }
            val name: String? = row[current.name]
            val active: Boolean? = row[current.active]
            val label: String? = row[current.items.atKey(7u).child { label }]
            assertEquals("tea", name)
            assertEquals(true, active)
            assertEquals("green", label)
            assertEquals(flag, current.name.required)
            assertEquals(flag, current.items.required)
            assertFalse(current.active.required)
        }
    }
}
