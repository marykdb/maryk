package maryk.yaml

import kotlin.test.Test

class BlockScalarIndentationTest {
    @Test
    fun rootBlockStopsAtTheNextDocumentAfterTrailingBlankLines() {
        for (marker in listOf("|", ">")) {
            for ((chomp, expected) in listOf("-" to "text", "" to "text\n", "+" to "text\n\n")) {
                createYamlReader("$marker$chomp\n text\n\n---\nnext\n").apply {
                    assertValue(expected)
                    assertStartDocument()
                    assertValue("next")
                    assertEndDocument()
                }
            }
        }
    }

    @Test
    fun endOfInputDoesNotInventALineBreak() {
        for (marker in listOf("|", ">")) {
            createYamlReader("$marker\n text").assertValue("text")
            createYamlReader("$marker+\n text").assertValue("text")
            createYamlReader("$marker-\n text").assertValue("text")
        }
    }

    @Test
    fun bareDocumentIndicatorsUseTheDocumentIndentationBaseline() {
        for (marker in listOf("|", ">")) {
            createYamlReader("${marker}1-\ntext\n").assertValue("text")
            createYamlReader("${marker}2-\n text\n").assertValue("text")
            createYamlReader("  ${marker}2-\n   text\n").assertValue("text")
            createYamlReader("${marker}7-\n         text\n").assertValue("   text")
        }
    }

    @Test
    fun nestedIndicatorsKeepTheirCollectionBaseline() {
        for (marker in listOf("|", ">")) {
            createYamlReader("value: ${marker}1-\n text\n").apply {
                assertStartObject()
                assertFieldName("value")
                assertValue("text")
                assertEndObject()
            }
            createYamlReader("- ${marker}1-\n text\n").apply {
                assertStartArray()
                assertValue("text")
                assertEndArray()
            }
        }
    }
}
