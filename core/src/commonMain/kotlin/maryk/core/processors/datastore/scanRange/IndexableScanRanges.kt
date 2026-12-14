package maryk.core.processors.datastore.scanRange

import maryk.core.processors.datastore.matchers.IndexPartialToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToBeOneOf
import maryk.core.processors.datastore.matchers.IndexPartialSizeToMatch
import maryk.core.processors.datastore.matchers.IsIndexPartialToMatch
import maryk.lib.extensions.compare.matchesRange
import maryk.lib.extensions.compare.matchesRangePart

/**
 * Defines ranges to scan on Indexables. Also contains partial matches to check.
 */
data class IndexableScanRanges internal constructor(
    override val ranges: List<ScanRange>,
    override val partialMatches: List<IsIndexPartialToMatch>? = null,
    val keyScanRange: KeyScanRanges,
    val valueMatches: List<IndexValueMatch> = emptyList()
): ScanRanges {
    private data class AnchoredPart(
        val index: Int,
        val size: Int?,
        val alternatives: IndexPartialToBeOneOf?,
        val prefix: ByteArray?,
    )

    private val anchoredParts by lazy {
        val sizes = partialMatches.orEmpty().filterIsInstance<IndexPartialSizeToMatch>()
            .associateBy { it.indexableIndex }
        val alternatives = partialMatches.orEmpty().filterIsInstance<IndexPartialToBeOneOf>()
            .filterNot { it.partialMatch }
            .associateBy { it.indexableIndex }
        val prefixes = partialMatches.orEmpty().filterIsInstance<IndexPartialToMatch>()
            .filter { it.partialMatch }.distinctBy { it.indexableIndex }.associateBy { it.indexableIndex }
        (sizes.keys + alternatives.keys + prefixes.keys).sorted().map { index ->
            AnchoredPart(index, sizes[index]?.size, alternatives[index], prefixes[index]?.toMatch)
        }
    }

    override fun matchesPartials(key: ByteArray, offset: Int, length: Int, sourceEnd: Int): Boolean {
        val keyIndex = sourceEnd - keyScanRange.keySize
        if (keyIndex < offset) {
            return false
        }

        if (!keyScanRange.matchesPartials(key, keyIndex, keyScanRange.keySize, sourceEnd) ||
            !super.matchesPartials(key, offset, length, sourceEnd)
        ) {
            return false
        }

        var hasExactPrefix = false
        ranges.forCandidates(key, offset, length) { range ->
            val start = range.start
            if (!range.isExactInclusiveRange() ||
                !key.matchesRangePart(offset, start, sourceLength = length, length = start.size)
            ) return@forCandidates

            if (start.size == length || hasExactPrefixExpansion(start) ||
                hasAnchoredExactPrefix(start, key, offset, sourceEnd)
            ) return true
            hasExactPrefix = true
        }
        return !hasExactPrefix
    }

    /** Test the encoded index value, excluding length suffixes, the primary key and any historic version. */
    fun containsIndexValue(key: ByteArray, valueSize: Int, offset: Int = 0): Boolean {
        ranges.forCandidates(key, offset, valueSize) { range ->
            val length = rangeLength(range, valueSize)
            if (!range.keyBeforeStart(key, offset, length) && !range.keyOutOfRange(key, offset, length)) return true
        }
        return false
    }

    private fun hasExactPrefixExpansion(rangeStart: ByteArray) =
        partialMatches?.any {
            (it is IndexPartialToMatch &&
                it.partialMatch &&
                it.toMatch.contentEquals(rangeStart)) ||
                (it is IndexPartialToBeOneOf &&
                    it.partialMatch &&
                    it.toBeOneOf.any(rangeStart::contentEquals))
        } == true

    private fun hasAnchoredExactPrefix(
        rangeStart: ByteArray,
        row: ByteArray? = null,
        sourceStart: Int = 0,
        sourceEnd: Int = row?.size ?: 0,
    ): Boolean {
        var offsets = setOf(0)
        for ((expectedIndex, part) in anchoredParts.withIndex()) {
            // Membership after a gap is a residual filter, not part of the
            // leading prefix. Still validate every contiguous anchored part
            // before accepting a byte sequence that could match two layouts.
            if (part.index != expectedIndex) return rangeStart.size in offsets
            val size = part.size
            // After complete equality or membership components, a text prefix
            // consumes the rest of the seek bound, not the rest of the row.
            if (size == null && part.prefix != null) {
                return offsets.any { offset ->
                    rangeStart.matchesRange(offset, part.prefix, sourceLength = rangeStart.size - offset)
                }
            }
            val nextOffsets = buildSet {
                for (offset in offsets) {
                    if (size != null) {
                        if (size <= rangeStart.size - offset) add(offset + size)
                    } else {
                        val alternative = checkNotNull(part.alternatives)
                        val actualSize = row?.let { alternative.getByteIndexAndSize(it, sourceStart, sourceEnd)?.second }
                        alternative.toBeOneOf.forEach { value ->
                            if ((actualSize == null || value.size == actualSize) &&
                                rangeStart.matchesRangePart(offset, value, sourceLength = rangeStart.size - offset)
                            ) {
                                add(offset + value.size)
                            }
                        }
                    }
                }
            }
            if (nextOffsets.isEmpty()) return false
            offsets = nextOffsets
        }
        return rangeStart.size in offsets
    }

    /** Compare an anchored equality prefix over its complete parts, without the remaining index values. */
    fun rangeLength(range: ScanRange, valueSize: Int): Int =
        if (
            range.start.size < valueSize && range.isExactInclusiveRange() &&
            (hasExactPrefixExpansion(range.start) || hasAnchoredExactPrefix(range.start))
        ) range.start.size else valueSize
}
