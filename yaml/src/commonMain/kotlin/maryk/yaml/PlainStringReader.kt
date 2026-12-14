package maryk.yaml

import maryk.json.ExceptionWhileReadingJson
import maryk.json.JsonToken
import maryk.json.TokenType
import maryk.lib.extensions.isLineBreak
import maryk.lib.extensions.isSpacing
import maryk.yaml.PlainStyleMode.FLOW_MAP
import maryk.yaml.PlainStyleMode.FLOW_SEQUENCE

internal enum class PlainStyleMode {
    NORMAL, FLOW_SEQUENCE, FLOW_MAP
}

/**
 * Reads a plain String
 * Set [startWith] to set first characters
 * Pass [tag] to set type on Value.
 * Pass [extraIndent] to set how many indents were present before the plain string so it can be added as map start values
 * [flowMode] determines which characters can stop the reader
 * [jsonTokenCreator] creates the right jsonToken. Could be field name or value.
 */
internal fun IsYamlCharWithIndentsReader.plainStringReader(
    startWith: String,
    tag: TokenType?,
    flowMode: PlainStyleMode,
    extraIndent: Int,
    jsonTokenCreator: JsonTokenCreator
): JsonToken {
    val storedValue = StringBuilder(startWith)

    fun storeCharAndProceed() {
        validateRawYamlScalarCharacter(lastChar)
        storedValue.append(lastChar)
        read()
    }

    fun createToken(): JsonToken {
        val value = storedValue.toString().trim(Char::isYamlSeparation)
        validateYamlScalar(value)
        return jsonTokenCreator(value, true, tag, extraIndent)
    }

    try {
        loop@ while (true) {
            when (this.lastChar) {
                '\n', '\r' -> {
                    while (storedValue.lastOrNull()?.isSpacing() == true) {
                        storedValue.deleteAt(storedValue.lastIndex)
                    }

                    val endLine = yamlReader.lineNumber
                    var passedComment = false
                    val currentIndentCount = this.yamlReader.skipEmptyLinesAndCommentsAndCountIndents {
                        passedComment = true
                    }
                    val readerIndentCount = when {
                        flowMode != PlainStyleMode.NORMAL ->
                            indentCount() + extraIndent + if (this is MapItemsReader<*>) 1 else 0
                        this is MapItemsReader<*> -> plainContinuationIndent(extraIndent)
                        this is SequenceItemsReader<*> -> indentCount() + 1
                        else -> indentCount() + extraIndent
                    }

                    if (currentIndentCount < readerIndentCount || passedComment) {
                        // The scalar consumes its own tag. Passing it to the parent
                        // would also emit an empty tagged value while unwinding.
                        return this.endIndentLevel(currentIndentCount, null) {
                            createToken()
                        }
                    }

                    if (this is DocumentReader && this.yamlReader.isAtDocumentMarker()) return createToken()
                    val emptyLines = yamlReader.lineNumber - endLine - 1
                    if (emptyLines == 0) storedValue.append(' ')
                    else repeat(emptyLines) { storedValue.append('\n') }
                }
                ':' -> {
                    if (yamlReader.consumeMappingSeparator()) {
                        // Only override token creators with non flow maps
                        if (flowMode != FLOW_MAP) {
                            val fieldName = storedValue.toString().trim(Char::isSpacing)
                            validateYamlScalar(fieldName)
                            // If new map return Object Start and push new token
                            this.foundMap(tag, extraIndent)?.let {
                                this.yamlReader.pushToken(
                                    (this.currentReader as IsYamlCharWithIndentsReader).checkAndCreateFieldName(fieldName, true)
                                )
                                return it
                            }

                            return this.checkAndCreateFieldName(fieldName, true)
                        }

                        // Else return specific token
                        return createToken()
                    }
                    storedValue.append(':')
                }
                '#' -> {
                    if (storedValue.lastOrNull()?.isSpacing() == true) {
                        while (!lastChar.isLineBreak()) read()
                        return createToken()
                    }
                    storeCharAndProceed()
                }
                else -> {
                    when (flowMode) {
                        FLOW_SEQUENCE -> {
                            if (this.lastChar == ',' || this.lastChar == ']') {
                                return createToken()
                            }
                        }
                        FLOW_MAP -> {
                            if (this.lastChar == ',' || this.lastChar == '}') {
                                return createToken()
                            }
                        }
                        else -> Unit
                    }

                    storeCharAndProceed()
                }
            }
        }
    } catch (e: ExceptionWhileReadingJson) {
        this.yamlReader.hasException = true
        return createToken()
    }
}
