package maryk.core.properties.types.numeric

/** Divide a finite nonzero IEEE magnitude by a count greater than its significand. */
internal fun divideBinaryMagnitudeByCount(magnitude: Long, count: Long, fractionBits: Int): Long {
    val storedExponent = (magnitude ushr fractionBits).toInt()
    val implicitBit = 1L shl fractionBits
    val fraction = magnitude and (implicitBit - 1)
    val significand = (fraction + if (storedExponent == 0) 0L else implicitBit).toULong()
    val divisor = count.toULong()
    var exponent = maxOf(storedExponent, 1)
    // Skip leading zero quotient bits, retaining the smallest subnormal unit.
    val leadingShift = minOf(exponent - 1, significand.countLeadingZeroBits() - divisor.countLeadingZeroBits())
    exponent -= leadingShift
    var remainder = significand shl leadingShift
    // Up to 53 quotient bits fit exactly in a Double. This keeps the loop's
    // quotient primitive on JS, while the ULong remainder decides every digit.
    var quotient = 0.0
    if (remainder >= divisor) {
        quotient = 1.0
        remainder -= divisor
    }

    // Generate a full significand, or stop at the smallest subnormal unit.
    val quotientLimit = implicitBit.toDouble()
    while (exponent > 1 && quotient < quotientLimit) {
        exponent--
        quotient *= 2.0
        remainder = remainder shl 1
        if (remainder >= divisor) {
            quotient++
            remainder -= divisor
        }
    }
    val twiceRemainder = remainder shl 1
    var rounded = quotient.toLong()
    if (twiceRemainder > divisor || twiceRemainder == divisor && (rounded and 1L) != 0L) rounded++

    // Adding the implicit bit encodes a normal exponent. A rounding carry advances it.
    return ((exponent - 1).toLong() shl fractionBits) + rounded
}
