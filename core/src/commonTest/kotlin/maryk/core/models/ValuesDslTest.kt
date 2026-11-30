package maryk.core.models

import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.values.IsValueItems
import maryk.core.values.ValueItem
import maryk.core.values.ValueItems
import maryk.core.values.Values
import maryk.core.values.div
import maryk.lib.exceptions.ParseException
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.EmbeddedMarykObject
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.expect

private class EditableDefaultsModel : DataModel<EditableDefaultsModel>() {
    val labels by list(1u, valueDefinition = StringDefinition(), default = mutableListOf("original"))
}

private class PropertyRegistrationModel : DataModel<PropertyRegistrationModel>() {
    val first by string(1u)
}
private class ExtraProperties : DataModel<ExtraProperties>() {
    val conflict by string(2u, alternativeNames = linkedSetOf("unusedAlias", "first"))
    val later by string(3u, default = "registered")
}

class ValuesDslTest {
    @Test
    fun assignmentsUseTheModelOfTheActiveBuilder() {
        val source = TestMarykModel.create(setDefaults = false) { string with "haha-outer" }
        assertFailsWith<IllegalArgumentException> {
            source.copy { EmbeddedMarykModel.value with "wrong field" }
        }
        val result = TestMarykModel.create(setDefaults = false) {
            embeddedValues with {
                assertFailsWith<IllegalArgumentException> { TestMarykModel.string with "wrong scope" }
                value with "inner"
            }
            string with "haha-outer"
        }
        assertEquals("haha-outer", result { string })
        assertEquals("inner", result { embeddedValues } / { value })
        assertEquals("haha-outer", source { string })
        assertNull(ValuesCollectorContext.currentItems())
    }

    @Test
    fun embeddedObjectBuilderKeepsPrebuiltChildValues() {
        val child = EmbeddedMarykObject.create { value with "inner" }
        val root = EmbeddedMarykObject.create {
            value with "outer"
            model with child
        }
        assertEquals(EmbeddedMarykObject("outer", EmbeddedMarykObject("inner")), root.toDataObject())
    }

    @Test
    fun defaultValuesBelongToEachRecordIncludingFallbackReads() {
        val model = EditableDefaultsModel()
        val first = model.create {}
        val second = model.create {}
        val absent = model.create(setDefaults = false) {}
        (first { labels } as MutableList<String>)[0] = "changed"
        (absent { labels } as MutableList<String>)[0] = "fallback edit"
        assertEquals(listOf("original"), second { labels })
        assertEquals(listOf("original"), absent { labels })
        assertEquals(listOf("original"), model.labels.definition.default)
    }

    @Test
    fun registrationUpdatesAllPropertyLookupsTogether() {
        val model = PropertyRegistrationModel()
        val extra = ExtraProperties()
        assertEquals(emptyList(), model.allWithDefaults)
        assertFailsWith<ParseException> { model.addSingle(extra.conflict) }
        assertFailsWith<IllegalArgumentException> { model.addSingle(model.first) }
        val iter = model.iterator()
        assertEquals("first", iter.next().name)
        assertFailsWith<UnsupportedOperationException> { iter.remove() }
        assertEquals(listOf("first"), model.map { it.name })
        assertNull(model[2u])
        assertNull(model["conflict"])
        assertNull(model["unusedAlias"])
        model.addSingle(extra.later)
        assertEquals("registered", model.create {}.original(3u))
    }

    @Test
    fun failedCopyDuringInputCollectionRestoresOuterFrame() {
        val throwingItems = object : IsValueItems by ValueItems() {
            override fun iterator(): Iterator<ValueItem> = error("Cannot iterate source")
        }
        val source = Values(TestMarykModel, throwingItems)
        val outer = TestMarykModel.create(setDefaults = false) {
            assertFailsWith<IllegalStateException> { source.copy {} }
            uint with 9u
        }
        assertEquals(9u, outer { uint })
        assertNull(ValuesCollectorContext.currentItems())
    }

    @Test
    fun nestedFailureRestoresOuterFrameAndDefaults() {
        val outer = TestMarykModel.create(setDefaults = false) {
            string with "haha-outer"
            assertFailsWith<IllegalStateException> {
                TestMarykModel.create {
                    string with "haha-inner"
                    error("Abort inner builder")
                }
            }
            uint with 3u
        }
        assertEquals("haha-outer", outer { string })
        assertEquals(3u, outer { uint })
        assertNull(outer.values[TestMarykModel.enum.index])
        assertNull(ValuesCollectorContext.currentItems())
        assertEquals(true, ValuesCollectorContext.currentSetDefaults())
    }

    @Test
    fun buildValuesWithDsl() {
        val v = TestMarykModel.create {
            string with "wrong"
            int with 999
            uint with 53u
            double with 2.3
        }

        expect("wrong") { v { string } }
        expect(999) { v { int } }
        expect(53u) { v { uint } }
    }

    @Test
    fun buildNestedEmbeddedValues() {
        val v = TestMarykModel.create {
            embeddedValues with {
                value with "X"
            }
        }

        expect("X") { v { embeddedValues } / { value } }
    }
}
