package io.maryk.app.ui.aggregate

import maryk.core.aggregations.AggregationsResponse
import maryk.core.aggregations.bucket.Bucket
import maryk.core.aggregations.metric.MinResponse
import maryk.core.aggregations.metric.StatsResponse
import maryk.core.aggregations.metric.SumResponse
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.Decimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BucketMetricTest {
    @Test
    fun usesTheUnsignedSumInTheTableAndChart() {
        val bucket = Bucket("2026-11-10", AggregationsResponse("metric" to SumResponse(Inventory.quantity.ref(), 17u)), 1uL)

        assertEquals(BucketMetric("Sum", "17", 17.0), selectBucketMetrics(bucket).single())
    }

    @Test
    fun keepsTextMetricsForTheTableWithoutInventingAChartValue() {
        val bucket = Bucket("2026-11-10", AggregationsResponse("metric" to MinResponse(Inventory.product.ref(), "Dock")), 1uL)

        assertEquals(BucketMetric("Min", "Dock", null), selectBucketMetrics(bucket).single())
    }

    @Test
    fun usesTheBucketCountWhenThereIsNoNestedMetric() {
        val bucket = Bucket("2026-11-10", AggregationsResponse(), 7uL)

        assertEquals(BucketMetric("Count", "7", 7.0), selectBucketMetrics(bucket).single())
    }

    @Test
    fun keepsEveryStatisticForEachBucket() {
        val stats = StatsResponse(Inventory.quantity.ref(), valueCount = 2uL, average = 10u, min = 5u, max = 15u, sum = 20u)
        val bucket = Bucket("2026-11-10", AggregationsResponse("metric" to stats), 3uL)

        assertEquals(
            listOf(
                BucketMetric("Count", "2", 2.0),
                BucketMetric("Sum", "20", 20.0),
                BucketMetric("Average", "10", 10.0),
                BucketMetric("Min", "5", 5.0),
                BucketMetric("Max", "15", 15.0),
            ),
            selectBucketMetrics(bucket),
        )
    }

    @Test
    fun usesApproximateDecimalGeometryWithExactTableValues() {
        for ((text, expectedPlotValue) in listOf(
            "-125.0625" to -125.0625,
            "0.000000000000000001" to 1e-18,
            "922337203685477580812345.6300" to 9.223372036854776e23,
        )) {
            val bucket = Bucket("2026-11-10", AggregationsResponse("metric" to SumResponse(Inventory.amount.ref(), Decimal.parse(text))), 1uL)
            assertEquals(BucketMetric("Sum", text, expectedPlotValue), selectBucketMetrics(bucket).single())
        }
    }

    @Test
    fun preservesExactDecimalsEvenIfTheirMagnitudeCannotBePlotted() {
        val text = "9".repeat(310)
        val bucket = Bucket("2026-11-10", AggregationsResponse("metric" to SumResponse(Inventory.amount.ref(), Decimal.parse(text))), 1uL)
        val metric = selectBucketMetrics(bucket).single()
        assertEquals(text, metric.value)
        assertEquals(null, metric.numeric)
        assertTrue(metric.outsideChartRange)
    }
}

private object Inventory : RootDataModel<Inventory>() {
    val quantity by number(1u, UInt32)
    val product by string(2u)
    val amount by decimal(3u, scale = 4u)
}
