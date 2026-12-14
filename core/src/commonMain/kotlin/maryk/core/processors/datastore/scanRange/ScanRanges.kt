package maryk.core.processors.datastore.scanRange

import maryk.core.processors.datastore.matchers.IsIndexPartialToMatch
import maryk.core.query.orders.Direction

/**
 * Defines ranges to scan. Also contains partial matches to check.
 */
interface ScanRanges {
    val ranges: List<ScanRange>
    val partialMatches: List<IsIndexPartialToMatch>?

    /** Checks if [key] matches the partial matches for this scan range */
    fun matchesPartials(
        key: ByteArray,
        offset: Int = 0,
        length: Int = key.size - offset,
        sourceEnd: Int = key.size
    ): Boolean = partialMatches?.all { it.match(key, offset, length, sourceEnd) } != false

    fun keyWithinRanges(key: ByteArray, keyIndex: Int = 0): Boolean {
        ranges.forCandidates(key, keyIndex, key.size - keyIndex) { range ->
            if (!range.keyBeforeStart(key, keyIndex) && !range.keyOutOfRange(key, keyIndex)) return true
        }
        return false
    }
}

/** Traverse in storage order, leaving the cursor's inclusive/exclusive rule to the scanner. */
fun ScanRanges.rangesForScan(direction: Direction, startKey: ByteArray?) =
    ScanRangeIterator(ranges, direction, startKey)

/** A single pass over disjoint scan ranges, with optional skips over known empty gaps. */
class ScanRangeIterator internal constructor(
    private val ranges: List<ScanRange>,
    direction: Direction,
    startKey: ByteArray?,
) : Iterator<ScanRange> {
    private val reverse = direction == Direction.DESC
    private var position = if (reverse) ranges.lastIndex else 0
    val remaining: Int get() = if (reverse) position + 1 else ranges.size - position

    init {
        if (startKey != null) skipTo(startKey)
    }

    override fun hasNext() = remaining > 0

    override fun next(): ScanRange {
        if (!hasNext()) throw NoSuchElementException()
        return ranges[if (reverse) position-- else position++]
    }

    /**
     * The storage iterator has reached [key], so no earlier unvisited partition
     * can contain a row. Keep the partition that may contain [key]. The byte
     * slice may be reused by the caller immediately after this call.
     */
    fun skipTo(key: ByteArray, offset: Int = 0, length: Int = key.size - offset) {
        if (ranges !is OrderedScanRanges || remaining == 0) return
        val candidate = ranges.lastStartAtOrBefore(key, offset, length)
        position = if (reverse) minOf(position, candidate) else maxOf(position, candidate)
    }
}

/** Generated partitions are disjoint. Hand-built ranges may overlap. */
internal inline fun List<ScanRange>.forCandidates(
    bytes: ByteArray, offset: Int, length: Int, visit: (ScanRange) -> Unit,
) {
    if (this is OrderedScanRanges) {
        val index = lastStartAtOrBefore(bytes, offset, length)
        if (index >= 0) visit(get(index))
    } else for (range in this) visit(range)
}

internal fun ScanRange.isExactInclusiveRange(): Boolean =
    start.isNotEmpty() && startInclusive && endInclusive && end?.contentEquals(start) == true
