package maryk.json

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class JsonWriterTest {
    @Test
    fun writesAdjacentMixedContainers() {
        val output = buildString {
            JsonWriter(writer = ::append).apply {
                writeStartArray()
                writeStartObject()
                writeEndObject()
                writeStartArray()
                writeEndArray()
                writeStartObject()
                writeFieldName("nested")
                writeStartArray()
                writeStartObject()
                writeEndObject()
                writeStartArray()
                writeEndArray()
                writeEndArray()
                writeEndObject()
                writeEndArray()
            }
        }
        assertEquals("""[{},[],{"nested":[{},[]]}]""", output)
    }

    @Test
    fun mixedContainersStillRequireObjectFieldNames() {
        for (startArray in listOf(true, false)) {
            val writer = JsonWriter {}
            writer.writeStartObject()
            writer.writeFieldName("child")
            writer.writeStartObject()
            writer.writeEndObject()
            assertFailsWith<IllegalJsonOperation> {
                if (startArray) writer.writeStartArray() else writer.writeStartObject()
            }
        }
        val arrayWriter = JsonWriter {}
        arrayWriter.writeStartArray()
        arrayWriter.writeStartObject()
        arrayWriter.writeEndObject()
        assertFailsWith<IllegalJsonOperation> { arrayWriter.writeFieldName("invalid") }
    }

    @Test
    fun writeExpectedJSON() {
        val output = buildString {
            val writer = JsonWriter { append(it) }
            writeJson(writer)
        }

        assertEquals(
            """[1,"#Test",3.5,true,{"test":false,"test2":"value"},{"another":"yes","null":null}]""",
            output
        )
    }

    @Test
    fun writeExpectedPrettyJSON() {
        val output = buildString {
            val writer = JsonWriter(pretty = true) {
                append(it)
            }
            writeJson(writer)
        }

        assertEquals(
            """
            [1, "#Test", 3.5, true, {
              "test": false,
              "test2": "value"
            }, {
              "another": "yes",
              "null": null
            }]""".trimIndent(),
            output
        )
    }

    @Test
    fun writeStringWithNewlinesIsEscaped() {
        val output = buildString {
            val writer = JsonWriter { append(it) }
            writer.writeStartObject()
            writer.writeFieldName("note")
            writer.writeString("Line one\nLine two\r\nLine three")
            writer.writeEndObject()
        }

        assertEquals(
            """{"note":"Line one\nLine two\r\nLine three"}""",
            output
        )
    }

    @Test
    fun writeFieldNameEscapesQuotes() {
        val output = buildString {
            val writer = JsonWriter { append(it) }
            writer.writeStartObject()
            writer.writeFieldName("say \"hi\"")
            writer.writeString("value")
            writer.writeEndObject()
        }

        assertEquals(
            """{"say \"hi\"":"value"}""",
            output
        )
    }

    @Test
    fun rejectedFieldsAndClosuresLeaveTheSinkAndNestingIntact() {
        val output = StringBuilder()
        val writer = JsonWriter { output.append(it) }
        writer.writeStartArray()
        assertFailsWith<IllegalJsonOperation> { writer.writeFieldName("outside") }
        writer.writeStartObject()
        writer.writeFieldName("first")
        writer.writeInt(1)
        val high = charArrayOf(0xd800.toChar()).concatToString()
        assertFailsWith<IllegalJsonOperation> { writer.writeFieldName(high) }
        assertEquals("[{\"first\":1", output.toString())
        writer.writeFieldName("next")
        assertFailsWith<IllegalJsonOperation> { writer.writeEndObject() }
        assertFailsWith<IllegalJsonOperation> { writer.writeFieldName("extra") }
        writer.writeString("🔥\u0000\u001f\"\\\nZ")
        writer.writeEndObject()
        writer.writeEndArray()
        assertEquals("""[{"first":1,"next":"🔥\u0000\u001f\"\\\nZ"}]""", output.toString())
    }

    @Test
    fun rejectsNonFiniteNumbers() {
        val writer = JsonWriter {}

        assertFailsWith<IllegalJsonOperation> { writer.writeDouble(Double.NaN) }
        assertFailsWith<IllegalJsonOperation> { writer.writeFloat(Float.POSITIVE_INFINITY) }
    }

    @Test
    fun rejectsMultipleRootValues() {
        val writer = JsonWriter {}
        writer.writeInt(1)

        assertFailsWith<IllegalJsonOperation> { writer.writeInt(2) }
    }

    @Test
    fun rejectsLoneSurrogates() {
        val writer = JsonWriter {}
        val highSurrogate = charArrayOf(0xD800.toChar()).concatToString()
        val lowSurrogate = charArrayOf(0xDC00.toChar()).concatToString()

        assertEquals(0xD800, highSurrogate.single().code)
        assertEquals(0xDC00, lowSurrogate.single().code)
        assertFailsWith<IllegalJsonOperation> { writer.writeString(highSurrogate) }
        assertFailsWith<IllegalJsonOperation> { writer.writeString(lowSurrogate) }
    }

    private fun writeJson(writer: IsJsonLikeWriter) {
        writer.apply {
            writeStartArray()
            writeInt(1)
            writeString("#Test")
            writeFloat(3.5f)
            writeValue("true")
            writeStartObject()
            writeFieldName("test")
            writeBoolean(false)
            writeFieldName("test2")
            writeString("value")
            writeEndObject()
            writeStartObject()
            writeFieldName("another")
            writeString("yes")
            writeFieldName("null")
            writeNull()
            writeEndObject()
            writeEndArray()
        }
    }

    @Test
    fun notStartWithUnallowedJSONTypes() {
        val _ = buildString {
            JsonWriter {
                append(it)
            }.apply {
                // Should not be able to start with end object
                assertFailsWith<IllegalJsonOperation> {
                    writeEndObject()
                }

                // Should not be able to start with end array
                assertFailsWith<IllegalJsonOperation> {
                    writeEndArray()
                }

                // Should not be able to start with field name
                assertFailsWith<IllegalJsonOperation> {
                    writeFieldName("test")
                }
            }
        }

    }

    @Test
    fun notAllowIllegalOperationsInsideAnArray() {
        val _ = buildString {
            JsonWriter {
                append(it)
            }.apply {
                writeStartArray()

                // Should not be able to write end object after start array
                assertFailsWith<IllegalJsonOperation> {
                    writeEndObject()
                }

                // Should not be able to write field name to array
                assertFailsWith<IllegalJsonOperation> {
                    writeFieldName("test")
                }
            }
        }
    }


    @Test
    fun notAllowIllegalOperationsInsideAnObject() {
        val _ = buildString {
            JsonWriter {
                append(it)
            }.apply {
                writeStartObject()

                // Should not be able to write end array after start object
                assertFailsWith<IllegalJsonOperation> {
                    writeEndArray()
                }

                // Should not be able to write value before a field name
                assertFailsWith<IllegalJsonOperation> {
                    writeValue("false")
                }

                // Should not be able to write string value before a field name
                assertFailsWith<IllegalJsonOperation> {
                    writeString("test")
                }
            }
        }


    }

    @Test
    fun notAllowIllegalOperationsInsideAnObjectFieldName() {
        val _ = buildString {
            JsonWriter {
                append(it)
            }.apply {
                writeStartObject()
                writeFieldName("field")

                // Should not be able to write end array after field name
                assertFailsWith<IllegalJsonOperation> {
                    writeEndArray()
                }

                // Should not be able to write end object after field name
                assertFailsWith<IllegalJsonOperation> {
                    writeEndObject()
                }

                // Should not be able to write field name after field name
                assertFailsWith<IllegalJsonOperation> {
                    writeFieldName("anotherField")
                }
            }
        }

    }
}
