package maryk.yaml

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import maryk.json.JsonToken
import maryk.json.JsonToken.FieldName
import maryk.json.JsonToken.MergeFieldName
import maryk.json.JsonToken.NullValue
import maryk.json.JsonToken.Value
import maryk.json.TokenType
import maryk.json.ValueType
import maryk.json.ValueType.Bool
import maryk.json.ValueType.IsNullValueType
import maryk.yaml.YamlValueType.Binary
import maryk.yaml.YamlValueType.TimeStamp
import kotlin.io.encoding.Base64

private val trueValues = setOf("True", "TRUE", "true")
private val falseValues = setOf("False", "FALSE", "false")
private val nullValues = setOf("~", "Null", "null", "NULL")
private val nanValues = setOf(".nan", ".NAN", ".Nan")
private val infinityRegEx = Regex("^([-+]?)(\\.inf|\\.Inf|\\.INF)$")
private const val binaryDigits = "[01_]+"
private const val octalDigits = "[0-7_]+"
private const val decimalDigits = "[0-9_]+"
private const val hexadecimalDigits = "[0-9a-fA-F_]+"
private val base2RegEx = Regex("^[-+]?0b($binaryDigits)$")
private val base8RegEx = Regex("^[-+]?0($octalDigits)$")
private val base10RegEx = Regex("^[-+]?(0|[1-9][0-9_]*)$")
private val base16RegEx = Regex("^[-+]?0x($hexadecimalDigits)$")
private val base60RegEx = Regex("^[-+]?[1-9][0-9_]*(:[0-5]?[0-9])+$")
private val floatRegEx = Regex("^[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?$")
internal val yamlTimestampPattern = Regex(
    "([0-9]{4})-([0-9]{1,2})-([0-9]{1,2})" +
        "(?:(?:[Tt]|[ \\t]+)([0-9]{1,2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]+))?" +
        "(?:[ \\t]*(?:Z|([-+])([0-9]{1,2})(?::([0-9]{2}))?))?)?"
)

internal typealias JsonTokenCreator = (value: String?, isPlainStringReader: Boolean, tag: TokenType?, extraIndentAtStart: Int) -> JsonToken

/**
 * Creates a FieldName based on [fieldName]
 * Will return an exception if [fieldName] was already present in [foundFieldNames]
 * Can create a MergeFieldName if token was << and was read by a PlainStringReader signalled by [isPlainStringReader] = true
 */
internal fun checkAndCreateFieldName(
    foundFieldNames: MutableSet<String?>,
    fieldName: String?,
    isPlainStringReader: Boolean
) =
    if (foundFieldNames.add(fieldName)) {
        if (isPlainStringReader && fieldName == "<<") {
            MergeFieldName
        } else {
            FieldName(fieldName)
        }
    } else {
        throw InvalidYamlContent("Duplicate field name $fieldName in flow map")
    }

/**
 * Creates a JsonToken.Value by reading [value] and [tag]
 * If from plain string with [isPlainStringReader] = true and [tag] = false it will try to determine ValueType from contents.
 */
internal fun createYamlValueToken(
    value: String?,
    tag: TokenType?,
    isPlainStringReader: Boolean
): Value<Any?> {
    return tag?.let { tokenType ->
        if (value == null && tokenType != ValueType.Null) {
            throw InvalidYamlContent("Cannot have a null value with explicit tag which is not !!null")
        }
        when (tokenType) {
            !is ValueType<*> -> {
                throw InvalidYamlContent("Cannot use non value tag with value $value")
            }
            is Bool -> when (value) {
                in trueValues -> Value(true, tokenType)
                in falseValues -> Value(false, tokenType)
                else -> throw InvalidYamlContent("Unknown !!bool value $value")
            }
            is IsNullValueType -> when (value) {
                null, in nullValues -> NullValue
                else -> throw InvalidYamlContent("Unknown !!null value $value")
            }
            is ValueType.Float -> when (value) {
                in nanValues -> Value(Double.NaN, tokenType)
                else -> {
                    findInfinity(value!!)?.let { return it }
                    findFloat(value)?.let { return it }
                    throw InvalidYamlContent("Expected float value and not $value")
                }
            }
            is ValueType.Int ->
                @Suppress("KotlinUnreachableCode")
                findInt(value!!)?.let<Value<Long>, Value<Long>> { return it }
                    ?: throw InvalidYamlContent("Not an integer: $value")
            is Binary -> {
                // YAML permits whitespace within the base64 data. MIME decoding
                // would also silently discard unrelated punctuation.
                val encoded = value!!.filterNot { it.isYamlSeparation() }
                try {
                    Value(Base64.decode(encoded), tokenType)
                } catch (_: IllegalArgumentException) {
                    throw InvalidYamlContent("Invalid base64 data in !!binary value")
                }
            }
            is TimeStamp -> {
                findTimestamp(value!!) ?: throw InvalidYamlContent("Invalid timestamp: $value")
            }
            else -> Value(value, tokenType)
        }
    } ?: if (value == null) {
        NullValue
    } else {
        if (isPlainStringReader) {
            return when (value) {
                in nullValues -> NullValue
                in trueValues -> Value(true, Bool)
                in falseValues -> Value(false, Bool)
                in nanValues -> Value(Double.NaN, ValueType.Float)
                else -> {
                    // All remaining implicit non-string forms start with a digit, sign or decimal point.
                    when (value.firstOrNull() ?: return Value(value, ValueType.String)) {
                        in '0'..'9', '+', '-', '.' -> Unit
                        else -> return Value(value, ValueType.String)
                    }
                    findInfinity(value)?.let { return it }
                    findInt(value)?.let { return it }
                    findFloat(value)?.let { return it }
                    if (value.length >= 8 && value[4] == '-') findTimestamp(value)?.let { return it }
                    Value(value, ValueType.String)
                }
            }
        }

        Value(value, ValueType.String)
    }
}

/** Tries to find infinity value in [value] and returns a Value with infinity if found */
private fun findInfinity(value: String): Value<Double>? {
    infinityRegEx.find(value)?.let {
        return if (value.startsWith("-")) {
            Value(Double.NEGATIVE_INFINITY, ValueType.Float)
        } else {
            Value(Double.POSITIVE_INFINITY, ValueType.Float)
        }
    }
    return null
}

/** Tries to find Integer value in [value] and returns a Value with a Long if found */
private fun findInt(value: String): Value<Long>? {
    val minus = if (value.startsWith('-')) {
        -1
    } else {
        1
    }
    base2RegEx.find(value)?.let { return parsePrefixedInteger(value, it, 2) }
    base8RegEx.find(value)?.let {
        val result = value.replace("_", "").toLongOrNull(8)
            ?: throw InvalidYamlContent("Integer value is out of range: $value")
        return Value(
            result,
            ValueType.Int
        )
    }
    base10RegEx.find(value)?.let {
        val result = value.replace("_", "").toLongOrNull(10)
            ?: throw InvalidYamlContent("Integer value is out of range: $value")
        return Value(
            result,
            ValueType.Int
        )
    }
    base16RegEx.find(value)?.let { return parsePrefixedInteger(value, it, 16) }
    base60RegEx.find(value)?.let {
        val segments = value.replace("_", "").split(':')
        var result = 0L
        segments.forEachIndexed { index, segment ->
            val component = segment.toLongOrNull()
                ?: throw InvalidYamlContent("Integer value is out of range: $value")
            val signedComponent = if (index == 0) component else component * minus
            result = result.checkedMultiply(60, value).checkedAdd(signedComponent, value)
        }
        return Value(result, ValueType.Int)
    }
    return null
}

private fun parsePrefixedInteger(source: String, match: MatchResult, radix: Int): Value<Long> {
    // The magnitude of Long.MIN_VALUE cannot be represented as a positive Long.
    val digits = match.groupValues[1].replace("_", "")
    val signed = if (source.startsWith('-')) "-$digits" else digits
    val result = signed.toLongOrNull(radix) ?: throw InvalidYamlContent("Integer value is out of range: $source")
    return Value(result, ValueType.Int)
}

private fun Long.checkedAdd(other: Long, source: String): Long =
    when {
        other > 0 && this > Long.MAX_VALUE - other -> throw InvalidYamlContent("Integer value is out of range: $source")
        other < 0 && this < Long.MIN_VALUE - other -> throw InvalidYamlContent("Integer value is out of range: $source")
        else -> this + other
    }

private fun Long.checkedMultiply(other: Long, source: String): Long {
    if (this == 0L || other == 0L) return 0L
    val result = this * other
    if (result / other != this) {
        throw InvalidYamlContent("Integer value is out of range: $source")
    }
    return result
}

/** Tries to find float value in [value] and returns a Double if found */
private fun findFloat(value: String): Value<Double>? {
    floatRegEx.find(value)?.let {
        return value.replace("_", "").toDoubleOrNull()?.let { double ->
            if (!double.isFinite()) {
                throw InvalidYamlContent("Float value is out of range: $value")
            }
            YamlDecimalValue(double, value)
        }
    }
    return null
}

/** A YAML timestamp can have a space before its offset and a single-digit hour. */
private fun findTimestamp(value: String): Value<LocalDateTime>? =
    yamlTimestampPattern.matchEntire(value)?.let { match ->
        try {
            val fields = match.groups
            val local = LocalDateTime(
                year = fields[1]!!.value.toInt(),
                month = fields[2]!!.value.toInt(),
                day = fields[3]!!.value.toInt(),
                hour = fields[4]?.value?.toInt() ?: 0,
                minute = fields[5]?.value?.toInt() ?: 0,
                second = fields[6]?.value?.toInt() ?: 0,
                nanosecond = parseNanoseconds(fields[7]?.value)
            )
            val dateTime = fields[8]?.let { sign ->
                // Keep the sign separate so -00:30 remains west of UTC.
                val direction = if (sign.value == "-") -1 else 1
                val offset = UtcOffset(
                    hours = direction * fields[9]!!.value.toInt(),
                    minutes = direction * (fields[10]?.value?.toInt() ?: 0)
                )
                local.toInstant(offset).toLocalDateTime(TimeZone.UTC)
            } ?: local
            Value(dateTime, TimeStamp)
        } catch (_: IllegalArgumentException) {
            throw InvalidYamlContent("Invalid timestamp: $value")
        }
    }

private fun parseNanoseconds(value: String?): Int =
    value?.let {
        if (it.length > 9) {
            throw InvalidYamlContent("Timestamp fraction has more than 9 digits: $it")
        }
        it.padEnd(9, '0').toInt()
    } ?: 0
