package maryk.lib

import java.math.BigDecimal
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class CompensatedDoubleSumDifferentialTest {
    @Test
    fun bothOutputWidthsAgreeWithExactArithmeticAcrossInputOrders() {
        val random = Random(7743)
        fun sample(): Double {
            val bits = random.nextLong().and(0x800f_ffff_ffff_ffffuL.toLong())
            return Double.fromBits(bits or (random.nextLong(2047) shl 52))
        }
        repeat(128) { case ->
            // Cancel most of the exponent bands. Leave two unrelated values to round.
            val pairs = List(31) { sample() }
            val inputs = pairs + pairs.map { -it } + sample() + sample()
            // BigDecimal(Double) preserves the binary value. A power-of-two count
            // also gives an exact terminating quotient without an intermediate rounding.
            val exact = inputs.fold(BigDecimal.ZERO) { sum, value -> sum + BigDecimal(value) }
            val mean = exact.divide(BigDecimal(inputs.size))
            val ordered = inputs.sortedBy { abs(it) }
            for (values in listOf(ordered, ordered.asReversed(), inputs.shuffled(random))) {
                val sum = CompensatedDoubleSum(0.0)
                values.forEach(sum::add)
                val count = values.size.toLong()
                assertEquals(exact.toDouble().toRawBits(), sum.sum().toRawBits(), "sum, case $case")
                assertEquals(exact.toFloat().toRawBits(), sum.sumFloat().toRawBits(), "float sum, case $case")
                assertEquals(mean.toDouble().toRawBits(), sum.average(count).toRawBits(), "mean, case $case")
                assertEquals(mean.toFloat().toRawBits(), sum.averageFloat(count).toRawBits(), "float mean, case $case")
            }
        }
    }
}
