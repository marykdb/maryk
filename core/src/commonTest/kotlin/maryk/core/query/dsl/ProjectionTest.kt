package maryk.core.query.dsl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with

class ProjectionTest {
    private object Text : DataModel<Text>() {
        val label by string(1u).required()
        val note by string(2u, required = false)
    }

    private object Item : DataModel<Item>() {
        val translations by map(1u, keyDefinition = StringDefinition(),
            valueDefinition = EmbeddedValuesDefinition(dataModel = { Text }))
    }

    private object Shelf : RootDataModel<Shelf>() {
        val items by map(1u, keyDefinition = StringDefinition(),
            valueDefinition = EmbeddedValuesDefinition(dataModel = { Item }))
        val featured by embed(2u, required = false, dataModel = { Item })
    }

    @Test
    fun wildcardAndKeyCoverageAreDirectional() {
        val labelPath = Shelf.path { items["a"] { translations[""] { label } } }
        val notePath = Shelf.path { items["a"] { translations[""] { note } } }
        val names = Shelf.project { items.all { translations.all { label } } }
        val notes = Shelf.project { items.all { translations.all { note } } }
        val detail = Text.create { label with "Example" }
        val item = Item.create { translations with mapOf("" to detail) }
        val row = Shelf.create { items with mapOf("a" to item) }
        val onlyOne = Shelf.scan(select = labelPath).project(row)
        assertEquals(FieldValue.NotSelected, onlyOne.read(names))
        val both = Shelf.scan(select = Shelf.select { +names; +notes })
        val result = both.project(row.filterWithSelect(both.select))
        val actual: Map<String, Map<String, String>> = result[names]
        assertEquals(mapOf("a" to mapOf("" to "Example")), actual)
        assertEquals(FieldValue.Present(null), result.read(notePath))
        assertEquals("Example", result[labelPath])
        assertEquals(FieldValue.NotSelected, result.read(Shelf.project { items }))
        val whole = Shelf.scan(select = Shelf.select { +items }).project(row)
        assertEquals(actual, whole[names])
        val byKey = Shelf.project { items["a"].project { translations.all { label } } }
        assertEquals(actual["a"], whole[byKey])
        assertEquals(actual["a"], result[byKey])
        assertEquals(FieldValue.NotSelected, onlyOne.read(byKey))
        assertFailsWith<IllegalArgumentException> { Shelf.project { items.all { Text.label } } }
    }

    @Test
    fun missingParentAndEmptyMapRemainDistinct() {
        val labels = Shelf.project { featured.project { translations.all { label } } }
        val request = Shelf.scan(select = labels)
        val missing = Shelf.create { items with emptyMap() }
        val empty = Shelf.create {
            items with emptyMap()
            featured with Item.create { translations with emptyMap() }
        }
        assertEquals(FieldValue.Present(null), request.project(missing).read(labels))
        assertEquals(FieldValue.Present(emptyMap<String, String>()), request.project(empty).read(labels))
        assertEquals(FieldValue.NotSelected, Shelf.scan(select = Shelf.select { +items }).project(empty).read(labels))
    }

    @Test
    fun requiredLeavesDoNotMakeKeysOrParentsMandatory() {
        val names = Shelf.project { items.all { translations.all { label } } }
        val one = Shelf.project { items["a"].project { translations.all { label } } }
        val empty = Shelf.create { items with emptyMap() }
        val missing: Map<String, String>? = empty[one]
        assertEquals(null, missing)
        assertFailsWith<IllegalArgumentException> {
            Shelf.required { items["a"] { translations["nl"] { label } } }
        }
        fun row(text: maryk.core.values.Values<Text>) = Shelf.create {
            items with mapOf("a" to Item.create { translations with mapOf("nl" to text) })
        }
        val actual: Map<String, Map<String, String>> = row(Text.create { label with "Box" })[names]
        assertEquals(mapOf("a" to mapOf("nl" to "Box")), actual)
        assertFailsWith<IllegalStateException> { row(Text.create {})[names] }
    }
}
