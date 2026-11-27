package maryk.core.processors.datastore.matchers

import maryk.core.processors.datastore.matchers.FuzzyMatchResult.MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.NO_MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.OUT_OF_RANGE
import maryk.core.properties.references.IsPropertyReference
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.exceptions.ParseException

/** Defines a matcher for a qualifier. */
sealed class IsQualifierMatcher

/**
 * Defines an exact [qualifier] matcher.
 * Optionally set [referencedQualifierMatcher] to match values behind a reference
 */
class QualifierExactMatcher(
    val reference: IsPropertyReference<*, *, *>?,
    val qualifier: ByteArray,
    val referencedQualifierMatcher: ReferencedQualifierMatcher? = null
) : IsQualifierMatcher() {
    fun compareTo(qualifier: ByteArray, offset: Int) =
        this.qualifier.compareToRange(qualifier, offset)
}

enum class FuzzyMatchResult {
    NO_MATCH, MATCH, OUT_OF_RANGE
}

/**
 * Defines a fuzzy qualifier matcher with [qualifierParts] and in between [fuzzyMatchers]
 * Optionally set [referencedQualifierMatcher] to match values behind a reference
 */
class QualifierFuzzyMatcher(
    val reference: IsPropertyReference<*, *, *>?,
    val qualifierParts: List<ByteArray>,
    val fuzzyMatchers: List<IsFuzzyMatcher>,
    val referencedQualifierMatcher: ReferencedQualifierMatcher? = null
) : IsQualifierMatcher() {
    /** Find first possible match */
    fun firstPossible() = qualifierParts.first()

    /** Compare current [qualifier] at [offset] */
    fun isMatch(
        qualifier: ByteArray,
        offset: Int,
        length: Int = qualifier.size - offset
    ): FuzzyMatchResult = match(qualifier, offset, length) {}

    /** Offset of the last wildcard in a complete, bounded qualifier, including its length prefix if present. */
    fun lastWildcardOffset(qualifier: ByteArray, offset: Int, length: Int): Int? {
        if (offset < 0 || offset > qualifier.size || length < 0 || length > qualifier.size - offset) return null
        var lastOffset: Int? = null
        val result = match(qualifier, offset, length) { lastOffset = it }
        return if (result == MATCH) lastOffset else null
    }

    private inline fun match(
        qualifier: ByteArray, offset: Int, length: Int, onWildcard: (Int) -> Unit,
    ): FuzzyMatchResult {
        if (offset < 0 || length < 0 || offset > qualifier.size) {
            return NO_MATCH
        }
        var index = offset
        // Clamp end to the physical array end
        val endExclusive = if (length > qualifier.size - offset) qualifier.size else offset + length

        for (qIndex in qualifierParts.indices) {
            val qPart = qualifierParts[qIndex]
            for (partIndex in qPart.indices) {
                if (index >= endExclusive) return NO_MATCH
                if (qualifier[index++] != qPart[partIndex]) {
                    return if (qIndex == 0) OUT_OF_RANGE else NO_MATCH
                }
            }

            if (qIndex <= fuzzyMatchers.lastIndex) {
                onWildcard(index)
                try {
                    fuzzyMatchers[qIndex].skip {
                        if (index >= endExclusive) {
                            // Force controlled exit for JS; Wasm would trap otherwise
                            throw IndexOutOfBoundsException()
                        }
                        qualifier[index++]
                    }
                } catch (_: IndexOutOfBoundsException) {
                    return NO_MATCH
                } catch (_: ParseException) {
                    return NO_MATCH
                }
            }
        }

        return if (index == endExclusive) MATCH else NO_MATCH
    }
}
