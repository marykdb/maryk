package maryk.datastore.shared

import maryk.core.exceptions.StorageException
import maryk.core.exceptions.TypeException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.matchers.IndexPartialSizeToMatch
import maryk.core.processors.datastore.scanRange.IndexableScanRanges
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.hasSplitComponent
import maryk.core.properties.definitions.index.splitStringForIndex
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsFuzzyReference
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.types.Bytes
import maryk.core.query.filters.And
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.filters.Or
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.requests.ScanRequest
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan

/** The first byte key above an exact variable-width index entry appends the minimum byte. */
fun ScanRange.ascendingIndexStartKey(entry: ByteArray, includeStart: Boolean): ByteArray =
    getAscendingStartKey(if (includeStart) entry else entry + 0.toByte())

/** A frozen start skips anchor resolution, even if the opening scan found no index entry. */
val IsScanRequest<*, *>.frozenIndexStart
    get() = (this as? ScanRequest<*>)?.frozenIndexStart

fun indexScanWindow(
    continuation: ScanContinuation?,
    request: IsScanRequest<*, *>,
    resolvedStart: ByteArray?,
): IndexScanWindow? = continuation?.originalWindow ?: resolvedStart
    ?.takeIf { continuation == null && request.startKey != null }
    ?.let { IndexScanWindow(Bytes(it), request.includeStart) }

/** Restrict candidate entries without allocating a copy of the recorded boundary. */
fun IndexScanWindow.accepts(sort: ByteArray, direction: Direction): Boolean =
    accepts(sort, direction, 0, sort.size)

fun IndexScanWindow.accepts(sort: ByteArray, direction: Direction, offset: Int, length: Int): Boolean {
    for (index in 0 until minOf(length, orderKey.size)) {
        val row = sort[offset + index].toUByte()
        val boundary = orderKey[index].toUByte()
        if (row != boundary) return if (direction == ASC) row > boundary else row < boundary
    }
    if (length == orderKey.size) return includeStart
    return if (direction == ASC) length > orderKey.size else length < orderKey.size
}

/** Report the outer bounds in traversal order for all the disjoint primary-key ranges. */
fun KeyScanRanges.tableScanFetchType(direction: Direction) = if (direction == ASC) {
    FetchByTableScan(direction, ranges.firstOrNull()?.getAscendingStartKey(startKey, includeStart),
        ranges.lastOrNull()?.getDescendingStartKey())
} else {
    FetchByTableScan(direction, ranges.lastOrNull()?.getDescendingStartKey(startKey, includeStart),
        ranges.firstOrNull()?.getAscendingStartKey())
}

/** A point lookup must apply the same start boundary and key predicates as a table scan. */
fun KeyScanRanges.matchesScanKey(key: ByteArray, direction: Direction): Boolean {
    val outsideStart = if (direction == ASC) keyBeforeStart(key) else keyAfterStart(key)
    return !outsideStart && keyWithinRanges(key, 0) && matchesPartials(key)
}

fun IsScanRequest<*, *>.planTableScan(
    tableScan: TableScan,
    ranges: KeyScanRanges,
    allowTableScan: Boolean = this.allowTableScan,
): ScanType {
    return planScan(tableScan, ranges, null, allowTableScan = allowTableScan)
}

/** The local engines use this exact decision for execution and optional page diagnostics. */
fun IsScanRequest<*, *>.planScan(
    requested: ScanType,
    ranges: KeyScanRanges,
    capture: ScanPageCapture?,
    uniqueLookupMissed: Boolean = false,
    allowTableScan: Boolean = this.allowTableScan,
): ScanType {
    if (requested !is TableScan) {
        if (requested is IndexScan) capture?.reason = ScanPlanReason.RequestedOrder
        return requested
    }
    if (uniqueLookupMissed) {
        capture?.reason = ScanPlanReason.MissingUniqueFallback
        return requested
    }
    if (!filterSoftDeleted) {
        capture?.reason = ScanPlanReason.IncludeSoftDeleted
        return dataModel.checkTableScanAllowed(requested, ranges, allowTableScan)
    }
    // A search token or geographic cell orders candidates independently of their primary keys.
    return dataModel.chooseScan(requested, ranges, where.takeIf { order == null }, allowTableScan, capture)
}

/** Seek within a fully equality-bound index using the requested primary key, even if the record is absent. */
fun IsScanRequest<*, *>.primaryStartInEqualityIndex(indexScan: IndexScan, ranges: IndexableScanRanges): ByteArray? {
    val key = startKey ?: return null
    if (ranges.keyScanRange.equalPairs.isEmpty() ||
        dataModel.orderToScanType(order, ranges.keyScanRange.equalPairs) !is TableScan ||
        indexScan.index is AnyOf || indexScan.index is GeoHash) return null
    val range = ranges.ranges.singleOrNull() ?: return null
    if (!range.startInclusive || !range.endInclusive || !range.start.contentEquals(range.end)) return null
    val parts = ranges.partialMatches.orEmpty().filterIsInstance<IndexPartialSizeToMatch>().sortedBy { it.indexableIndex }
    if (parts.size != indexScan.index.indexPartCount || parts.indices.any { parts[it].indexableIndex != it }) return null

    // The range already contains the encoded components. Index rows append their sizes in reverse order, then the primary key.
    val result = range.start.copyOf(range.start.size + parts.sumOf { it.size.calculateVarByteLength() } + key.size)
    var offset = range.start.size
    for (part in parts.asReversed()) part.size.writeVarBytes { result[offset++] = it }
    key.writeBytes { result[offset++] = it }
    return result
}

/**
 * Try to find index scans for Table Scan since they can make the scan a lot shorter
 *
 * A fully equality-bound superset of the first matching index can narrow
 * the candidates without changing primary-key order. Component order does
 * not matter when every component is fixed.
 * Unrelated indexes and ties retain declaration priority. Use Order to guide scans.
 */
fun <DM: IsRootDataModel> DM.optimizeTableScan(
    tableScan: TableScan,
    keyScanRanges: KeyScanRanges,
    filter: IsFilter? = null,
    allowTableScan: Boolean = false,
): ScanType = chooseScan(tableScan, keyScanRanges, filter, allowTableScan, null)

private fun IsRootDataModel.chooseScan(
    tableScan: TableScan, keyScanRanges: KeyScanRanges, filter: IsFilter?,
    allowTableScan: Boolean, capture: ScanPageCapture?,
): ScanType {
    fun chosen(index: IsIndexable, reason: ScanPlanReason): IndexScan {
        capture?.reason = reason
        return IndexScan(index, tableScan.direction)
    }

    val equalPairs = keyScanRanges.equalPairs
    val indexes = Meta.indexes.orEmpty()
    // Equality on the whole string need not produce a token, even in the first matching tuple.
    fun binding(part: IsIndexable) = if (part is IsIndexablePropertyReference<*> && !part.hasSplitComponent()) {
        equalPairs.firstOrNull { part.isForPropertyReference(it.reference) }?.reference
    } else null

    fun hasDistinctBindings(parts: List<IsIndexable>): Boolean {
        for (i in parts.indices) {
            val reference = binding(parts[i]) ?: return false
            if (reference.hasWildcard()) return false
            // Short composite keys can check earlier components without building a set.
            for (j in 0 until i) {
                val earlier = parts[j]
                if (earlier is IsIndexablePropertyReference<*> && earlier.isForPropertyReference(reference)) return false
            }
        }
        return true
    }

    indexLoop@ for ((position, index) in indexes.withIndex()) {
        when (index) {
            is Multiple -> {
                var tokenLookup = false
                for (part in index.references) {
                    if (part is Split && part.hasTokenEquality(equalPairs)) tokenLookup = true
                    else if (binding(part) == null) continue@indexLoop
                }
                if (tokenLookup) return chosen(index, ScanPlanReason.TokenEquality)
            }
            is Split -> {
                if (index.hasTokenEquality(equalPairs)) return chosen(index, ScanPlanReason.TokenEquality)
                continue
            }
            is AnyOf -> {
                if (hasSupportedSearchMatch(index, filter)) return chosen(index, ScanPlanReason.TextSearch)
                continue
            }
            is GeoHash -> {
                if (hasSupportedGeoMatch(index, filter)) return chosen(index, ScanPlanReason.GeographicFilter)
                continue
            }
            is IsIndexablePropertyReference<*> -> if (binding(index) == null) continue
            else -> throw TypeException("Indexable type of $index is not supported")
        }
        var best = index
        if (index.indexPartCount < equalPairs.size) {
            for (i in position + 1 until indexes.size) {
                val candidate = indexes[i] as? Multiple ?: continue
                val parts = candidate.references
                if (parts.size <= best.indexPartCount || parts.size > equalPairs.size) continue
                val coversFirst = if (index is Multiple) parts.containsAll(index.references) else index in parts
                if (!coversFirst || !hasDistinctBindings(parts)) continue
                best = candidate
                // Each component needs a distinct equality, so later indexes can at most tie.
                if (parts.size == equalPairs.size) break
            }
        }
        if (best !== index) {
            capture?.replacedIndexPosition = position
            return chosen(best, ScanPlanReason.MoreSpecificEquality)
        }
        return chosen(best, ScanPlanReason.Equality)
    }
    capture?.reason = ScanPlanReason.PrimaryRange
    return checkTableScanAllowed(tableScan, keyScanRanges, allowTableScan)
}

/** Only an exact token predicate requires a posting. Whole strings can produce zero or many tokens. */
internal fun Split.hasTokenEquality(pairs: List<ReferenceValuePair<*>>): Boolean {
    val value = pairs.firstOrNull { isForPropertyReference(it.reference) }?.value as? String ?: return false
    return splitStringForIndex(value, on).singleOrNull() == value
}

private fun AnyPropertyReference.hasWildcard(): Boolean {
    var current: AnyPropertyReference? = this
    while (current != null) {
        if (current is IsFuzzyReference) return true
        current = (current as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
    }
    return false
}

/** Validate an explicitly required table scan without promoting it to an active-only index. */
fun IsRootDataModel.checkTableScanAllowed(
    tableScan: TableScan,
    keyScanRanges: KeyScanRanges,
    allowTableScan: Boolean = false,
): TableScan {
    val minimumKeyScanByteRange = this.Meta.minimumKeyScanByteRange ?: this.Meta.keyByteSize.toUInt()

    if (!allowTableScan && keyScanRanges.equalBytes < minimumKeyScanByteRange) {
        throw StorageException("${this.Meta.name}: Key scan bytes (${keyScanRanges.equalBytes}) must be more or equal than minimum key scan bytes ($minimumKeyScanByteRange). Or set an order to guide scan to an index")
    }

    return tableScan
}

private fun hasSupportedGeoMatch(indexable: GeoHash, filter: IsFilter?): Boolean = when (filter) {
    is GeoWithinBox -> indexable.reference.isForPropertyReference(filter.reference)
    is GeoWithinRadius -> indexable.reference.isForPropertyReference(filter.reference)
    is GeoWithinPolygon -> indexable.reference.isForPropertyReference(filter.reference)
    is And -> filter.filters.any { hasSupportedGeoMatch(indexable, it) }
    else -> false
}

private fun hasSupportedSearchMatch(indexable: AnyOf, filter: IsFilter?): Boolean = when (filter) {
    null -> false
    is Matches -> filter.nameValuePairs.any { (name, _) -> indexable.name == name }
    is MatchesPrefix -> filter.nameValuePairs.any { (name, _) -> indexable.name == name }
    is MatchesRegEx -> filter.nameRegexPairs.any { (name, _) -> indexable.name == name }
    is And -> filter.filters.any { hasSupportedSearchMatch(indexable, it) }
    is Or -> filter.filters.isNotEmpty() && filter.filters.all { hasSupportedSearchMatch(indexable, it) }
    else -> false
}
