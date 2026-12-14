package maryk.core.processors.datastore.scanRange

import maryk.core.processors.datastore.matchers.IndexPartialSizeToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToBeBigger
import maryk.core.processors.datastore.matchers.IndexPartialToBeOneOf
import maryk.core.processors.datastore.matchers.IndexPartialToBeSmaller
import maryk.core.processors.datastore.matchers.IndexPartialToMatch
import maryk.core.processors.datastore.matchers.IndexPartialToRegexMatch
import maryk.core.processors.datastore.matchers.IsIndexPartialToMatch
import maryk.core.processors.datastore.matchers.convertFilterToIndexPartsToMatch
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.query.filters.And
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx

/** Create a scan range with [filter] and [keyScanRange] */
fun IsIndexable.createScanRange(filter: IsFilter?, keyScanRange: KeyScanRanges, startIndexKey: ByteArray? = null): IndexableScanRanges {
    val listOfKeyParts = mutableListOf<IsIndexPartialToMatch>()
    if (this is AnyOf) {
        addSearchCandidateParts(filter, keyScanRange.keySize, listOfKeyParts)
    } else {
        convertFilterToIndexPartsToMatch(this, keyScanRange.keySize, null, filter, listOfKeyParts)
    }
    listOfKeyParts.sortWith(compareBy<IsIndexPartialToMatch> { it.indexableIndex }.thenBy {
        when (it) {
            is IndexPartialToMatch -> 0
            is IndexPartialToBeOneOf -> 1
            else -> 2
        }
    })
    return createScanRangeFromParts(listOfKeyParts, keyScanRange, startIndexKey, this is AnyOf)
}

private fun AnyOf.addSearchCandidateParts(
    filter: IsFilter?,
    keySize: Int,
    parts: MutableList<IsIndexPartialToMatch>,
) {
    when (filter) {
        is And -> {
            // Each conjunct can match a different token. Narrow by one conjunct
            // and leave the full filter to the primary-row check.
            for (child in filter.filters) {
                addSearchCandidateParts(child, keySize, parts)
                if (parts.isNotEmpty()) break
            }
        }
        is Matches, is MatchesPrefix, is MatchesRegEx ->
            convertFilterToIndexPartsToMatch(this, keySize, null, filter, parts)
        else -> Unit
    }
}

/**
 * Create scan range from [listOfParts]
 * It writes complete start and end keys with the partials to match
 */
private fun createScanRangeFromParts(
    listOfParts: MutableList<IsIndexPartialToMatch>,
    keyScanRange: KeyScanRanges,
    startIndexKey: ByteArray?,
    isAnyOf: Boolean
): IndexableScanRanges {
    val bounds = ScanRangeBuilder()
    var nextPart = 0
    var rangePart: Int? = null
    val valueMatches = mutableListOf<IndexValueMatch>()
    val toAdd = mutableListOf<IndexPartialSizeToMatch>()
    val toRemove = mutableListOf<IsIndexPartialToMatch>()

    for (part in listOfParts) {
        if (part.indexableIndex > nextPart || rangePart?.let { part.indexableIndex > it } == true) break
        if (part.indexableIndex < nextPart) {
            if (isAnyOf && part is IndexPartialToMatch) {
                valueMatches += IndexValueMatch(part.toMatch, part.partialMatch)
                toRemove += part
            }
            continue
        }
        when (part) {
            is IndexPartialToMatch -> {
                bounds.append(part.toMatch)
                nextPart++
                if (part.partialMatch) {
                    // A text prefix ends inside this component. Following predicates
                    // stay residual. AnyOf still collects additional search terms.
                    if (!isAnyOf) break
                } else {
                    toAdd += IndexPartialSizeToMatch(
                        part.indexableIndex, null, part.keySize, part.indexPartCount, part.toMatch.size,
                    )
                    toRemove += part
                }
            }
            is IndexPartialToBeOneOf -> {
                bounds.append(part.toBeOneOf)
                nextPart++
            }
            is IndexPartialToBeBigger -> {
                rangePart = nextPart
                // Seek inclusively, then enforce strictness on the actual part.
                // Advancing a string prefix would skip longer values.
                if (bounds.lower.isEmpty()) bounds.lower = part.toBeSmaller
            }
            is IndexPartialToBeSmaller -> {
                rangePart = nextPart
                if (bounds.upper.isEmpty()) {
                    bounds.upper = part.toBeBigger
                    bounds.endInclusive = false
                    // Include all trailing fields at an inclusive boundary.
                    bounds.afterUpperPrefix = part.inclusive
                }
            }
            is IndexPartialToRegexMatch, is IndexPartialSizeToMatch -> Unit
        }
    }

    // A lower bound alone leaves the complete equality prefix as the upper boundary.
    if (rangePart != null && bounds.upper.isEmpty() && nextPart > 0) {
        bounds.afterUpperPrefix = true
        bounds.endInclusive = false
    }

    listOfParts.removeAll(toRemove)
    listOfParts.addAll(toAdd)
    return IndexableScanRanges(
        ranges = bounds.build(startIndexKey),
        partialMatches = listOfParts,
        keyScanRange = keyScanRange,
        valueMatches = valueMatches
    )
}
