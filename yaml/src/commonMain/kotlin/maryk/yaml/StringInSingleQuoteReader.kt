package maryk.yaml

import maryk.json.ExceptionWhileReadingJson
import maryk.json.JsonToken
import maryk.json.TokenType
import maryk.lib.extensions.isSpacing

/**
 * Reads a single quoted string.
 * Pass [tag] to set type on Value.
 * [jsonTokenCreator] creates the right jsonToken. Could be field name or value.
 */
internal fun IsYamlCharReader.singleQuoteString(
    tag: TokenType?,
    extraIndentAtStart: Int,
    jsonTokenCreator: JsonTokenCreator
): JsonToken {
    var aQuoteFound = false
    val storedValue = StringBuilder()

    try {
        read() // skip starting quote

        loop@ while (true) {
            if (lastChar == '\'') {
                if (aQuoteFound) {
                    storedValue.append(lastChar)
                    aQuoteFound = false
                } else {
                    aQuoteFound = true
                }
            } else {
                if (aQuoteFound) {
                    break@loop
                } else if (lastChar.isQuotedWhitespace()) {
                    readQuotedWhitespace(storedValue)
                    continue@loop
                } else {
                    validateRawYamlScalarCharacter(lastChar, allowQuotedNonC0 = true)
                    storedValue.append(lastChar)
                }
            }
            read()
        }

        val value = storedValue.toString()
        validateYamlScalar(value)
        return jsonTokenCreator(value, false, tag, extraIndentAtStart)
    } catch (e: ExceptionWhileReadingJson) {
        this.yamlReader.hasException = true

        if (aQuoteFound) {
            val value = storedValue.toString()
            validateYamlScalar(value)
            return jsonTokenCreator(value, false, tag, extraIndentAtStart)
        } else {
            throw InvalidYamlContent("Single quoted string was never closed")
        }
    }
}

// The character source normalizes LF, CRLF and CR to LF before scalar parsing.
internal fun Char.isQuotedWhitespace() = this == '\n' || isSpacing()

internal fun IsYamlCharReader.readQuotedWhitespace(value: StringBuilder, escapedBreak: Boolean = false) {
    val contentEnd = value.length
    while (lastChar.isSpacing()) {
        value.append(lastChar)
        read()
    }
    if (lastChar != '\n') return

    value.setLength(contentEnd)
    do {
        read()
        while (lastChar.isSpacing()) read()
        if (lastChar == '\n') value.append('\n')
    } while (lastChar == '\n')

    if (!escapedBreak && value.length == contentEnd) value.append(' ')
}
