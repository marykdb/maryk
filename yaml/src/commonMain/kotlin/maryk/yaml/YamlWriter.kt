package maryk.yaml

import maryk.json.AbstractJsonLikeWriter
import maryk.json.IllegalJsonOperation
import maryk.json.JsonEmbedType
import maryk.json.JsonEmbedType.ComplexField
import maryk.json.JsonEmbedType.Object
import maryk.json.JsonWriteException
import maryk.json.JsonType
import maryk.json.JsonType.ARRAY_VALUE
import maryk.json.JsonType.COMPLEX_FIELD_NAME_END
import maryk.json.JsonType.COMPLEX_FIELD_NAME_START
import maryk.json.JsonType.END_ARRAY
import maryk.json.JsonType.END_OBJ
import maryk.json.JsonType.FIELD_NAME
import maryk.json.JsonType.OBJ_VALUE
import maryk.json.JsonType.START
import maryk.json.JsonType.START_ARRAY
import maryk.json.JsonType.START_OBJ
import maryk.json.JsonType.TAG

private val toSanitizeRegex = Regex("[\\[{]+.*|.*[#:\n]+.*")
private val flowStructureRegex = Regex(".*[\\[\\]{},?].*")
private val trueValues = setOf("True", "TRUE", "true", "yes", "Yes", "YES", "on", "On", "ON", "y", "Y")
private val falseValues = setOf("False", "FALSE", "false", "no", "No", "NO", "off", "Off", "OFF", "n", "N")
private val nullValues = setOf("~", "Null", "null", "NULL")
private val nanValues = setOf(".nan", ".NAN", ".Nan", ".NaN")
private val infinityRegEx = Regex("^([-+]?)(\\.inf|\\.Inf|\\.INF)$")
private val base2RegEx = Regex("^[-+]?0b([0-1_]+)$")
private val base8RegEx = Regex("^[-+]?0o?([0-7_]+)$")
private val base10RegEx = Regex("^[-+]?(0|[1-9][0-9_]*)$")
private val base16RegEx = Regex("^[-+]?0x([0-9a-fA-F_]+)$")
private val base60RegEx = Regex("^[-+]?[0-9][0-9_]*(:[0-5]?[0-9])+(\\.[0-9_]*)?$")
private val floatRegEx = Regex("^[-+]?(\\.[0-9][0-9_]*|[0-9][0-9_]*(\\.[0-9_]*)?)([eE][-+]?[0-9]+)?$")
private val indicatorStartChars = setOf('*', '&', '!', '|', '>', '%', '@', '`', '\'', '"', '#', ',', '[', ']', '{', '}')

/** A Yaml writer which writes to [writer] */
class YamlWriter(
    private val writer: (String) -> Unit
) : AbstractJsonLikeWriter() {
    private val spacing: String = "  "
    private val arraySpacing: String = "- "

    private var prefix: String = ""
    private var prefixWasWritten = false
    private val arrayPrefixes = mutableListOf<String>()
    private var compactStartedAtLevel: Int? = null
    private var pendingObjectStart = false
    private var pendingObjectStartHasTag = false

    private val prefixToWrite: String
        get() = if (this.prefixWasWritten) {
            this.prefixWasWritten = false
            ""
        } else prefix

    private val lastIsCompact: Boolean
        get() {
            this.compactStartedAtLevel?.let {
                if (this.typeStack.size < it) {
                    this.compactStartedAtLevel = null
                } else return true
            }

            return this.typeStack.lastOrNull()?.isSimple == true
        }

    private fun writePendingObjectStart() {
        if (this.pendingObjectStart) {
            writer("\n")
            this.prefixWasWritten = false
            this.pendingObjectStart = false
            this.pendingObjectStartHasTag = false
        }
    }

    private fun checkRootValueAllowed() {
        if (typeStack.isEmpty() && lastType != START && lastType != TAG) {
            throw IllegalJsonOperation("Multiple YAML root values are not allowed")
        }
    }

    override fun writeStartObject(isCompact: Boolean) {
        checkRootValueAllowed()
        val lastType = this.lastType
        val lastEmbedType = typeStack.lastOrNull()
        val parentCompact = lastIsCompact
        super.writeStartObject(isCompact)
        writePendingObjectStart()
        if (isCompact || parentCompact) {
            if (lastType == FIELD_NAME
                || lastType == TAG
                || lastType == COMPLEX_FIELD_NAME_END
            ) {
                writer(" ")
            } else if (lastEmbedType is JsonEmbedType.Array) {
                // The parent sequence determines the entry marker, even when
                // this particular mapping uses flow style.
                if (!parentCompact) writer("$prefixToWrite$arraySpacing")
                else if (lastType != START_ARRAY) writer(", ")
            }
            writer("{")

            if (this.compactStartedAtLevel == null) this.compactStartedAtLevel = this.typeStack.size
        } else {
            val prefixWasWrittenBefore = this.prefixWasWritten
            if (lastType == FIELD_NAME || lastType == TAG) {
                this.prefixWasWritten = false
                this.pendingObjectStart = true
                this.pendingObjectStartHasTag = lastType == TAG
            } else if (lastType == COMPLEX_FIELD_NAME_END) {
                writer(" ")
            }

            // If starting object within array then add array field
            if (lastEmbedType is JsonEmbedType.Array && (!prefixWasWrittenBefore || lastType == START_ARRAY)) {
                writer("$prefixToWrite$arraySpacing")
                this.prefixWasWritten = true
            }

            if (lastEmbedType != null && lastEmbedType != ComplexField) {
                prefix += spacing
            }
        }
    }

    override fun writeEndObject() {
        if (this.lastIsCompact) {
            super.writeEndObject()
            writer("}")
            if (!this.lastIsCompact) {
                writer("\n")
                this.prefixWasWritten = false
            }
        } else {
            if (this.lastType == START_OBJ) {
                if (this.pendingObjectStart) {
                    if (!this.pendingObjectStartHasTag) {
                        writer(" {}")
                    }
                } else {
                    writer("$prefixToWrite{}")
                }
                this.pendingObjectStart = false
                this.pendingObjectStartHasTag = false
                if (this.typeStack.size > 1) {
                    writer("\n")
                    this.prefixWasWritten = false
                }
            }
            super.writeEndObject()
            if (this.typeStack.isNotEmpty() && this.typeStack.last() !== ComplexField) {
                prefix = prefix.removeSuffix(spacing)
            }
        }
    }

    override fun writeStartArray(isCompact: Boolean) {
        checkRootValueAllowed()
        val lastType = this.lastType
        val parent = typeStack.lastOrNull()
        val parentCompact = lastIsCompact
        super.writeStartArray(isCompact)
        arrayPrefixes += prefix
        writePendingObjectStart()
        if (!parentCompact) {
            when (lastType) {
                TAG -> {
                    if (!isCompact) {
                        writer("\n")
                        if (parent is JsonEmbedType.Array) {
                            this.prefix += "  "
                        }
                        this.prefixWasWritten = false
                    } else {
                        writer(" ")
                    }
                }
                FIELD_NAME, COMPLEX_FIELD_NAME_END -> {
                    if (!isCompact) {
                        writer("\n")
                        this.prefixWasWritten = false
                    } else {
                        writer(" ")
                    }
                }
                START_ARRAY, ARRAY_VALUE, END_OBJ, END_ARRAY -> {
                    if (parent is JsonEmbedType.Array) {
                        writer("$prefixToWrite- ")
                        this.prefixWasWritten = true
                        prefix += spacing
                    }
                }
                else -> Unit
            }
        } else if (lastType == TAG || lastType == FIELD_NAME || lastType == COMPLEX_FIELD_NAME_END) {
            writer(" ")
        } else if (parent is JsonEmbedType.Array &&
            lastType in arrayOf(ARRAY_VALUE, END_OBJ, END_ARRAY)
        ) {
            writer(",")
        }

        if (isCompact || parentCompact) {
            writer("[")
            if (this.compactStartedAtLevel == null) {
                this.compactStartedAtLevel = this.typeStack.size
            }
            this.prefixWasWritten = false
        }
    }

    override fun writeEndArray() {
        if (this.lastIsCompact) {
            super.writeEndArray()
            writer("]")
            if (!this.lastIsCompact) {
                writer("\n")
                this.prefixWasWritten = false
            }
        } else {
            if (lastType == START_ARRAY) {
                val parent = typeStack.getOrNull(typeStack.lastIndex - 1)
                val emptyPrefix = if (parent is Object) prefix + spacing else prefixToWrite
                writer("${emptyPrefix}[]")
                if (parent != null) writer("\n")
                prefixWasWritten = false
            }
            super.writeEndArray()
        }
        prefix = arrayPrefixes.removeAt(arrayPrefixes.lastIndex)
    }

    /** Writes the field [name] for an object */
    override fun writeFieldName(name: String) = writeFieldName(name, preserveStringType = false)

    /** Writes a key whose YAML scalar type must remain a string. */
    fun writeStringFieldName(name: String) = writeFieldName(name, preserveStringType = true)

    private fun writeFieldName(name: String, preserveStringType: Boolean) {
        name.requirePairedSurrogates()
        val lastType = this.lastType
        super.writeFieldName(name)
        writePendingObjectStart()
        val isCompact = this.lastIsCompact
        val quote = shouldQuoteFieldName(name, isCompact) || (preserveStringType && hasImplicitScalarType(name))
        val renderedName = renderScalar(name, quote, escapeLineBreaks = true)

        if (isCompact) {
            if (lastType != START_OBJ) {
                writer(", ")
            }
            writer("$renderedName:")
        } else {
            writer("$prefixToWrite$renderedName:")
        }
    }

    /** Writes a string [value] including quotes */
    override fun writeString(value: String) = writeValueInternal(value, quoteStrings = true)

    /** Writes a [value] excluding quotes */
    override fun writeValue(value: String) = writeValueInternal(value, quoteStrings = false)

    override fun writeDouble(double: Double) = writeValue(
        when {
            double.isNaN() -> ".nan"
            double == Double.POSITIVE_INFINITY -> ".inf"
            double == Double.NEGATIVE_INFINITY -> "-.inf"
            else -> double.toString()
        }
    )

    override fun writeFloat(float: Float) = writeValue(
        when {
            float.isNaN() -> ".nan"
            float == Float.POSITIVE_INFINITY -> ".inf"
            float == Float.NEGATIVE_INFINITY -> "-.inf"
            else -> float.toString()
        }
    )

    private fun writeValueInternal(value: String, quoteStrings: Boolean) {
        value.requirePairedSurrogates()
        val multiline = typeStack.isNotEmpty() && !lastIsCompact && '\n' in value && !requiresEscapedScalar(value)
        val renderedValue = if (quoteStrings && !multiline) {
            sanitizeValue(value, quoteFlowDelimiters = this.lastIsCompact)
        } else {
            value
        }
        if (typeStack.isNotEmpty()) {
            val lastTypeBeforeOperation = this.lastType

            if ((lastTypeBeforeOperation == TAG && renderedValue.isNotEmpty()) || lastTypeBeforeOperation == COMPLEX_FIELD_NAME_END) {
                writer(" ")
            }

            when (typeStack.last()) {
                is Object -> {
                    super.checkObjectValueAllowed()
                    if (lastTypeBeforeOperation == FIELD_NAME) {
                        writer(" ")
                    }

                    if (this.lastIsCompact) {
                        writer(renderedValue)
                    } else {
                        if (multiline) {
                            writeMultilineValue(value, lastTypeBeforeOperation)
                        } else {
                            writer("$renderedValue\n")
                            this.prefixWasWritten = false
                        }
                        return
                    }
                    this.prefixWasWritten = false
                }
                is JsonEmbedType.Array -> {
                    super.checkArrayValueAllowed()
                    if (this.lastIsCompact) {
                        if (lastTypeBeforeOperation in arrayOf(ARRAY_VALUE, END_OBJ, END_ARRAY)) {
                            writer(", ")
                        }
                        writer(renderedValue)
                    } else {
                        if (multiline) {
                            writeMultilineValue(value, lastTypeBeforeOperation)
                        } else {
                            if (lastTypeBeforeOperation == TAG) {
                                writer("$renderedValue\n")
                            } else {
                                writer("$prefixToWrite$arraySpacing$renderedValue\n")
                            }
                            this.prefixWasWritten = false
                        }
                        return
                    }
                }
                is ComplexField -> {
                    throw IllegalJsonOperation("Complex fields cannot contain values directly, start an array or object before adding them")
                }
            }
        } else {
            val tagged = lastType == TAG
            checkTypeIsAllowed(OBJ_VALUE, arrayOf(START, TAG))
            if (tagged) writer(" ")
            writer(renderedValue)
        }
    }

    private fun writeMultilineValue(value: String, lastTypeBeforeOperation: JsonType) {
        val chompIndicator = when {
            value.endsWith("\n\n") -> "+"
            value.endsWith('\n') -> ""
            else -> "-"
        }
        // A space on a leading blank line or at the start of the first content
        // line is data and must not be consumed as indentation.
        val first = value.indexOfFirst { it != '\n' }
        val needsExplicitIndent = first < 0 || value[first] == ' '
        val indentationIndicator = if (needsExplicitIndent) "2" else ""
        when (typeStack.last()) {
            is Object -> {
                writer("|$chompIndicator$indentationIndicator")
                writer("\n")
            }
            is JsonEmbedType.Array -> {
                if (lastTypeBeforeOperation == TAG) {
                    writer("|$chompIndicator$indentationIndicator\n")
                } else {
                    writer("$prefixToWrite$arraySpacing|$chompIndicator$indentationIndicator\n")
                }
            }
            is ComplexField -> {
                throw IllegalJsonOperation("Complex fields cannot contain values directly, start an array or object before adding them")
            }
        }
        // Keep one final blank line for clip, but omit the split sentinel for keep.
        val indentation = prefix + spacing
        val lastStart = if (chompIndicator == "+") value.lastIndex else value.length
        val block = StringBuilder()
        var start = 0
        while (start <= lastStart) {
            val newline = value.indexOf('\n', start)
            val end = if (newline < 0) value.length else newline
            block.append(indentation).appendRange(value, start, end).append('\n')
            if (block.length >= 8192) {
                writer(block.toString())
                block.clear()
            }
            if (newline < 0) break
            start = end + 1
        }
        if (block.isNotEmpty()) writer(block.toString())
        prefixWasWritten = false
    }

    /** Writes a [tag] to YAML output */
    fun writeTag(tag: String) {
        tag.requirePairedSurrogates()
        if (typeStack.isEmpty() && lastType != START) {
            throw IllegalJsonOperation("A YAML tag must precede its value")
        }
        if (typeStack.lastOrNull() is Object && lastType != FIELD_NAME && lastType != COMPLEX_FIELD_NAME_END) {
            throw IllegalJsonOperation("Tagged object values require a field name")
        }
        writePendingObjectStart()
        if (this.lastType == FIELD_NAME || this.lastType == COMPLEX_FIELD_NAME_END) {
            writer(" ")
        }

        val lastTypeBeforeCheck = this.lastType

        // If last type is TAG then write it away with an empty value for it
        if (lastType == TAG) {
            writeValue("")
        }

        checkTypeIsAllowed(
            TAG,
            arrayOf(
                START,
                FIELD_NAME,
                ARRAY_VALUE,
                START_ARRAY,
                END_ARRAY,
                END_OBJ,
                COMPLEX_FIELD_NAME_START,
                COMPLEX_FIELD_NAME_END
            )
        )

        if (!this.lastIsCompact) {
            if (this.typeStack.lastOrNull() is JsonEmbedType.Array) {
                writer("$prefixToWrite$arraySpacing$tag")
                this.prefixWasWritten = true
            } else {
                writer(tag)
            }
        } else {
            if (this.typeStack.isNotEmpty()
                && lastTypeBeforeCheck != START_ARRAY
                && this.typeStack.last() is JsonEmbedType.Array
            ) {
                writer(", $tag")
            } else {
                writer(tag)
            }
        }
    }

    fun writeStartComplexField() {
        if (typeStack.isEmpty()) throw IllegalJsonOperation("Complex fields require an enclosing collection")
        writePendingObjectStart()
        checkTypeIsAllowed(
            COMPLEX_FIELD_NAME_START,
            arrayOf(START_OBJ, START_ARRAY, OBJ_VALUE, END_OBJ, END_ARRAY)
        )

        writer("$prefixToWrite? ")
        prefixWasWritten = true

        typeStack.add(ComplexField)

        prefix += spacing
    }

    fun writeEndComplexField() {
        if (typeStack.lastOrNull() !== ComplexField) throw IllegalJsonOperation("There is no complex field to close")
        writePendingObjectStart()
        checkTypeIsAllowed(
            COMPLEX_FIELD_NAME_END,
            arrayOf(END_OBJ, END_ARRAY, OBJ_VALUE)
        )

        prefix = prefix.removeSuffix(spacing)

        typeStack.removeAt(typeStack.lastIndex)

        writer("$prefixToWrite:")
        this.prefixWasWritten = true
    }

    /** If value contains yaml incompatible values it will be surrounded by quotes */
    private fun sanitizeValue(value: String, quoteFlowDelimiters: Boolean) =
        renderScalar(value, shouldQuote(value, quoteFlowDelimiters), quoteFlowDelimiters || typeStack.isEmpty())

    private fun renderScalar(value: String, quote: Boolean, escapeLineBreaks: Boolean): String = when {
        requiresEscapedScalar(value) || (escapeLineBreaks && '\n' in value) -> buildString {
            append('"')
            value.forEach { character ->
                val escaped = when (character) {
                    '\u0000' -> "\\0"
                    '\u0007' -> "\\a"
                    '\b' -> "\\b"
                    '\t' -> "\\t"
                    '\n' -> "\\n"
                    '\u000B' -> "\\v"
                    '\u000C' -> "\\f"
                    '\r' -> "\\r"
                    '\u001B' -> "\\e"
                    '\u2028' -> "\\L"
                    '\u2029' -> "\\P"
                    '\uFEFF' -> "\\uFEFF"
                    '\uFFFE' -> "\\uFFFE"
                    '\uFFFF' -> "\\uFFFF"
                    '"' -> "\\\""
                    '\\' -> "\\\\"
                    else -> if (character.code in 0x00..0x1F || character.code in 0x7F..0x9F) {
                        "\\x${character.code.toString(16).padStart(2, '0')}"
                    } else {
                        null
                    }
                }
                if (escaped == null) append(character) else append(escaped)
            }
            append('"')
        }
        quote -> "'${value.replace("'", "''")}'"
        else -> value
    }

    // The default literal-block chomping drops a newline when the scalar has no content.
    private fun requiresEscapedScalar(value: String) = value == "\n" || value.any {
        it.code in 0x00..0x09 || it.code in 0x0B..0x1F || it.code in 0x7F..0x9F ||
            it == '\u2028' || it == '\u2029' || it == '\uFEFF' || it == '\uFFFE' || it == '\uFFFF'
    }

    private fun String.requirePairedSurrogates() {
        var index = 0
        while (index < length) {
            val character = this[index]
            when {
                character.isHighSurrogate() -> {
                    if (index + 1 >= length || !this[index + 1].isLowSurrogate()) {
                        throw JsonWriteException("YAML text contains an unpaired UTF-16 surrogate")
                    }
                    index++
                }
                character.isLowSurrogate() -> {
                    throw JsonWriteException("YAML text contains an unpaired UTF-16 surrogate")
                }
            }
            index++
        }
    }

    private fun shouldQuote(value: String, quoteFlowDelimiters: Boolean): Boolean {
        if (value.isEmpty() || value != value.trim()) return true
        if (value == "--" || value.startsWith("---") || value.startsWith("...")) return true
        if (value.first() in indicatorStartChars) return true
        if (value == "?" || value == "-") return true
        if (value.startsWith("- ") || value.startsWith("? ") || value.startsWith(": ")) return true
        if (value.matches(toSanitizeRegex)) return true
        if (quoteFlowDelimiters && value.matches(flowStructureRegex)) return true
        return hasImplicitScalarType(value)
    }

    private fun hasImplicitScalarType(value: String): Boolean {
        if (value in nullValues || value in trueValues || value in falseValues || value in nanValues || value == "<<" || value == "=") return true
        // The remaining implicit forms all start with a digit, sign or decimal point.
        when (value.firstOrNull() ?: return false) {
            in '0'..'9', '+', '-', '.' -> Unit
            else -> return false
        }
        // Some readers accept underscores immediately after a decimal point.
        if (value.startsWith("._") || value.startsWith("+._") || value.startsWith("-._") || infinityRegEx.matches(value)) return true
        if (base2RegEx.matches(value)
            || base8RegEx.matches(value)
            || base10RegEx.matches(value)
            || base16RegEx.matches(value)
            || base60RegEx.matches(value)
            || floatRegEx.matches(value)
            || yamlTimestampPattern.matches(value)
        ) {
            return true
        }
        return false
    }

    private fun shouldQuoteFieldName(value: String, quoteFlowDelimiters: Boolean): Boolean {
        if (value.isEmpty() || value != value.trim()) return true
        if (value.startsWith("---") || value.startsWith("...")) return true
        if (value.first() in indicatorStartChars) return true
        if (value == "?" || value == "-" || value == "<<" || value.startsWith(':') || value.endsWith(':')) return true
        if (value.startsWith("- ") || value.startsWith("? ") || value.startsWith(": ")) return true
        if (value.contains('\n') || value.contains(": ") || value.contains(":\t") || value.contains(" #")) return true
        if (quoteFlowDelimiters && value.matches(flowStructureRegex)) return true
        return false
    }
}
