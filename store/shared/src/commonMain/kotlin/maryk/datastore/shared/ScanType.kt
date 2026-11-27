package maryk.datastore.shared

import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.requests.ScanUpdatesRequest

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
