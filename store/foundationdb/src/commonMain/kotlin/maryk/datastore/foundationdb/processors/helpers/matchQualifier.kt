package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Transaction
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.NO_MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.OUT_OF_RANGE
import maryk.core.processors.datastore.matchers.IsQualifierMatcher
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.processors.datastore.matchers.ReferencedQualifierMatcher
import maryk.core.properties.references.TypeReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.references.IsPropertyReference
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.helpers.matchedQualifier
import maryk.datastore.shared.helpers.readFuzzyValue
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.hasStoredValuePayload

/**
 * FoundationDB version of `matchQualifier`, mirroring the RocksDB behaviour but using FoundationDB primitives.
 * It relies on existing helpers on Transaction: `getValue` and `iterateValues`, which read historical values
 * when `toVersion` is provided and iterate ranges via AsyncIterable.
 */
internal fun <T : Any> Transaction.matchQualifier(
    tableDirs: IsTableDirectories,
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    reference: IsPropertyReference<T, *, *>,
    toVersion: ULong?,
    decryptValue: DecryptValue? = null,
    preparedValues: PreparedFilterRead? = null,
    matcher: (T?) -> Boolean
): Boolean =
    this.matchQualifier(
        tableDirs = tableDirs,
        key = key,
        keyOffset = keyOffset,
        keyLength = keyLength,
        reference = reference,
        qualifierMatcher = reference.toQualifierMatcher(),
        toVersion = toVersion,
        decryptValue = decryptValue,
        preparedValues = preparedValues,
        matcher = matcher
    )

internal fun <T : Any> Transaction.matchQualifier(
    tableDirs: IsTableDirectories,
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    reference: IsPropertyReference<T, *, *>,
    qualifierMatcher: IsQualifierMatcher,
    toVersion: ULong?,
    decryptValue: DecryptValue? = null,
    preparedValues: PreparedFilterRead? = null,
    matcher: (T?) -> Boolean
): Boolean {
    when (qualifierMatcher) {
        is QualifierExactMatcher -> {
            val qualifier = ByteArray(keyLength + qualifierMatcher.qualifier.size)
            key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
            qualifierMatcher.qualifier.copyInto(qualifier, keyLength)

            return when (val referencedMatcher = qualifierMatcher.referencedQualifierMatcher) {
                null -> {
                    var index = 0
                    val localReference = qualifierMatcher.reference
                    val actualReference = if (localReference is TypeReference<*, *, *> || localReference is SimpleTypedValueReference<*, *, *>) {
                        localReference
                    } else tableDirs.dataStore.dataModelsById.getValue(tableDirs.modelId).getPropertyReferenceByStorageBytes(
                        qualifierMatcher.qualifier.size, { qualifierMatcher.qualifier[index++] }
                    )
                    if (!hasActiveStoredType(tableDirs, key.copyOfRange(keyOffset, keyOffset + keyLength), actualReference, toVersion, decryptValue)) return matcher(null)
                    if (requiresStoredReferenceStructure(actualReference)) {
                        @Suppress("UNCHECKED_CAST")
                        return matcher(readFilterStructure(tableDirs, key.copyOfRange(keyOffset, keyOffset + keyLength), actualReference, toVersion, decryptValue) as T?)
                    }
                    val value = this.getValue(
                        tableDirs,
                        toVersion,
                        qualifier,
                        keyLength = keyLength,
                        decryptValue = decryptValue,
                        preparedValue = if (toVersion == null) preparedValues?.get(qualifierMatcher.qualifier) else null
                    ) { valueBytes, offset, length ->
                        valueBytes.convertToValue(reference, offset, length)
                    }
                    if (value != null) matcher(value)
                    else matchExactFromRange(tableDirs, toVersion, keyLength, qualifier, reference, decryptValue, matcher)
                }
                else ->
                    matchReferenced(
                        tableDirs = tableDirs,
                        toVersion = toVersion,
                        qualifier = qualifier,
                        keyLength = keyLength,
                        referencedMatcher = referencedMatcher,
                        reference = reference,
                        decryptValue = decryptValue,
                        matcher = matcher
                    )
            }
        }
        is QualifierFuzzyMatcher -> {
            val firstPossible = qualifierMatcher.firstPossible()
            val qualifier = ByteArray(keyLength + firstPossible.size)
            key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
            firstPossible.copyInto(qualifier, keyLength)

            val result = this.iterateValues(
                tableDirs,
                toVersion,
                keyLength,
                qualifier,
                decryptValue = null
            ) { referenceBytes, refOffset, refLength, valueBytes, valOffset, valLength ->
                when (qualifierMatcher.isMatch(referenceBytes, refOffset, refLength)) {
                    NO_MATCH -> null
                    MATCH -> {
                        var index = refOffset
                        val actualReference = tableDirs.dataStore.dataModelsById.getValue(tableDirs.modelId)
                            .getPropertyReferenceByStorageBytes(refLength, { referenceBytes[index++] })
                        if (!hasActiveStoredType(tableDirs, key.copyOfRange(keyOffset, keyOffset + keyLength), actualReference, toVersion, decryptValue)) return@iterateValues null
                        if (!hasStoredValuePayload(actualReference.comparablePropertyDefinition, valueBytes, valOffset, valLength)) return@iterateValues null
                        val matches = when (val referencedMatcher = qualifierMatcher.referencedQualifierMatcher) {
                            null -> {
                                @Suppress("UNCHECKED_CAST")
                                val value = (readFuzzyValue(qualifierMatcher.reference, actualReference) as T?)
                                    ?: if (requiresStoredReferenceStructure(actualReference)) {
                                        readFilterStructure(tableDirs, key.copyOfRange(keyOffset, keyOffset + keyLength), actualReference, toVersion, decryptValue) as T?
                                    } else getValue(tableDirs, toVersion,
                                        matchedQualifier(key, keyOffset, keyLength, referenceBytes, refOffset, refLength),
                                        keyLength = keyLength, decryptValue = decryptValue) { bytes, offset, length ->
                                        bytes.convertToValue(reference, offset, length)
                                    }
                                matcher(value)
                            }
                            else ->
                                matchReferenced(
                                    tableDirs = tableDirs,
                                    toVersion = toVersion,
                                    qualifier = matchedQualifier(key, keyOffset, keyLength, referenceBytes, refOffset, refLength),
                                    keyLength = keyLength,
                                    referencedMatcher = referencedMatcher,
                                    reference = reference,
                                    decryptValue = decryptValue,
                                    matcher = matcher
                                )
                        }
                        if (matches) true else null
                    }
                    OUT_OF_RANGE -> false
                }
            }
            return result == true
        }
    }
}

private fun <T : Any> Transaction.matchReferenced(
    tableDirs: IsTableDirectories,
    toVersion: ULong?,
    qualifier: ByteArray,
    keyLength: Int,
    referencedMatcher: ReferencedQualifierMatcher,
    reference: IsPropertyReference<T, *, *>,
    decryptValue: DecryptValue? = null,
    matcher: (T?) -> Boolean
): Boolean {
    var index = keyLength
    val actualReference = tableDirs.dataStore.dataModelsById.getValue(tableDirs.modelId)
        .getPropertyReferenceByStorageBytes(qualifier.size - keyLength, { qualifier[index++] })
    if (!hasActiveStoredType(tableDirs, qualifier.copyOfRange(0, keyLength), actualReference, toVersion, decryptValue)) return false
    val referencedKey = this.getValue(
        tableDirs,
        toVersion,
        qualifier,
        keyLength = keyLength,
        decryptValue = decryptValue
    ) { valueBytes, offset, length ->
        valueBytes.convertToValue(referencedMatcher.reference, offset, length)
    }

    if (referencedKey == null) return false

    // When the reference points to another model, try to resolve its directories if available
    val nextDirs = tableDirs.dataStore.getTableDirs(referencedMatcher.reference.propertyDefinition.dataModel)

    return this.matchQualifier(
        tableDirs = nextDirs,
        key = referencedKey.bytes,
        keyOffset = 0,
        keyLength = referencedKey.bytes.size,
        reference = reference,
        qualifierMatcher = referencedMatcher.qualifierMatcher,
        toVersion = toVersion,
        decryptValue = decryptValue,
        matcher = matcher
    )
}

/**
 * Fallback helper for exact qualifier matching. If a direct get does not return a value,
 * iterate the range and compare the qualifier bytes exactly, then decode and test the value.
 */
private fun <T : Any> Transaction.matchExactFromRange(
    tableDirs: IsTableDirectories,
    toVersion: ULong?,
    keyLength: Int,
    qualifier: ByteArray,
    reference: IsPropertyReference<T, *, *>,
    decryptValue: DecryptValue? = null,
    matcher: (T?) -> Boolean
): Boolean {
    val exact = qualifier.copyOfRange(keyLength, qualifier.size)
    val iterRes = this.iterateValues(
        tableDirs,
        toVersion,
        keyLength,
        qualifier,
        decryptValue = decryptValue
    ) { referenceBytes, refOffset, refLength, valueBytes, valOffset, valLength ->
        if (refLength == exact.size) {
            var i = 0
            while (i < exact.size && referenceBytes[refOffset + i] == exact[i]) i++
            if (i == exact.size) {
                val v = valueBytes.convertToValue(reference, valOffset, valLength)
                if (matcher(v)) true else null
            } else null
        } else null
    }
    return iterRes == true
}
