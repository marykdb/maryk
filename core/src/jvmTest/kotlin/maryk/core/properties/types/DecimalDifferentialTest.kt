package maryk.core.properties.types

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode.HALF_EVEN
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class DecimalDifferentialTest {
    @Test
    fun decimalArithmeticAndStorageAgreeWithBigDecimal() {
        val random = Random(7741)
        fun sample(width: Int) = BigDecimal(BigInteger(random.nextBytes(width)), random.nextInt(19))
        for (width in listOf(1, 2, 4, 7, 8, 9, 16, 32, 64, 128)) repeat(32) {
            val a = sample(width)
            val b = sample(width)
            val left = Decimal.parse(a.toPlainString())
            val right = Decimal.fromUnscaled(b.unscaledValue().toString(), b.scale().toUInt())
            val scale = random.nextInt(19)
            assertEquals(a.toPlainString(), left.toString())
            assertEquals(b.toPlainString(), right.toString())
            assertEquals(a.unscaledValue(), BigInteger(left.toSignedBytes(width)))
            assertEquals(left, Decimal.fromSignedBytes(a.unscaledValue().toByteArray(), a.scale().toUInt()))
            assertEquals(a.compareTo(b), left.compareTo(right))
            assertEquals((a + b).toPlainString(), (left + right).toString())
            assertEquals(a.setScale(scale, HALF_EVEN).toPlainString(), left.rescaleRounded(scale.toUInt()).toString())
            assertEquals((a * b).setScale(scale, HALF_EVEN).toPlainString(), left.multiplyRounded(right, scale.toUInt()).toString())
            if (b.signum() != 0) {
                assertEquals(a.divide(b, scale, HALF_EVEN).toPlainString(), left.divideRounded(right, scale.toUInt()).toString())
                val remainder = a.remainder(b).setScale(maxOf(a.scale(), b.scale()))
                assertEquals(remainder.toPlainString(), (left % right).toString())
            }
        }
    }

    @Test
    fun quotientAndRemainderCoverDifferentWidthsAndLongRunsOfZeroBytes() {
        val random = Random(7742)
        repeat(1_000) {
            val divisor = BigInteger(random.nextBytes(random.nextInt(1, 65))).takeUnless { it.signum() == 0 } ?: BigInteger.ONE
            val quotient = BigInteger(random.nextBytes(random.nextInt(1, 65))).shiftLeft(random.nextInt(33))
            val numerator = quotient * divisor
            val left = Decimal.fromUnscaled(numerator.toString(), 0u)
            val right = Decimal.fromUnscaled(divisor.toString(), 0u)
            assertEquals(quotient.toString(), (left / right).toString())
            val offset = BigInteger(random.nextBytes(16))
            val expected = (numerator + offset).remainder(divisor)
            assertEquals(expected.toString(), ((left + Decimal.parse(offset.toString())) % right).toString())
        }
    }
}
