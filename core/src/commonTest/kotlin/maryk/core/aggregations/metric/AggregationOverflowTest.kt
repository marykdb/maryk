package maryk.core.aggregations.metric

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt8
import maryk.core.properties.types.numeric.SInt64
import maryk.core.properties.types.numeric.UInt64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

private object OverflowModel : RootDataModel<OverflowModel>() {
    val byte by number(1u, type = SInt8)
    val long by number(2u, type = SInt64)
    val ulong by number(3u, type = UInt64)
    val decimal by decimal(4u, scale = 2u, byteSize = 1)
    val float by number(5u, type = Float32)
    val double by number(6u, type = Float64)
}

class AggregationOverflowTest {
    @Test
    fun floatSumAndAverageDoNotRoundThroughDouble() {
        val ref = OverflowModel.ref { float }
        val sum = SumAggregator(Sum(ref))
        listOf(1f, 1f / (1 shl 24), Float.MIN_VALUE).forEach { value -> sum.aggregate { value } }
        assertEquals(0x3f800001, assertNotNull(sum.toResponse().value).toRawBits())

        val average = AverageAggregator(Average(ref))
        listOf(2f, 2f, 1f / (1 shl 22), Float.MIN_VALUE).forEach { value -> average.aggregate { value } }
        assertEquals(0x3f800001, assertNotNull(average.toResponse().value).toRawBits())
    }

    @Test
    fun cancellingLargeValuesPreservesTheSmallerContribution() {
        val stats = StatsAggregator(Stats(OverflowModel.ref { double }))
        listOf(1e16, 1.0, -1e16).forEach { value -> stats.aggregate { value } }
        assertEquals(1.0, stats.toResponse().sum)
        assertEquals(1.0 / 3, stats.toResponse().average)
    }

    @Test
    fun finiteFloatingAveragesSurviveAnOutOfRangeSum() {
        val floats = AverageAggregator(Average(OverflowModel.ref { float }))
        val doubles = AverageAggregator(Average(OverflowModel.ref { double }))
        repeat(2) {
            floats.aggregate { Float.MAX_VALUE }
            doubles.aggregate { Double.MAX_VALUE }
        }
        assertEquals(Float.MAX_VALUE.toRawBits(), floats.toResponse().value?.toRawBits())
        assertEquals(Double.MAX_VALUE, doubles.toResponse().value)
    }

    @Test
    fun meanOfIdenticalMaximumDoublesPreservesTheirValueAfterScaling() {
        for (value in listOf(Double.MAX_VALUE, -Double.MAX_VALUE)) {
            val average = AverageAggregator(Average(OverflowModel.ref { double }))
            repeat(5) { average.aggregate { value } }
            assertEquals(value, average.toResponse().value)
        }
    }

    @Test
    fun oppositeFiniteValuesCanRecoverAnOverflowedFloatingSum() {
        val stats = StatsAggregator(Stats(OverflowModel.ref { double }))
        listOf(Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE).forEach { value -> stats.aggregate { value } }
        assertEquals(Double.MAX_VALUE, stats.toResponse().sum)
        assertEquals(Double.MAX_VALUE / 3, assertNotNull(stats.toResponse().average), Double.MAX_VALUE * 1e-16)
    }

    @Test
    fun subnormalContributionsSurviveScalingAndCancellation() {
        for (scaleUpFirst in listOf(false, true)) {
            val max = Double.MAX_VALUE
            val tiny = Double.MIN_VALUE
            val values = if (scaleUpFirst) listOf(max, max, tiny, -max, -max)
                else listOf(max, tiny, max, -max, -max)
            val sum = SumAggregator(Sum(OverflowModel.ref { double }))
            values.forEach { value -> sum.aggregate { value } }
            assertEquals(tiny, sum.toResponse().value)
        }
    }

    @Test
    fun scalingRemainderIsIncludedBeforeAveraging() {
        val average = AverageAggregator(Average(OverflowModel.ref { double }))
        val max = Double.MAX_VALUE
        listOf(max, max, 7 * Double.MIN_VALUE, -max, -max).forEach { value -> average.aggregate { value } }
        assertEquals(Double.MIN_VALUE, average.toResponse().value)
    }

    @Test
    fun subnormalContributionSurvivesUnequalOverflowAndCancellation() {
        val max = Double.MAX_VALUE
        val belowMax = Double.fromBits(max.toBits() - 1L)
        val tiny = 3 * Double.MIN_VALUE
        for (sign in listOf(1.0, -1.0)) {
            val stats = StatsAggregator(Stats(OverflowModel.ref { double }))
            listOf(-max, -belowMax, tiny, belowMax, max).forEach { value -> stats.aggregate { value * sign } }
            assertEquals(tiny * sign, stats.toResponse().sum)
            assertEquals(Double.MIN_VALUE * sign, stats.toResponse().average)
        }
    }

    @Test
    fun averagesNearUnderflowRoundOnce() {
        val small = Double.fromBits(0x0020fbb4ac22813bL)
        val large = Double.fromBits(0x44eb1765ef02f46dL)
        val stats = StatsAggregator(Stats(OverflowModel.ref { double }))
        listOf(-small, large, -small, large, -large, 123 * Double.MIN_VALUE, -large, small)
            .forEach { value -> stats.aggregate { value } }
        assertEquals(-Double.fromBits(0x00043eed2b08a03fL), stats.toResponse().average)
    }

    @Test
    fun floatAveragesKeepFractionsWhenTheSumIsWhole() {
        val average = AverageAggregator(Average(OverflowModel.ref { float }))
        val stats = StatsAggregator(Stats(OverflowModel.ref { float }))
        listOf(1f, 2f).forEach { value -> average.aggregate { value }; stats.aggregate { value } }
        assertEquals(1.5f, average.toResponse().value)
        assertEquals(1.5f, stats.toResponse().average)
    }

    @Test
    fun doubleAveragesKeepFractionsWhenTheSumIsWhole() {
        val average = AverageAggregator(Average(OverflowModel.ref { double }))
        val stats = StatsAggregator(Stats(OverflowModel.ref { double }))
        listOf(1.0, 2.0).forEach { value -> average.aggregate { value }; stats.aggregate { value } }
        assertEquals(1.5, average.toResponse().value)
        assertEquals(1.5, stats.toResponse().average)
    }

    @Test
    fun averagesUseExactSumsForNarrowAndFullWidthIntegers() {
        val bytes = AverageAggregator(Average(OverflowModel.ref { byte }))
        repeat(128) { bytes.aggregate { 1.toByte() } }
        assertEquals(1.toByte(), bytes.toResponse().value)
        val longs = AverageAggregator(Average(OverflowModel.ref { long }))
        repeat(2) { longs.aggregate { Long.MAX_VALUE } }
        assertEquals(Long.MAX_VALUE, longs.toResponse().value)
        val unsigned = AverageAggregator(Average(OverflowModel.ref { ulong }))
        repeat(2) { unsigned.aggregate { ULong.MAX_VALUE } }
        assertEquals(ULong.MAX_VALUE, unsigned.toResponse().value)
    }

    @Test
    fun typedSumAndStatsRejectFinalOverflow() {
        val sum = SumAggregator(Sum(OverflowModel.ref { byte }))
        val stats = StatsAggregator(Stats(OverflowModel.ref { long }))
        repeat(2) { sum.aggregate { 127.toByte() }; stats.aggregate { Long.MAX_VALUE } }
        assertFailsWith<ArithmeticException> { sum.toResponse() }
        assertFailsWith<ArithmeticException> { stats.toResponse() }
    }

    @Test
    fun intermediateOverflowAndNegativeDivisionDoNotLoseInformation() {
        val sum = SumAggregator(Sum(OverflowModel.ref { long }))
        listOf(Long.MAX_VALUE, Long.MAX_VALUE, -Long.MAX_VALUE).forEach { value -> sum.aggregate { value } }
        assertEquals(Long.MAX_VALUE, sum.toResponse().value)
        val average = AverageAggregator(Average(OverflowModel.ref { long }))
        listOf(-1L, 0L).forEach { value -> average.aggregate { value } }
        assertEquals(0L, average.toResponse().value)
    }

    @Test
    fun decimalAverageCanFitEvenWhenItsSumDoesNot() {
        val average = AverageAggregator(Average(OverflowModel.ref { decimal }))
        val sum = SumAggregator(Sum(OverflowModel.ref { decimal }))
        repeat(2) { average.aggregate { Decimal.parse("1.00") }; sum.aggregate { Decimal.parse("1.00") } }
        assertEquals(Decimal.parse("1.00"), average.toResponse().value)
        assertFailsWith<ArithmeticException> { sum.toResponse() }
    }
}
