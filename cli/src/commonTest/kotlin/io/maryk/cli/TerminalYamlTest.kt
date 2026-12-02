package io.maryk.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalYamlTest {
    @Test
    fun rendersChunksWithTheSameLineBreaksAndControlsAsACompleteDocument() {
        val chunks = listOf("header: ", "text\r\n\n - ", "\u001B[", "31mvalue\u001B[0m\t \n \n")
        val rendered = renderTerminalYaml(preview = false) { write -> chunks.forEach(write) }

        assertEquals(renderTerminalYaml(chunks.joinToString(""), preview = false), rendered)
        assertFalse(rendered.shortened)
    }

    @Test
    fun shortensLongLinesWithoutCuttingUnicodeOrLosingTheNextLine() {
        val first = "a".repeat(255)
        val rendered = renderTerminalYaml(preview = true) { write ->
            write(first + "\uD83C")
            write("\uDF0Dtail\nnext: ")
            write("value\n")
        }

        assertEquals(listOf("$first…", "next: value"), rendered.lines)
        assertTrue(rendered.shortened)
    }

    @Test
    fun keepsOnlyTheRequestedPrefixAcrossYamlChunks() {
        fun preview(limit: Int) = compactTextPrefix(limit) { append ->
            append(" \t title:")
            append("\n   ")
            append("large value")
            append("x".repeat(4_000))
        }

        assertEquals("title: large", preview(12))
        assertEquals("title: ", preview(7))
    }

    @Test
    fun dropsTrailingWhitespaceFromACompleteSummary() {
        val result = compactTextPrefix(50) { append ->
            append("first:  one")
            append("\nsecond:\t")
            append(" two\r\n")
        }

        assertEquals("first: one second: two", result)
    }

    @Test
    fun trimsWhitespaceAtTheLimitOnlyWhenTheRestIsBlank() {
        val prefix = "text\u00A0"
        assertEquals("text", compactTextPrefix(5) { write -> write("$prefix\t  ") })
        assertEquals(prefix, compactTextPrefix(5) { write ->
            write(prefix)
            write(" more")
        })
    }
}
