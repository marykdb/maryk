package maryk.yaml

import kotlin.test.Test

class LiteralStringReaderTest {
    @Test
    fun explicitIndentWithoutContentHasNoFinalBreakToClip() {
        for (marker in listOf("|", ">")) {
            for ((chomp, expected) in listOf("" to "", "-" to "", "+" to "\n\n")) {
                createYamlReader("value: " + marker + "2" + chomp + "\n  \n \n").apply {
                    assertStartObject()
                    assertFieldName("value")
                    assertValue(expected)
                    assertEndObject()
                    assertEndDocument()
                }
            }
        }
    }

    @Test
    fun longBlockKeepsItsContentsAndFollowingField() {
        val line = "small line of text ".repeat(20)
        val body = ("  $line\n").repeat(128)
        for ((marker, separator) in listOf("|" to "\n", ">" to " ")) {
            YamlReader("value: $marker-\n" + body + "next: true\n").apply {
                assertStartObject()
                assertFieldName("value")
                assertValue(List(128) { line }.joinToString(separator))
                assertFieldName("next")
                assertValue(true)
                assertEndObject()
                assertEndDocument()
            }
        }
    }

    @Test
    fun keepsSpacesBeyondExplicitIndentAtEndOfInput() {
        for (marker in listOf("|", ">")) {
            for (chomp in listOf("", "-", "+")) {
                createYamlReader("${marker}2$chomp\n   ").assertValue("  ")
                createYamlReader("text: ${marker}2$chomp\n   ").apply {
                    assertStartObject()
                    assertFieldName("text")
                    assertValue(" ")
                    assertEndObject()
                }
            }
        }
    }

    @Test
    fun finalLiteralValueClosesItsMappingWithoutAnExtraNull() {
        for (suffix in listOf("", "\n")) {
            createYamlReader("text: |-\n  first\n  second$suffix").apply {
                assertStartObject()
                assertFieldName("text")
                assertValue("first\nsecond")
                assertEndObject()
            }
            createYamlReader("outer:\n  text: |-\n    first\n    second$suffix").apply {
                assertStartObject()
                assertFieldName("outer")
                assertStartObject()
                assertFieldName("text")
                assertValue("first\nsecond")
                assertEndObject()
                assertEndObject()
            }
        }
    }

    @Test
    fun failOnLiteralStringWithoutBreak() {
        createYamlReader("  | test").apply {
            assertInvalidYaml()
        }
    }

    @Test
    fun rejectsUnpairedSurrogates() {
        val surrogate = charArrayOf(0xD800.toChar()).concatToString()
        createYamlReader("|\n $surrogate").assertInvalidYaml()
    }

    @Test
    fun failOnInvalidIndent() {
        createYamlReader("""
            |   |
            | test
        """.trimMargin()).apply {
            assertInvalidYaml()
        }
    }

    @Test
    fun readLiteralString() {
        createYamlReader("""
            ||
            |
            | test
            | another
            |  line
            |
            |  - haha
        """.trimMargin() + "\n").apply {
            assertValue("\ntest\nanother\n line\n\n - haha\n")
        }
    }

    @Test
    fun readLiteralStringInArray() {
        createYamlReader("""
            |- |
            |  test
            |- |
            |  test2
        """.trimMargin() + "\n").apply {
            assertStartArray()
            assertValue("test\n")
            assertValue("test2\n")
            assertEndArray()
        }
    }


    @Test
    fun failOnInvalidPresetIndent() {
        createYamlReader("""
            | |3
            |  test
        """.trimMargin()).apply {
            assertInvalidYaml()
        }
    }

    @Test
    fun readWithPresetIndent() {
        createYamlReader("""
            | |7
            |         test
        """.trimMargin() + "\n").apply {
            assertValue("  test\n")
        }
    }

    @Test
    fun preserveExactSurplusIndentWithPresetIndent() {
        createYamlReader("""
            | |2
            |    test
        """.trimMargin() + "\n").apply {
            assertValue("  test\n")
        }
    }

    @Test
    fun readWithStripChompIndent() {
        createYamlReader("""
            | |-
            | test
            |
            |
        """.trimMargin()).apply {
            assertValue("test")
        }
    }


    @Test
    fun readWithKeepChompIndent() {
        createYamlReader("""
            | |+
            | test
            |
            |
        """.trimMargin()).apply {
            assertValue("test\n\n")
        }
    }

    @Test
    fun readWithClipChompIndent() {
        createYamlReader("""
            | |
            | test
            |
            |
        """.trimMargin()).apply {
            assertValue("test\n")
        }
    }

    @Test
    fun readWithArrayWithMultipleChompsIndent() {
        createYamlReader("""
            | - |
            |   test1
            |
            |
            | - |+
            |   test2
            |
            |
            |#ignore
            | - |-
            |   test3
            |
            |
            | - |-2
            |   test4
        """.trimMargin()).apply {
            assertStartArray()
            assertValue("test1\n")
            assertValue("test2\n\n\n")
            assertValue("test3")
            assertValue("test4")
            assertEndArray()
        }
    }
}
