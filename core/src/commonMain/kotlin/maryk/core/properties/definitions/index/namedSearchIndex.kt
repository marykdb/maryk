package maryk.core.properties.definitions.index

import maryk.core.models.IsRootDataModel
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReference

fun IsRootDataModel.namedSearchIndex(name: String) =
    this.Meta.indexes
        ?.filterIsInstance<AnyOf>()
        ?.firstOrNull { it.name == name }

internal fun AnyOf.queryToStorageByteArrays(value: String, partial: Boolean = false): List<ByteArray> =
    references.flatMap { reference ->
        val storageReference = reference.searchStorageReference()
        reference.searchTokens(value).map { token ->
            reference.encodeIndexComponent(storageReference.toStorageBytes(token), partial)
        }
    }.distinctByContent()

private fun IsIndexablePropertyReference<String>.searchTokens(value: String): List<String> = when (this) {
    is Normalize -> reference.searchTokens(value).map(::normalizeStringForIndex)
    is Split -> when (val source = reference) {
        // Split writes the tokens of Normalize's source and normalizes each token separately.
        is Normalize -> source.reference.searchTokens(value)
            .flatMap { splitStringForIndex(it, on) }
            .map(::normalizeStringForIndex)
        else -> source.searchTokens(value).flatMap { splitStringForIndex(it, on) }
    }
    is LegacyNormalize -> reference.searchTokens(value)
    is LegacyNormalizeV2 -> reference.searchTokens(value)
    else -> listOf(value)
}

fun IsRootDataModel.matchesNamedSearchIndex(
    name: String,
    value: String,
    valueMatcher: (IsPropertyReference<*, *, *>, (Any?) -> Boolean) -> Boolean
): Boolean {
    val searchIndex = namedSearchIndex(name) ?: return false
    val expectedValues = searchIndex.references.flatMap { it.searchTokens(value) }.distinct()
    if (expectedValues.isEmpty()) return false

    return expectedValues.all { expectedValue ->
        searchIndex.anySearchToken(valueMatcher) { it == expectedValue }
    }
}

fun IsRootDataModel.matchesNamedSearchIndexPrefix(
    name: String,
    value: String,
    valueMatcher: (IsPropertyReference<*, *, *>, (Any?) -> Boolean) -> Boolean
): Boolean {
    val searchIndex = namedSearchIndex(name) ?: return false
    val expectedPrefixes = searchIndex.references.flatMap { it.searchTokens(value) }.distinct()
    if (expectedPrefixes.isEmpty()) return false

    return expectedPrefixes.all { expectedPrefix ->
        searchIndex.anySearchToken(valueMatcher) { it.startsWith(expectedPrefix) }
    }
}

fun IsRootDataModel.matchesNamedSearchIndexRegex(
    name: String,
    regex: Regex,
    valueMatcher: (IsPropertyReference<*, *, *>, (Any?) -> Boolean) -> Boolean
): Boolean {
    val searchIndex = namedSearchIndex(name) ?: return false

    return searchIndex.anySearchToken(valueMatcher, regex::matches)
}

private fun AnyOf.anySearchToken(
    valueMatcher: (IsPropertyReference<*, *, *>, (Any?) -> Boolean) -> Boolean,
    predicate: (String) -> Boolean,
): Boolean =
    references.any { reference ->
        valueMatcher(reference.toPropertyReference()) { actualValue ->
            val text = actualValue as? String ?: return@valueMatcher false
            reference.searchTokens(text).any(predicate)
        }
    }

private tailrec fun IsIndexablePropertyReference<String>.searchStorageReference(): IsIndexablePropertyReference<String> = when (this) {
    is Normalize -> reference.searchStorageReference()
    is Split -> reference.searchStorageReference()
    is LegacyNormalize -> reference.searchStorageReference()
    is LegacyNormalizeV2 -> reference.searchStorageReference()
    else -> this
}

internal fun IsIndexablePropertyReference<String>.toPropertyReference(): IsPropertyReference<*, *, *> =
    when (val reference = searchStorageReference()) {
        is Reversed -> reference.reference
        is IsPropertyReference<*, *, *> -> reference
        else -> throw IllegalArgumentException("Search index reference $this cannot be resolved to a property reference")
    }

private fun List<ByteArray>.distinctByContent(): List<ByteArray> {
    val distinct = mutableListOf<ByteArray>()
    this.forEach { bytes ->
        if (distinct.none { it.contentEquals(bytes) }) {
            distinct.add(bytes)
        }
    }
    return distinct
}
