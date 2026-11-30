package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.references.IsValuePropertyReference
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.lib.extensions.compare.compareTo

/** Type of scan to perform. On Table or one of the indexes */
sealed class ScanType {
    abstract val direction: Direction

    /** Scan over the table in [direction] */
    data class TableScan(
        override val direction: Direction = ASC
    ) : ScanType()

    /** Scan over update history in [direction] */
    data class UpdateHistoryScan(
        override val direction: Direction = Direction.DESC
    ) : ScanType()

    /** Scan over [index] in [direction]*/
    data class IndexScan(
        val index: IsIndexable,
        override val direction: Direction
    ) : ScanType()
}

/** Only the default current update window uses newest-first order. Bounded catch-up uses the query's scan order. */
fun ScanUpdatesRequest<*>.canUseUpdateHistoryIndex() =
    order == null && startKey == null && includeStart && fromVersion == 0uL && toVersion == null && maxVersions == 1u

/** A complete primary key or unique equality can bound a simple ordered read to one record. */
fun IsScanRequest<*, *>.canSeekOrderedSingleton(
    scan: ScanType,
    ranges: KeyScanRanges,
    continuation: ScanContinuation?,
): Boolean {
    if (this !is ScanRequest<*> || toVersion != null || startKey != null || allowTableScan ||
        !filterSoftDeleted || continuation?.originalWindow != null
    ) return false
    val orderReference = (scan as? ScanType.IndexScan)?.index as? IsValuePropertyReference<*, *, *, *> ?: return false
    return orderReference.parentReference == null && (ranges.isSingleKey() || !ranges.uniques.isNullOrEmpty())
}

/** A resolved lookup can prove that there is no candidate. */
class OrderedIndexLookup<DM : IsRootDataModel>(val key: Key<DM>?)

/** A resolved singleton uses the same strict secondary ordering boundary as an index traversal. */
fun ScanContinuation?.admitsOrderedSingleton(key: Key<*>, sortKey: ByteArray, direction: Direction): Boolean {
    if (this == null) return true
    if (this.key == key) return false
    val previous = orderKey?.bytes ?: return false
    return if (direction == ASC) sortKey > previous else sortKey < previous
}
