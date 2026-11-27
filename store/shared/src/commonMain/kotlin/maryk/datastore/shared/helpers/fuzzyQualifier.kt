package maryk.datastore.shared.helpers

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.processors.datastore.matchers.IsQualifierMatcher
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.rethrowIfFatal

/** Combine a record key with a matched property qualifier. */
fun matchedQualifier(
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    referenceBytes: ByteArray,
    refOffset: Int,
    refLength: Int
): ByteArray {
    val qualifier = ByteArray(keyLength + refLength)
    key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
    referenceBytes.copyInto(qualifier, keyLength, refOffset, refOffset + refLength)
    return qualifier
}

/**
 * Decode one wildcard map key or set element from a matched qualifier.
 * A wildcard reference resolves to a list, but its qualifier encodes a single scalar value.
 */
fun readFuzzyValue(
    reference: IsPropertyReference<*, *, *>,
    referenceBytes: ByteArray,
    refOffset: Int,
    refLength: Int
): Any? = when (reference) {
    is MapAnyKeyReference<*, *, *> -> readFuzzyValue(reference, referenceBytes, refOffset, refLength)
    is SetAnyValueReference<*, *> -> readFuzzyValue(reference, referenceBytes, refOffset, refLength)
    else -> null
}

/** The concrete row already contains the decoded identity, including any wildcard ancestors. */
fun readFuzzyValue(reference: AnyPropertyReference?, matched: AnyPropertyReference): Any? = when {
    reference is MapAnyKeyReference<*, *, *> && matched is MapValueReference<*, *, *> -> matched.key
    reference is SetAnyValueReference<*, *> && matched is SetItemReference<*, *> -> matched.value
    else -> null
}

/** Decode one key, rather than the list resolved by a wildcard map reference. */
fun <K : Any> readFuzzyValue(
    reference: MapAnyKeyReference<K, *, *>,
    referenceBytes: ByteArray,
    refOffset: Int,
    refLength: Int
): K? = readFuzzyScalarValue(reference.toQualifierMatcher(), reference, referenceBytes, refOffset, refLength)

/** Decode one element, rather than the list resolved by a wildcard set reference. */
fun <T : Any> readFuzzyValue(
    reference: SetAnyValueReference<T, *>,
    referenceBytes: ByteArray,
    refOffset: Int,
    refLength: Int
): T? = readFuzzyScalarValue(reference.toQualifierMatcher(), reference, referenceBytes, refOffset, refLength)

/** Decode a scalar using a matcher compiled once for a range of stored qualifiers. */
fun <T : Any> readFuzzyScalarValue(
    matcher: IsQualifierMatcher,
    definition: IsStorageBytesEncodable<T>,
    referenceBytes: ByteArray,
    refOffset: Int,
    refLength: Int
): T? {
    // The byte slice belongs to the terminal record when a filter follows links.
    var terminal = matcher
    while (true) {
        val next = when (terminal) {
            is QualifierExactMatcher -> terminal.referencedQualifierMatcher
            is QualifierFuzzyMatcher -> terminal.referencedQualifierMatcher
        } ?: break
        terminal = next.qualifierMatcher
    }
    if (terminal !is QualifierFuzzyMatcher) return null
    var readIndex = terminal.lastWildcardOffset(referenceBytes, refOffset, refLength) ?: return null
    return try {
        val valueLength = initIntByVar { referenceBytes[readIndex++] }
        val end = readIndex + valueLength // The matcher consumed this length inside the slice.
        definition.readStorageBytes(valueLength) {
            if (readIndex >= end) throw IndexOutOfBoundsException()
            referenceBytes[readIndex++]
        }.takeIf { readIndex == end }
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        if (error.isSkippableDataError()) null else throw error
    }
}
