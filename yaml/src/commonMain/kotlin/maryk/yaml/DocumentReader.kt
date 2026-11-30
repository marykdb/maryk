package maryk.yaml

import maryk.json.ExceptionWhileReadingJson
import maryk.json.JsonToken
import maryk.json.JsonToken.EndDocument
import maryk.json.JsonToken.StartDocument
import maryk.json.JsonToken.Value
import maryk.json.TokenType
import maryk.json.ValueType
import maryk.lib.exceptions.ParseException
import maryk.lib.extensions.isLineBreak
import maryk.yaml.PlainStyleMode.NORMAL

/** Read single or multiple yaml documents until end of stream or "..." */
internal class DocumentReader(
    yamlReader: YamlReaderImpl
) : YamlCharReader(yamlReader),
    IsYamlCharWithIndentsReader {
    private var finishedWithDirectives: Boolean? = null
    private var firstDocumentContentWasFound = false
    private var contentWasFound = false
    private var indentCount: Int = 0

    override fun readUntilToken(extraIndent: Int, tag: TokenType?): JsonToken {
        if (this.lastChar == '\u0000') {
            this.read()
        }

        while (this.lastChar == '#' || this.lastChar.isLineBreak()) {
            if (this.lastChar == '#') {
                while (!this.lastChar.isLineBreak()) {
                    read()
                }
            } else {
                read()
            }
        }

        if (this.yamlReader.isAtDocumentMarker()) {
            val marker = this.lastChar
            read()
            read()
            try {
                read()
            } catch (_: ExceptionWhileReadingJson) {
                this.yamlReader.hasException = true
            }
            return if (marker == '-') this.readDocumentStartMarker() else EndDocument
        }

        return when (this.lastChar) {
            '%' -> {
                if (this.finishedWithDirectives == true) {
                    throw InvalidYamlContent("Cannot start another directives block")
                }

                this.finishedWithDirectives = false
                this.read()

                this.directiveReader {
                    this.readUntilToken(0, tag)
                }
            }
            '-' -> {
                this.readAfterSequenceIndicator()

                when (this.lastChar) {
                    '-' -> plainStringReader("-")
                    ' ', '\n', '\r' -> {
                        checkAlreadyOnIndent()

                        SequenceItemsReader(
                            yamlReader = this.yamlReader,
                            parentReader = this
                        ).let {
                            this.currentReader = it
                            it.readUntilToken(0, tag)
                        }
                    }
                    else -> this.plainStringReader("-", null, NORMAL, 0) { value, isPlainString, tagg, _ ->
                        createYamlValueToken(value, tagg, isPlainString)
                    }
                }
            }
            '.' -> plainStringReader("")
            '\t' -> throw InvalidYamlContent("Tabs cannot be used for indentation")
            ' ' -> {
                val indentCount = this.yamlReader.skipEmptyLinesAndCommentsAndCountIndents()

                if (this.indentCount <= 0 && !this.contentWasFound) {
                    this.indentCount = indentCount
                }
                if (indentCount != this.indentCount) {
                    throw InvalidYamlContent("Cannot have a new indent level which is lower than current")
                } else {
                    this.selectReaderAndRead(true, tag, 0) { value, isPlainString, tagg, _ ->
                        createYamlValueToken(value, tagg, isPlainString)
                    }
                }
            }
            else -> {
                if (this.finishedWithDirectives == false) {
                    throw InvalidYamlContent("Directives has to end with an start document --- separator")
                }
                this.checkAlreadyOnIndent()

                this.selectReaderAndRead(true, tag, 0) { value, isPlainString, tagg, _ ->
                    createYamlValueToken(value, tagg, isPlainString)
                }
            }
        }.also {
            this.firstDocumentContentWasFound = true
            this.contentWasFound = true
        }
    }

    override fun foundMap(tag: TokenType?, startedAtIndent: Int): JsonToken {
        return MapItemsReader(
            this.yamlReader,
            this,
            indentToAdd = startedAtIndent
        ).let {
            this.currentReader = it
            it.readUntilToken(0, tag)
        }
    }

    override fun checkAndCreateFieldName(fieldName: String?, isPlainStringReader: Boolean) =
        throw ParseException("FieldNames are only allowed within maps")

    override fun continueIndentLevel(extraIndent: Int, tag: TokenType?): JsonToken {
        return if (this.indentCount == 0) {
            readUntilToken(extraIndent, tag)
        } else {
            this.selectReaderAndRead(true, tag, extraIndent) { value, isPlainString, tagg, _ ->
                createYamlValueToken(value, tagg, isPlainString)
            }
        }
    }

    override fun endIndentLevel(
        indentCount: Int,
        tag: TokenType?,
        tokenToReturn: (() -> JsonToken)?
    ): JsonToken {
        tokenToReturn?.let {
            this.yamlReader.setUnclaimedIndenting(indentCount)
            return it()
        }
        if (indentCount < this.indentCount && indentCount > 0) {
            throw InvalidYamlContent("Document should not have a lower indent than started")
        }
        return readUntilToken(indentCount, tag)
    }

    override fun indentCount() = this.indentCount

    override fun handleReaderInterrupt(): JsonToken = EndDocument

    private fun readDocumentStartMarker(): JsonToken {
        if (!this.firstDocumentContentWasFound || this.finishedWithDirectives == false) {
            this.finishedWithDirectives = true
            return if (this.yamlReader.hasException) EndDocument else this.readUntilToken(0)
        }

        this.contentWasFound = false
        this.indentCount = 0
        this.finishedWithDirectives = null
        this.yamlReader.resetDocumentDirectives()
        return StartDocument
    }

    private fun plainStringReader(startWith: String): JsonToken {
        checkAlreadyOnIndent()

        return this.plainStringReader(startWith, null, NORMAL, 0) { value, _, _, _ ->
            Value(value, ValueType.String)
        }
    }

    /** Checks if indentation was not reset and thus reading on a lower indent than started */
    private fun checkAlreadyOnIndent() {
        if (this.indentCount > 0 && this.contentWasFound) {
            throw InvalidYamlContent("Document should not have a lower indent than started")
        }
    }
}
