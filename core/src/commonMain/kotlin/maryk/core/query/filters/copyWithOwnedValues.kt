package maryk.core.query.filters

import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.values.copyValueWithOwnedContent

/** Copy built-in filters and their mutable operands before retaining them for a subscription. */
internal fun IsFilter.copyWithOwnedValues(): IsFilter {
    checkFilterNesting(this)
    return copyFilter()
}

private fun IsFilter.copyFilter(): IsFilter = when (this) {
    is And -> copy(filters = filters.map(IsFilter::copyFilter))
    is Or -> copy(filters = filters.map(IsFilter::copyFilter))
    is Not -> copy(filters = filters.map(IsFilter::copyFilter))
    is Equals -> copy(referenceValuePairs = referenceValuePairs.copyOperands())
    is GreaterThan -> copy(referenceValuePairs = referenceValuePairs.copyOperands())
    is GreaterThanEquals -> copy(referenceValuePairs = referenceValuePairs.copyOperands())
    is LessThan -> copy(referenceValuePairs = referenceValuePairs.copyOperands())
    is LessThanEquals -> copy(referenceValuePairs = referenceValuePairs.copyOperands())
    is ValueIn -> copy(referenceValuePairs = referenceValuePairs.map { pair ->
        pair.copy(values = pair.values.mapTo(linkedSetOf(), ::copyValueWithOwnedContent))
    })
    is Exists -> copy(references = references.toList())
    is Prefix -> copy(referenceValuePairs = referenceValuePairs.toList())
    is RegEx -> copy(referenceValuePairs = referenceValuePairs.toList())
    is Range -> copy(referenceValuePairs = referenceValuePairs.toList())
    is Matches -> copy(nameValuePairs = nameValuePairs.toList())
    is MatchesPrefix -> copy(nameValuePairs = nameValuePairs.toList())
    is MatchesRegEx -> copy(nameRegexPairs = nameRegexPairs.toList())
    is GeoWithinPolygon -> copy(vertices = vertices.toList())
    else -> this
}

private fun List<ReferenceValuePair<Any>>.copyOperands() = map { pair ->
    pair.copy(value = copyValueWithOwnedContent(pair.value))
}
