package maryk.yaml

import maryk.json.JsonToken
import maryk.json.TokenType
import maryk.lib.extensions.isLineBreak
import maryk.lib.extensions.isSpacing
import maryk.yaml.ChompStyle.CLIP
import maryk.yaml.ChompStyle.KEEP
import maryk.yaml.ChompStyle.STRIP

private enum class ChompStyle { STRIP, CLIP, KEEP }

/** Literal (|) and folded (>) scalars share indentation, trailing breaks and EOF handling. */
internal class BlockScalarReader<P : IsYamlCharWithIndentsReader>(
    yamlReader: YamlReaderImpl,
    parentReader: P,
    private val folded: Boolean,
    private val createToken: (String) -> JsonToken
) : YamlCharWithParentReader<P>(yamlReader, parentReader) {
    private val value = StringBuilder()
    private var chomp = CLIP
    private var pendingBreaks = 0

    override fun readUntilToken(extraIndent: Int, tag: TokenType?): JsonToken {
        val inDocument = parentReader is DocumentReader
        val parentIndent = parentReader.indentCount()
        // A bare document node has a conceptual parent at indentation -1.
        // If the header itself is indented, that same offset applies to its
        // explicit indentation indicator.
        val minimum = if (inDocument) parentIndent else parentIndent + 1
        var indent = readHeader(if (inDocument) parentIndent - 1 else parentIndent)
        var previousIndented = false

        while (true) {
            read() // Skip the header or previous line's break.
            var spaces = 0
            // Once the indent is known, any further spaces are scalar content, even at EOF.
            while (lastChar == ' ' && (indent == null || spaces < indent)) {
                spaces++
                read()
            }
            if (lastChar.isLineBreak()) {
                pendingBreaks++
                continue
            }
            if (inDocument && yamlReader.isAtDocumentMarker()) {
                yamlReader.setUnclaimedIndenting(spaces)
                return finish()
            }
            if (spaces < minimum || (indent != null && spaces < indent)) {
                if (inDocument && spaces < minimum && lastChar != '#' && !yamlReader.isAtDocumentMarker()) {
                    throw InvalidYamlContent("Block scalar content is indented less than its document")
                }
                if (spaces >= minimum && value.isEmpty()) {
                    throw InvalidYamlContent("Expected a continuation of block")
                }
                yamlReader.setUnclaimedIndenting(spaces)
                return finish()
            }
            if (indent == null) indent = spaces

            val indented = lastChar.isSpacing()
            // A blank line separates paragraphs. Lines beginning with extra spaces or
            // tabs keep every break on either side, as do the initial empty lines.
            if (folded && value.isNotEmpty() && !previousIndented && !indented) {
                pendingBreaks--
                if (pendingBreaks == 0) value.append(' ')
            }
            repeat(pendingBreaks) { value.append('\n') }
            previousIndented = indented
            pendingBreaks = 0
            while (!lastChar.isLineBreak()) {
                validateRawYamlScalarCharacter(lastChar)
                value.append(lastChar)
                read()
            }
            pendingBreaks = 1
        }
    }

    private fun readHeader(baseIndent: Int): Int? {
        var indent: Int? = null
        while (true) {
            when (lastChar) {
                in '1'..'9' -> {
                    if (indent != null) throw InvalidYamlContent("Cannot define indentation twice")
                    indent = lastChar.digitToInt() + baseIndent
                }
                '+', '-' -> {
                    if (chomp != CLIP) throw InvalidYamlContent("Cannot define chomping twice")
                    chomp = if (lastChar == '+') KEEP else STRIP
                }
                else -> break
            }
            read()
        }
        if (lastChar.isSpacing()) {
            while (lastChar.isSpacing()) read()
            if (lastChar == '#') {
                while (!lastChar.isLineBreak()) read()
            }
        }
        if (!lastChar.isLineBreak()) throw InvalidYamlContent("Expected a line break after block scalar header")
        return indent
    }

    override fun handleReaderInterrupt(): JsonToken = finish()

    private fun finish(): JsonToken {
        when (chomp) {
            KEEP -> repeat(pendingBreaks) { value.append('\n') }
            CLIP -> if (value.isNotEmpty() && pendingBreaks > 0) value.append('\n')
            STRIP -> Unit
        }
        currentReader = parentReader
        val text = value.toString()
        validateYamlScalar(text)
        return createToken(text)
    }
}
