package maryk.yaml

import maryk.json.JsonToken
import maryk.json.TokenType
import maryk.lib.extensions.isLineBreak

/** Folded style string reader */
internal class FoldedStringReader<P: IsYamlCharWithIndentsReader>(
    yamlReader: YamlReaderImpl,
    parentReader: P,
    jsonTokenConstructor: (String?) -> JsonToken
) : LiteralStringReader<P>(yamlReader, parentReader, jsonTokenConstructor) {
    override fun readUntilToken(extraIndent: Int, tag: TokenType?): JsonToken {
        // Read options and end at first line break
        readStartForOptionsAndReturnIndent("Folded >")

        val startIndentCount = findAndSetStartingIndentation()
        if (startIndentCount < this.indentCount!!) {
            this.yamlReader.setUnclaimedIndenting(startIndentCount)
            return this.createTokenAndClose()
        }

        var previousWasOnBaseIndent = this.indentCount?.let { it == startIndentCount } != false

        loop@ while (true) {
            when (this.lastChar) {
                '\n', '\r' -> {
                    bodyEndedAtLineBreak = true
                    this.foundLineBreaks = 1
                    val subtractLineBreak = previousWasOnBaseIndent || this.storedValue.isEmpty()
                    read()

                    var currentIndentCount = 0
                    whitespace@ while (this.lastChar == ' ' || this.lastChar.isLineBreak()) {
                        if (this.lastChar.isLineBreak()) {
                            currentIndentCount = 0
                            this.foundLineBreaks++
                        } else {
                            currentIndentCount++
                        }
                        read()
                        if (currentIndentCount == this.indentCount!!) {
                            break@whitespace
                        }
                    }

                    if (currentIndentCount < this.indentCount!!) {
                        this.yamlReader.setUnclaimedIndenting(currentIndentCount)
                        break@loop
                    }

                    if (subtractLineBreak) {
                        this.foundLineBreaks--
                    }

                    repeat(this.foundLineBreaks) {
                        this.storedValue += '\n'
                    }

                    if (this.lastChar == ' ') {
                        if (previousWasOnBaseIndent) {
                            this.storedValue += '\n'
                        }
                        previousWasOnBaseIndent = false
                    } else {
                        if (this.foundLineBreaks == 0) {
                            this.storedValue += ' '
                        }
                        previousWasOnBaseIndent = true
                    }
                }
                else -> {
                    this.storeCharAndProceed()
                }
            }
        }

        return this.createTokenAndClose()
    }
}
