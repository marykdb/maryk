package maryk.datastore.foundationdb.processors.helpers

import maryk.core.processors.datastore.scanRange.ScanRangeIterator
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.lib.extensions.compare.compareTo

internal const val RANGE_SCAN_BATCH_SIZE = 512

/** Small queries start small; rejected candidates progressively increase read-ahead. */
internal class AdaptiveRangeBatch(limit: UInt) {
    private var size = limit.coerceIn(1u, RANGE_SCAN_BATCH_SIZE.toUInt()).toInt()

    fun nextSize(): Int = size.also { size = (size * 2).coerceAtMost(RANGE_SCAN_BATCH_SIZE) }
}

internal data class RangeBatchResult(
    val count: Int,
    val lastKey: ByteArray?,
    val completed: Boolean,
    val stoppedByCallback: Boolean = false
)

internal fun Transaction.forEachInRangeBatch(
    range: Range,
    reverse: Boolean,
    batchSize: Int = RANGE_SCAN_BATCH_SIZE,
    prepareBatch: (List<KeyValue>) -> Unit = {},
    process: (KeyValue) -> Boolean
): RangeBatchResult {
    require(batchSize > 0) { "Range batch size must be positive" }
    // Java asList already selects EXACT for a finite row limit. Keep the
    // binding's default; the local probe found no benefit from WANT_ALL.
    val batch = getRange(range, batchSize, reverse).asList().awaitResult()
    prepareBatch(batch)
    var count = 0
    var lastKey: ByteArray? = null

    for (kv in batch) {
        count++
        lastKey = kv.key
        if (!process(kv)) {
            return RangeBatchResult(count, lastKey, completed = false, stoppedByCallback = true)
        }
    }

    return RangeBatchResult(count, lastKey, completed = count < batchSize)
}

/**
 * A bounded range read cannot tell us where the next stored key is. After a
 * miss in a large plan, one extra read in the same view can skip millions of
 * empty partitions. Return false only when the namespace is exhausted.
 */
internal fun TransactionRunner.advanceAfterMiss(
    ranges: ScanRangeIterator,
    begin: ByteArray,
    end: ByteArray,
    reverse: Boolean,
    prefix: ByteArray,
    prefixEnd: ByteArray,
    moveTo: (ByteArray) -> Unit = { ranges.skipTo(it, prefix.size) },
): Boolean {
    if (ranges.remaining < 32) return true
    val lower = if (reverse) prefix else end
    val upper = if (reverse) begin else prefixEnd
    if (lower >= upper) return false
    val next = run { tr ->
        tr.getRange(Range(lower, upper), 1, reverse).asList().awaitResult().firstOrNull()
    } ?: return false
    moveTo(next.key)
    return true
}
