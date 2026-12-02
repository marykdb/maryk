package io.maryk.app.ui

import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopClockStateTest {
    @Test
    fun retainsEditableDigitsAndOnlyConfirmsACompleteTime() {
        val clock = DesktopClockState(LocalTime(8, 3))
        assertEquals("08", clock.hour)
        assertEquals("03", clock.minute)

        clock.updateHour("24")
        assertNull(clock.time)
        clock.updateHour("9")
        clock.updateMinute("")
        assertNull(clock.time)
        clock.updateMinute("60")
        assertNull(clock.time)

        clock.updateMinute("59")
        clock.updateHour("9a")
        assertEquals(LocalTime(9, 59), clock.time)
    }
}
