package maryk.yaml

import kotlin.test.Test

class PlainScalarContinuationTest {
    @Test
    fun mappingValueMayContinueAtParentIndentPlusOne() {
        createYamlReader("value:\n  first\n\n second\n tail").apply {
            assertStartObject()
            assertFieldName("value")
            assertValue("first\nsecond tail")
            assertEndObject()
            assertEndDocument()
        }
        createYamlReader("outer:\n  value:\n    first\n\n   second\n   tail").apply {
            assertStartObject()
            assertFieldName("outer")
            assertStartObject()
            assertFieldName("value")
            assertValue("first\nsecond tail")
            assertEndObject()
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun sequenceValueMayContinueAtItemIndentPlusOne() {
        createYamlReader("-\n  first\n\n second\n tail").apply {
            assertStartArray()
            assertValue("first\nsecond tail")
            assertEndArray()
            assertEndDocument()
        }
    }
}
