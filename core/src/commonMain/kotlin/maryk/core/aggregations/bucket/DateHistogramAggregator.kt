package maryk.core.aggregations.bucket

import maryk.core.aggregations.IsAggregator
import maryk.core.aggregations.ValueByPropertyReference
import maryk.core.properties.types.roundToDateUnit

/** The aggregator to bucket dates */
data class DateHistogramAggregator<T: Comparable<*>>(
    override val request: DateHistogram<T>
) : IsAggregator<T, DateHistogram<T>, DateHistogramResponse<T>> {
    private val bucketAggregates = mutableMapOf<T, BucketAggregator<T>>()

    override fun aggregate(valueFetcher: ValueByPropertyReference<*>) {
        @Suppress("UNCHECKED_CAST")
        val value = valueFetcher(request.reference) as T?

        if (value != null) {
            val roundedValue = value.roundToDateUnit(request.dateUnit)

            val bucket = bucketAggregates.getOrPut(roundedValue) {
                BucketAggregator(roundedValue, request.aggregations)
            }
            bucket.aggregate(valueFetcher)
        }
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
