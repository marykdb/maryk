package maryk.core.aggregations.bucket

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import maryk.core.aggregations.IsAggregator
import maryk.core.aggregations.ValueByPropertyReference
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.roundToDateUnit
import kotlin.time.Instant

/** The aggregator to bucket dates */
data class DateHistogramAggregator<T: Comparable<*>>(
    override val request: DateHistogram<T>
) : IsAggregator<T, DateHistogram<T>, DateHistogramResponse<T>> {
    private val bucketAggregates = mutableMapOf<T, BucketAggregator<T>>()
    private val millisecondDates = (request.reference.comparablePropertyDefinition as? DateTimeDefinition)
        ?.precision == TimePrecision.MILLIS

    override fun aggregate(valueFetcher: ValueByPropertyReference<*>) {
        @Suppress("UNCHECKED_CAST")
        val value = valueFetcher(request.reference) as T?

        if (value != null) {
            val boundary = value.roundToDateUnit(request.dateUnit)
            val roundedValue = clipBucketToWireRange(boundary)

            val bucket = bucketAggregates.getOrPut(roundedValue) {
                BucketAggregator(roundedValue, request.aggregations)
            }
            bucket.aggregate(valueFetcher)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun clipBucketToWireRange(boundary: T): T = when {
        boundary is LocalDate && boundary.toEpochDays() < Int.MIN_VALUE.toLong() ->
            LocalDate.fromEpochDays(Int.MIN_VALUE) as T
        boundary is LocalDateTime && millisecondDates && boundary.year <= FIRST_EPOCH_MILLISECOND_YEAR ->
            maxOf(boundary, Instant.fromEpochMilliseconds(Long.MIN_VALUE).toLocalDateTime(TimeZone.UTC)) as T
        else -> boundary
    }

    @Suppress("UNCHECKED_CAST")
    override fun toResponse() =
        DateHistogramResponse(
            request.reference,
            bucketAggregates.values.sortedWith { first, second ->
                (first.key as Comparable<T>).compareTo(second.key)
            }.map { it.toResponse() }
        )
}

// Gregorian year containing Long.MIN_VALUE milliseconds since the Unix epoch.
private const val FIRST_EPOCH_MILLISECOND_YEAR = -292_275_055
