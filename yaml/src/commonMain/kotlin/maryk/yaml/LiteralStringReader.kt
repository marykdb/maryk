package maryk.yaml

import maryk.json.JsonToken
import maryk.json.ExceptionWhileReadingJson
import maryk.json.TokenType
import maryk.lib.extensions.isLineBreak
import maryk.lib.extensions.isSpacing
import maryk.yaml.ChompStyle.CLIP
import maryk.yaml.ChompStyle.KEEP
import maryk.yaml.ChompStyle.STRIP

internal enum class ChompStyle {
    STRIP, CLIP, KEEP
}

/** Literal style string reader */
internal open class LiteralStringReader<P: IsYamlCharWithIndentsReader>(
    yamlReader: YamlReaderImpl,
    parentReader: P,
    private var jsonTokenConstructor: (String?) -> JsonToken
) : YamlCharWithParentReader<P>(yamlReader, parentReader) {
    private val parentIndentCount = this.parentReader.indentCount()

    protected var storedValue: String = ""
    protected var indentCount: Int? = null
    protected var foundLineBreaks: Int = 0
    protected var bodyEndedAtLineBreak = false
    private var chompStyle: ChompStyle = CLIP

    override fun readUntilToken(extraIndent: Int, tag: TokenType?): JsonToken {
        // Read options and end at first line break
        readStartForOptionsAndReturnIndent("Literal |")

        val startingIndentation = findAndSetStartingIndentation()
        if (startingIndentation < this.indentCount!!) {
            this.yamlReader.setUnclaimedIndenting(startingIndentation)
            return this.createTokenAndClose()
        }

        loop@ while (true) {
            when (this.lastChar) {
                '\n', '\r' -> {
                    bodyEndedAtLineBreak = true
                    this.storedValue += this.lastChar
                    this.foundLineBreaks = 0
                    read()
                    var currentIndentCount = 0
                    whitespace@ while (this.lastChar == ' ' || this.lastChar.isLineBreak()) {
                        if (this.lastChar.isLineBreak()) {
                            for (it in this.indentCount!! until currentIndentCount) {
                                this.storedValue += ' '
                            }
                            currentIndentCount = 0
                            this.foundLineBreaks++
                        } else {
                            currentIndentCount++
                        }
                        read()
                        if (currentIndentCount == this.indentCount) {
                            break@whitespace
                        }
                    }

                    if (currentIndentCount < this.indentCount!!) {
                        this.yamlReader.setUnclaimedIndenting(currentIndentCount)
                        break@loop
                    }

                    for (it in 0 until this.foundLineBreaks) {
                        this.storedValue += '\n'
                    }
                }
                else -> {
                    this.storeCharAndProceed()
                }
            }
        }

        return this.createTokenAndClose()
    }

    protected fun readStartForOptionsAndReturnIndent(description: String) {
        options@ while (true) {
            when {
                this.lastChar.isDigit() && this.lastChar != '0' -> {
                    if (this.indentCount != null) {
                        throw InvalidYamlContent("Cannot define indentation twice")
                    }
                    val baseIndent = if (parentReader is DocumentReader) 0 else parentIndentCount
                    this.indentCount = this.lastChar.digitToInt() + baseIndent
                }
                this.lastChar == '+' -> {
                    if (this.chompStyle != CLIP) {
                        throw InvalidYamlContent("Cannot define chomping twice")
                    }
                    this.chompStyle = KEEP
                }
                this.lastChar == '-' -> {
                    if (this.chompStyle != CLIP) {
                        throw InvalidYamlContent("Cannot define chomping twice")
                    }
                    this.chompStyle = STRIP
                }
                else -> {
                    break@options
                }
            }
            read()
        }

        // Previous reader left it just after |
        if (this.lastChar.isSpacing()) {
            do {
                read()
            } while (this.lastChar.isSpacing())
            if (this.lastChar == '#') {
                while (!this.lastChar.isLineBreak()) read()
            }
        }
        if (!this.lastChar.isLineBreak()) {
            throw InvalidYamlContent("$description should always be followed by a linebreak")
        }
    }

    protected fun findAndSetStartingIndentation(): Int {
        val inDocument = this.parentReader is DocumentReader
        val minimumContentIndent = if (inDocument) maxOf(1, this.parentIndentCount) else this.parentIndentCount + 1
        val explicitIndent = this.indentCount
        var currentIndentCount = 0
        val blankLines = mutableListOf<Pair<Int, Char>>()
        try {
            read() // go past the header line break
            while (this.lastChar == ' ' || this.lastChar.isLineBreak()) {
                if (this.lastChar.isLineBreak()) {
                    blankLines += currentIndentCount to this.lastChar
                    currentIndentCount = 0
                } else {
                    currentIndentCount++
                }
                read()
            }
        } catch (end: ExceptionWhileReadingJson) {
            val indent = explicitIndent ?: emptyBlockIndent(blankLines, minimumContentIndent)
            val trailingSpaces = if (explicitIndent == null) 0 else maxOf(0, currentIndentCount - indent)
            appendLeadingBlankLines(blankLines, indent, explicitIndent != null, hasContent = trailingSpaces > 0)
            if (trailingSpaces > 0) {
                storedValue += " ".repeat(trailingSpaces)
                bodyEndedAtLineBreak = false
            }
            throw end
        }
        val mayEndDocument = currentIndentCount == 0 && (lastChar == '-' || lastChar == '.' || lastChar == '#')
        if (inDocument && currentIndentCount < minimumContentIndent && !mayEndDocument) {
            throw InvalidYamlContent("Block scalar content is indented less than its document")
        }
        val hasContent = currentIndentCount >= minimumContentIndent
        if (this.indentCount == null) {
            this.indentCount = if (hasContent) currentIndentCount else emptyBlockIndent(blankLines, minimumContentIndent)
        } else if (hasContent && this.indentCount!! > currentIndentCount) {
            if (blankLines.isEmpty()) {
                throw InvalidYamlContent("Expected a continuation of block")
            }
        }
        appendLeadingBlankLines(blankLines, this.indentCount!!, explicitIndent != null, hasContent)
        if (currentIndentCount > this.indentCount!!) {
            for (it in this.indentCount!! until currentIndentCount) {
                this.storedValue += ' '
            }
        }
        return currentIndentCount
    }

    private fun emptyBlockIndent(lines: List<Pair<Int, Char>>, minimum: Int): Int =
        maxOf(minimum, lines.maxOfOrNull { it.first } ?: 0)

    private fun appendLeadingBlankLines(
        lines: List<Pair<Int, Char>>,
        indent: Int,
        explicitIndent: Boolean,
        hasContent: Boolean,
    ) {
        // The writer can explicitly indent whitespace-only content. An empty
        // implicit block with blank lines only retains them in keep mode.
        if (!hasContent && chompStyle != KEEP && !(explicitIndent && lines.any { it.first >= indent })) return
        for ((lineIndent, lineBreak) in lines) {
            repeat(maxOf(0, lineIndent - indent)) { this.storedValue += ' ' }
            this.storedValue += lineBreak
        }
        bodyEndedAtLineBreak = lines.isNotEmpty()
    }

    protected fun storeCharAndProceed() {
        validateRawYamlScalarCharacter(lastChar)
        bodyEndedAtLineBreak = false
        foundLineBreaks = 0
        this.storedValue += lastChar
        read()
    }

    override fun handleReaderInterrupt(): JsonToken {
        return this.createTokenAndClose()
    }

    protected fun createTokenAndClose(): JsonToken {
        when (this.chompStyle) {
            KEEP -> for (it in 0 until this.foundLineBreaks) {
                this.storedValue += '\n'
            }
            CLIP -> {
                this.storedValue = this.storedValue.trimEnd('\n')
                if (bodyEndedAtLineBreak) this.storedValue += '\n'
            }
            STRIP -> {
                this.storedValue = this.storedValue.trimEnd('\n')
            }
        }

        this.currentReader = this.parentReader
        validateYamlScalar(this.storedValue)
        return this.jsonTokenConstructor(this.storedValue)
    }
}
