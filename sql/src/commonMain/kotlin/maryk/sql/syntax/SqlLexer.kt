package maryk.sql.syntax

import maryk.sql.equalsAsciiIgnoreCase

internal enum class SqlTokenKind {
    IDENTIFIER,
    QUOTED_IDENTIFIER,
    STRING,
    NUMBER,
    PARAMETER,
    SYMBOL,
    EOF,
}

internal data class SqlToken(
    val kind: SqlTokenKind,
    val text: String,
    val position: Int,
) {
    fun isKeyword(keyword: String): Boolean =
        kind == SqlTokenKind.IDENTIFIER && text.equalsAsciiIgnoreCase(keyword)

    fun isSymbol(symbol: String): Boolean = kind == SqlTokenKind.SYMBOL && text == symbol
}

internal const val DEFAULT_MAX_SQL_TOKENS = 16_384
internal const val DEFAULT_MAX_SQL_PARAMETERS = 1_024
private const val MAX_SQL_LENGTH = 64 * 1024

/** Applies the lexical resource limits shared by read and write statements. */
internal fun validateSqlText(text: String) {
    val tokens = SqlLexer(text, DEFAULT_MAX_SQL_TOKENS).tokenize()
    if (tokens.count { it.kind == SqlTokenKind.PARAMETER } > DEFAULT_MAX_SQL_PARAMETERS) {
        throw SqlParseException("Parameter limit of $DEFAULT_MAX_SQL_PARAMETERS exceeded", text.length)
    }
}

internal class SqlLexer(
    private val text: String,
    private val maxTokens: Int,
) {
    private var index = 0
    private val tokens = mutableListOf<SqlToken>()
    private var count = 0
    private var retain = true

    /** Classification still validates the full statement and all token limits. */
    fun tokenize(retainAfterFirst: ((SqlToken) -> Boolean)? = null): List<SqlToken> {
        if (text.length > MAX_SQL_LENGTH) {
            fail("SQL text exceeds the $MAX_SQL_LENGTH character limit", MAX_SQL_LENGTH)
        }
        if (maxTokens < 1) fail("Token limit must be positive", 0)
        validateSurrogates()

        var decide = retainAfterFirst
        while (index < text.length) {
            when {
                text[index].isWhitespace() -> index++
                startsWith("--") -> skipLineComment()
                startsWith("/*") -> skipBlockComment()
                text[index] == '\'' -> readDelimited(SqlTokenKind.STRING, '\'')
                text[index] == '"' -> readDelimited(SqlTokenKind.QUOTED_IDENTIFIER, '"')
                text[index] == '?' -> addToken(SqlTokenKind.PARAMETER, "?", index++)
                text[index].isDigit() || text[index] == '.' && peekChar(1)?.isDigit() == true -> readNumber()
                text[index].isIdentifierStart() -> readIdentifier()
                else -> readSymbol()
            }
            if (decide != null && count > 0) {
                retain = decide(tokens.first())
                decide = null
            }
        }
        tokens += SqlToken(SqlTokenKind.EOF, "", text.length)
        return tokens
    }

    private fun validateSurrogates() {
        var characterIndex = 0
        while (characterIndex < text.length) {
            val code = text[characterIndex].code
            when {
                code in HIGH_SURROGATE_RANGE -> {
                    if (characterIndex + 1 >= text.length || text[characterIndex + 1].code !in LOW_SURROGATE_RANGE) {
                        fail("Unpaired high surrogate", characterIndex)
                    }
                    characterIndex += 2
                }
                code in LOW_SURROGATE_RANGE -> fail("Unpaired low surrogate", characterIndex)
                else -> characterIndex++
            }
        }
    }

    private fun skipLineComment() {
        index += 2
        while (index < text.length && text[index] != '\n' && text[index] != '\r') index++
    }

    private fun skipBlockComment() {
        val position = index
        index += 2
        while (index + 1 < text.length && !startsWith("*/")) index++
        if (index + 1 >= text.length) fail("Unterminated block comment", position)
        index += 2
    }

    private fun readDelimited(kind: SqlTokenKind, delimiter: Char) {
        val position = index++
        var start = index
        var value: StringBuilder? = null
        while (index < text.length) {
            val character = text[index++]
            if (character != delimiter) continue
            if (index < text.length && text[index] == delimiter) {
                if (retain) {
                    if (value == null) value = StringBuilder()
                    value.append(text, start, index)
                }
                start = ++index
            } else {
                val decoded = if (!retain) "" else value?.append(text, start, index - 1)?.toString()
                    ?: text.substring(start, index - 1)
                addToken(kind, decoded, position)
                return
            }
        }
        val description = if (kind == SqlTokenKind.STRING) "string literal" else "quoted identifier"
        fail("Unterminated $description", position)
    }

    private fun readNumber() {
        val position = index
        if (text[index] == '.') index++
        while (peekChar()?.isDigit() == true) index++
        if (peekChar() == '.' && peekChar(1) != '.') {
            index++
            while (peekChar()?.isDigit() == true) index++
        }
        if (peekChar() == 'e' || peekChar() == 'E') {
            val exponentPosition = index++
            if (peekChar() == '+' || peekChar() == '-') index++
            if (peekChar()?.isDigit() != true) fail("Expected exponent digits", exponentPosition)
            while (peekChar()?.isDigit() == true) index++
        }
        if (peekChar()?.isIdentifierStart() == true) {
            fail("Invalid character after numeric literal", index)
        }
        addToken(SqlTokenKind.NUMBER, if (retain) text.substring(position, index) else "", position)
    }

    private fun readIdentifier() {
        val position = index++
        while (peekChar()?.isIdentifierPart() == true) index++
        addToken(SqlTokenKind.IDENTIFIER, if (retain) text.substring(position, index) else "", position)
    }

    private fun readSymbol() {
        val position = index
        val symbol = when (val first = text[index++]) {
            '<' -> when (peekChar()) { '=' -> "<="; '>' -> "<>"; else -> "<" }
            '>' -> if (peekChar() == '=') ">=" else ">"
            '!' -> if (peekChar() == '=') "!=" else "!"
            '|' -> if (peekChar() == '|') "||" else "|"
            '(' -> "("
            ')' -> ")"
            ',' -> ","
            '.' -> "."
            '=' -> "="
            else -> if (retain) first.toString() else ""
        }
        if (symbol.length == 2) index++
        addToken(SqlTokenKind.SYMBOL, symbol, position)
    }

    private fun addToken(kind: SqlTokenKind, value: String, position: Int) {
        if (count >= maxTokens) fail("Token limit of $maxTokens exceeded", position)
        count++
        if (retain) tokens += SqlToken(kind, value, position)
    }

    private fun startsWith(value: String): Boolean = text.startsWith(value, index)

    private fun peekChar(offset: Int = 0): Char? = text.getOrNull(index + offset)

    private fun fail(message: String, position: Int): Nothing =
        throw SqlParseException("$message at position $position", position)

    private companion object {
        val HIGH_SURROGATE_RANGE = 0xD800..0xDBFF
        val LOW_SURROGATE_RANGE = 0xDC00..0xDFFF
    }
}

private fun Char.isIdentifierStart(): Boolean = this == '_' || isLetter() || code >= 0x80

private fun Char.isIdentifierPart(): Boolean = isIdentifierStart() || isDigit() || this == '$'
