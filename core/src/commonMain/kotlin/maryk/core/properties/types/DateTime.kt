package maryk.core.properties.types

import kotlinx.datetime.DateTimeArithmeticException
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import maryk.core.extensions.bytes.initLong
import maryk.core.extensions.bytes.initShort
import maryk.core.extensions.bytes.initUInt
import maryk.core.extensions.bytes.writeBytes
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.types.TimePrecision.MILLIS
import maryk.core.properties.types.TimePrecision.NANOS
import maryk.core.properties.types.TimePrecision.SECONDS
import maryk.lib.exceptions.ParseException
import kotlin.time.Instant

fun LocalDateTime.writeBytes(precision: TimePrecision, writer: (byte: Byte) -> Unit) {
    val epochInstant = this.toInstant(TimeZone.UTC)
    when (precision) {
        NANOS -> {
            epochInstant.epochSeconds.writeBytes(writer, 7)
            epochInstant.nanosecondsOfSecond.toUInt().writeBytes(writer)
        }
        MILLIS -> {
            epochInstant.epochSeconds.writeBytes(writer, 7)
            (epochInstant.nanosecondsOfSecond / 1000000).toShort().writeBytes(writer)
        }
        SECONDS -> {
            epochInstant.epochSeconds.writeBytes(writer, 7)
        }
    }
}

fun DateTimeDefinition.Companion.byteSize(precision: TimePrecision) = when (precision) {
    NANOS -> 11
    MILLIS -> 9
    SECONDS -> 7
}

fun LocalDateTime.Companion.fromByteReader(length: Int, reader: () -> Byte) = when (length) {
    7 -> localDateTimeFromEpochSeconds(
        initLong(reader, 7)
    )
    9 -> {
        val epochSeconds = initLong(reader, 7)
        val milliseconds = initShort(reader).toInt()
        require(milliseconds in 0..999) {
            "Invalid millisecond fraction for DateTime conversion: $milliseconds"
        }
        localDateTimeFromEpochSeconds(epochSeconds, milliseconds * 1000000)
    }
    11 -> {
        val epochSeconds = initLong(reader, 7)
        val nanosecond = initUInt(reader)
        require(nanosecond <= 999_999_999u) {
            "Invalid nanosecond fraction for DateTime conversion: $nanosecond"
        }
        localDateTimeFromEpochSeconds(epochSeconds, nanosecond.toInt())
    }
    else ->
        throw IllegalArgumentException("Invalid length for bytes for DateTime conversion: $length")
}


/** The instant constructor can saturate seconds that the platform cannot represent. */
internal fun localDateTimeFromEpochSeconds(seconds: Long, nanos: Int = 0): LocalDateTime {
    val instant = Instant.fromEpochSeconds(seconds, nanos)
    if (instant.epochSeconds != seconds || instant.nanosecondsOfSecond != nanos) {
        throw ParseException("DateTime exceeds the supported epoch range")
    }
    return try {
        instant.toLocalDateTime(TimeZone.UTC)
    } catch (cause: DateTimeArithmeticException) {
        throw ParseException("DateTime exceeds the supported calendar range", cause)
    }
}
