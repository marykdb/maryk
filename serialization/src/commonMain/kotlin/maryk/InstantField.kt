package maryk

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.types.TimePrecision
import maryk.core.records.Field
import kotlin.time.Instant

/** Absolute events are stored as Maryk UTC date-times with full nanosecond precision. */
internal class InstantField<M : Any>(index: UInt, name: String, required: Boolean) :
    Field.Native<M, LocalDateTime>(index, name, DateTimeDefinition(required = required, precision = TimePrecision.NANOS)) {
    fun store(value: Instant) = value.toLocalDateTime(TimeZone.UTC)
    fun restore(value: LocalDateTime) = value.toInstant(TimeZone.UTC)
}
