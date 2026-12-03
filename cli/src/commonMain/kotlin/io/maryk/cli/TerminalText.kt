package io.maryk.cli

internal fun String.toTerminalText(): String = buildString {
    this@toTerminalText.forEach { character ->
        when (character) {
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\u001B' -> append("\\u001b")
            else -> {
                if (character.isTerminalControl()) {
                    append("\\u")
                    append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
    }
}

/** Command results are already split into lines; embedded delimiters are data. */
internal fun String.toTerminalOutput(): String = toTerminalText()

private fun Char.isTerminalControl(): Boolean =
    isISOControl() || code == 0x061c || code in 0x200e..0x200f ||
        code in 0x2028..0x202e || code in 0x2066..0x2069
