package maryk.core.query.changes

import kotlinx.datetime.LocalDateTime
import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.exceptions.RequestException
import maryk.core.models.asValues
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.exceptions.InvalidSizeException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.query.RequestContext
import maryk.core.values.div
import maryk.lib.exceptions.ParseException
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.expect

class ListChangeTest {
    private val listPropertyChange = ListChange(
        TestMarykModel.ref { listOfString }.change(
            addValuesAtIndex = mapOf(2u to "a", 3u to "abc"),
            addValuesToEnd = listOf("four", "five"),
            deleteValues = listOf("three")
        )
    )

    private val context = RequestContext(
        mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun constructorKeepsDeletesAndAppendsInTheirOwnSlots() {
        val change = listPropertyChange.listValueChanges.single()
        val decoded = ListValueChanges.asValues(change, context).toDataObject()
        assertEquals(change, decoded)
        assertEquals(listOf("three"), decoded.deleteValues)
        assertEquals(listOf("four", "five"), decoded.addValuesToEnd)
    }

    @Test
    fun mappedChangeCannotReplaceItsTargetInsideThePayload() {
        val json = """{"list":{"reference":"listOfString","addValuesToEnd":["redirected"]}}"""
        for (strict in listOf(false, true)) {
            context.requireKnownJsonFields = strict
            assertFailsWith<ParseException> { ListChange.Serializer.readJson(json, context) }
        }
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.listPropertyChange, ListChange, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.listPropertyChange, ListChange, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            listOfString:
              addValuesToEnd: [four, five]
              addValuesAtIndex:
                2: a
                3: abc
              deleteValues: [three]

            """.trimIndent()
        ) {
            checkYamlConversion(this.listPropertyChange, ListChange, { this.context })
        }
    }

    @Test
    fun changeValuesTest() {
        val original = TestMarykModel.create {
            string with "hello world"
            int with 5
            uint with 3u
            double with 2.3
            dateTime with LocalDateTime(2018, 7, 18, 0, 0)
            list with listOf(3, 4, 5)
            embeddedValues with {
                value with "test"
                marykModel with {
                    string with "hi world"
                    int with 3
                    uint with 67u
                    double with 232523.3
                    dateTime with LocalDateTime(2020, 10, 18, 0, 0)
                    list with listOf(33, 44, 55)
                }
            }
        }

        val changed = original.change(
            ListChange(
                TestMarykModel.ref { list }.change(
                    deleteValues = listOf(3),
                    addValuesAtIndex = mapOf(
                        1u to 999
                    ),
                    addValuesToEnd = listOf(8)
                )
            )
        )

        assertEquals(listOf(4, 999, 5, 8), changed { list })
        assertEquals(listOf(3, 4, 5), original { list })

        val deepChanged = original.change(
            ListChange(
                TestMarykModel.ref { embeddedValues { marykModel { list } } }.change(
                    deleteValues = listOf(33),
                    addValuesAtIndex = mapOf(
                        1u to 9999
                    ),
                    addValuesToEnd = listOf(88)
                )
            )
        )

        assertEquals(listOf(44, 9999, 55, 88), deepChanged { embeddedValues } / { marykModel } / { list })
        assertEquals(listOf(33, 44, 55), original { embeddedValues } / { marykModel } / { list })
    }

    @Test
    fun deletingDuplicateValuesRemovesOneOccurrencePerRequestedValue() {
        val original = TestMarykModel.create { list with listOf(3, 4, 3, 3) }
        val changed = original.change(ListChange(TestMarykModel.ref { list }.change(
            deleteValues = listOf(3), addValuesAtIndex = mapOf(1u to 9),
        )))
        assertEquals(listOf(4, 9, 3, 3), changed { list })
        assertEquals(listOf(3, 4, 3, 3), original { list })
        val repeatedDeletion = original.change(ListChange(TestMarykModel.ref { list }.change(
            deleteValues = listOf(3, 3, 999),
        )))
        assertEquals(listOf(4, 3), repeatedDeletion { list })
    }

    @Test
    fun oversizedAddIndexDoesNotWrap() {
        val original = TestMarykModel.create {
            list with listOf(3, 4, 5)
        }

        assertFailsWith<RequestException> {
            original.change(
                ListChange(
                    TestMarykModel.ref { list }.change(
                        addValuesAtIndex = mapOf(UInt.MAX_VALUE to 999)
                    )
                )
            )
        }
    }

    @Test
    fun validateAddedValuesAgainstListElementDefinition() {
        val tooLong = "12345678901"
        val exceptions = mutableListOf<ValidationException>()

        ListChange(
            TestMarykModel.ref { listOfString }.change(
                addValuesAtIndex = mapOf(3u to tooLong),
                addValuesToEnd = listOf(tooLong),
                deleteValues = listOf(tooLong)
            )
        ).validate(exceptions::add)

        assertEquals(2, exceptions.size)
        assertEquals(
            setOf("listOfString.@3", "listOfString.*"),
            exceptions.map {
                assertIs<InvalidSizeException>(it).reference!!.completeName
            }.toSet()
        )
    }

    @Test
    fun validAndEmptyListChangesRemainValid() {
        val validChange = ListChange(
            TestMarykModel.ref { listOfString }.change(
                addValuesAtIndex = mapOf(1u to "valid"),
                addValuesToEnd = listOf("also valid"),
                deleteValues = listOf("not present")
            )
        )
        val emptyChange = ListChange(TestMarykModel.ref { listOfString }.change())

        validChange.validate { error("valid list change failed validation: $it") }
        emptyChange.validate { error("empty list change failed validation: $it") }
    }
}
