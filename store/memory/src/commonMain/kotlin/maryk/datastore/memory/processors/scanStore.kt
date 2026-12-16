package maryk.datastore.memory.processors

import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.responses.DataFetchType
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataStore

internal fun <DM : IsRootDataModel> scanStore(
    dataStore: DataStore<DM>,
    scanRequest: IsScanRequest<DM, *>,
    recordFetcher: (IsRootDataModel, Key<*>) -> DataRecord<*>?,
    direction: Direction,
    scanRange: KeyScanRanges,
    scanCapture: ScanPageCapture?,
    pageBudget: ReadPageBudget? = null,
    processStoreValue: (DataRecord<DM>, ByteArray?) -> Boolean
): DataFetchType {
    val toVersion = scanRequest.toVersion?.let(::HLC)
    val scanRecords = dataStore.records
    val historical = toVersion?.takeIf { dataStore.hasArchivedRecords }

    var currentSize = 0u
    fun include(record: DataRecord<DM>): Boolean =
        !scanRequest.shouldBeFiltered(record, toVersion, recordFetcher) &&
            processStoreValue(record, null) && (++currentSize == scanRequest.limit || pageBudget?.isFull == true)

    val reverse = direction == DESC
    val ranges = scanRange.rangesForScan(direction, scanRange.startKey)
    for (range in ranges) {
        val start = if (reverse) range.getDescendingStartKey(scanRange.startKey, scanRange.includeStart)
            else range.getAscendingStartKey(scanRange.startKey, scanRange.includeStart)
        val inclusive = reverse || start == null || !range.keyBeforeStart(start) && !scanRange.keyBeforeStart(start)
        var reachedNextRange = false
        fun withinRange(key: ByteArray): Boolean {
            val past = if (reverse) range.keyBeforeStart(key) else range.keyOutOfRange(key)
            if (past) {
                reachedNextRange = true
                ranges.skipTo(key)
            }
            return !past
        }

        // Descending seeks may land on the exclusive upper bound itself.
        var checkUpper = reverse
        fun visit(record: DataRecord<DM>, key: ByteArray): Boolean {
            if (checkUpper) {
                if (range.keyOutOfRange(key) || scanRange.keyAfterStart(key)) return true
                checkUpper = false
            }
            scanCapture?.visitRangeEntry()
            return !scanRange.matchesPartials(key) || !include(record)
        }

        if (historical != null) {
            dataStore.forEachHistoricalRecordFrom(historical, start, inclusive, reverse, ::withinRange, ::visit)
        } else {
            val startIndex = if (start == null) scanRecords.lastIndex else {
                val boundary = Bytes(start)
                val found = scanRecords.binarySearch { it.key compareTo boundary }
                when {
                    found < 0 -> -found - (if (reverse) 2 else 1)
                    inclusive -> found
                    else -> found + 1
                }
            }

            // After the ascending seek, an unfiltered full-width range has no
            // remaining key predicates. Avoid copying each immutable key.
            val upper = range.end
            val openTail = !reverse && scanRange.partialMatches.isNullOrEmpty() &&
                (upper == null || range.endInclusive && upper.size == scanRange.keySize && upper.all { it == (-1).toByte() })
            for (record in scanRecords.iterateFrom(startIndex, reverse)) {
                if (openTail && record.key.size == scanRange.keySize) {
                    scanCapture?.visitRangeEntry()
                    if (include(record)) break
                    continue
                }
                val key = record.key.bytes
                if (!withinRange(key) || !visit(record, key)) break
            }
        }
        // Exhausting the ordered source also exhausts every later partition.
        if (!reachedNextRange) break
    }

    return scanRange.tableScanFetchType(direction)
}
