package maryk.core.yaml

private val documentStart = Regex(
    "---(?=[ \\t\\r\\n]|(?![\\s\\S]))[ \\t]*(?:#[^\\r\\n]*)?(?:\\r\\n|[\\r\\n])?",
)
private val documentEnd = Regex("\\.\\.\\.(?=[ \\t\\r\\n]|(?![\\s\\S]))")
private val directive = Regex("%")
private val lineBreaks = charArrayOf('\r', '\n')

private fun Regex.rootMarkers(text: String): Sequence<MatchResult> = sequence {
    var lineStart = 0
    while (lineStart < text.length) {
        matchAt(text, lineStart)?.let { yield(it) }
        val lineEnd = text.indexOfAny(lineBreaks, lineStart)
        if (lineEnd == -1) break
        lineStart = lineEnd + 1
        if (text[lineEnd] == '\r' && text.getOrNull(lineStart) == '\n') lineStart++
    }
}

/** Splits a text input at explicit root document markers for independent record decoding. */
fun splitMarykYamlDocuments(content: String): Sequence<String> = sequence {
    var start = 0
    var searchFrom = 0
    var explicit = false
    for (marker in documentStart.rootMarkers(content)) {
        val boundary = marker.range.first
        // A directive before an explicit start belongs to the following document.
        val prefix = content.substring(searchFrom, boundary)
        val directiveStart = directive.rootMarkers(prefix).firstOrNull()?.range?.first?.plus(searchFrom)
        val previous = content.substring(start, directiveStart ?: boundary)
        if (directiveStart != null && previous.hasYamlContent() && documentEnd.rootMarkers(previous).none()) {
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
    val end = documentEnd.rootMarkers(document).firstOrNull() ?: return document
    require(!document.substring(end.range.last + 1).hasYamlContent()) {
        "Unexpected YAML content after document end marker."
    }
    return document.substring(0, end.range.first)
}

private fun String.hasYamlContent(): Boolean =
    lineSequence().map { it.trimStart(' ', '\t') }.any { it.isNotEmpty() && !it.startsWith('#') }
