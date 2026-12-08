package maryk.core.processors.datastore

import maryk.lib.exceptions.ParseException

// The requested part is filled in while unwinding a successful layout.
private val validLengthSuffix = 0 to 0

fun findByteIndexAndSizeByPartIndex(
    partIndex: Int,
    indexable: ByteArray,
    keySize: Int,
    sourceStart: Int = 0,
    sourceEnd: Int = indexable.size,
    indexPartCount: Int = partIndex + 1
): Pair<Int, Int> {
    val sourceLength = sourceEnd - keySize - sourceStart

    if (partIndex in 0 until indexPartCount && sourceLength >= indexPartCount) {
        // The backtracking decoder tries the one-byte lengths first. When every length
        // fits and the lengths cover the value exactly, that first layout is complete.
        findPartWithSingleByteLengths(indexable, sourceStart + sourceLength, sourceLength, partIndex, indexPartCount)
            ?.let { return it }
    }
    return findPartWithVariableLengths(indexable, sourceStart, sourceLength, partIndex, indexPartCount)
}

private fun findPartWithVariableLengths(
    indexable: ByteArray,
    sourceStart: Int,
    sourceLength: Int,
    partIndex: Int,
    partCount: Int,
): Pair<Int, Int> {
    fun decodeLengths(endExclusive: Int, decodedCount: Int, valueBytesTotal: Int): Pair<Int, Int>? {
        if (decodedCount == partCount) return validLengthSuffix.takeIf { endExclusive == valueBytesTotal }
        if (endExclusive <= valueBytesTotal) return null

        var start = endExclusive - 1
        val lastByte = indexable[sourceStart + start].toInt()
        if (lastByte < 0) return null
        var decodedValue = lastByte

        val maxEncodedLength = minOf(5, endExclusive)
        for (encodedLength in 1..maxEncodedLength) {
            if (decodedValue >= 0 && decodedValue <= start - valueBytesTotal) {
                val resolved = decodeLengths(start, decodedCount + 1, valueBytesTotal + decodedValue)
                if (resolved != null) {
                    return if (decodedCount == partIndex) valueBytesTotal to decodedValue else resolved
                }
            }

            // A longer candidate must immediately prepend a continuation byte.
            if (encodedLength == maxEncodedLength) break
            val preceding = indexable[sourceStart + start - 1].toInt()
            if (preceding >= 0) break
            if (encodedLength == 4 && lastByte > 0x0F) throw ParseException("Malformed varInt")
            decodedValue = (decodedValue shl 7) or (preceding and 0x7F)
            start--
        }
        return null
    }

    val part = decodeLengths(sourceLength, 0, 0)
        ?: throw ParseException("Could not resolve index part lengths from trailing var ints")
    if (partIndex !in 0 until partCount) {
        throw IndexOutOfBoundsException("Index part $partIndex is outside the decoded layout")
    }
    return part
}

private fun findPartWithSingleByteLengths(
    indexable: ByteArray,
    lengthsEnd: Int,
    sourceLength: Int,
    partIndex: Int,
    partCount: Int,
): Pair<Int, Int>? {
    val valueLength = sourceLength - partCount
    var partOffset = 0
    var partSize = 0
    var total = 0
    for (index in 0 until partCount) {
        val size = indexable[lengthsEnd - index - 1].toInt()
        if (size < 0 || size > valueLength - total) return null
        if (index == partIndex) {
            partOffset = total
            partSize = size
        }
        total += size
    }
    return if (total == valueLength) partOffset to partSize else null
}

fun findByteIndexByPartIndex(
    partIndex: Int,
    indexable: ByteArray,
    keySize: Int,
    sourceStart: Int = 0,
    sourceEnd: Int = indexable.size,
    indexPartCount: Int = partIndex + 1
): Int {
    return findByteIndexAndSizeByPartIndex(partIndex, indexable, keySize, sourceStart, sourceEnd, indexPartCount).first
}
