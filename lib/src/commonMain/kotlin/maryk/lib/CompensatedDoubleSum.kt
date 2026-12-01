package maryk.lib

/**
 * Accumulates finite doubles in units of [Double.MIN_VALUE]. This keeps cancellation
 * exact, even if an intermediate sum would overflow or hide a much smaller input.
 */
class CompensatedDoubleSum(initial: Double) {
    // Signed base-2^32 digits. Allocate only the word range used by the inputs.
    private var digits = LongArray(0)
    private var firstWord = 0
    private var lastWord = -1
    private var nonFinite = 0.0
    private var negativeZero = initial.toRawBits() == Long.MIN_VALUE

    init {
        add(initial)
    }

    fun add(value: Double) {
        if (!value.isFinite()) {
            nonFinite += value
            return
        }
        if (!nonFinite.isFinite()) return

        val bits = value.toRawBits()
        negativeZero = negativeZero && bits == Long.MIN_VALUE
        if (value == 0.0) return

        val exponent = (bits ushr 52).toInt() and 0x7ff
        val significand = (bits and FractionMask) or if (exponent == 0) 0L else HiddenBit
        val shift = maxOf(0, exponent - 1)
        val word = shift / WordBits
        val offset = shift % WordBits
        val low = significand shl offset
        val sign = if (bits < 0) -1L else 1L
        addWord(word, (low and WordMask) * sign)
        addWord(word + 1, (low ushr WordBits) * sign)
        if (offset > 0) addWord(word + 2, (significand ushr (Long.SIZE_BITS - offset)) * sign)
    }

    fun sum(): Double = rounded(1L)

    fun average(count: Long): Double {
        require(count > 0)
        return rounded(count)
    }

    private fun addWord(start: Int, addend: Long) {
        var index = start
        var carry = addend
        while (carry != 0L) {
            if (index < firstWord || index - firstWord >= digits.size) {
                val newFirst = if (digits.isEmpty()) index else minOf(index, firstWord)
                val size = maxOf(4, digits.size * 2, index - newFirst + 1, lastWord - newFirst + 1)
                val expanded = LongArray(size)
                if (lastWord >= 0) {
                    digits.copyInto(expanded, firstWord - newFirst, endIndex = lastWord - firstWord + 1)
                }
                firstWord = newFirst
                digits = expanded
            }
            lastWord = maxOf(lastWord, index)
            val position = index - firstWord
            val total = digits[position] + carry
            // Leave room for many additions without carrying after each one.
            if (total in -DigitLimit..DigitLimit) {
                digits[position] = total
                return
            }
            digits[position] = total and WordMask
            carry = total shr WordBits
            index++
        }
    }

    private fun rounded(divisor: Long): Double {
        if (!nonFinite.isFinite()) return nonFinite
        if (lastWord < 0) return if (negativeZero) -0.0 else 0.0

        // Four lower words give the quotient at least 64 bits before rounding when
        // the accumulator scale is above the subnormal range, even for a Long divisor.
        val baseWord = maxOf(0, firstWord - 4)
        val words = LongArray(lastWord - baseWord + 3)
        var carry = 0L
        for (index in firstWord..lastWord) {
            val value = digits[index - firstWord] + carry
            words[index - baseWord] = value and WordMask
            carry = value shr WordBits
        }
        words[words.lastIndex - 1] = carry and WordMask
        val negative = carry < 0
        if (negative) {
            words[words.lastIndex] = WordMask
            carry = 1L
            for (index in firstWord - baseWord until words.size) {
                val value = (words[index] xor WordMask) + carry
                words[index] = value and WordMask
                carry = value ushr WordBits
            }
        }

        val remainder = if (divisor == 1L) 0L else divide(words, divisor)
        val last = words.indexOfLast { it != 0L }
        val highBit = if (last == -1) 0 else last * WordBits + Long.SIZE_BITS - 1 - words[last].countLeadingZeroBits()
        var shift = maxOf(0, highBit - 52)
        val start = shift / WordBits
        val offset = shift % WordBits
        val pair = words[start] or ((words.getOrNull(start + 1) ?: 0L) shl WordBits)
        var significand = pair ushr offset
        if (offset > 0) significand = significand or ((words.getOrNull(start + 2) ?: 0L) shl (Long.SIZE_BITS - offset))
        significand = significand and (HiddenBit * 2 - 1)
        val odd = significand and 1L != 0L
        val roundUp = if (shift == 0) {
            val complement = divisor - remainder
            remainder > complement || remainder == complement && odd
        } else {
            val halfBit = shift - 1
            val halfWord = halfBit / WordBits
            val halfMask = 1L shl (halfBit % WordBits)
            words[halfWord] and halfMask != 0L && (
                odd || remainder != 0L || words[halfWord] and (halfMask - 1) != 0L ||
                    (0 until halfWord).any { words[it] != 0L }
                )
        }
        if (roundUp) significand++
        if (significand == HiddenBit * 2) {
            significand = HiddenBit
            shift++
        }
        val exponent = if (significand < HiddenBit) 0 else shift + baseWord * WordBits + 1
        val sign = if (negative) Long.MIN_VALUE else 0L
        if (exponent >= 0x7ff) return Double.fromBits(sign or (0x7ffL shl 52))
        return Double.fromBits(sign or (exponent.toLong() shl 52) or (significand and FractionMask))
    }

    private fun divide(words: LongArray, divisor: Long): Long {
        var remainder = 0L
        if (divisor <= Int.MAX_VALUE.toLong()) {
            for (index in words.indices.reversed()) {
                val numerator = (remainder shl WordBits) or words[index]
                words[index] = numerator / divisor
                remainder = numerator % divisor
            }
        } else {
            val denominator = divisor.toULong()
            var unsignedRemainder = 0uL
            for (index in words.indices.reversed()) {
                val word = words[index]
                var quotient = 0L
                for (bit in WordBits - 1 downTo 0) {
                    unsignedRemainder = (unsignedRemainder shl 1) or ((word ushr bit) and 1L).toULong()
                    if (unsignedRemainder >= denominator) {
                        unsignedRemainder -= denominator
                        quotient = quotient or (1L shl bit)
                    }
                }
                words[index] = quotient
            }
            remainder = unsignedRemainder.toLong()
        }
        return remainder
    }
}

private const val WordBits = 32
private const val WordMask = 0xffff_ffffL
private const val DigitLimit = 1L shl 60
private const val HiddenBit = 1L shl 52
private const val FractionMask = HiddenBit - 1
