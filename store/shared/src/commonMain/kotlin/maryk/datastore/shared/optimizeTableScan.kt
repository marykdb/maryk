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
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.references.IsIndexablePropertyReference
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
    if (!filterSoftDeleted) return dataModel.checkTableScanAllowed(tableScan, ranges, allowTableScan)
    // A search token or geographic cell orders candidates independently of their primary keys.
    return dataModel.optimizeTableScan(tableScan, ranges, where.takeIf { order == null }, allowTableScan)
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
 * This compares on equal pairs for ordering indexes and named search matches for
 * search indexes. If user wants to scan over a specific ordering index, they should
 * use an Order to select that index.
 */
fun <DM: IsRootDataModel> DM.optimizeTableScan(
    tableScan: TableScan,
    keyScanRanges: KeyScanRanges,
    filter: IsFilter? = null,
    allowTableScan: Boolean = false,
): ScanType {
    val equalPairs = keyScanRanges.equalPairs
    this.Meta.indexes?.let { indexes ->
        indexWalk@ for (indexable in indexes) {
            when (indexable) {
                is Multiple -> {
                    for (subIndexable in indexable.references) {
                        if (subIndexable !is IsIndexablePropertyReference<*> ||
                            !equalPairs.any { subIndexable.isForPropertyReference(it.reference) }
                        ) {
                            continue@indexWalk // no equal pair found so continue
                        }
                    }
                    return IndexScan(indexable, tableScan.direction)
                }
                is Reversed<*> -> {
                    if (!equalPairs.any { indexable.isForPropertyReference(it.reference) }) {
                        continue@indexWalk // no equal pair found so continue
                    }
                    return IndexScan(indexable, tableScan.direction)
                }
                is IsIndexablePropertyReference<*> -> {
                    if (!equalPairs.any { indexable.isForPropertyReference(it.reference) }) {
                        continue@indexWalk // no equal pair found so continue
                    }
                    return IndexScan(indexable, tableScan.direction)
                }
                is AnyOf -> {
                    if (!hasSupportedSearchMatch(indexable, filter)) {
                        continue@indexWalk
                    }
                    return IndexScan(indexable, tableScan.direction)
                }
                is GeoHash -> {
                    if (!hasSupportedGeoMatch(indexable, filter)) {
                        continue@indexWalk
                    }
                    return IndexScan(indexable, tableScan.direction)
                }
                is Split -> continue@indexWalk
                else -> throw TypeException("Indexable type of $indexable is not supported")
            }
        }
    }

    return checkTableScanAllowed(tableScan, keyScanRanges, allowTableScan)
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
