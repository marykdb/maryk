package maryk.core.properties.types

import maryk.lib.extensions.compare.compareTo
import kotlin.experimental.inv

/** Exact fixed-point decimal with an arbitrary-size signed unscaled integer. */
class Decimal private constructor(
    private val integer: SignedInteger,
    val scale: UInt,
) : Comparable<Decimal> {
    init {
        require(scale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
    }

    /** Compatibility accessor for callers whose value fits in a signed [Long]. */
    val unscaledValue: Long get() = integer.toLongExact()

    operator fun plus(other: Decimal): Decimal {
        val resultScale = maxOf(scale, other.scale)
        return Decimal(
            integer.multiplyPowerOfTen((resultScale - scale).toInt()) +
                other.integer.multiplyPowerOfTen((resultScale - other.scale).toInt()),
            resultScale,
        )
    }

    operator fun minus(other: Decimal): Decimal = this + -other

    operator fun unaryMinus(): Decimal = Decimal(-integer, scale)

    operator fun times(other: Decimal): Decimal {
        val resultScale = scale + other.scale
        require(resultScale <= MAX_SCALE) { "Decimal multiplication scale exceeds $MAX_SCALE" }
        return Decimal(integer * other.integer, resultScale)
    }

    operator fun div(other: Decimal): Decimal = divideExact(other)

    /** Exact remainder with a quotient truncated towards zero. */
    operator fun rem(other: Decimal): Decimal {
        require(other.integer.isNotZero()) { "Cannot divide by zero" }
        val resultScale = maxOf(scale, other.scale)
        val numerator = integer.multiplyPowerOfTen((resultScale - scale).toInt())
        val denominator = other.integer.multiplyPowerOfTen((resultScale - other.scale).toInt())
        return Decimal(numerator.divideAndRemainder(denominator).second, resultScale)
    }

    /** Multiply to [resultScale], rounding ties to the nearest even unscaled integer. */
    fun multiplyRounded(other: Decimal, resultScale: UInt): Decimal {
        require(resultScale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
        val product = integer * other.integer
        val exponent = resultScale.toInt() - scale.toInt() - other.scale.toInt()
        return Decimal(
            if (exponent >= 0) product.multiplyPowerOfTen(exponent)
            else divideHalfEven(product, SignedInteger.powerOfTen(-exponent)),
            resultScale,
        )
    }

    /** Divide to [resultScale], rounding ties to the nearest even unscaled integer. */
    fun divideRounded(other: Decimal, resultScale: UInt): Decimal {
        require(other.integer.isNotZero()) { "Cannot divide by zero" }
        require(resultScale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
        val exponent = resultScale.toInt() + other.scale.toInt() - scale.toInt()
        val numerator = if (exponent >= 0) integer.multiplyPowerOfTen(exponent) else integer
        val denominator = if (exponent >= 0) other.integer else other.integer.multiplyPowerOfTen(-exponent)
        return Decimal(divideHalfEven(numerator, denominator), resultScale)
    }

    /** Change scale, rounding ties to the nearest even unscaled integer. */
    fun rescaleRounded(newScale: UInt): Decimal =
        if (newScale >= scale) rescaleExact(newScale) else divideRounded(fromUnscaled(1L, 0u), newScale)

    private fun divideHalfEven(numerator: SignedInteger, denominator: SignedInteger): SignedInteger {
        val (quotient, remainder) = numerator.divideAndRemainder(denominator)
        val halfway = remainder.magnitude.timesTwo().compareTo(denominator.magnitude)
        return if (halfway > 0 || halfway == 0 && quotient.magnitude.isOdd()) {
            quotient + SignedInteger.of(numerator.negative != denominator.negative, UnsignedInteger.ONE)
        } else quotient
    }

    fun divideExact(other: Decimal, resultScale: UInt = scale): Decimal {
        require(other.integer.isNotZero()) { "Cannot divide by zero" }
        require(resultScale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
        val exponent = resultScale.toInt() + other.scale.toInt() - scale.toInt()
        val numerator = if (exponent >= 0) integer.multiplyPowerOfTen(exponent) else integer
        val denominator = if (exponent >= 0) other.integer else other.integer.multiplyPowerOfTen(-exponent)
        val (quotient, remainder) = numerator.divideAndRemainder(denominator)
        if (remainder.isNotZero()) throw ArithmeticException("Decimal division would lose precision")
        return Decimal(quotient, resultScale)
    }

    fun rescaleExact(newScale: UInt): Decimal {
        require(newScale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
        if (newScale == scale) return this
        val difference = newScale.toInt() - scale.toInt()
        return if (difference > 0) {
            Decimal(integer.multiplyPowerOfTen(difference), newScale)
        } else {
            val (quotient, remainder) = integer.divideAndRemainder(SignedInteger.powerOfTen(-difference))
            if (remainder.isNotZero()) throw ArithmeticException("Decimal rescale would lose precision")
            Decimal(quotient, newScale)
        }
    }

    override fun compareTo(other: Decimal): Int {
        if (scale == other.scale) return integer.compareTo(other.integer)
        val resultScale = maxOf(scale, other.scale)
        return integer.multiplyPowerOfTen((resultScale - scale).toInt()).compareTo(
            other.integer.multiplyPowerOfTen((resultScale - other.scale).toInt())
        )
    }

    override fun toString(): String {
        val digits = integer.magnitude.toDecimalString()
        val prefix = if (integer.negative) "-" else ""
        if (scale == 0u) return prefix + digits
        val padded = digits.padStart(scale.toInt() + 1, '0')
        val pointIndex = padded.length - scale.toInt()
        return "$prefix${padded.substring(0, pointIndex)}.${padded.substring(pointIndex)}"
    }

    override fun equals(other: Any?): Boolean =
        other is Decimal && integer == other.integer && scale == other.scale

    override fun hashCode(): Int = 31 * integer.hashCode() + scale.hashCode()

    internal fun fitsInSignedBytes(byteSize: Int) = integer.fitsInSignedBytes(byteSize)

    internal fun toSignedBytes(byteSize: Int) = integer.toSignedBytes(byteSize)

    internal fun divideAndRemainder(count: Long): Pair<Decimal, Decimal> {
        require(count > 0L) { "Divisor must be positive" }
        val (quotient, remainder) = integer.divideAndRemainder(SignedInteger.fromLong(count))
        return Decimal(quotient, scale) to Decimal(remainder, scale)
    }

    companion object {
        const val MAX_SCALE = 18u

        fun fromUnscaled(unscaledValue: Long, scale: UInt): Decimal = Decimal(SignedInteger.fromLong(unscaledValue), scale)

        internal fun fromUnsigned(value: ULong) = Decimal(SignedInteger(false, UnsignedInteger.fromULong(value)), 0u)

        /** Creates a decimal from an arbitrary-size signed integer and an explicit fixed-point [scale]. */
        fun fromUnscaled(unscaledValue: String, scale: UInt): Decimal {
            require(integerPattern.matches(unscaledValue)) { "Invalid unscaled decimal value `$unscaledValue`" }
            val magnitude = UnsignedInteger.parseDecimal(unscaledValue.removePrefix("+").removePrefix("-"))
            return Decimal(SignedInteger(unscaledValue.startsWith('-') && !magnitude.isZero, magnitude), scale)
        }

        fun parse(value: String): Decimal {
            require(decimalPattern.matches(value)) { "Invalid decimal value `$value`" }
            val unsigned = value.removePrefix("+").removePrefix("-")
            val separator = unsigned.indexOf('.')
            val scale = if (separator < 0) 0u else (unsigned.length - separator - 1).toUInt()
            require(scale <= MAX_SCALE) { "Decimal scale must be between 0 and $MAX_SCALE" }
            val magnitude = UnsignedInteger.parseDecimal(unsigned.replace(".", ""))
            return Decimal(SignedInteger(value.startsWith('-') && !magnitude.isZero, magnitude), scale)
        }

        internal fun fromSignedBytes(bytes: ByteArray, scale: UInt): Decimal =
            Decimal(SignedInteger.fromSignedBytes(bytes), scale)

        internal fun maximumForSignedBytes(byteSize: Int, scale: UInt): Decimal =
            Decimal(SignedInteger.maximumForSignedBytes(byteSize), scale)

        private val integerPattern = Regex("[+-]?[0-9]+")
        private val decimalPattern = Regex("[+-]?[0-9]+(?:\\.[0-9]+)?")
    }
}

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun Byte.toDecimal(scale: UInt = 0u): Decimal = toLong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun Short.toDecimal(scale: UInt = 0u): Decimal = toLong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun Int.toDecimal(scale: UInt = 0u): Decimal = toLong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun Long.toDecimal(scale: UInt = 0u): Decimal = Decimal.fromUnscaled(this, 0u).rescaleExact(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun UByte.toDecimal(scale: UInt = 0u): Decimal = toULong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun UShort.toDecimal(scale: UInt = 0u): Decimal = toULong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun UInt.toDecimal(scale: UInt = 0u): Decimal = toULong().toDecimal(scale)

/** Creates an exact decimal integer value, optionally preserving [scale] trailing zeros. */
fun ULong.toDecimal(scale: UInt = 0u): Decimal = Decimal.fromUnsigned(this).rescaleExact(scale)

private class UnsignedInteger private constructor(private val bytes: ByteArray) : Comparable<UnsignedInteger> {
    val isZero get() = bytes.isEmpty()

    override fun compareTo(other: UnsignedInteger): Int {
        if (bytes.size != other.bytes.size) return bytes.size.compareTo(other.bytes.size)
        bytes.indices.forEach { index ->
            val comparison = bytes[index].toUByte().compareTo(other.bytes[index].toUByte())
            if (comparison != 0) return comparison
        }
        return 0
    }

    operator fun plus(other: UnsignedInteger): UnsignedInteger {
        val result = ByteArray(maxOf(bytes.size, other.bytes.size) + 1)
        var carry = 0
        for (offset in 0 until result.size) {
            val left = bytes.getOrNull(bytes.size - 1 - offset)?.toUByte()?.toInt() ?: 0
            val right = other.bytes.getOrNull(other.bytes.size - 1 - offset)?.toUByte()?.toInt() ?: 0
            val sum = left + right + carry
            result[result.lastIndex - offset] = sum.toByte()
            carry = sum ushr 8
        }
        return ofBytes(result)
    }

    fun subtract(other: UnsignedInteger): UnsignedInteger {
        require(this >= other) { "Unsigned subtraction underflow" }
        val result = bytes.copyOf()
        var borrow = 0
        for (offset in bytes.indices) {
            val index = result.lastIndex - offset
            var difference = result[index].toUByte().toInt() -
                (other.bytes.getOrNull(other.bytes.lastIndex - offset)?.toUByte()?.toInt() ?: 0) - borrow
            if (difference < 0) {
                difference += 256
                borrow = 1
            } else borrow = 0
            result[index] = difference.toByte()
        }
        return ofBytes(result)
    }

    operator fun times(other: UnsignedInteger): UnsignedInteger {
        if (isZero || other.isZero) return ZERO
        // Carry after each product so the accumulator stays below 256 squared,
        // independent of the number of digits in either operand.
        val result = ByteArray(bytes.size + other.bytes.size)
        for (leftIndex in bytes.indices.reversed()) {
            val left = bytes[leftIndex].toUByte().toInt()
            var carry = 0
            for (rightIndex in other.bytes.indices.reversed()) {
                val target = leftIndex + rightIndex + 1
                val sum = left * other.bytes[rightIndex].toUByte().toInt() + result[target].toUByte().toInt() + carry
                result[target] = sum.toByte()
                carry = sum ushr 8
            }
            result[leftIndex] = carry.toByte()
        }
        return ofBytes(result)
    }

    fun multiplySmall(value: Int): UnsignedInteger {
        if (isZero || value == 0) return ZERO
        val result = ByteArray(bytes.size + 4)
        var carry = 0
        for (offset in bytes.indices) {
            val product = bytes[bytes.lastIndex - offset].toUByte().toInt() * value + carry
            result[result.lastIndex - offset] = product.toByte()
            carry = product ushr 8
        }
        var index = result.size - bytes.size - 1
        while (carry != 0) {
            result[index--] = carry.toByte()
            carry = carry ushr 8
        }
        return ofBytes(result)
    }

    fun divideAndRemainder(divisor: UnsignedInteger): Pair<UnsignedInteger, UnsignedInteger> {
        require(!divisor.isZero) { "Cannot divide by zero" }
        if (this < divisor) return ZERO to this
        if (bytes.size <= ULong.SIZE_BYTES) {
            val n = toULongExact()
            val d = divisor.toULongExact()
            return fromULong(n / d) to fromULong(n % d)
        }

        if (divisor.bytes.size <= 3) return divideBySmall(divisor)

        // Binary long division in two fixed buffers. The first divisor.size - 1
        // bytes cannot produce a quotient digit, so start with that remainder.
        val denominator = divisor.bytes
        val prefix = denominator.size - 1
        val quotient = ByteArray(bytes.size - prefix)
        val remainder = ByteArray(denominator.size)
        bytes.copyInto(remainder, destinationOffset = 1, endIndex = prefix)
        for (index in quotient.indices) {
            val next = bytes[prefix + index].toInt()
            var digit = 0
            for (bit in 7 downTo 0) {
                var carry = (next ushr bit) and 1
                for (i in remainder.indices.reversed()) {
                    val doubled = (remainder[i].toUByte().toInt() shl 1) or carry
                    remainder[i] = doubled.toByte()
                    carry = doubled ushr 8
                }
                // Before each shift the remainder is below the denominator.
                // One subtraction suffices and absorbs any high carry bit.
                if (carry != 0 || remainder >= denominator) {
                    var borrow = 0
                    for (i in remainder.indices.reversed()) {
                        val difference = remainder[i].toUByte().toInt() - denominator[i].toUByte().toInt() - borrow
                        remainder[i] = difference.toByte()
                        borrow = difference ushr 31
                    }
                    digit = digit or (1 shl bit)
                }
            }
            quotient[index] = digit.toByte()
        }
        return ofBytes(quotient) to ofBytes(remainder)
    }

    private fun divideBySmall(divisor: UnsignedInteger): Pair<UnsignedInteger, UnsignedInteger> {
        // A remainder below 2^24 leaves room for another byte in UInt on every target.
        val denominator = divisor.toULongExact().toUInt()
        val quotient = ByteArray(bytes.size)
        var remainder = 0u
        for (index in bytes.indices) {
            val digit = (remainder shl 8) or bytes[index].toUByte().toUInt()
            quotient[index] = (digit / denominator).toByte()
            remainder = digit % denominator
        }
        return ofBytes(quotient) to fromULong(remainder.toULong())
    }

    fun toDecimalString(): String {
        if (bytes.size <= ULong.SIZE_BYTES) return toULongExact().toString()

        // Divide a working copy in place. Six digits keep remainder * 256
        // plus the next byte within signed Int on every target.
        val remaining = bytes.copyOf()
        var first = 0
        val groups = mutableListOf<Int>()
        while (first < remaining.size) {
            var remainder = 0
            for (index in first until remaining.size) {
                val value = (remainder shl 8) or remaining[index].toUByte().toInt()
                remaining[index] = (value / 1_000_000).toByte()
                remainder = value % 1_000_000
            }
            groups += remainder
            while (first < remaining.size && remaining[first] == 0.toByte()) first++
        }
        return buildString {
            append(groups.last())
            for (index in groups.lastIndex - 1 downTo 0) append(groups[index].toString().padStart(6, '0'))
        }
    }

    fun toULongExact(): ULong {
        if (bytes.size > ULong.SIZE_BYTES) throw NumberFormatException("Value does not fit in Long")
        var result = 0uL
        bytes.forEach { result = (result shl 8) or it.toUByte().toULong() }
        return result
    }

    fun toByteArray() = bytes.copyOf()

    fun timesTwo() = multiplySmall(2)

    fun isOdd() = !isZero && (bytes.last().toInt() and 1) != 0

    override fun equals(other: Any?) = other is UnsignedInteger && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()

    companion object {
        val ZERO = UnsignedInteger(ByteArray(0))
        val ONE = UnsignedInteger(byteArrayOf(1))

        fun ofBytes(bytes: ByteArray): UnsignedInteger {
            val first = bytes.indexOfFirst { it != 0.toByte() }
            return if (first < 0) ZERO else UnsignedInteger(bytes.copyOfRange(first, bytes.size))
        }

        fun fromULong(value: ULong): UnsignedInteger {
            if (value == 0uL) return ZERO
            val size = ULong.SIZE_BYTES - value.countLeadingZeroBits() / 8
            return UnsignedInteger(ByteArray(size) { (value shr ((size - 1 - it) * 8)).toByte() })
        }

        fun parseDecimal(value: String): UnsignedInteger {
            // Two decimal digits always fit in a byte. Take up to six digits
            // at a time so each byte times the factor plus carry fits in Int.
            val result = ByteArray(value.length / 2 + 1)
            var first = result.size
            var start = 0
            while (start < value.length) {
                var carry = 0
                var factor = 1
                repeat(minOf(6, value.length - start)) {
                    carry = carry * 10 + (value[start++] - '0')
                    factor *= 10
                }
                for (index in result.lastIndex downTo first) {
                    val next = result[index].toUByte().toInt() * factor + carry
                    result[index] = next.toByte()
                    carry = next ushr 8
                }
                while (carry != 0) {
                    result[--first] = carry.toByte()
                    carry = carry ushr 8
                }
            }
            return if (first == result.size) ZERO else UnsignedInteger(result.copyOfRange(first, result.size))
        }
    }
}

private class SignedInteger(val negative: Boolean, val magnitude: UnsignedInteger) : Comparable<SignedInteger> {
    init { require(!negative || !magnitude.isZero) }

    operator fun plus(other: SignedInteger): SignedInteger = when {
        negative == other.negative -> SignedInteger(negative, magnitude + other.magnitude)
        magnitude >= other.magnitude -> of(negative, magnitude.subtract(other.magnitude))
        else -> of(other.negative, other.magnitude.subtract(magnitude))
    }

    operator fun unaryMinus() = of(!negative, magnitude)
    operator fun times(other: SignedInteger) = of(negative != other.negative, magnitude * other.magnitude)

    override fun compareTo(other: SignedInteger): Int {
        if (negative != other.negative) return if (negative) -1 else 1
        val comparison = magnitude.compareTo(other.magnitude)
        return if (negative) -comparison else comparison
    }

    fun multiplyPowerOfTen(power: Int): SignedInteger {
        if (power == 0 || magnitude.isZero) return this
        var result = magnitude
        repeat(power / 6) { result = result.multiplySmall(1_000_000) }
        var factor = 1
        repeat(power % 6) { factor *= 10 }
        if (factor != 1) result = result.multiplySmall(factor)
        return of(negative, result)
    }

    fun divideAndRemainder(divisor: SignedInteger): Pair<SignedInteger, SignedInteger> {
        require(!divisor.magnitude.isZero) { "Cannot divide by zero" }
        val (quotient, remainder) = magnitude.divideAndRemainder(divisor.magnitude)
        return of(negative != divisor.negative, quotient) to of(negative, remainder)
    }

    fun isNotZero() = !magnitude.isZero
    fun toLongExact(): Long {
        val value = magnitude.toULongExact()
        if (negative && value == Long.MIN_VALUE.toULong()) return Long.MIN_VALUE
        if (value > Long.MAX_VALUE.toULong()) throw NumberFormatException("Value does not fit in Long")
        return if (negative) -value.toLong() else value.toLong()
    }

    fun fitsInSignedBytes(byteSize: Int): Boolean = try {
        toSignedBytes(byteSize)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    fun toSignedBytes(byteSize: Int): ByteArray {
        require(byteSize > 0) { "Byte size must be positive" }
        val result = ByteArray(byteSize)
        val magnitudeBytes = magnitude.toByteArray()
        require(magnitudeBytes.size <= byteSize) { "Value does not fit in $byteSize bytes" }
        magnitudeBytes.copyInto(result, byteSize - magnitudeBytes.size)
        if (!negative) {
            require(result.first().toInt() >= 0) { "Value does not fit in $byteSize bytes" }
            return result
        }
        result.indices.forEach { result[it] = result[it].inv() }
        var carry = 1
        for (index in result.indices.reversed()) {
            val sum = result[index].toUByte().toInt() + carry
            result[index] = sum.toByte()
            carry = sum ushr 8
        }
        require(result.first().toInt() < 0) { "Value does not fit in $byteSize bytes" }
        return result
    }

    override fun equals(other: Any?) = other is SignedInteger && negative == other.negative && magnitude == other.magnitude
    override fun hashCode() = 31 * negative.hashCode() + magnitude.hashCode()

    companion object {
        fun of(negative: Boolean, magnitude: UnsignedInteger) =
            if (magnitude.isZero) SignedInteger(false, magnitude) else SignedInteger(negative, magnitude)

        fun fromLong(value: Long): SignedInteger = SignedInteger(
            value < 0, UnsignedInteger.fromULong(if (value < 0) 0uL - value.toULong() else value.toULong())
        )

        fun powerOfTen(power: Int) = SignedInteger(false, UnsignedInteger.parseDecimal("1" + "0".repeat(power)))

        fun fromSignedBytes(bytes: ByteArray): SignedInteger {
            require(bytes.isNotEmpty()) { "Signed bytes cannot be empty" }
            val negative = bytes.first().toInt() < 0
            val magnitude = bytes.copyOf()
            if (negative) {
                magnitude.indices.forEach { magnitude[it] = magnitude[it].inv() }
                var carry = 1
                for (index in magnitude.indices.reversed()) {
                    val sum = magnitude[index].toUByte().toInt() + carry
                    magnitude[index] = sum.toByte()
                    carry = sum ushr 8
                }
            }
            return of(negative, UnsignedInteger.ofBytes(magnitude))
        }

        fun maximumForSignedBytes(byteSize: Int): SignedInteger {
            require(byteSize > 0) { "Byte size must be positive" }
            val bytes = ByteArray(byteSize) { 0xff.toByte() }
            bytes[0] = 0x7f
            return fromSignedBytes(bytes)
        }
    }
}
