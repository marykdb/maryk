package maryk.yaml

import maryk.json.IllegalJsonOperation
import maryk.json.JsonWriteException
import maryk.json.ValueType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal class YamlWriterTest {
    @Test
    fun stringValuesAndKeysRetainScalarLookalikes() {
        for (text in listOf("Word", "nullish", "één", "TRUE", "Null", "0x12", "-.Inf", ".NaN", "2024-12-01", "12:34:56")) {
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartObject()
                    writeStringFieldName(text)
                    writeString(text)
                    writeEndObject()
                }
            }
            createYamlReader(output).apply {
                assertStartObject()
                assertFieldName(text)
                assertValue(text)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun largeBlocksPreserveIndentationChompingAndFollowingFields() {
        for (ending in listOf("", "\n", "\n\n\n")) {
            val value = "\n  \n" + "🍋 trailing  \n".repeat(1200) + "last" + ending
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartObject()
                    writeFieldName("block")
                    writeString(value)
                    writeFieldName("escaped")
                    writeString("🍋\t\n")
                    writeEndObject()
                }
            }
            createYamlReader(output).apply {
                assertStartObject()
                assertFieldName("block")
                assertValue(value)
                assertFieldName("escaped")
                assertValue("🍋\t\n")
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun preservesKeysAndValuesThatLookLikeYamlSyntax() {
        val keys = listOf("#note", "<<", ":prefix", "suffix:", "[item", "]item", "{item", "}item", ",item", "line\nbreak")
        val values = listOf("-", ",item", "]item", "}item", "?item", "<<", "=", "item\u2028more", "item\u2029more")
        for (compact in listOf(false, true)) {
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartObject(compact)
                    for ((index, key) in keys.withIndex()) {
                        writeFieldName(key)
                        writeString(values[index % values.size])
                    }
                    writeEndObject()
                }
            }
            createYamlReader(output).apply {
                assertStartObject()
                for ((index, key) in keys.withIndex()) {
                    assertFieldName(key)
                    assertValue(values[index % values.size])
                }
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun preservesDocumentMarkerPrefixesAtTheRoot() {
        for (value in listOf("--- literal", "... literal", "---text", "...text", "--")) {
            val output = buildString { YamlWriter(::append).writeString(value) }
            createYamlReader(output).apply {
                assertValue(value)
                assertEndDocument()
            }
        }
    }

    @Test
    fun quotesStringsThatAnIndependentYamlReaderWouldResolveAsNumbers() {
        val values = listOf("1_0.1", "10.5_5", ".1_2", "1:02.5", "-2:00.0", ".NaN", "._7", ".__0", "._0e0", "+._", "-._1")
        for (value in values) {
            assertEquals("'$value'", buildString { YamlWriter(::append).writeString(value) })
            for (compact in listOf(false, true)) {
                val output = buildString {
                    YamlWriter(::append).apply {
                        writeStartObject(compact)
                        writeStringFieldName(value)
                        writeString(value)
                        writeEndObject()
                    }
                }
                assertEquals(if (compact) "{'$value': '$value'}\n" else "'$value': '$value'\n", output)
                createYamlReader(output).apply {
                    assertStartObject()
                    assertFieldName(value)
                    assertValue(value)
                    assertEndObject()
                    assertEndDocument()
                }
            }
        }
    }

    @Test
    fun escapesNonPrintableCodePointsInKeysAndValues() {
        val text = "a\uFFFE\uFFFFb"
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeStringFieldName(text)
                writeString(text)
                writeEndObject()
            }
        }
        assertEquals("\"a\\uFFFE\\uFFFFb\": \"a\\uFFFE\\uFFFFb\"\n", output)
        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName(text)
            assertValue(text)
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun preservesABomAsDataAndASingleNewlineAsContent() {
        val value = "\uFEFFtext"
        assertEquals("\"\\uFEFFtext\"", buildString { YamlWriter(::append).writeString(value) })
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeStringFieldName(value)
                writeString("\n")
                writeEndObject()
            }
        }
        assertEquals("\"\\uFEFFtext\": \"\\n\"\n", output)
        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName(value)
            assertValue("\n")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun readsFirstQuotedKeyInSequenceItem() {
        createYamlReader("- '#key': first\n  next: second\n- \"<<\": value\n").apply {
            assertStartArray()
            assertStartObject()
            assertFieldName("#key")
            assertValue("first")
            assertFieldName("next")
            assertValue("second")
            assertEndObject()
            assertStartObject()
            assertFieldName("<<")
            assertValue("value")
            assertEndObject()
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun preservesMultilineStringsWithLeadingIndentationOrTabs() {
        val values = listOf("  first\nsecond", "\n   first\n second", "\tfirst\nsecond", "\t\n\t", "\u00a0first\nsecond", "\n\u2009\n")
        for (compact in listOf(false, true)) {
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartArray(compact)
                    values.forEach(::writeString)
                    writeEndArray()
                }
            }
            createYamlReader(output).apply {
                assertStartArray()
                values.forEach { assertValue(it) }
                assertEndArray()
                assertEndDocument()
            }
        }
    }

    @Test
    fun separatesTagsFromQuotedEmptyStringsInEveryContainerStyle() {
        for (compact in listOf(false, true)) {
            val objectOutput = buildString {
                YamlWriter(::append).apply {
                    writeStartObject(compact)
                    writeFieldName("empty")
                    writeTag("!!str")
                    writeString("")
                    writeFieldName("tail")
                    writeString("next")
                    writeEndObject()
                }
            }
            assertTrue(objectOutput.contains("!!str ''"), objectOutput)
            createYamlReader(objectOutput).apply {
                assertStartObject()
                assertFieldName("empty")
                assertValue("")
                assertFieldName("tail")
                assertValue("next")
                assertEndObject()
                assertEndDocument()
            }
            val arrayOutput = buildString {
                YamlWriter(::append).apply {
                    writeStartArray(compact)
                    writeTag("!!str")
                    writeString("")
                    writeString("next")
                    writeEndArray()
                }
            }
            assertTrue(arrayOutput.contains("!!str ''"), arrayOutput)
            createYamlReader(arrayOutput).apply {
                assertStartArray()
                assertValue("")
                assertValue("next")
                assertEndArray()
                assertEndDocument()
            }
        }
    }

    @Test
    fun preservesEmptyBlockArraysAtRootAndInObjects() {
        val root = buildString {
            YamlWriter(::append).apply {
                writeStartArray()
                writeEndArray()
            }
        }
        assertEquals("[]", root)
        createYamlReader(root).apply {
            assertStartArray()
            assertEndArray()
            assertEndDocument()
        }
        for (tagged in listOf(false, true)) {
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartObject()
                    writeFieldName("items")
                    if (tagged) writeTag("!!seq")
                    writeStartArray()
                    writeEndArray()
                    writeFieldName("next")
                    writeInt(1)
                    writeEndObject()
                }
            }
            createYamlReader(output).apply {
                assertStartObject()
                assertFieldName("items")
                assertStartArray()
                assertEndArray()
                assertFieldName("next")
                assertValue(1L)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun compactObjectsKeepTheirBlockSequenceEntryMarkers() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartArray()
                writeStartObject(isCompact = true)
                writeFieldName("name")
                writeString("Ada")
                writeEndObject()
                writeString("middle")
                writeStartObject(isCompact = true)
                writeEndObject()
                writeStartArray()
                writeStartObject(isCompact = true)
                writeEndObject()
                writeEndArray()
                writeEndArray()
            }
        }
        assertEquals("- {name: Ada}\n- middle\n- {}\n- - {}\n", output)
        createYamlReader(output).apply {
            assertStartArray()
            assertStartObject()
            assertFieldName("name")
            assertValue("Ada")
            assertEndObject()
            assertValue("middle")
            assertStartObject()
            assertEndObject()
            assertStartArray()
            assertStartObject()
            assertEndObject()
            assertEndArray()
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun writesMixedContainersAndScalarsInBlockAndCompactArrays() {
        for (compact in listOf(false, true)) {
            val output = buildString {
                YamlWriter(::append).apply {
                    writeStartArray(compact)
                    writeStartObject()
                    writeEndObject()
                    writeInt(1)
                    writeStartArray()
                    writeEndArray()
                    writeInt(2)
                    writeStartObject()
                    writeFieldName("nested")
                    writeStartArray()
                    writeEndArray()
                    writeFieldName("value")
                    writeInt(3)
                    writeEndObject()
                    writeStartArray()
                    writeEndArray()
                    writeStartObject()
                    writeEndObject()
                    writeEndArray()
                }
            }
            createYamlReader(output).apply {
                assertStartArray()
                assertStartObject()
                assertEndObject()
                assertValue(1L)
                assertStartArray()
                assertEndArray()
                assertValue(2L)
                assertStartObject()
                assertFieldName("nested")
                assertStartArray()
                assertEndArray()
                assertFieldName("value")
                assertValue(3L)
                assertEndObject()
                assertStartArray()
                assertEndArray()
                assertStartObject()
                assertEndObject()
                assertEndArray()
                assertEndDocument()
            }
        }
    }

    @Test
    fun emptyArraysPreserveNestedBlockIndentation() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartArray()
                writeStartArray()
                writeStartArray()
                writeEndArray()
                writeStartArray()
                writeInt(1)
                writeEndArray()
                writeEndArray()
                writeStartArray()
                writeEndArray()
                writeEndArray()
            }
        }
        createYamlReader(output).apply {
            assertStartArray()
            assertStartArray()
            assertStartArray()
            assertEndArray()
            assertStartArray()
            assertValue(1L)
            assertEndArray()
            assertEndArray()
            assertStartArray()
            assertEndArray()
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun taggedCompactArrayElementsHaveOneSeparator() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartArray(true)
                writeInt(1)
                writeTag("!!seq")
                writeStartArray()
                writeEndArray()
                writeInt(2)
                writeEndArray()
            }
        }
        createYamlReader(output).apply {
            assertStartArray()
            assertValue(1L)
            assertStartArray()
            assertEndArray()
            assertValue(2L)
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun writesCanonicalNonFiniteFloatScalars() {
        assertEquals(".nan", buildString { YamlWriter(::append).writeDouble(Double.NaN) })
        assertEquals(".inf", buildString { YamlWriter(::append).writeDouble(Double.POSITIVE_INFINITY) })
        assertEquals("-.inf", buildString { YamlWriter(::append).writeFloat(Float.NEGATIVE_INFINITY) })
    }

    @Test
    fun rejectsUnpairedSurrogatesInWrittenText() {
        val highSurrogate = charArrayOf(0xD800.toChar()).concatToString()
        val lowSurrogate = charArrayOf(0xDC00.toChar()).concatToString()
        val invalidValues = listOf(highSurrogate, lowSurrogate, "before${highSurrogate}after")

        invalidValues.forEach { value ->
            assertFailsWith<JsonWriteException> {
                YamlWriter {}.writeString(value)
            }
            assertFailsWith<JsonWriteException> {
                YamlWriter {}.writeValue(value)
            }
            assertFailsWith<JsonWriteException> {
                YamlWriter {}.apply {
                    writeStartObject()
                    writeFieldName(value)
                }
            }
            assertFailsWith<JsonWriteException> {
                YamlWriter {}.writeTag(value)
            }
        }
    }

    @Test
    fun safelyRendersRootAndNestedStringScalars() {
        val values = listOf(
            "null", "true", "1", "*alias", "&anchor", "!tag", "#comment", "|", ">", "%directive", "@reserved", "`reserved",
            "---", "- value", "? value", ": value", "\r", "\u0000", "\u0001", "\u0085", "\u009F", "", " value "
        )

        values.forEach { value ->
            val rootOutput = buildString {
                YamlWriter(::append).writeString(value)
            }
            assertTrue(rootOutput.isNotEmpty())
            createYamlReader(rootOutput).apply {
                assertValue(value, ValueType.String)
                assertEndDocument()
            }

            val nestedOutput = buildString {
                YamlWriter(::append).apply {
                    writeStartObject()
                    writeFieldName("value")
                    writeString(value)
                    writeEndObject()
                }
            }
            createYamlReader(nestedOutput).apply {
                assertStartObject()
                assertFieldName("value")
                assertValue(value, ValueType.String)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun writeExpectedYAML() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()
                writeValue("1")
                writeString("#Test's")
                writeValue("3.5")
                writeValue("true")
                writeStartObject()
                writeFieldName("test")
                writeValue("false")
                writeFieldName("test2")
                writeString("value")
                writeEndObject()
                writeStartObject()
                writeFieldName("another")
                writeString("yes")
                writeEndObject()
                writeEndArray()
            }

        }

        assertEquals(
            """
            - 1
            - '#Test''s'
            - 3.5
            - true
            - test: false
              test2: value
            - another: 'yes'

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYamlInMapEmbeddedInMap() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject()
                writeFieldName("t1")
                writeStartObject()
                writeFieldName("c1")
                writeValue("v1")
                writeFieldName("c2")
                writeValue("v2")
                writeEndObject()
                writeFieldName("t2")
                writeStartObject()
                writeFieldName("c3")
                writeValue("v3")
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals(
            """
            t1:
              c1: v1
              c2: v2
            t2:
              c3: v3

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYamlInmapWithSimpleChildMap() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject()
                writeFieldName("t1")
                writeStartObject(true)
                writeFieldName("c1")
                writeValue("v1")
                writeFieldName("c2")
                writeValue("v2")
                writeEndObject()
                writeFieldName("t2")
                writeStartObject(true)
                writeFieldName("c3")
                writeValue("v3")
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals(
            """
            t1: {c1: v1, c2: v2}
            t2: {c3: v3}

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYamlInSimpleEmbeddedMaps() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject(true)
                writeFieldName("t1")
                writeStartObject()
                writeFieldName("c1")
                writeValue("v1")
                writeFieldName("c2")
                writeValue("v2")
                writeEndObject()
                writeFieldName("t2")
                writeStartObject()
                writeFieldName("c3")
                writeValue("v3")
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals(
            """
            {t1: {c1: v1, c2: v2}, t2: {c3: v3}}

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeMultilineStringInObject() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("note")
                writeValue(
                    "Line one\nLine two\nLine three"
                )
                writeEndObject()
            }
        }

        assertEquals(
            """
            note: |-
              Line one
              Line two
              Line three

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeMultilineStringInArray() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartArray()
                writeValue(
                    "Line one\nLine two"
                )
                writeEndArray()
            }
        }

        assertEquals(
            """
            - |-
              Line one
              Line two

            """.trimIndent(),
            output
        )
    }

    @Test
    fun preserveMultilineTrailingNewlinesInObjectFields() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("strip")
                writeValue("Line one\nLine two")
                writeFieldName("clip")
                writeValue("Line one\nLine two\n")
                writeFieldName("keep")
                writeValue("Line one\nLine two\n\n\n")
                writeFieldName("after")
                writeValue("preserved")
                writeEndObject()
            }
        }

        assertEquals(
            "strip: |-\n  Line one\n  Line two\nclip: |\n  Line one\n  Line two\n  \nkeep: |+\n  Line one\n  Line two\n  \n  \nafter: preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("strip")
            assertValue("Line one\nLine two")
            assertFieldName("clip")
            assertValue("Line one\nLine two\n")
            assertFieldName("keep")
            assertValue("Line one\nLine two\n\n\n")
            assertFieldName("after")
            assertValue("preserved")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun preserveMultilineTrailingNewlinesInArray() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartArray()
                writeValue("Line one\nLine two")
                writeValue("Line one\nLine two\n")
                writeValue("Line one\nLine two\n\n\n")
                writeValue("preserved")
                writeEndArray()
            }
        }

        assertEquals(
            "- |-\n  Line one\n  Line two\n- |\n  Line one\n  Line two\n  \n- |+\n  Line one\n  Line two\n  \n  \n- preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartArray()
            assertValue("Line one\nLine two")
            assertValue("Line one\nLine two\n")
            assertValue("Line one\nLine two\n\n\n")
            assertValue("preserved")
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun preserveWhitespaceOnlyMultilineObjectFields() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("clip")
                writeString("\n")
                writeFieldName("keep")
                writeString("\n\n")
                writeFieldName("spaces")
                writeString("  \n \n")
                writeFieldName("after")
                writeString("preserved")
                writeEndObject()
            }
        }

        assertEquals(
            "clip: \"\\n\"\nkeep: |+2\n  \n  \nspaces: |2\n    \n   \n  \nafter: preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("clip")
            assertValue("\n")
            assertFieldName("keep")
            assertValue("\n\n")
            assertFieldName("spaces")
            assertValue("  \n \n")
            assertFieldName("after")
            assertValue("preserved")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun preserveWhitespaceOnlyMultilineArrayItems() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartArray()
                writeString("\n")
                writeString("\n\n")
                writeString("  \n \n")
                writeString("preserved")
                writeEndArray()
            }
        }

        assertEquals(
            "- \"\\n\"\n- |+2\n  \n  \n- |2\n    \n   \n  \n- preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartArray()
            assertValue("\n")
            assertValue("\n\n")
            assertValue("  \n \n")
            assertValue("preserved")
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun preserveWhitespaceOnlyLinesInMultilineObjectFields() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("internal")
                writeString("a\n  \nb")
                writeFieldName("leading")
                writeString("\n  \ntext")
                writeFieldName("trailing")
                writeString("a\n \n")
                writeFieldName("after")
                writeString("preserved")
                writeEndObject()
            }
        }

        assertEquals(
            "internal: |-\n  a\n    \n  b\nleading: |-2\n  \n    \n  text\ntrailing: |\n  a\n   \n  \nafter: preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("internal")
            assertValue("a\n  \nb")
            assertFieldName("leading")
            assertValue("\n  \ntext")
            assertFieldName("trailing")
            assertValue("a\n \n")
            assertFieldName("after")
            assertValue("preserved")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun preserveWhitespaceOnlyLinesInMultilineArrayItems() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartArray()
                writeString("a\n  \nb")
                writeString("\n  \ntext")
                writeString("a\n \n")
                writeString("preserved")
                writeEndArray()
            }
        }

        assertEquals(
            "- |-\n  a\n    \n  b\n- |-2\n  \n    \n  text\n- |\n  a\n   \n  \n- preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartArray()
            assertValue("a\n  \nb")
            assertValue("\n  \ntext")
            assertValue("a\n \n")
            assertValue("preserved")
            assertEndArray()
            assertEndDocument()
        }
    }

    @Test
    fun preserveLeadingAndInternalBlankLinesInNestedObject() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("nested")
                writeStartObject()
                writeFieldName("note")
                writeString("\nLine one\n\nLine two")
                writeFieldName("after")
                writeString("preserved")
                writeEndObject()
                writeFieldName("rootAfter")
                writeString("preserved")
                writeEndObject()
            }
        }

        assertEquals(
            "nested:\n  note: |-\n    \n    Line one\n    \n    Line two\n  after: preserved\nrootAfter: preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("nested")
            assertStartObject()
            assertFieldName("note")
            assertValue("\nLine one\n\nLine two")
            assertFieldName("after")
            assertValue("preserved")
            assertEndObject()
            assertFieldName("rootAfter")
            assertValue("preserved")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun preserveTaggedMultilineValuesInObjectsAndArrays() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("tagged")
                writeTag("!!str")
                writeString("Object\nvalue\n")
                writeFieldName("values")
                writeStartArray()
                writeTag("!!str")
                writeString("Array\nvalue\n\n")
                writeString("preserved")
                writeEndArray()
                writeEndObject()
            }
        }

        assertEquals(
            "tagged: !!str |\n  Object\n  value\n  \nvalues:\n- !!str |+\n  Array\n  value\n  \n- preserved\n",
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("tagged")
            assertValue("Object\nvalue\n", ValueType.String)
            assertFieldName("values")
            assertStartArray()
            assertValue("Array\nvalue\n\n", ValueType.String)
            assertValue("preserved")
            assertEndArray()
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun quoteAliasLikeStringValues() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("ref")
                writeString("*alias")
                writeEndObject()
            }
        }

        assertEquals(
            """
            ref: '*alias'

            """.trimIndent(),
            output
        )

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("ref")
            assertValue("*alias")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun quoteFlowDelimitersInCompactMapValues() {
        listOf('[', ']', '{', '}', ',').forEach { delimiter ->
            val value = "value$delimiter"
            val output = buildString {
                YamlWriter { append(it) }.apply {
                    writeStartObject(true)
                    writeFieldName("value")
                    writeString(value)
                    writeEndObject()
                }
            }

            assertEquals("{value: '$value'}\n", output)

            createYamlReader(output).apply {
                assertStartObject()
                assertFieldName("value")
                assertValue(value)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun quoteFlowDelimitersInCompactSequenceValues() {
        listOf('[', ']', '{', '}', ',').forEach { delimiter ->
            val value = "value$delimiter"
            val output = buildString {
                YamlWriter { append(it) }.apply {
                    writeStartArray(true)
                    writeString(value)
                    writeEndArray()
                }
            }

            assertEquals("['$value']\n", output)

            createYamlReader(output).apply {
                assertStartArray()
                assertValue(value)
                assertEndArray()
                assertEndDocument()
            }
        }
    }

    @Test
    fun quoteFlowDelimitersInCompactMapKeys() {
        listOf('[', ']', '{', '}', ',').forEach { delimiter ->
            val key = "key$delimiter"
            val output = buildString {
                YamlWriter { append(it) }.apply {
                    writeStartObject(true)
                    writeFieldName(key)
                    writeString("value")
                    writeEndObject()
                }
            }

            assertEquals("{'$key': value}\n", output)

            createYamlReader(output).apply {
                assertStartObject()
                assertFieldName(key)
                assertValue("value")
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun quoteFlowMapKeysWithEmbeddedQuotes() {
        val key = "key, it's]"
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject(true)
                writeFieldName(key)
                writeString("value")
                writeEndObject()
            }
        }

        assertEquals("{'key, it''s]': value}\n", output)

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName(key)
            assertValue("value")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun quoteQuestionMarkInCompactMapKey() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject(true)
                writeFieldName("?")
                writeString("value")
                writeEndObject()
            }
        }

        assertEquals("{'?': value}\n", output)

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("?")
            assertValue("value")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun quoteQuestionMarkInBlockMapKey() {
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject()
                writeFieldName("normal")
                writeString("first")
                writeFieldName("?")
                writeString("value")
                writeEndObject()
            }
        }

        assertEquals("normal: first\n'?': value\n", output)

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("normal")
            assertValue("first")
            assertFieldName("?")
            assertValue("value")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun keepNumericAndTimeMapKeysUnquoted() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeFieldName("12")
                writeString("numeric")
                writeFieldName("12:55")
                writeString("time")
                writeEndObject()
            }
        }

        assertEquals("12: numeric\n12:55: time\n", output)
        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("12")
            assertValue("numeric")
            assertFieldName("12:55")
            assertValue("time")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun quoteFlowDelimitersAndEmbeddedQuotesRoundTrip() {
        val value = "value, it's]"
        val output = buildString {
            YamlWriter { append(it) }.apply {
                writeStartObject(true)
                writeFieldName("value")
                writeString(value)
                writeEndObject()
            }
        }

        assertEquals("{value: 'value, it''s]'}\n", output)

        createYamlReader(output).apply {
            assertStartObject()
            assertFieldName("value")
            assertValue(value)
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun writeYamlInDoubleArray() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()
                writeStartArray()
                writeValue("1")
                writeValue("2")
                writeEndArray()
                writeStartArray()
                writeValue("3")
                writeValue("4")
                writeEndArray()
                writeEndArray()
            }
        }

        assertEquals(
            """
            - - 1
              - 2
            - - 3
              - 4

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeEmptyObjectInNestedArrays() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartArray()
                writeStartArray()
                writeStartObject()
                writeEndObject()
                writeEndArray()
                writeEndArray()
            }
        }

        assertEquals("- - {}\n", output)
    }

    @Test
    fun writeEmptyObjectAtRoot() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeEndObject()
            }
        }

        assertEquals("{}", output)
        createYamlReader(output).apply {
            assertStartObject()
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun writeEmptyObjectInArrayBeforeSibling() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartArray()
                writeStartObject()
                writeEndObject()
                writeValue("next")
                writeEndArray()
            }
        }

        assertEquals("- {}\n- next\n", output)
    }

    @Test
    fun writeTaggedEmptyObjectWithoutFlowMap() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeFieldName("map")
                writeTag("!map")
                writeStartObject()
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals("map: !map\n", output)
    }

    @Test
    fun writeEmptyObjectAsComplexMapKeyAndValue() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject()
                writeStartComplexField()
                writeStartObject()
                writeEndObject()
                writeEndComplexField()
                writeStartObject()
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals("? {}\n: {}\n", output)
    }

    @Test
    fun writeEmptyObjectInsideCompactObject() {
        val output = buildString {
            YamlWriter(::append).apply {
                writeStartObject(true)
                writeFieldName("map")
                writeStartObject()
                writeEndObject()
                writeEndObject()
            }
        }

        assertEquals("{map: {}}\n", output)
    }

    @Test
    fun writeYamlIndoubleArrayAndTag() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()
                writeTag("!tag")
                writeStartArray()
                writeValue("1")
                writeValue("2")
                writeEndArray()
                writeTag("!tag")
                writeStartArray()
                writeValue("3")
                writeValue("4")
                writeEndArray()
                writeEndArray()
            }
        }

        assertEquals(
            """
            - !tag
              - 1
              - 2
            - !tag
              - 3
              - 4

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYamlIndoubleArrayWithLessComplexChild() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()
                writeStartArray(true)
                writeValue("1")
                writeValue("2")
                writeEndArray()
                writeStartArray(true)
                writeValue("3")
                writeValue("4")
                writeEndArray()
                writeEndArray()
            }
        }

        assertEquals(
            """
            - [1, 2]
            - [3, 4]

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYamlInlessComplexDoubleArray() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray(true)
                writeStartArray() // should be automatically simple
                writeValue("1")
                writeValue("2")
                writeEndArray()
                writeStartArray()
                writeValue("3")
                writeValue("4")
                writeEndArray()
                writeEndArray()
            }
        }

        assertEquals(
            """
            [[1, 2],[3, 4]]

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYAMLWithTags() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeTag("!!omap")
                writeStartObject()
                writeFieldName("t1")
                writeTag("!!str")
                writeValue("true")
                writeFieldName("t2")
                writeTag("!!set")
                writeStartArray()
                writeTag("!!int")
                writeValue("30")
                writeEndArray()
                writeFieldName("t3")
                writeTag("!!omap")
                writeStartObject()
                writeFieldName("a1")
                writeValue("1")
                writeEndObject()
                writeFieldName("t4")
                writeTag("!!omap")
                writeStartObject(true)
                writeFieldName("a1")
                writeTag("!!int")
                writeValue("1")
                writeEndObject()
                writeFieldName("t5")
                writeTag("!!set")
                writeStartArray(true)
                writeTag("!!int")
                writeValue("30")
                writeEndArray()
                writeEndObject()
            }
        }

        assertEquals(
            """
            !!omap
            t1: !!str true
            t2: !!set
            - !!int 30
            t3: !!omap
              a1: 1
            t4: !!omap {a1: !!int 1}
            t5: !!set [!!int 30]

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYAMLWithTagsInArray() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject()
                writeFieldName("key")
                writeStartArray()
                writeTag("!Foo")
                writeStartObject()
                writeFieldName("k1")
                writeValue("30")
                writeEndObject()
                writeTag("!Bar")
                writeStartObject()
                writeFieldName("k2")
                writeValue("40")
                writeEndObject()
                writeEndArray()
                writeEndObject()
            }
        }

        assertEquals(
            """
            key:
            - !Foo
              k1: 30
            - !Bar
              k2: 40

            """.trimIndent(),
            output
        )
    }

    @Test
    fun writeYAMLWithComplexFields() {
        val output = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()
                writeStartObject()

                writeStartComplexField()
                writeStartArray()
                writeValue("a1")
                writeValue("a2")
                writeEndArray()
                writeEndComplexField()
                writeValue("value 1")

                writeStartComplexField()
                writeStartObject()
                writeFieldName("f1")
                writeValue("v1")
                writeFieldName("f2")
                writeValue("v2")
                writeEndObject()
                writeEndComplexField()
                writeTag("!tag")
                writeValue("value 2")

                writeStartComplexField()
                writeStartObject(true)
                writeFieldName("f1")
                writeValue("v1")
                writeFieldName("f2")
                writeValue("v2")
                writeEndObject()
                writeEndComplexField()
                writeStartArray()
                writeValue("a1")
                writeValue("a2")
                writeEndArray()

                writeStartComplexField()
                writeStartArray(true)
                writeValue("a1")
                writeValue("a2")
                writeEndArray()
                writeEndComplexField()
                writeStartObject()
                writeFieldName("f1")
                writeValue("v1")
                writeFieldName("f2")
                writeValue("v2")
                writeEndObject()

                writeEndObject()
                writeEndArray()
            }
        }

        assertEquals(
            """
            - ? - a1
                - a2
              : value 1
              ? f1: v1
                f2: v2
              : !tag value 2
              ? {f1: v1, f2: v2}
              :
              - a1
              - a2
              ? [a1, a2]
              : f1: v1
                f2: v2

            """.trimIndent(),
            output
        )
    }

    @Test
    fun rejectsAdditionalRootValuesBeforeWritingFragments() {
        for (root in listOf("scalar", "mapping", "sequence", "tagged")) {
            val sink = StringBuilder()
            val writer = YamlWriter { sink.append(it) }
            when (root) {
                "scalar" -> writer.writeInt(4)
                "mapping" -> { writer.writeStartObject(); writer.writeEndObject() }
                "sequence" -> { writer.writeStartArray(true); writer.writeEndArray() }
                "tagged" -> { writer.writeTag("!!str"); writer.writeString("first") }
            }
            val first = sink.toString()
            assertFailsWith<IllegalJsonOperation> { writer.writeInt(7) }
            assertFailsWith<IllegalJsonOperation> { writer.writeStartArray() }
            assertFailsWith<IllegalJsonOperation> { writer.writeStartObject(true) }
            assertFailsWith<IllegalJsonOperation> { writer.writeTag("!!str") }
            assertFailsWith<IllegalJsonOperation> { writer.writeFieldName("next") }
            assertEquals(first, sink.toString(), root)
        }
    }

    @Test
    fun rejectedFieldsAndClosuresLeaveNestingAndOutputIntact() {
        for (flow in listOf(false, true)) {
            val output = StringBuilder()
            val writer = YamlWriter { output.append(it) }
            writer.writeStartObject(flow)
            assertFailsWith<IllegalJsonOperation> { writer.writeStartArray(true) }
            writer.writeFieldName("key")
            assertFailsWith<IllegalJsonOperation> { writer.writeEndObject() }
            assertFailsWith<IllegalJsonOperation> { writer.writeFieldName("other") }
            writer.writeStartArray(true)
            assertFailsWith<IllegalJsonOperation> { writer.writeFieldName("invalid") }
            assertFailsWith<IllegalJsonOperation> { writer.writeEndObject() }
            writer.writeInt(42)
            writer.writeEndArray()
            assertFailsWith<IllegalJsonOperation> { writer.writeTag("!!str") }
            writer.writeEndObject()
            assertEquals(if (flow) "{key: [42]}" else "key: [42]", output.toString().trimEnd())
        }
    }

    @Test
    fun notStartWithUnallowedYAMLTypes() {
        val _ = buildString {
            YamlWriter {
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
            YamlWriter {
                append(it)
            }.apply {
                writeStartArray()

                // Should not be able to write end object after start array
                assertFailsWith<IllegalJsonOperation> {
                    writeEndObject()
                }

                // Should not be able to write fieldname to array
                assertFailsWith<IllegalJsonOperation> {
                    writeFieldName("test")
                }
            }
        }
    }

    @Test
    fun notAllowIllegalOperationsWithinAnObject() {
        val _ = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject()

                // Should not be able to write end array after start object
                assertFailsWith<IllegalJsonOperation> {
                    writeEndArray()
                }

                // Should not be able to write value before a fieldname
                assertFailsWith<IllegalJsonOperation> {
                    writeValue("false")
                }

                // Should not be able to write string value before a fieldname
                assertFailsWith<IllegalJsonOperation> {
                    writeString("test")
                }
            }
        }
    }

    @Test
    fun notAllowIllegalOperationsAfterAnObjectFieldName() {
        val _ = buildString {
            YamlWriter {
                append(it)
            }.apply {
                writeStartObject()
                writeFieldName("field")

                // Should not be able to write end array after fieldname
                assertFailsWith<IllegalJsonOperation> {
                    writeEndArray()
                }

                // Should not be able to write end object after fieldname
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
