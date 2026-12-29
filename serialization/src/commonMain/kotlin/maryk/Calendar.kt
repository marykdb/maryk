package maryk

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/**
 * Calendar values for clients that only edit ISO dates or minute-precision times.
 * The storage mapping still uses Maryk DateDefinition and TimeDefinition.
 */
@Serializable
@JvmInline
value class CalendarDate(val iso: String) : Comparable<CalendarDate> {
    init {
        require(iso.length == 10 && iso[4] == '-' && iso[7] == '-') { "Expected YYYY-MM-DD" }
        // Validate the calendar day without applying a device time zone.
        require(Instant.parse(iso + "T00:00:00Z").toString().startsWith(iso)) { "Invalid date" }
    }
    val year get() = iso.substring(0, 4).toInt()
    override fun compareTo(other: CalendarDate) = iso.compareTo(other.iso)
    override fun toString() = iso
}

@Serializable
@JvmInline
value class ClockMinute(val iso: String) : Comparable<ClockMinute> {
    init {
        require(iso.length == 5 && iso[2] == ':' &&
            iso[0] in '0'..'2' && iso[1] in '0'..'9' && iso.substring(0, 2).toInt() < 24 &&
            iso[3] in '0'..'5' && iso[4] in '0'..'9') { "Expected HH:mm" }
    }
    override fun compareTo(other: ClockMinute) = iso.compareTo(other.iso)
    override fun toString() = iso
}
