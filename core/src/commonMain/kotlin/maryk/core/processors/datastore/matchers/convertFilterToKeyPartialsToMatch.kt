package maryk.core.processors.datastore.matchers

import maryk.core.exceptions.TypeException
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.index.encodeIndexComponent
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.isStorageOrderReversed
import maryk.core.properties.definitions.index.queryToStorageByteArrays
import maryk.core.properties.definitions.index.normalizeStringForIndex
import maryk.core.properties.definitions.index.coveringPrefixes
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.query.filters.IsReferenceValuePairsFilter
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.LessThanEquals
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.Range
import maryk.core.query.filters.RegEx
import maryk.core.query.filters.ValueIn
import maryk.core.properties.types.GeoBounds
import maryk.core.properties.types.radiusBounds
import maryk.core.query.pairs.ReferenceValuePair
import maryk.lib.extensions.compare.compareTo

/**
 * Convert [filter] for [indexable] into [listOfIndexParts], [listOfEqualPairs] and [listOfUniqueFilters]
 */
fun convertFilterToIndexPartsToMatch(
    indexable: IsIndexable,
    keySize: Int,
    convertIndex: ((Int) -> Int)?,
    filter: IsFilter?,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
    listOfEqualPairs: MutableList<ReferenceValuePair<Any>>? = null,
    listOfUniqueFilters: MutableList<UniqueToMatch>? = null,
    totalIndexPartCount: Int = indexable.indexPartCount
) {
    when (filter) {
        null -> return
        is Equals -> handleEquals(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, listOfEqualPairs, listOfUniqueFilters)
        is Prefix -> handlePrefix(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts)
        is Matches -> handleMatches(filter, indexable, keySize, totalIndexPartCount, listOfIndexParts)
        is MatchesPrefix -> handleMatchesPrefix(filter, indexable, keySize, totalIndexPartCount, listOfIndexParts)
        is MatchesRegEx -> handleMatchesRegEx(filter, indexable, keySize, totalIndexPartCount, listOfIndexParts)
        is GreaterThan -> handleComparison(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, false, false)
        is GreaterThanEquals -> handleComparison(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, false, true)
        is LessThan -> handleComparison(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, true, false)
        is LessThanEquals -> handleComparison(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, true, true)
        is Range -> handleRange(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts)
        is ValueIn -> handleValueIn(filter, indexable, convertIndex, keySize, totalIndexPartCount, listOfIndexParts, listOfUniqueFilters)
        is RegEx -> handleRegEx(filter, indexable, keySize, totalIndexPartCount, listOfIndexParts)
        is GeoWithinBox -> handleGeoBounds(
            filter.reference,
            GeoBounds(
                filter.southWestAtWirePrecision.latitude,
                filter.southWestAtWirePrecision.longitude,
                filter.northEastAtWirePrecision.latitude,
                filter.northEastAtWirePrecision.longitude,
            ),
            indexable,
            keySize,
            totalIndexPartCount,
            listOfIndexParts,
        )
        is GeoWithinRadius -> handleGeoBounds(
            filter.reference,
            filter.centerAtWirePrecision.radiusBounds(filter.radiusMeters),
            indexable,
            keySize,
            totalIndexPartCount,
            listOfIndexParts,
        )
        is GeoWithinPolygon -> handleGeoBounds(
            filter.reference,
            filter.geometry.bounds,
            indexable,
            keySize,
            totalIndexPartCount,
            listOfIndexParts,
        )
        is And -> filter.filters.forEach { subFilter ->
            convertFilterToIndexPartsToMatch(indexable, keySize, convertIndex, subFilter, listOfIndexParts, listOfEqualPairs, listOfUniqueFilters, totalIndexPartCount)
        }
        else -> { /* Skip unsupported filters */ }
    }
}

private fun handleGeoBounds(
    reference: IsPropertyReference<*, *, *>,
    bounds: GeoBounds,
    indexable: IsIndexable,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
) {
    if (indexable !is GeoHash || !indexable.reference.isForPropertyReference(reference)) return
    // One prefix cover is a safe candidate superset for multiple spatial predicates.
    // Adding another would concatenate the prefix alternatives into invalid index ranges.
    if (listOfIndexParts.any { it is IndexPartialToBeOneOf && it.partialMatch }) return
    val prefixes = indexable.coveringPrefixes(bounds)
    if (prefixes.isNotEmpty()) {
        listOfIndexParts += IndexPartialToBeOneOf(
            indexableIndex = 0,
            fromByteIndex = null,
            keySize = keySize,
            indexPartCount = indexPartCount,
            toBeOneOf = prefixes.sortedWith { first, second -> first compareTo second },
            partialMatch = true,
        )
    }
}

private fun handleMatches(
    filter: Matches,
    indexable: IsIndexable,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    if (indexable !is AnyOf) return

    for ((name, value) in filter.nameValuePairs) {
        if (indexable.name != name) continue

        val matchBytes = indexable.queryToStorageByteArrays(value)
        if (matchBytes.isEmpty()) continue

        listOfIndexParts += matchBytes.map { bytes ->
            IndexPartialToMatch(0, null, keySize, indexPartCount, bytes)
        }
        return
    }
}

private fun handleMatchesPrefix(
    filter: MatchesPrefix,
    indexable: IsIndexable,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    if (indexable !is AnyOf) return

    for ((name, value) in filter.nameValuePairs) {
        if (indexable.name != name) continue

        val matchBytes = indexable.queryToStorageByteArrays(value, partial = true)
        if (matchBytes.isEmpty()) continue

        listOfIndexParts += matchBytes.map { bytes ->
            IndexPartialToMatch(0, null, keySize, indexPartCount, bytes, partialMatch = true)
        }
        return
    }
}

private fun handleMatchesRegEx(
    filter: MatchesRegEx,
    indexable: IsIndexable,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    if (indexable !is AnyOf) return

    for ((name, regex) in filter.nameRegexPairs) {
        if (indexable.name != name) continue

        listOfIndexParts += IndexPartialToRegexMatch(0, keySize, indexPartCount, regex, null)
        return
    }
}

private fun handleEquals(
    filter: Equals,
    indexable: IsIndexable,
    convertIndex: ((Int) -> Int)?,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
    listOfEqualPairs: MutableList<ReferenceValuePair<Any>>?,
    listOfUniqueFilters: MutableList<UniqueToMatch>?
) {
    listOfEqualPairs?.addAll(filter.referenceValuePairs)
    walkFilterReferencesAndValues(filter, indexable, listOfIndexParts, listOfUniqueFilters) { index, definition, byteArray ->
        val keyIndex = convertIndex?.invoke(index)
        val component = definition.encodeIndexComponent(byteArray)
        listOfIndexParts.add(IndexPartialToMatch(index, keyIndex, keySize, indexPartCount, component))
    }
}

private fun handlePrefix(
    filter: Prefix,
    indexable: IsIndexable,
    convertIndex: ((Int) -> Int)?,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    // A prefix may identify several unique values, so it cannot use an exact lookup.
    walkFilterReferencesAndValues(filter, indexable, listOfIndexParts) { index, definition, byteArray ->
        val keyIndex = convertIndex?.invoke(index)
        val component = definition.encodeIndexComponent(byteArray, partial = true)
        listOfIndexParts.add(IndexPartialToMatch(index, keyIndex, keySize, indexPartCount, component, partialMatch = true))
    }
}

private fun handleComparison(
    filter: IsReferenceValuePairsFilter<*>,
    indexable: IsIndexable,
    convertIndex: ((Int) -> Int)?,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
    isReversed: Boolean,
    isInclusive: Boolean
) {
    walkFilterReferencesAndValues(filter, indexable, listOfIndexParts) { index, keyDefinition, byteArray ->
        if (keyDefinition is Split) return@walkFilterReferencesAndValues
        val keyIndex = convertIndex?.invoke(index)
        listOfIndexParts.add(
            indexPartialWithDirection(
                !keyDefinition.isStorageOrderReversed() xor isReversed,
                index,
                keyIndex,
                keySize,
                indexPartCount,
                keyDefinition.encodeIndexComponent(byteArray),
                isInclusive
            )
        )
    }
}

private fun handleRange(
    filter: Range,
    indexable: IsIndexable,
    convertIndex: ((Int) -> Int)?,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    for ((reference, value) in filter.referenceValuePairs) {
        getDefinitionOrNull(indexable, reference, listOfIndexParts) { index, keyDefinition ->
            if (keyDefinition is Split) return@getDefinitionOrNull
            val keyIndex = convertIndex?.invoke(index)
            val fromBytes = convertValueToIndexableBytes(keyDefinition, value.from)
            val toBytes = convertValueToIndexableBytes(keyDefinition, value.to)
            val reversed = keyDefinition.isStorageOrderReversed()
            listOfIndexParts.add(
                indexPartialWithDirection(
                    !reversed,
                    index,
                    keyIndex,
                    keySize,
                    indexPartCount,
                    fromBytes,
                    value.inclusiveFrom
                )
            )
            listOfIndexParts.add(
                indexPartialWithDirection(
                    reversed,
                    index,
                    keyIndex,
                    keySize,
                    indexPartCount,
                    toBytes,
                    value.inclusiveTo
                )
            )
        }
    }
}

private fun handleValueIn(
    filter: ValueIn,
    indexable: IsIndexable,
    convertIndex: ((Int) -> Int)?,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
    listOfUniqueFilters: MutableList<UniqueToMatch>?
) {
    for ((reference, value) in filter.referenceValuePairs) {
        getDefinitionOrNull(indexable, reference, listOfIndexParts) { index, keyDefinition ->
            val keyIndex = convertIndex?.invoke(index)
            val sorted = value.map { convertValueToIndexableBytes(keyDefinition, it) }.sortedWith { a, b -> a compareTo b }
            // Different operands can represent the same stored timestamp, decimal
            // or normalized string. Visit each physical range only once.
            val distinct = sorted.filterIndexed { position, bytes ->
                position == 0 || !bytes.contentEquals(sorted[position - 1])
            }
            listOfIndexParts.add(IndexPartialToBeOneOf(index, keyIndex, keySize, indexPartCount, distinct))
        }

        listOfUniqueFilters?.let {
            val propertyReference: AnyPropertyReference = reference
            propertyReference.comparablePropertyDefinition.let {
                // Unique matchers are conjunctive single-record lookups, not alternatives.
                if (it is IsComparableDefinition<*, *> && it.unique && value.size == 1) {
                    createUniqueToMatch(reference, it, value.single())?.let(listOfUniqueFilters::add)
                }
            }
        }
    }
}

private fun handleRegEx(
    filter: RegEx,
    indexable: IsIndexable,
    keySize: Int,
    indexPartCount: Int,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>
) {
    for ((reference, regex) in filter.referenceValuePairs) {
        getDefinitionOrNull(indexable, reference, listOfIndexParts) { index, keyDefinition ->
            listOfIndexParts += IndexPartialToRegexMatch(index, keySize, indexPartCount, regex, stringTransformerForIndex(keyDefinition))
        }
    }
}

private fun stringTransformerForIndex(
    indexableRef: IsIndexablePropertyReference<Any>,
) = when (indexableRef) {
    is Normalize -> ::normalizeStringForIndex
    else -> null
}

private fun indexPartialWithDirection(
    bigger: Boolean,
    index: Int,
    keyIndex: Int?,
    keySize: Int,
    indexPartCount: Int,
    byteArray: ByteArray,
    inclusive: Boolean
): IsIndexPartialToMatch = if (bigger) {
    IndexPartialToBeBigger(index, keyIndex, keySize, indexPartCount, byteArray, inclusive)
} else {
    IndexPartialToBeSmaller(index, keyIndex, keySize, indexPartCount, byteArray, inclusive)
}

private fun convertValueToIndexableBytes(
    indexableRef: IsIndexablePropertyReference<Any>,
    value: Any,
    forIndex: Boolean = true,
): ByteArray = ByteArray(indexableRef.calculateStorageByteLength(value)).also { byteArray ->
    var byteReadIndex = 0
    indexableRef.writeStorageBytes(value) { byteArray[byteReadIndex++] = it }
}.let { if (forIndex) indexableRef.encodeIndexComponent(it) else it }

/** Walk [referenceValuePairs] using [indexable] into [handleKeyBytes] */
private fun <T : Any> walkFilterReferencesAndValues(
    referenceValuePairs: IsReferenceValuePairsFilter<T>,
    indexable: IsIndexable,
    listOfIndexParts: MutableList<IsIndexPartialToMatch>,
    listOfUniqueFilters: MutableList<UniqueToMatch>? = null,
    handleKeyBytes: (Int, IsIndexablePropertyReference<Any>, ByteArray) -> Unit
) {
    for ((reference, value) in referenceValuePairs.referenceValuePairs) {
        getDefinitionOrNull(indexable, reference, listOfIndexParts) { index, keyDefinition ->
            handleKeyBytes(index, keyDefinition, convertValueToIndexableBytes(keyDefinition, value, forIndex = false))
        }

        listOfUniqueFilters?.let {
            val propertyReference: AnyPropertyReference = reference
            propertyReference.comparablePropertyDefinition.let {
                if (it is IsComparableDefinition<*, *> && it.unique) {
                    createUniqueToMatch(reference, it, value)?.let(listOfUniqueFilters::add)
                }
            }
        }
    }
}

@Suppress("UNCHECKED_CAST")
private fun <T : Any> createUniqueToMatch(
    reference: IsPropertyReference<out T, IsSerializablePropertyDefinition<out T, IsPropertyContext>, *>,
    definition: IsComparableDefinition<*, *>,
    value: T
): UniqueToMatch? {
    if (reference is MapKeyReference<*, *, *>) return null
    val matcher = reference.toQualifierMatcher() as? QualifierExactMatcher ?: return null
    if (matcher.referencedQualifierMatcher != null) return null
    return UniqueToMatch(
        matcher.qualifier,
        definition as IsComparableDefinition<out Comparable<Any>, IsPropertyContext>,
        value as Comparable<*>
    )
}

/** Get key definition by [reference] and [processKeyDefinitionWhenFound] using [indexable] or null if not part of key */
private fun <T : Any> getDefinitionOrNull(
    indexable: IsIndexable,
    reference: IsPropertyReference<out T, IsSerializablePropertyDefinition<out T, IsPropertyContext>, *>,
    listOfIndexParts: List<IsIndexPartialToMatch>,
    processKeyDefinitionWhenFound: (Int, IsIndexablePropertyReference<Any>) -> Unit
) {
    resolveDefinitionOrNull(indexable, reference)?.let { (index, keyDefinition) ->
        // Each wildcard predicate can match a different member of the row. An atom can
        // supply several bounds, but only that atom may constrain this posting component.
        if ((reference is SetAnyValueReference<*, *> || reference is MapAnyKeyReference<*, *, *>) &&
            listOfIndexParts.any { it.indexableIndex == index }
        ) return
        processKeyDefinitionWhenFound(index, keyDefinition)
    }
}

private fun <T : Any> resolveDefinitionOrNull(
    indexable: IsIndexable,
    reference: IsPropertyReference<out T, IsSerializablePropertyDefinition<out T, IsPropertyContext>, *>,
    indexOffset: Int = 0
): Pair<Int, IsIndexablePropertyReference<Any>>? =
    when (indexable) {
        is Multiple -> {
            var currentIndexOffset = indexOffset
            for (subIndexable in indexable.references) {
                resolveDefinitionOrNull(subIndexable, reference, currentIndexOffset)?.let { return it }
                currentIndexOffset += subIndexable.indexPartCount
            }
            null
        }
        is AnyOf -> indexable.references.firstOrNull { keyDef ->
            keyDef.isForPropertyReference(reference)
        }?.let { keyDef ->
            @Suppress("UNCHECKED_CAST")
            indexOffset to (keyDef as IsIndexablePropertyReference<Any>)
        }
        // GeoHash only narrows spatial predicates. Ordinary predicates are evaluated on the row.
        is GeoHash -> null
        is IsIndexablePropertyReference<*> -> {
            if (indexable.isForPropertyReference(reference)) {
                @Suppress("UNCHECKED_CAST")
                indexOffset to (indexable as IsIndexablePropertyReference<Any>)
            } else {
                null
            }
        }
        else -> throw TypeException("Impossible option $indexable for keyDefinition")
    }
