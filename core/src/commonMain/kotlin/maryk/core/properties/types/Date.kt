package maryk.core.properties.types

import kotlinx.datetime.LocalDate
import maryk.core.extensions.bytes.initInt
import maryk.core.extensions.bytes.writeBytes
import maryk.lib.exceptions.ParseException

internal fun LocalDate.storageEpochDays(): Int {
    val days = toEpochDays()
    val stored = days.toInt()
    if (stored.toLong() != days) throw ParseException("Date $this exceeds the signed 32-bit epoch-day range")
    return stored
}

internal fun LocalDate.writeBytes(writer: (byte: Byte) -> Unit) {
    storageEpochDays().writeBytes(writer)
}

/** Reads a date from bytes [reader] */
internal fun localDateFromByteReader(reader: () -> Byte) = LocalDate.fromEpochDays(
    initInt(reader)
)
