package maryk.core.query.filters

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.atPrecision
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.TypeReference
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.MapAnyValueReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.query.ValueRange
import maryk.core.query.pairs.operandDefinition
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.distanceTo
import maryk.core.properties.types.isWithinBox

/**
 * Test if values should be filtered based on given [filter]
 */
fun matchesFilter(
    filter: IsFilter?,
    valueMatcher: (AnyPropertyReference, (Any?) -> Boolean) -> Boolean,
    normalizer: (AnyPropertyReference, Any?) -> Any? = { _, value -> value },
    searchMatcher: (String, String) -> Boolean = { _, _ -> false },
    searchPrefixMatcher: (String, String) -> Boolean = { _, _ -> false },
    searchRegexMatcher: (String, Regex) -> Boolean = { _, _ -> false }
): Boolean = matchesFilterWithPresence(
    filter, valueMatcher, { reference -> valueMatcher(reference) { it != null } },
    normalizer, searchMatcher, searchPrefixMatcher, searchRegexMatcher,
)

/**
 * Match filters when stored presence can be tested independently from value decoding.
 * [presenceMatcher] receives both concrete and wildcard references from [Exists];
 * comparisons and search predicates keep using their existing callbacks.
 */
fun matchesFilterWithPresence(
    filter: IsFilter?,
    valueMatcher: (AnyPropertyReference, (Any?) -> Boolean) -> Boolean,
    presenceMatcher: (AnyPropertyReference) -> Boolean,
    normalizer: (AnyPropertyReference, Any?) -> Any? = { _, value -> value },
    searchMatcher: (String, String) -> Boolean = { _, _ -> false },
    searchPrefixMatcher: (String, String) -> Boolean = { _, _ -> false },
    searchRegexMatcher: (String, Regex) -> Boolean = { _, _ -> false }
): Boolean {
    if (filter == null) {
        return true
    }

    checkFilterNesting(filter)
    // A map key lives in the qualifier. Its entry's presence determines whether the key is available.
    return matchesFilterInternal(filter, { reference, test ->
        when (reference) {
            is MapKeyReference<*, *, *> -> test(reference.key.takeIf { presenceMatcher(reference.entryReference()) })
            // Stored scalar cases can arrive with their payload. A discriminator compares only the case.
            is TypeReference<*, *, *> -> valueMatcher(reference) { value ->
                test(if (value is TypedValue<*, *>) reference.resolveFromAny(value) else value)
            }
            else -> valueMatcher(reference, test)
        }
    }, presenceMatcher, normalizer, searchMatcher, searchPrefixMatcher, searchRegexMatcher)
}

private fun matchesFilterInternal(
    filter: IsFilter,
    valueMatcher: (AnyPropertyReference, (Any?) -> Boolean) -> Boolean,
    presenceMatcher: (AnyPropertyReference) -> Boolean,
    normalizer: (AnyPropertyReference, Any?) -> Any?,
    searchMatcher: (String, String) -> Boolean,
    searchPrefixMatcher: (String, String) -> Boolean,
    searchRegexMatcher: (String, Regex) -> Boolean
): Boolean {
    when (filter.filterType) {
        FilterType.And -> {
            val and = filter as And
            for (aFilter in and.filters) {
                if (!matchesFilterInternal(aFilter, valueMatcher, presenceMatcher, normalizer, searchMatcher, searchPrefixMatcher, searchRegexMatcher)) return false
            }
            return true
        }
        FilterType.Or -> {
            val or = filter as Or
            for (aFilter in or.filters) {
                if (matchesFilterInternal(aFilter, valueMatcher, presenceMatcher, normalizer, searchMatcher, searchPrefixMatcher, searchRegexMatcher)) return true
            }
            return false
        }
        FilterType.Not -> {
            val notFilter = (filter as Not)
            for (aFilter in notFilter.filters) {
                // If internal filter succeeds, then fail
                if (matchesFilterInternal(aFilter, valueMatcher, presenceMatcher, normalizer, searchMatcher, searchPrefixMatcher, searchRegexMatcher)) return false
            }
            return true
        }
        FilterType.Exists -> {
            val exists = filter as Exists
            for (propRef in exists.references) {
                val entry = if (propRef is MapKeyReference<*, *, *>) propRef.entryReference() else propRef
                if (!presenceMatcher(entry)) return false
            }
            return true
        }
        FilterType.Equals -> {
            val equals = filter as Equals
            for ((propRef, value) in equals.referenceValuePairs) {
                val isAnyCollectionReference =
                    propRef is MapAnyValueReference<*, *, *> ||
                        propRef is MapAnyKeyReference<*, *, *> ||
                        propRef is SetAnyValueReference<*, *>

                if (!valueMatcher(propRef) { actualValue ->
                    val normalizedValue = normalizer(propRef, value)
                    if (isAnyCollectionReference && actualValue is Collection<*>) {
                        actualValue.any { transformedEquals(propRef, normalizer(propRef, it), normalizedValue) }
                    } else {
                        transformedEquals(propRef, normalizer(propRef, actualValue), normalizedValue)
                    }
                }) return false
            }
            return true
        }
        FilterType.LessThan ->
            return matchesOrderedFilter(filter as LessThan, valueMatcher, normalizer) { it > 0 }
        FilterType.LessThanEquals ->
            return matchesOrderedFilter(filter as LessThanEquals, valueMatcher, normalizer) { it >= 0 }
        FilterType.GreaterThan ->
            return matchesOrderedFilter(filter as GreaterThan, valueMatcher, normalizer) { it < 0 }
        FilterType.GreaterThanEquals ->
            return matchesOrderedFilter(filter as GreaterThanEquals, valueMatcher, normalizer) { it <= 0 }
        FilterType.Prefix -> {
            val prefixFilter = filter as Prefix
            for ((propRef, prefix) in prefixFilter.referenceValuePairs) {
                if (!valueMatcher(propRef) {
                        val normalizedActual = normalizer(propRef, it)
                        val normalizedPrefix = normalizer(propRef, prefix)
                        when {
                            normalizedActual is Collection<*> && normalizedPrefix is Collection<*> ->
                                normalizedPrefix.all { prefixPart ->
                                    prefixPart is String && normalizedActual.any { it is String && it.startsWith(prefixPart) }
                                }
                            normalizedActual is Collection<*> && normalizedPrefix is String ->
                                normalizedActual.any { it is String && it.startsWith(normalizedPrefix) }
                            normalizedActual is String && normalizedPrefix is Collection<*> ->
                                normalizedPrefix.any { it is String && normalizedActual.startsWith(it) }
                            normalizedActual is String && normalizedPrefix is String ->
                                normalizedActual.startsWith(normalizedPrefix)
                            else -> false
                        }
                    }) return false
            }
            return true
        }
        FilterType.Range -> {
            val rangeFilter = filter as Range
            for ((propRef, range) in rangeFilter.referenceValuePairs) {
                val definition = propRef.operandDefinition()
                val bounds = range.normalized(propRef, definition, normalizer)
                @Suppress("UNCHECKED_CAST")
                if (!valueMatcher(propRef) {
                        val normalizedActual = definition.atComparisonPrecision(normalizer(propRef, it)) as? Comparable<Any>
                        normalizedActual != null && normalizedActual in bounds
                    }) return false
            }
            return true
        }
        FilterType.RegEx -> {
            val regExFilter = filter as RegEx
            for ((propRef, regEx) in regExFilter.referenceValuePairs) {
                if (!valueMatcher(propRef) {
                        when (val normalizedActual = normalizer(propRef, it)) {
                            is Collection<*> -> normalizedActual.any { it is String && regEx.matches(it) }
                            is String -> regEx.matches(normalizedActual)
                            else -> false
                        }
                    }) return false
            }
            return true
        }
        FilterType.ValueIn -> {
            val valueInFilter = filter as ValueIn
            for ((propRef, values) in valueInFilter.referenceValuePairs) {
                if (!valueMatcher(propRef) {
                        val normalizedActual = normalizer(propRef, it)
                        normalizedActual != null && values.any { value -> transformedEquals(propRef, normalizedActual, normalizer(propRef, value)) }
                    }) return false
            }
            return true
        }
        FilterType.Matches -> {
            val matches = filter as Matches
            for ((name, value) in matches.nameValuePairs) {
                if (!searchMatcher(name, value)) return false
            }
            return true
        }
        FilterType.MatchesPrefix -> {
            val matchesPrefix = filter as MatchesPrefix
            for ((name, value) in matchesPrefix.nameValuePairs) {
                if (!searchPrefixMatcher(name, value)) return false
            }
            return true
        }
        FilterType.MatchesRegEx -> {
            val matchesRegEx = filter as MatchesRegEx
            for ((name, regex) in matchesRegEx.nameRegexPairs) {
                if (!searchRegexMatcher(name, regex)) return false
            }
            return true
        }
        FilterType.GeoWithinBox -> {
            val geoFilter = filter as GeoWithinBox
            return valueMatcher(geoFilter.reference) {
                it is GeoPoint && it.isWithinBox(
                    geoFilter.southWestAtWirePrecision.latitude,
                    geoFilter.southWestAtWirePrecision.longitude,
                    geoFilter.northEastAtWirePrecision.latitude,
                    geoFilter.northEastAtWirePrecision.longitude,
                )
            }
        }
        FilterType.GeoWithinRadius -> {
            val geoFilter = filter as GeoWithinRadius
            return valueMatcher(geoFilter.reference) {
                it is GeoPoint && geoFilter.centerAtWirePrecision.distanceTo(it) <= geoFilter.radiusMeters
            }
        }
        FilterType.GeoWithinPolygon -> {
            val geoFilter = filter as GeoWithinPolygon
            return valueMatcher(geoFilter.reference) {
                it is GeoPoint && geoFilter.geometry.contains(it)
            }
        }
    }
}

private inline fun matchesOrderedFilter(
    filter: IsReferenceValuePairsFilter<*>,
    valueMatcher: (AnyPropertyReference, (Any?) -> Boolean) -> Boolean,
    crossinline normalizer: (AnyPropertyReference, Any?) -> Any?,
    crossinline accepts: (Int) -> Boolean,
): Boolean {
    for ((reference, value) in filter.referenceValuePairs) {
        val operand = normalizer(reference, value)
        val definition = if (operand is LocalDateTime || operand is LocalTime) reference.operandDefinition() else null
        val expected = if (definition == null) operand else definition.atComparisonPrecision(operand)
        @Suppress("UNCHECKED_CAST")
        if (!valueMatcher(reference) {
                val normalized = normalizer(reference, it)
                val actual = if (definition == null) normalized else definition.atComparisonPrecision(normalized)
                actual != null && accepts((expected as Comparable<Any>).compareTo(actual))
            }) return false
    }
    return true
}

@Suppress("UNCHECKED_CAST")
private fun ValueRange<*>.normalized(
    propertyReference: AnyPropertyReference,
    definition: IsPropertyDefinition<*>,
    normalizer: (AnyPropertyReference, Any?) -> Any?
) = ValueRange(
    from = definition.atComparisonPrecision(normalizer(propertyReference, this.from)) as Comparable<Any>,
    to = definition.atComparisonPrecision(normalizer(propertyReference, this.to)) as Comparable<Any>,
    inclusiveFrom = this.inclusiveFrom,
    inclusiveTo = this.inclusiveTo
)

/** Ordinary floating values retain raw payload identity; collection qualifiers canonicalize NaNs. */
private fun transformedEquals(reference: AnyPropertyReference, actual: Any?, expected: Any?): Boolean {
    val definition = reference.comparablePropertyDefinition
    val memberDefinition = (definition as? IsCollectionDefinition<*, *, *, *>)?.valueDefinition
        ?: reference.operandDefinition()
    if (memberDefinition is StringDefinition && actual is Collection<*> && expected is Collection<*> &&
        actual.size >= 16 && expected.size >= 16 && actual.all { it is String } && expected.all { it is String }
    ) {
        // Collection equality means containment; order and repeated expected members do not matter.
        return actual.toHashSet().containsAll(expected)
    }
    val qualifierIdentity = definition is IsSetDefinition<*, *> || reference is SetAnyValueReference<*, *> ||
        reference is SetItemReference<*, *> || reference is MapAnyKeyReference<*, *, *> || reference is MapKeyReference<*, *, *>
    return when {
        actual is Collection<*> && expected is Collection<*> -> expected.all { expectedValue ->
            actual.any { filterScalarEquals(memberDefinition, it, expectedValue, qualifierIdentity) }
        }
        actual is Collection<*> -> actual.any { filterScalarEquals(memberDefinition, it, expected, qualifierIdentity) }
        expected is Collection<*> -> expected.any { filterScalarEquals(memberDefinition, actual, it, qualifierIdentity) }
        else -> filterScalarEquals(memberDefinition, actual, expected, qualifierIdentity)
    }
}

private fun filterScalarEquals(
    definition: IsPropertyDefinition<*>,
    actual: Any?,
    expected: Any?,
    qualifierIdentity: Boolean,
): Boolean {
    if (definition is NumberDefinition<*> && actual is Number && expected is Number) {
        when (definition.type) {
            Float32 -> {
                val left = actual.toFloat()
                val right = expected.toFloat()
                return if (qualifierIdentity) left.toBits() == right.toBits() else left.toRawBits() == right.toRawBits()
            }
            Float64 -> {
                val left = actual.toDouble()
                val right = expected.toDouble()
                return if (qualifierIdentity) left.toBits() == right.toBits() else left.toRawBits() == right.toRawBits()
            }
            else -> Unit
        }
    }
    if (actual == expected) return true
    // Transport and storage rescale decimal operands to the property's scale.
    // Compare the same amounts locally without rounding a finer operand.
    if (actual is Decimal && expected is Decimal) return actual.compareTo(expected) == 0
    if (actual is GeoPoint && expected is GeoPoint) return actual.asLong() == expected.asLong()
    return definition.atComparisonPrecision(actual) == definition.atComparisonPrecision(expected)
}

/** Match the precision used by both index keys and Protobuf filter operands. */
private fun IsPropertyDefinition<*>.atComparisonPrecision(value: Any?): Any? = when (value) {
    is LocalDateTime -> if (this is DateTimeDefinition) value.atPrecision(precision) else value
    is LocalTime -> if (this is TimeDefinition) value.atPrecision(precision) else value
    else -> value
}
