package maryk.datastore.indexeddb

import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.DESC
import maryk.lib.extensions.compare.compareTo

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
    for (range in if (reverse) scan.ranges.asReversed() else scan.ranges) {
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
        scanInBatches(
            storeName, lower, includeLower, upper, includeUpper, reverse, UInt.MAX_VALUE,
            firstBatchSize = firstBatchSize,
        ) { key, value ->
            if (key.size == scan.keySize && scan.matchesPartials(key)) keepScanning = process(key, value)
            keepScanning
        }
        if (!keepScanning) break
    }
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
