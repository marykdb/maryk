package maryk.lib

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompensatedDoubleSumTest {
    @Test
    fun descendingExponentsKeepTheEntireRangeAvailableForCancellation() {
        val bands = (2023 downTo 1 step 32).map { Double.fromBits(it.toLong() shl 52) }
        val total = CompensatedDoubleSum(0.0)
        bands.forEach(total::add)
        total.add(Double.MIN_VALUE)
        bands.asReversed().forEach { total.add(-it) }
        assertEquals(Double.MIN_VALUE, total.sum())
        total.add(-Double.MAX_VALUE)
        total.add(Double.MAX_VALUE)
        assertEquals(Double.MIN_VALUE, total.sum())
    }

    @Test
    fun roundsTheExactResultDirectlyToFloat32() {
        val minSubnormal = Float.fromBits(1).toDouble()
        val sum = CompensatedDoubleSum(1.0)
        sum.add(1.0 / (1 shl 24))
        sum.add(minSubnormal)
        assertEquals(0x3f800001, sum.sumFloat().toRawBits())
        assertEquals(0x3f000001, sum.averageFloat(2).toRawBits())
        assertEquals(0, CompensatedDoubleSum(minSubnormal).averageFloat(2).toRawBits())
        assertEquals(2, CompensatedDoubleSum(3.0 * minSubnormal).averageFloat(2).toRawBits())
        assertEquals(Int.MIN_VALUE, CompensatedDoubleSum(-Double.MIN_VALUE).sumFloat().toRawBits())
    }

    @Test
    fun keepsAResidualBelowSeveralBandsOfCancellation() {
        val bands = listOf(900, 600, 300, 100).map { Double.fromBits((it.toLong() + 1023) shl 52) }
        for (residual in listOf(1.0, -1.0, Double.MIN_VALUE)) {
            val values = bands + residual + bands.map { -it }
            val total = CompensatedDoubleSum(values.first())
            values.drop(1).forEach(total::add)
            assertEquals(residual, total.sum())
            assertEquals(residual / values.size, total.average(values.size.toLong()))
        }
    }

    @Test
    fun averagesBeforeRoundingOverflowAndRoundsHalfwayToEven() {
        val maximum = CompensatedDoubleSum(Double.MAX_VALUE)
        maximum.add(Double.MAX_VALUE)
        assertEquals(Double.POSITIVE_INFINITY, maximum.sum())
        assertEquals(Double.MAX_VALUE, maximum.average(2L))

        assertEquals(0.0, CompensatedDoubleSum(Double.MIN_VALUE).average(2L))
        assertEquals(2 * Double.MIN_VALUE, CompensatedDoubleSum(3 * Double.MIN_VALUE).average(2L))
        assertEquals(1.0, CompensatedDoubleSum(9_223_372_036_854_775_808.0).average(Long.MAX_VALUE))
    }

    @Test
    fun followsFloatingPointRulesForNonFiniteTermsAndZero() {
        val total = CompensatedDoubleSum(Double.POSITIVE_INFINITY)
        total.add(1.0)
        assertEquals(Double.POSITIVE_INFINITY, total.average(2L))
        total.add(Double.NEGATIVE_INFINITY)
        assertTrue(total.sum().isNaN())
        assertEquals(Long.MIN_VALUE, CompensatedDoubleSum(-0.0).sum().toRawBits())
        assertEquals(Long.MIN_VALUE, CompensatedDoubleSum(-Double.MIN_VALUE).average(2L).toRawBits())
    }
}
