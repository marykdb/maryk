package io.maryk.cli

internal data class TerminalYaml(val lines: List<String>, val shortened: Boolean)

internal fun renderTerminalYaml(yaml: String, preview: Boolean): TerminalYaml = if (preview) {
    renderTerminalYaml(preview = true) { write -> write(yaml.trimEnd()) }
} else {
    TerminalYaml(sanitizeYaml(yaml).trimEnd().lines(), shortened = false)
}

/** Collect display lines directly from the YAML writer, without retaining a second copy of the document. */
internal fun renderTerminalYaml(preview: Boolean, render: ((String) -> Unit) -> Unit): TerminalYaml {
    val lines = mutableListOf<String>()
    var pending = StringBuilder()
    var lineTruncated = false
    var shortened = false

    fun finishLine() {
        if (lineTruncated && pending.lastOrNull()?.isHighSurrogate() == true) {
            pending.setLength(pending.length - 1)
        }
        val line = sanitizeYaml(pending.toString())
        lines += if (lineTruncated) "$line…" else line
        shortened = shortened || lineTruncated
        pending = StringBuilder()
        lineTruncated = false
    }

    render { chunk ->
        var start = 0
        while (start < chunk.length) {
            val newline = chunk.indexOf('\n', start)
            val end = if (newline < 0) chunk.length else newline
            val retainedEnd = if (preview) minOf(end, start + (MAX_PREVIEW_LINE_CHARS - pending.length)) else end
            pending.append(chunk, start, retainedEnd)
            lineTruncated = lineTruncated || retainedEnd < end
            if (newline >= 0) finishLine()
            start = end + 1
        }
    }
    finishLine()
    while (lines.size > 1 && lines.last().isBlank()) lines.removeAt(lines.lastIndex)
    lines[lines.lastIndex] = lines.last().trimEnd()
    return TerminalYaml(lines, shortened)
}

/** Collect a compact preview as YAML is written, retaining only enough text to detect truncation. */
internal fun compactTextPrefix(limit: Int, render: ((String) -> Unit) -> Unit): String {
    if (limit <= 0) return ""
    val result = StringBuilder()
    var spacePending = false
    var contentPastLimit = false
    render { chunk ->
        for (char in chunk) {
            if (result.length == limit) {
                if (!result.last().isWhitespace() || contentPastLimit) break
                contentPastLimit = !char.isWhitespace()
                continue
            }
            if (char == ' ' || char in '\t'..'\r') {
                spacePending = result.isNotEmpty()
            } else if (result.isNotEmpty() || !char.isWhitespace()) {
                if (spacePending) {
                    result.append(' ')
                    spacePending = false
                }
                if (result.length < limit) {
                    result.append(char)
                } else {
                    contentPastLimit = !char.isWhitespace()
                }
            }
        }
    }
    return if (contentPastLimit) result.toString() else result.toString().trimEnd()
}

private const val MAX_PREVIEW_LINE_CHARS = 256
private val terminalAnsiEscape = Regex("\\u001B\\[[0-?]*[ -/]*[@-~]|\\u009B[0-?]*[ -/]*[@-~]")

private fun sanitizeYaml(value: String): String {
    val text = if ('\u001B' in value || '\u009B' in value) terminalAnsiEscape.replace(value, "") else value
    return if (text.any(::isHiddenControl)) text.filterNot(::isHiddenControl) else text
}

private fun isHiddenControl(char: Char): Boolean = char != '\n' && char != '\t' && char.isISOControl()
