package maryk.core.yaml

import maryk.json.JsonToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class MarykYamlDocumentsTest {
    @Test
    fun treatsTheStartMarkerAndItsInlineValueAsOneDocument() {
        for (lineBreak in listOf("\n", "\r\n", "\r")) {
            val input = listOf("# preamble", "--- {a: 1}", "... # end", "--- {a: 2}", "--- # empty")
                .joinToString(lineBreak)
            val documents = splitMarykYamlDocuments(input).toList()
            assertEquals(listOf("{a: 1}${lineBreak}... # end$lineBreak", "{a: 2}$lineBreak", ""), documents)
            assertEquals("{a: 1}$lineBreak", marykYamlDocumentBody(documents[0]))
            for (document in documents.take(2)) assertIs<JsonToken.StartObject>(MarykYamlReader(document).nextToken())
        }
        assertFailsWith<IllegalArgumentException> { marykYamlDocumentBody("{a: 1}\n... extra") }
    }

    @Test
    fun keepsDirectivesAndIndentedMarkerTextWithTheCorrectRecord() {
        val first = "label: |+\n  --- # scalar content\n  ...\n\n...\n"
        val second = "%YAML 1.2\n---\nlabel: other\n"
        val documents = splitMarykYamlDocuments(first + second).toList()
        assertEquals(listOf(first, second), documents)
        assertEquals(first.removeSuffix("...\n"), marykYamlDocumentBody(documents[0]))
        for (document in documents) assertIs<JsonToken.StartObject>(MarykYamlReader(document).nextToken())
    }

    @Test
    fun treatsUnicodeSeparatorsAsScalarContent() {
        for (separator in listOf('\u0085', '\u2028', '\u2029')) {
            val scalar = "label: East${separator}... # comment"
            val quoted = "label: \"East${separator}--- West\""
            assertEquals(scalar, marykYamlDocumentBody(scalar))
            assertEquals(listOf(quoted), splitMarykYamlDocuments(quoted).toList())
            val document = "$scalar\r\n...\r\n"
            assertEquals("$scalar\r\n", marykYamlDocumentBody(document))
            assertEquals(listOf("---$separator"), splitMarykYamlDocuments("---$separator").toList())
            assertEquals(listOf(separator.toString()), splitMarykYamlDocuments(separator.toString()).toList())
        }
    }
}
