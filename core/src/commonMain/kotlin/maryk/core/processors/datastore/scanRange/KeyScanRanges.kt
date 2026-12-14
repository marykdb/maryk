package maryk.core.processors.datastore.scanRange

import maryk.core.processors.datastore.matchers.IsIndexPartialToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToMatch
import maryk.core.processors.datastore.matchers.UniqueToMatch
import maryk.core.query.pairs.ReferenceValuePair
import maryk.lib.extensions.compare.compareDefinedRange

/** Defines ranges to scan for key. Also contains partial matches to check. */
data class KeyScanRanges internal constructor(
    override val ranges: List<ScanRange>,
    override val partialMatches: List<IsIndexPartialToMatch>? = null,
    val startKey: ByteArray?,
    val includeStart: Boolean,
    val keySize: Int,
    val equalPairs: List<ReferenceValuePair<Any>>,
    val uniques: List<UniqueToMatch>? = null,
    val equalBytes: UInt,
): ScanRanges {
    override fun matchesPartials(key: ByteArray, offset: Int, length: Int, sourceEnd: Int): Boolean {
        if (!super.matchesPartials(key, offset, length, sourceEnd)) {
            return false
        }

        // All generated primary-key ranges have the same fixed-width bounds.
        // The exactness of their suffix is independent of the chosen prefix.
        if (ranges is OrderedScanRanges) return length == keySize || !ranges.first().isExactInclusiveRange()

        var hasExactRange = false
        for (range in ranges) {
            if (!range.isExactInclusiveRange()) continue
            if (range.start.size == length || hasExactPrefixExpansion(range.start)) return true
            hasExactRange = true
        }
        return !hasExactRange
    }

    override fun keyWithinRanges(key: ByteArray, keyIndex: Int): Boolean {
        ranges.forCandidates(key, keyIndex, keySize) { range ->
            val rangeLength = if (range.isExactInclusiveRange()) keySize else key.size - keyIndex
            if (!range.keyBeforeStart(key, keyIndex, rangeLength) && !range.keyOutOfRange(key, keyIndex, rangeLength)) return true
        }
        return false
    }

    fun keyBeforeStart(key: ByteArray, offset: Int = 0) =
        startKey?.compareDefinedRange(key, offset, keySize)?.let {
            if (includeStart) it > 0 else it >= 0
        } == true

    fun keyAfterStart(key: ByteArray, offset: Int = 0) =
        startKey?.compareDefinedRange(key, offset, keySize)?.let {
            if (includeStart) it < 0 else it <= 0
        } == true

    fun isSingleKey() = ranges.singleOrNull()?.let { range ->
        range.start.size == keySize &&
        range.end?.contentEquals(range.start) == true &&
        range.startInclusive &&
        range.endInclusive
    } == true

    private fun hasExactPrefixExpansion(rangeStart: ByteArray) =
        partialMatches?.any {
            it is IndexPartialToMatch &&
                it.partialMatch &&
                it.toMatch.contentEquals(rangeStart)
        } == true
}
