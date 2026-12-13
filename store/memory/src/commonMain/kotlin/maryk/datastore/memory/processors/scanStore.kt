package maryk.datastore.memory.processors

import maryk.datastore.shared.ScanPageCapture
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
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
    processStoreValue: (DataRecord<DM>, ByteArray?) -> Boolean
): DataFetchType {
    val toVersion = scanRequest.toVersion?.let(::HLC)
    val scanRecords = dataStore.records
    val historical = toVersion?.takeIf { dataStore.hasArchivedRecords }

    var currentSize = 0u
    fun include(record: DataRecord<DM>, key: ByteArray): Boolean {
        scanCapture?.visitRangeEntry()
        return scanRange.matchesPartials(key) &&
            !scanRequest.shouldBeFiltered(record, toVersion, recordFetcher) &&
            processStoreValue(record, null) && ++currentSize == scanRequest.limit
    }

    when (direction) {
        ASC -> {
            for (range in scanRange.ranges) {
                val startKey = range.getAscendingStartKey(scanRange.startKey, scanRange.includeStart)
                val inclusive = !range.keyBeforeStart(startKey) && !scanRange.keyBeforeStart(startKey)
                if (historical != null) {
                    dataStore.forEachHistoricalRecordFrom(
                        historical, startKey, inclusive, reverse = false,
                        withinRange = { key -> !range.keyOutOfRange(key) },
                    ) { record, key ->
                        !include(record, key)
                    }
                    if (currentSize == scanRequest.limit) break
                    continue
                }

                val start = Bytes(startKey)
                val startIndex = scanRecords.binarySearch { it.key compareTo start }.let { index ->
                    when {
                        index < 0 -> index * -1 - 1 // If negative start and thus not found at first entry point
                        // The start key has already advanced unless its bytes were at their maximum.
                        !inclusive -> index + 1
                        else -> index
                    }
                }

                for (record in scanRecords.iterateFrom(startIndex)) {
                    val recordKey = record.key.bytes

                    if (range.keyOutOfRange(recordKey)) {
                        break
                    }

                    if (include(record, recordKey)) break
                }
                if (currentSize == scanRequest.limit) break
            }
        }
        DESC -> {
            for (range in scanRange.ranges.reversed()) {
                val lastKey = range.getDescendingStartKey(scanRange.startKey, scanRange.includeStart)
                if (historical != null) {
                    dataStore.forEachHistoricalRecordFrom(
                        historical, lastKey, inclusive = true, reverse = true,
                        withinRange = { key -> !range.keyBeforeStart(key) },
                    ) { record, key ->
                        range.keyOutOfRange(key) || scanRange.keyAfterStart(key) || !include(record, key)
                    }
                    if (currentSize == scanRequest.limit) break
                    continue
                }

                val startIndex = lastKey?.let { endRange ->
                    val end = Bytes(endRange)
                    scanRecords.binarySearch { it.key compareTo end }.let { index ->
                        when {
                            index < 0 -> index * -1 - 2 // If negative start before first entry point because it should be before match
                            else -> index
                        }
                    }
                } ?: scanRecords.lastIndex

                var withinUpperBound = false
                for (record in scanRecords.iterateFrom(startIndex, reverse = true)) {
                    val recordKey = record.key.bytes

                    if (range.keyBeforeStart(recordKey)) {
                        break
                    }

                    // Once a key passes the upper bounds, every following key is smaller.
                    if (!withinUpperBound) {
                        if (range.keyOutOfRange(recordKey) || scanRange.keyAfterStart(recordKey)) continue
                        withinUpperBound = true
                    }

                    if (include(record, recordKey)) break
                }
                if (currentSize == scanRequest.limit) break
            }
        }
    }

    return scanRange.tableScanFetchType(direction)
}
