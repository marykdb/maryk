package maryk.json

import maryk.json.JsonEmbedType.ComplexField
import maryk.json.JsonEmbedType.Object
import maryk.json.JsonType.START_ARRAY
import maryk.json.JsonType.START_OBJ

/** A JSON writer which writes to [writer] */
class JsonWriter(
    private val pretty: Boolean = false,
    private val writer: (String) -> Unit
) : AbstractJsonLikeWriter() {
    private val indent = if (pretty) "  " else ""
    private val separator = if (pretty) ", " else ","
    private val colonSpace = if (pretty) ": " else ":"

    override fun writeStartObject(isCompact: Boolean) {
        checkRootValueAllowed()
        writeCommaIfNeeded()
        super.writeStartObject(isCompact)
        writer("{")
        makePretty()
    }

    override fun writeEndObject() {
        super.writeEndObject()
        makePretty()
        writer("}")
    }

    override fun writeStartArray(isCompact: Boolean) {
        checkRootValueAllowed()
        writeCommaIfNeeded()
        super.writeStartArray(isCompact)
        writer("[")
    }

    override fun writeEndArray() {
        super.writeEndArray()
        writer("]")
    }

    /** Writes the field name for an object */
    override fun writeFieldName(name: String) {
        val field = quoted(name, colonSpace)
        val needsComma = lastType != START_OBJ
        super.writeFieldName(name)
        if (needsComma) {
            writer(",")
            makePretty()
        }
        writer(field)
    }

    /** Writes a string value including quotes */
    override fun writeString(value: String) = writeValue(quoted(value))

    override fun writeDouble(double: Double) {
        requireFinite(double)
        writeValue(double.toString())
    }

    override fun writeFloat(float: Float) {
        requireFinite(float)
        writeValue(float.toString())
    }

    /** Writes a value excluding quotes */
    override fun writeValue(value: String) = if (typeStack.isNotEmpty()) {
        when (typeStack.last()) {
            is Object -> {
                super.checkObjectValueAllowed()
                writer(value)
            }
            is JsonEmbedType.Array -> {
                writeCommaIfNeeded()
                super.checkArrayValueAllowed()
                writer(value)
            }
            is ComplexField -> {
                throw JsonWriteException("Complex fields are not possible in JSON")
            }
        }
    } else {
        checkTypeIsAllowed(JsonType.OBJ_VALUE, arrayOf(JsonType.START))
        writer(value)
    }

    private fun checkRootValueAllowed() {
        if (typeStack.isEmpty() && lastType != JsonType.START) {
            throw IllegalJsonOperation("Multiple JSON root values are not allowed")
        }
    }

    private fun requireFinite(value: Double) {
        if (value.isNaN() || value.isInfinite()) {
            throw IllegalJsonOperation("JSON numbers must be finite")
        }
    }

    private fun requireFinite(value: Float) {
        if (value.isNaN() || value.isInfinite()) {
            throw IllegalJsonOperation("JSON numbers must be finite")
        }
    }

    private fun writeCommaIfNeeded() {
        if (lastType != START_ARRAY && typeStack.isNotEmpty() && typeStack.last() is JsonEmbedType.Array) {
            writer(separator)
        }
    }

    private fun makePretty() {
        if (pretty) {
            writer("\n${indent.repeat(typeStack.count { it is Object })}")
        }
    }

    /** Validate first and emit one complete token, including delimiters, to the sink. */
    private fun quoted(value: String, suffix: String = "") = buildString(value.length + suffix.length + 2) {
        append('"')
        var start = 0
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char.isHighSurrogate()) {
                if (value.getOrNull(index + 1)?.isLowSurrogate() != true) {
                    throw IllegalJsonOperation("JSON strings cannot contain lone UTF-16 surrogates")
                }
                index += 2
                continue
            }
            if (char.isLowSurrogate()) throw IllegalJsonOperation("JSON strings cannot contain lone UTF-16 surrogates")
            if (char < ' ' || char == '\\' || char == '"') {
                appendRange(value, start, index)
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> {
                        append("\\u00")
                        append("0123456789abcdef"[char.code shr 4])
                        append("0123456789abcdef"[char.code and 15])
                    }
                }
                start = index + 1
            }
            index++
        }
        appendRange(value, start, value.length)
        append('"')
        append(suffix)
    }
}
