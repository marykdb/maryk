package maryk.core.processors.datastore.scanRange

import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.matchers.IndexPartialSizeToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToBeBigger
import maryk.core.processors.datastore.matchers.IndexPartialToBeOneOf
import maryk.core.processors.datastore.matchers.IndexPartialToBeSmaller
import maryk.core.processors.datastore.matchers.IndexPartialToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToRegexMatch
import maryk.core.processors.datastore.matchers.IsIndexPartialToMatch
import maryk.core.processors.datastore.matchers.UniqueToMatch
import maryk.core.processors.datastore.matchers.convertFilterToIndexPartsToMatch
import maryk.core.query.filters.IsFilter
import maryk.core.query.pairs.ReferenceValuePair

/** Create a scan range by [filter] and [startKey] */
fun <DM : IsRootDataModel> DM.createScanRange(filter: IsFilter?, startKey: ByteArray?, includeStart: Boolean = true): KeyScanRanges {
    val keyParts = mutableListOf<IsIndexPartialToMatch>()
    val uniqueFilters = mutableListOf<UniqueToMatch>()
    val equalPairs = mutableListOf<ReferenceValuePair<Any>>()
    convertFilterToIndexPartsToMatch(
        this.Meta.keyDefinition,
        this.Meta.keyByteSize,
        { this.Meta.keyIndices[it] },
        filter,
        keyParts,
        equalPairs,
        uniqueFilters
    )

    keyParts.sortWith(compareBy<IsIndexPartialToMatch> { it.indexableIndex }.thenBy {
        when (it) {
            is IndexPartialToMatch -> 0
            is IndexPartialToBeOneOf -> 1
            else -> 2
        }
    })

    return createScanRangeFromParts(startKey, includeStart, keyParts, equalPairs, uniqueFilters)
}

/**
 * Create scan range from [keyParts] and check with [startKey]
 * It writes complete start and end keys with the partials to match
 */
private fun <DM : IsRootDataModel> DM.createScanRangeFromParts(
    startKey: ByteArray?,
    includeStart: Boolean,
    keyParts: MutableList<IsIndexPartialToMatch>,
    equalPairs: List<ReferenceValuePair<Any>>,
    uniqueFilters: List<UniqueToMatch>
): KeyScanRanges {
    val bounds = ScanRangeBuilder()
    var nextPart = 0
    var rangePart: Int? = null
    val toRemove = mutableListOf<IsIndexPartialToMatch>()
    for (part in keyParts) {
        // Only a contiguous prefix can be sought. Once a range begins, only
        // the opposite bound on that component may still affect the seek.
        if (part.indexableIndex > nextPart || rangePart?.let { part.indexableIndex > it } == true) break
        if (part.indexableIndex < nextPart) continue
        when (part) {
            is IndexPartialToMatch -> {
                bounds.append(part.toMatch)
                nextPart++
                toRemove += part
            }
            is IndexPartialToBeOneOf -> {
                bounds.append(part.toBeOneOf)
                nextPart++
            }
            is IndexPartialToBeBigger -> {
                rangePart = nextPart
                if (bounds.lower.isEmpty()) {
                    bounds.lower = part.toBeSmaller
                    bounds.startInclusive = part.inclusive
                    toRemove += part
                }
            }
            is IndexPartialToBeSmaller -> {
                rangePart = nextPart
                if (bounds.upper.isEmpty()) {
                    bounds.upper = part.toBeBigger
                    bounds.endInclusive = part.inclusive
                    toRemove += part
                }
            }
            is IndexPartialToRegexMatch, is IndexPartialSizeToMatch -> Unit
        }
    }

    keyParts.removeAll(toRemove)
    val ranges = bounds.build(keySize = Meta.keyByteSize)
    return KeyScanRanges(
        ranges = ranges,
        partialMatches = keyParts,
        equalPairs = equalPairs,
        uniques = uniqueFilters,
        keySize = Meta.keyByteSize,
        startKey = startKey,
        includeStart = includeStart,
        equalBytes = bounds.equalBytes,
    )
}
