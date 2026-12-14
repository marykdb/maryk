package maryk.core.processors.datastore.scanRange

import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.MAX_BYTE
import maryk.lib.extensions.compare.compareDefinedRange
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.nextByteInSameLength

/**
 * Each leading component is either fixed or a sorted list of encoded alternatives.
 * Only the last component can supply different lower and upper bounds.
 */
internal class ScanRangeBuilder {
    private val components = mutableListOf<List<ByteArray>>()
    var lower = byteArrayOf()
    var upper = byteArrayOf()
    var startInclusive = true
    var endInclusive = true
    var afterUpperPrefix = false
    var equalBytes = 0u
        private set

    fun append(bytes: ByteArray) {
        components += listOf(bytes)
    }

    fun append(alternatives: List<ByteArray>) {
        components += alternatives
    }

    /** Complete the open ends of a fixed-width primary key. */
    private fun padToKeySize(keySize: Int) {
        val remaining = keySize - components.sumOf { it.first().size }
        lower = lower.paddedTo(remaining, if (startInclusive) 0 else MAX_BYTE)
        upper = upper.paddedTo(remaining, if (endInclusive) MAX_BYTE else 0)
    }

    private fun ByteArray.paddedTo(size: Int, fill: Byte): ByteArray =
        if (size == this.size) this else copyOf(size).also { it.fill(fill, this.size) }

    fun build(startKey: ByteArray? = null, keySize: Int? = null): List<ScanRange> {
        if (components.any { it.isEmpty() }) return emptyList()
        if (keySize != null) padToKeySize(keySize)
        val strides = IntArray(components.size)
        var count = 1
        for (index in components.indices.reversed()) {
            strides[index] = count
            val choices = components[index].size
            if (count > Int.MAX_VALUE / choices) {
                throw RequestException("Too many scan ranges. Reduce the number of combined ValueIn alternatives.")
            }
            count *= choices
        }
        val product = OrderedScanRanges(
            components.toList(), strides, count, lower, upper, startInclusive, endInclusive, afterUpperPrefix, startKey,
        )
        if (product.isEmpty()) return emptyList()
        val first = product[0]
        if (keySize != null) {
            // Fixed-width parts preserve storage order. The extremes share
            // exactly the bytes fixed across all choices, even if the final
            // suffix is contradictory and the scan will return no ranges.
            val last = checkNotNull(if (count == 1) first.end else product.last().end)
            var common = 0
            while (common < keySize && first.start[common] == last[common]) common++
            equalBytes = common.toUInt()
        }
        // Each partition has identical suffix constraints. Resolve impossible
        // open intervals once, before a scanner tries every empty partition.
        val end = first.end
        if (end != null && end.isNotEmpty()) {
            if (end < first.start) return emptyList()
            if (startKey == null && (!startInclusive || !endInclusive)) {
                if (first.start.contentEquals(end)) return emptyList()
                if (keySize != null && !startInclusive && !endInclusive &&
                    first.start.nextByteInSameLength().contentEquals(end)
                ) return emptyList()
            }
        }
        return if (product.size == 1) listOf(first) else product
    }
}

/**
 * The last dimension varies fastest. Key parts have fixed widths and variable
 * index parts have terminators, so concatenating complete components preserves
 * byte order. A partial component (text prefix or spatial cover) is terminal.
 * No range except the one being visited needs to be retained.
 */
internal class OrderedScanRanges(
    private val components: List<List<ByteArray>>,
    private val strides: IntArray,
    private val count: Int,
    private val lower: ByteArray,
    private val upper: ByteArray,
    private val startInclusive: Boolean,
    private val endInclusive: Boolean,
    private val afterUpperPrefix: Boolean,
    startKey: ByteArray?,
) : AbstractList<ScanRange>(), RandomAccess {
    private val firstIndex = if (startKey == null) 0 else firstEndingAtOrAfter(startKey)
    private val clampedStart = startKey?.takeIf {
        firstIndex < count && compareStart(firstIndex, it, 0, it.size) < 0
    }
    override val size get() = count - firstIndex

    private fun firstEndingAtOrAfter(startKey: ByteArray): Int {
        var low = 0
        var high = count
        while (low < high) {
            val mid = low + (high - low) / 2
            val end = rangeAt(mid).end
            if (end != null && end.isNotEmpty() && end < startKey) low = mid + 1 else high = mid
        }
        return low
    }

    /** Compare component slices directly so cursor seeks do not allocate intermediate ranges. */
    fun lastStartAtOrBefore(bytes: ByteArray, offset: Int, length: Int): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = low + (high - low) / 2
            val comparison = if (mid == 0 && clampedStart != null) clampedStart.compareToRange(bytes, offset, length)
                else compareStart(firstIndex + mid, bytes, offset, length)
            if (comparison <= 0) low = mid + 1 else high = mid
        }
        return low - 1
    }

    private fun compareStart(position: Int, bytes: ByteArray, offset: Int, length: Int): Int {
        var consumed = 0
        for (i in components.indices) {
            val part = component(position, i)
            val comparison = part.compareDefinedRange(bytes, offset + consumed, length - consumed)
            if (comparison != 0) return comparison
            consumed += part.size
        }
        return lower.compareToRange(bytes, offset + consumed, length - consumed)
    }

    private fun component(position: Int, dimension: Int): ByteArray {
        val choices = components[dimension]
        return choices[position / strides[dimension] % choices.size]
    }

    override fun get(index: Int): ScanRange {
        if (index !in indices) throw IndexOutOfBoundsException("Scan range $index of $size")
        return rangeAt(firstIndex + index, if (index == 0) clampedStart else null)
    }

    private fun rangeAt(position: Int, startOverride: ByteArray? = null): ScanRange {
        var prefixSize = 0
        for (i in components.indices) prefixSize += component(position, i).size
        val start = ByteArray(prefixSize + lower.size)
        var offset = 0
        for (i in components.indices) {
            val bytes = component(position, i)
            bytes.copyInto(start, offset)
            offset += bytes.size
        }
        lower.copyInto(start, offset)
        val end = ByteArray(prefixSize + upper.size)
        start.copyInto(end, endIndex = prefixSize)
        upper.copyInto(end, prefixSize)
        val bound = if (afterUpperPrefix) {
            end.nextByteInSameLength().let { if (it === end) byteArrayOf() else it }
        } else end
        return ScanRange(startOverride ?: start, startInclusive, bound, endInclusive)
    }
}
