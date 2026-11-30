package maryk.core.yaml

private val documentStart = Regex(
    "^---(?=[ \\t\\r\\n]|$)[ \\t]*(?:#[^\\r\\n]*)?(?:\\r\\n|[\\r\\n])?",
    RegexOption.MULTILINE,
)
private val documentEnd = Regex("^\\.\\.\\.(?=[ \\t\\r\\n]|$)", RegexOption.MULTILINE)
private val directive = Regex("^%", RegexOption.MULTILINE)

/** Splits a text input at explicit root document markers for independent record decoding. */
fun splitMarykYamlDocuments(content: String): Sequence<String> = sequence {
    var start = 0
    var searchFrom = 0
    var explicit = false
    for (marker in documentStart.findAll(content)) {
        val boundary = marker.range.first
        // A directive before an explicit start belongs to the following document.
        val prefix = content.substring(searchFrom, boundary)
        val directiveStart = directive.find(prefix)?.range?.first?.plus(searchFrom)
        val previous = content.substring(start, directiveStart ?: boundary)
        if (directiveStart != null && previous.hasYamlContent() && !documentEnd.containsMatchIn(previous)) {
            throw IllegalArgumentException("Expected a YAML end marker before directives for the next document.")
        }
        if (explicit || previous.hasYamlContent()) yield(previous)
        searchFrom = marker.range.last + 1
        start = directiveStart ?: searchFrom
        explicit = true
    }
    val tail = content.substring(start)
    if (explicit || tail.hasYamlContent()) yield(tail)
}

/** Returns the document body and rejects content after its explicit end marker. */
fun marykYamlDocumentBody(document: String): String {
    val end = documentEnd.find(document) ?: return document
    require(!document.substring(end.range.last + 1).hasYamlContent()) {
        "Unexpected YAML content after document end marker."
    }
    return document.substring(0, end.range.first)
}

private fun String.hasYamlContent(): Boolean =
    lineSequence().any { it.isNotBlank() && !it.trimStart().startsWith('#') }
