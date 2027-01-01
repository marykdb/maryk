package maryk.core.properties.definitions.index

fun splitStringForIndex(value: String, splitOn: SplitOn): List<String> = when (splitOn) {
    SplitOn.Whitespace -> buildList { value.forEachWhitespaceToken { add(it) } }
    SplitOn.WordBoundary -> splitOnWordBoundaries(value)
}

internal inline fun String.forEachWhitespaceToken(emit: (String) -> Unit) {
    var start = 0
    for (index in indices) {
        when (this[index]) {
            ' ', '\t', '\n', '\r' -> {
                if (start < index) emit(substring(start, index))
                start = index + 1
            }
        }
    }
    if (start < length) emit(substring(start))
}

private fun splitOnWordBoundaries(value: String): List<String> {
    val parts = mutableListOf<String>()
    val current = StringBuilder()

    fun flush() {
        if (current.isNotEmpty()) {
            parts += current.toString()
            current.clear()
        }
    }

    for (char in value) {
        if (char.isWhitespace() || char in nameBoundaryChars) {
            flush()
        } else {
            current.append(char)
        }
    }
    flush()

    return parts
}

private val nameBoundaryChars = setOf('-', '‐', '‑', '‒', '–', '—')
