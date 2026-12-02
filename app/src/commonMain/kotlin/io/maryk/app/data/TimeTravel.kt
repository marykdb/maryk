package io.maryk.app.data

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import maryk.core.clock.HLC
import maryk.datastore.shared.runCatchingNonFatal

internal data class TimeTravelWallTime(val time: LocalTime, val includesSeconds: Boolean)

internal data class TimeTravelChoice(val offset: UtcOffset, val version: ULong)

internal data class TimeTravelResolution(val choices: List<TimeTravelChoice>, val error: String? = null)

internal const val invalidTimeTravelInput = "Time travel error: enter a valid date and time."
internal const val ambiguousTimeTravelInput = "This local time occurs twice. Select an offset."

internal fun parseTimeTravelDate(value: String): LocalDate? {
    val parts = value.trim().split('-')
    if (parts.size != 3) return null
    val year = parts[0].toIntOrNull() ?: return null
    val month = parts[1].toIntOrNull() ?: return null
    val day = parts[2].toIntOrNull() ?: return null
    return runCatchingNonFatal { LocalDate(year, month, day) }.getOrNull()
}

internal fun parseTimeTravelTime(value: String): TimeTravelWallTime? {
    val input = value.trim()
    if (input.none { it in '0'..'9' } || input.any { it !in '0'..'9' && it != ':' }) return null
    val parts = when {
        ':' in input -> input.split(':')
        input.length <= 2 -> listOf(input)
        input.length <= 4 -> listOf(input.dropLast(2), input.takeLast(2))
        input.length <= 6 -> listOf(input.dropLast(4), input.takeLast(4).take(2), input.takeLast(2))
        else -> return null
    }
    if (parts.size > 3 || parts.any { it.length !in 1..2 }) return null
    val hour = parts[0].toInt()
    val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
    val second = parts.getOrNull(2)?.toIntOrNull() ?: 0
    return runCatchingNonFatal {
        TimeTravelWallTime(LocalTime(hour, minute, second), includesSeconds = parts.size == 3)
    }.getOrNull()
}

internal fun resolveTimeTravel(dateText: String, timeText: String, zone: TimeZone): TimeTravelResolution {
    val date = parseTimeTravelDate(dateText) ?: return TimeTravelResolution(emptyList(), invalidTimeTravelInput)
    val wallTime = parseTimeTravelTime(timeText) ?: return TimeTravelResolution(emptyList(), invalidTimeTravelInput)
    val (time, includesSeconds) = wallTime
    val dateTime = date.atTime(LocalTime(time.hour, time.minute, if (includesSeconds) time.second else 59, 999_999_999))
    val offsets = validTimeTravelOffsets(dateTime, zone)
    if (offsets.isEmpty()) {
        return TimeTravelResolution(emptyList(), "This local time does not exist in ${zone.id}.")
    }
    val maxMillis = HLC(ULong.MAX_VALUE).toPhysicalUnixTime()
    val choices = offsets.mapNotNull { offset ->
        val millis = dateTime.toInstant(offset).toEpochMilliseconds()
        if (millis < 0 || millis.toULong() > maxMillis) null
        else TimeTravelChoice(offset, HLC(millis.toULong(), 0xFFFFFu).timestamp)
    }.sortedBy { it.version }
    return TimeTravelResolution(choices, invalidTimeTravelInput.takeIf { choices.isEmpty() })
}

internal fun UtcOffset.travelLabel(): String = if (totalSeconds == 0) "UTC" else "UTC$this"

internal expect fun validTimeTravelOffsets(time: LocalDateTime, zone: TimeZone): List<UtcOffset>
