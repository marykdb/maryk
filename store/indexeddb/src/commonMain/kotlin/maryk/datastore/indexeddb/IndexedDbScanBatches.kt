package maryk.datastore.indexeddb

import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.ScanRangeIterator
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.DESC
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

private const val ScanBatchSize = 256u

internal suspend fun IndexedDbByteStore.scanInBatches(
    storeName: String,
    startKey: ByteArray? = null,
    includeStart: Boolean = true,
    endKey: ByteArray? = null,
    includeEnd: Boolean = true,
    reverse: Boolean = false,
    targetLimit: UInt,
    batchSize: UInt = ScanBatchSize,
    firstBatchSize: UInt = batchSize,
    process: suspend (key: ByteArray, value: ByteArray) -> Boolean,
) {
    if (targetLimit == 0u) return

    var nextStartKey = startKey
    var nextIncludeStart = includeStart
    var nextEndKey = endKey
    var nextIncludeEnd = includeEnd
    val pageLimit = minOf(targetLimit, batchSize)
    var requestedRows = minOf(pageLimit, firstBatchSize)
    var processed = 0u

    while (true) {
        val rows = scan(
            storeName = storeName,
            startKey = nextStartKey,
            includeStart = nextIncludeStart,
            endKey = nextEndKey,
            includeEnd = nextIncludeEnd,
            reverse = reverse,
            limit = requestedRows,
        )
        if (rows.isEmpty()) return

        for ((key, value) in rows) {
            if (!process(key, value)) return
            processed++
            if (processed >= targetLimit) return
        }

        if (rows.size.toUInt() < requestedRows) return
        requestedRows = pageLimit
        val lastKey = rows.last().first
        if (reverse) {
            nextEndKey = lastKey
            nextIncludeEnd = false
        } else {
            nextStartKey = lastKey
            nextIncludeStart = false
        }
    }
}

/** Intersect each primary-key range with the cursor before opening its IndexedDB cursor. */
internal suspend fun IndexedDbByteStore.scanTableRanges(
    storeName: String,
    scan: KeyScanRanges,
    direction: Direction,
    firstBatchSize: UInt = ScanBatchSize,
    process: suspend (ByteArray, ByteArray) -> Boolean,
) {
    val reverse = direction == DESC
    val boundary = scan.startKey
    val ranges = scan.rangesForScan(direction, boundary)
    for (range in ranges) {
        var lower = range.start
        var includeLower = range.startInclusive
        var upper = range.end
        var includeUpper = range.endInclusive
        if (boundary != null) {
            if (!reverse && boundary >= lower) {
                includeLower = scan.includeStart && (boundary > lower || includeLower)
                lower = boundary
            } else if (reverse && (upper == null || boundary <= upper)) {
                includeUpper = scan.includeStart && (upper == null || boundary < upper || includeUpper)
                upper = boundary
            }
        }
        if (upper != null && (lower > upper || (lower.contentEquals(upper) && !(includeLower && includeUpper)))) continue
        var keepScanning = true
        var empty = true
        scanInBatches(
            storeName, lower, includeLower, upper, includeUpper, reverse, UInt.MAX_VALUE,
            firstBatchSize = firstBatchSize,
        ) { key, value ->
            empty = false
            if (key.size == scan.keySize && scan.matchesPartials(key)) keepScanning = process(key, value)
            keepScanning
        }
        if (!keepScanning) break
        if (empty && !advanceAfterMiss(storeName, ranges, lower, upper, reverse, includeLower, includeUpper)) break
    }
}

/**
 * A cursor bounded to one partition cannot see the next stored key. For large
 * sparse plans, seek one key beyond a miss. Version suffixes follow the entire
 * sort key and therefore cannot change which partition could contain the row.
 */
internal suspend fun IndexedDbByteStore.advanceAfterMiss(
    storeName: String,
    ranges: ScanRangeIterator,
    lower: ByteArray,
    upper: ByteArray?,
    reverse: Boolean,
    includeLower: Boolean = true,
    includeUpper: Boolean = false,
    prefix: ByteArray? = null,
): Boolean {
    if (ranges.remaining < 32) return true
    val next = if (reverse) {
        scan(storeName, endKey = lower, includeEnd = !includeLower, reverse = true, limit = 1u).firstOrNull()?.first
    } else {
        if (upper == null) return false
        getAllKeys(storeName, startKey = upper, includeStart = !includeUpper, limit = 1).firstOrNull()
    } ?: return false
    if (prefix != null && !next.matchesRangePart(0, prefix, length = prefix.size)) return false
    ranges.skipTo(next, prefix?.size ?: 0)
    return true
}

/** Seek one fixed-width row, continuing past malformed neighbors without using them as logical boundaries. */
internal suspend fun IndexedDbByteStore.firstRowOfSize(
    storeName: String,
    rowSize: Int,
    startKey: ByteArray?,
    endKey: ByteArray?,
    reverse: Boolean = false,
    acceptValue: (ByteArray) -> Boolean = { true },
): Pair<ByteArray, ByteArray>? {
    val first = scan(storeName, startKey = startKey, endKey = endKey, includeEnd = false, reverse = reverse, limit = 1u)
        .firstOrNull() ?: return null
    if (first.first.size == rowSize && acceptValue(first.second)) return first

    var match: Pair<ByteArray, ByteArray>? = null
    scanInBatches(
        storeName = storeName,
        startKey = if (reverse) startKey else first.first,
        includeStart = reverse,
        endKey = if (reverse) first.first else endKey,
        includeEnd = false,
        reverse = reverse,
        targetLimit = UInt.MAX_VALUE,
    ) { key, value ->
        if (key.size == rowSize && acceptValue(value)) match = key to value
        match == null
    }
    return match
}
