@file:Suppress("UnusedReceiverParameter")

package maryk.core.properties.types

import kotlinx.datetime.LocalTime
import maryk.core.extensions.bytes.initUInt
import maryk.core.extensions.bytes.initULong
import maryk.core.extensions.bytes.writeBytes
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.IsCoreEnum
import maryk.lib.exceptions.ParseException

enum class TimePrecision(
    override val index: UInt,
    override val alternativeNames: Set<String>? = null
) : IndexedEnumComparable<TimePrecision>, IsCoreEnum {
    SECONDS(1u), MILLIS(2u), NANOS(4u);

    companion object : IndexedEnumDefinition<TimePrecision>(
        TimePrecision::class, { entries }
    )
}

internal fun TimePrecision.quantizedNanosecond(nanosecond: Int): Int = when (this) {
    TimePrecision.SECONDS -> 0
    TimePrecision.MILLIS -> nanosecond / 1_000_000 * 1_000_000
    TimePrecision.NANOS -> nanosecond
}

internal fun LocalTime.writeBytes(precision: TimePrecision, writer: (byte: Byte) -> Unit) {
    when (precision) {
        TimePrecision.NANOS -> this.toNanosecondOfDay().toULong().writeBytes(writer, 6)
        TimePrecision.MILLIS -> this.toMillisecondOfDay().toUInt().writeBytes(writer)
        TimePrecision.SECONDS -> this.toSecondOfDay().toUInt().writeBytes(writer, 3)
    }
}

internal fun TimeDefinition.Companion.byteSize(precision: TimePrecision) = when (precision) {
    TimePrecision.NANOS -> 6
    TimePrecision.MILLIS -> 4
    TimePrecision.SECONDS -> 3
}

internal fun LocalTime.Companion.fromByteReader(length: Int, reader: () -> Byte): LocalTime = when (length) {
    6 -> TimePrecision.NANOS.timeFromUnitsOfDay(initULong(reader, length).toLong())
    4 -> TimePrecision.MILLIS.timeFromUnitsOfDay(initUInt(reader, length).toLong())
    3 -> TimePrecision.SECONDS.timeFromUnitsOfDay(initUInt(reader, length).toLong())
    else -> throw IllegalArgumentException("Invalid length for bytes for Time conversion: $length")
}

internal fun TimePrecision.timeFromUnitsOfDay(units: Long): LocalTime {
    val nanosPerUnit = when (this) {
        TimePrecision.SECONDS -> 1_000_000_000L
        TimePrecision.MILLIS -> 1_000_000L
        TimePrecision.NANOS -> 1L
    }
    if (units !in 0L until (86_400_000_000_000L / nanosPerUnit)) {
        throw ParseException("Time value $units is outside one day at $this precision")
    }
    return LocalTime.fromNanosecondOfDay(units * nanosPerUnit)
}
