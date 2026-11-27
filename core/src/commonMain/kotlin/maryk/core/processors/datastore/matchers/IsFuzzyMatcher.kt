package maryk.core.processors.datastore.matchers

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.properties.definitions.IsFixedStorageBytesEncodable
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.lib.exceptions.ParseException

/** Describes a fuzzy match where any byte will be matched */
sealed class IsFuzzyMatcher {
    abstract fun skip(reader: () -> Byte)
}

/** Exact fuzzy [length] match */
class FuzzyExactLengthMatch internal constructor(
    val length: Int,
    private val lengthPrefixed: Boolean
) : IsFuzzyMatcher() {
    constructor(length: Int) : this(length, false)

    override fun skip(reader: () -> Byte) {
        if (lengthPrefixed && initIntByVar(reader) != length) {
            throw ParseException("Unexpected stored member width, expected $length")
        }
        repeat(length) {
            val _ = reader()
        }
    }
}

/** Dynamic fuzzy length match, will read the length from the first bytes */
object FuzzyDynamicLengthMatch : IsFuzzyMatcher() {
    override fun skip(reader: () -> Byte) {
        val length = initIntByVar(reader)
        if (length < 0) {
            throw ParseException("Negative fuzzy match length")
        }

        repeat(length) {
            val _ = reader()
        }
    }
}

/** Map keys and set items carry a length prefix even when their definition fixes their width. */
internal fun IsPropertyDefinition<*>.storedMemberMatcher(): IsFuzzyMatcher =
    if (this is IsFixedStorageBytesEncodable<*>) FuzzyExactLengthMatch(byteSize, lengthPrefixed = true)
    else FuzzyDynamicLengthMatch
