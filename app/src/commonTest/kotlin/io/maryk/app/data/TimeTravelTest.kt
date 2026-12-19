package io.maryk.app.data

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZoneContext
import maryk.core.clock.HLC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class TimeTravelTest {
    private val zone = TimeZoneContext.System.get("Europe/Amsterdam")

    @Test
    fun autumnOverlapOffersBothInstantsInOrder() {
        val result = resolveTimeTravel("2026-10-25", "02:30:00", zone)

        assertNull(result.error)
        assertEquals(listOf("UTC+02:00", "UTC+01:00"), result.choices.map { it.offset.travelLabel() })
        assertEquals(
            listOf(Instant.parse("2026-10-25T00:30:00.999Z"), Instant.parse("2026-10-25T01:30:00.999Z")),
            result.choices.map { Instant.fromEpochMilliseconds(HLC(it.version).toPhysicalUnixTime().toLong()) },
        )
    }

    @Test
    fun springGapCannotSilentlyShiftTheSelectedTime() {
        val result = resolveTimeTravel("2026-03-29", "02:30", zone)

        assertEquals(emptyList(), result.choices)
        assertEquals("This local time does not exist in Europe/Amsterdam.", result.error)
    }

    @Test
    fun minutePrecisionUsesTheLastMillisecondOfTheMinute() {
        val result = resolveTimeTravel("2026-10-25", "0330", zone)

        assertNull(result.error)
        assertEquals(
            Instant.parse("2026-10-25T02:30:59.999Z").toEpochMilliseconds().toULong(),
            HLC(result.choices.single().version).toPhysicalUnixTime(),
        )
    }

    @Test
    fun fieldsAndQueriesShareTheSameTimeValidation() {
        assertEquals(LocalDate(2024, 2, 29), parseTimeTravelDate("2024-2-29"))
        assertNull(parseTimeTravelDate("2026-02-29"))
        assertNull(parseTimeTravelTime("24:00"))
        assertEquals(TimeTravelWallTime(LocalTime(9, 0), false), parseTimeTravelTime("9"))
        assertEquals(TimeTravelWallTime(LocalTime(9, 30, 42), true), parseTimeTravelTime("93042"))
        assertNull(parseTimeTravelTime("09:30:invalid"))
        assertNull(parseTimeTravelTime("09:30:00:00"))
        assertNull(parseTimeTravelTime("09:60"))
        assertNull(parseTimeTravelTime("09::30"))
        assertNull(parseTimeTravelTime("09:30:"))
        assertNull(parseTimeTravelTime("09:"))
        assertNull(parseTimeTravelTime(":30"))
        assertNull(parseTimeTravelTime(":"))
    }
}
