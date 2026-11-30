package maryk.yaml

import maryk.json.JsonToken
import maryk.json.ValueType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DocumentReaderTest {
    @Test
    fun documentMarkersCloseBlockCollectionsAndKeepPendingNulls() {
        for (lineBreak in listOf("\n", "\r\n", "\r")) {
            val documents = "row:\n  - plain\n  -\nempty:\n---\nnext\n".replace("\n", lineBreak)
            var offset = 0
            for (reader in listOf(YamlReader(documents), YamlReader { documents.getOrNull(offset++) })) {
                reader.apply {
                    assertStartObject()
                    assertFieldName("row")
                    assertStartArray()
                    assertValue("plain")
                    assertValue(null, ValueType.Null)
                    assertEndArray()
                    assertFieldName("empty")
                    assertValue(null, ValueType.Null)
                    assertEndObject()
                    assertStartDocument()
                    assertValue("next")
                    assertEndDocument()
                }
            }
        }
        for (marker in listOf("...", "... # end\n", "---")) for (emptyItem in listOf(false, true)) {
            val body = if (emptyItem) "- plain\n-\n" else "- plain\n"
            createYamlReader(body + marker).apply {
                assertStartArray()
                assertValue("plain")
                if (emptyItem) assertValue(null, ValueType.Null)
                assertEndArray()
                if (marker == "---") assertStartDocument()
                assertEndDocument()
            }
        }
    }

    @Test
    fun documentMarkerLookalikesRemainData() {
        val yaml = "...name: one\n---name: two\nvalue: |\n  ---\n  ...\n...\ntrailing"
        var offset = 0
        YamlReader { yaml.getOrNull(offset++) }.apply {
            assertStartObject()
            assertFieldName("...name")
            assertValue("one")
            assertFieldName("---name")
            assertValue("two")
            assertFieldName("value")
            assertValue("---\n...\n")
            assertEndObject()
            assertEndDocument()
            assertEquals(yaml.indexOf("trailing"), offset)
        }
    }

    @Test
    fun documentStartAtEofSurvivesPreviousNonPlainValues() {
        for (start in listOf("\"plain\"", "[plain]", "{row: plain}", "  plain")) {
            val reader = createYamlReader("$start\n---")
            val tokens = generateSequence { reader.nextToken() }.take(12).takeWhile { it !is JsonToken.EndDocument }.toList()
            assertEquals(JsonToken.StartDocument, tokens.last(), start)
        }
    }

    @Test
    fun nonBreakingSpacesStayInsidePlainValuesAndKeys() {
        val space = '\u00a0'
        for (value in listOf("$space", "${space}head", "tail$space", "label:${space}value")) {
            createYamlReader("$value\n...").apply {
                assertValue(value)
                assertEndDocument()
            }
            for (yaml in listOf("$value: $value\n", "{$value: $value}\n")) {
                createYamlReader(yaml).apply {
                    assertStartObject()
                    assertFieldName(value)
                    assertValue(value)
                    assertEndObject()
                    assertEndDocument()
                }
            }
            for (yaml in listOf("- $value\n", "[$value]\n")) {
                createYamlReader(yaml).apply {
                    assertStartArray()
                    assertValue(value)
                    assertEndArray()
                    assertEndDocument()
                }
            }
        }
        createYamlReader("first: tail$space\n  continued\n").apply {
            assertStartObject()
            assertFieldName("first")
            assertValue("tail$space continued")
            assertEndObject()
            assertEndDocument()
        }
    }

    @Test
    fun plainRootScalarEndsAtDocumentEndMarker() {
        for (marker in listOf("...", "...\n", "... # end\n")) {
            createYamlReader("plain\n$marker").apply {
                assertValue("plain")
                assertEndDocument()
            }
        }
    }

    @Test
    fun plainRootScalarEndsAtNextDocumentMarker() {
        for (beforeMarker in listOf("\n", " # inline\n", "\n# comment\n")) {
            createYamlReader("plain${beforeMarker}---\nnext\n").apply {
                assertValue("plain")
                assertStartDocument()
                assertValue("next")
                assertEndDocument()
            }
        }
        createYamlReader("plain\n---").apply {
            assertValue("plain")
            assertStartDocument()
            assertEndDocument()
        }
    }

    @Test
    fun plainRootDocumentEndMarkerLeavesFollowingInputUnread() {
        val yaml = "plain\n...\ntrailing"
        var index = 0
        YamlReader { yaml.getOrNull(index++) }.apply {
            assertValue("plain")
            assertEndDocument()
            assertEquals(yaml.indexOf("trailing"), index)
        }
    }

    @Test
    fun plainRootScalarContinuesThroughMarkerPrefixesAndIndentedMarkers() {
        createYamlReader("plain\n...word\n---word\n ...\n ---").apply {
            assertValue("plain ...word ---word ... ---")
            assertEndDocument()
        }
        for (suffix in listOf(".", "..", "-", "--")) {
            createYamlReader("plain\n$suffix").apply {
                assertValue("plain $suffix")
                assertEndDocument()
            }
        }
    }

    @Test
    fun markerPrefixesWithNoSeparationRemainPlainScalars() {
        for (scalar in listOf("---pending", "...pending", "--", "..", ".")) {
            createYamlReader(scalar).apply {
                assertValue(scalar)
                assertEndDocument()
            }
        }
        createYamlReader("{value: valid}\n...extra").apply {
            assertStartObject()
            assertFieldName("value")
            assertValue("valid")
            assertEndObject()
            assertValue("...extra")
        }
    }

    @Test
    fun sequenceIndicatorAtEndOfInputKeepsItsEmptyItem() {
        for (terminator in listOf("", "\n")) {
            createYamlReader("-$terminator").apply {
                assertStartArray()
                assertValue(null, ValueType.Null)
                assertEndArray()
                assertEndDocument()
            }
            createYamlReader("items:\n  -$terminator").apply {
                assertStartObject()
                assertFieldName("items")
                assertStartArray()
                assertValue(null, ValueType.Null)
                assertEndArray()
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun emptyRootBlockScalarsDoNotConsumeDocumentMarkers() {
        for (style in listOf("|", ">")) {
            createYamlReader("$style # empty\n...\n").apply {
                assertValue("")
                assertEndDocument()
            }
            createYamlReader("$style # empty\n---\nnext\n").apply {
                assertValue("")
                assertStartDocument()
                assertValue("next")
                assertEndDocument()
            }
        }
    }

    @Test
    fun resetsDirectivesBetweenDocuments() {
        createYamlReader(
            """
            |%YAML 1.2
            |---
            | first
            |---
            |%YAML 1.2
            |---
            """.trimMargin()
        ).apply {
            assertValue("first")
            assertStartDocument()
            assertEndDocument()
        }
    }

    @Test
    fun rejectsYamlDirectiveWithNonDotVersionSeparator() {
        assertFailsWith<InvalidYamlContent> {
            createYamlReader("%YAML 1x2\n---").nextToken()
        }
    }

    @Test
    fun readDocument() {
        createYamlReader("""
        |%YAML 1.2
        |# Comment
        |---
        |  Test
        |---
        | Test2
        |---
        |    Hoho
        |...
        """.trimMargin()).apply {
            assertValue("Test")
            assertStartDocument()
            assertValue("Test2")
            assertStartDocument()
            assertValue("Hoho")
            assertEndDocument()
        }
    }

    @Test
    fun readCommentWithDirective() {
        createYamlReader("""
        |%YAML 1.2
        |# Comment
        |---
        """.trimMargin()).apply {
            assertEndDocument()
        }
    }

    @Test
    fun readMultiLineComment() {
        createYamlReader("""
        |  # Comment
        |  # Line 2
        """.trimMargin()).apply {
            assertEndDocument()
        }
    }

    @Test
    fun failOnWrongIndent() {
        createYamlReader("""
        |  k1: 1
        | k2: 2
        """.trimMargin()).apply {
            assertStartObject()
            assertFieldName("k1")
            assertValue(1, ValueType.Int)
            assertEndObject()
            assertInvalidYaml()
        }
    }

    @Test
    fun failOnWrongWithCommentIndent() {
        createYamlReader("""
        |  k1: 1
        |
        |   # ignore
        |
        | k2: 2
        """.trimMargin()).apply {
            assertStartObject()
            assertFieldName("k1")
            assertValue(1, ValueType.Int)
            assertEndObject()
            assertInvalidYaml()
        }
    }

    @Test
    fun failOnWrongerIndent() {
        createYamlReader("""
        |  k1: 1
        |k2: 2
        """.trimMargin()).apply {
            assertStartObject()
            assertFieldName("k1")
            assertValue(1, ValueType.Int)
            assertEndObject()
            assertInvalidYaml()
        }
    }

    @Test
    fun failOnWrongArrayIndent() {
        createYamlReader("""
        |  k1: 1
        |--
        """.trimMargin()).apply {
            assertStartObject()
            assertFieldName("k1")
            assertValue(1.toLong())
            assertEndObject()
            assertInvalidYaml()
        }
    }

    @Test
    fun failOnMultipleDirectivesBlocks() {
        createYamlReader("""
        |%YAML 1.2
        |---
        |%YAML 1.2
        """.trimMargin()).apply {
            assertInvalidYaml()
        }
    }

    @Test
    fun failOnNoCloseOfDirectiveWithDocumentIndicator() {
        createYamlReader("""
        |%YAML 1.2
        |test
        """.trimMargin()).apply {
            assertInvalidYaml()
        }
    }

    @Test
    fun readsQuotedSingleDashAsScalar() {
        createYamlReader("'-'").apply {
            assertValue("-")
            assertEndDocument()
        }
    }

    @Test
    fun readsNegativeRootScalarAsNumber() {
        createYamlReader("-2").apply {
            assertValue(-2, ValueType.Int)
            assertEndDocument()
        }
    }

    @Test
    fun readDoubleDash() {
        createYamlReader("""
        |-- test
        """.trimMargin()).apply {
            assertValue("-- test")
        }
    }

    @Test
    fun readSingleDotBreak() {
        createYamlReader("""
        |.
        """.trimMargin()).apply {
            assertValue(".")
        }
    }

    @Test
    fun readSingleDot() {
        createYamlReader("""
        |. test
        """.trimMargin()).apply {
            assertValue(". test")
        }
    }

    @Test
    fun readDoubleDot() {
        createYamlReader("""
        |.. dot
        """.trimMargin()).apply {
            assertValue(".. dot")
        }
    }

    @Test
    fun readDoubleDotBreak() {
        createYamlReader("""
        |..
        """.trimMargin()).apply {
            assertValue("..")
        }
    }

    @Test
    fun readEndDocument() {
        createYamlReader("""
        |...
        """.trimMargin()).apply {
            assertEndDocument()
        }
    }
}
