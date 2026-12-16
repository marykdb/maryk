package maryk.datastore.foundationdb.processors

import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.KeyValue
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.responses.DataFetchType
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.AdaptiveRangeBatch
import maryk.datastore.foundationdb.processors.helpers.advanceAfterMiss
import maryk.datastore.foundationdb.processors.helpers.PreparedFilterRead
import maryk.datastore.foundationdb.processors.helpers.RangeBatchResult
import maryk.datastore.foundationdb.processors.helpers.filterReadQualifiers
import maryk.datastore.foundationdb.processors.helpers.forEachInRangeBatch
import maryk.datastore.foundationdb.processors.helpers.packDescendingExclusiveEnd
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.TransactionRunner
import maryk.lib.extensions.compare.compareDefinedRange
import maryk.lib.extensions.compare.compareToRange
import kotlin.math.min

internal fun <DM : IsRootDataModel> scanStore(
    transactionRunner: TransactionRunner,
    tableDirs: IsTableDirectories,
    scanRequest: IsScanRequest<DM, *>,
    direction: Direction,
    scanRange: KeyScanRanges,
    decryptValue: DecryptValue? = null,
    scanCapture: ScanPageCapture?,
    pageBudget: ReadPageBudget? = null,
    processStoreValue: (Transaction, Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
    val batches = AdaptiveRangeBatch(scanRequest.limit)
    val prefix = tableDirs.keysPrefix
    val prefixSize = prefix.size
    val keySize = scanRange.keySize
    val prefixEnd = Range.startsWith(prefix).end
    val toVersion = scanRequest.toVersion
    val filterQualifiers = if (toVersion == null) {
        filterReadQualifiers(scanRequest.where, scanRequest.filterSoftDeleted)
    } else emptyList()

    fun pageFull(count: UInt) = count >= scanRequest.limit || pageBudget?.isFull == true

    fun processCandidate(tr: Transaction, row: KeyValue, filterRead: PreparedFilterRead?): Boolean {
        val packedKey = row.key
        val historicKey = toVersion?.let { packedKey.copyOfRange(prefixSize, packedKey.size) }
        // Current key rows already contain the creation version.
        val creationVersion = (if (historicKey == null) row.value.readHLCTimestampIfExact()
            else tr.readCreationVersion(tableDirs, historicKey, toVersion)) ?: return false
        if (scanRequest.shouldBeFiltered(tr, tableDirs, packedKey, prefixSize, keySize, creationVersion, toVersion, decryptValue,
                preparedValues = filterRead)) return false
        val key = scanRequest.dataModel.key(historicKey ?: packedKey.copyOfRange(prefixSize, packedKey.size))
        return processStoreValue(tr, key, creationVersion, null)
    }

    val ranges = scanRange.rangesForScan(direction, scanRange.startKey)
    when (direction) {
        ASC -> {
            var streamed = 0u
            var startKeyFilter = scanRange.startKey
            var includeStartFilter = scanRange.includeStart

            for (range in ranges) {
                if (pageFull(streamed)) break

                val effectiveStart = startKeyFilter
                val effectiveInclude = includeStartFilter
                if (effectiveStart != null && range.keyOutOfRange(effectiveStart)) {
                    continue
                }

                val beginKey = range.getAscendingStartKey(effectiveStart, effectiveInclude)
                val begin = if (beginKey.isEmpty()) {
                    prefix
                } else {
                    packKey(prefix, beginKey)
                }

                val endExclusiveKey = range.getDescendingStartKey()
                val end = when {
                    endExclusiveKey == null -> prefixEnd
                    endExclusiveKey.isEmpty() -> prefix
                    else -> packKey(prefix, endExclusiveKey)
                }

                val cmpLength = min(begin.size, end.size)
                val beginGteEnd = when (val cmp = begin.compareDefinedRange(end, 0, cmpLength)) {
                    0 -> begin.size >= end.size
                    else -> cmp > 0
                }
                if (beginGteEnd) continue

                val before = streamed
                var nextBegin = begin
                while (!pageFull(streamed)) {
                    val result = transactionRunner.run { tr ->
                        tr.forEachTableBatch(Range(nextBegin, end), false, batches.nextSize(), tableDirs, prefixSize,
                            keySize, filterQualifiers) { kv, filterRead ->
                            if (pageFull(streamed)) return@forEachTableBatch false
                            scanCapture?.visitRangeEntry()
                            val packedKey = kv.key

                            if (!scanRange.keyWithinRanges(packedKey, prefixSize)) return@forEachTableBatch true
                            if (!scanRange.matchesPartials(packedKey, prefixSize, keySize)) return@forEachTableBatch true

                            if (effectiveStart != null) {
                                val cmp = effectiveStart.compareToRange(packedKey, prefixSize, keySize)
                                if (cmp > 0) return@forEachTableBatch true
                                if (!effectiveInclude && cmp == 0) return@forEachTableBatch true
                            }

                            if (processCandidate(tr, kv, filterRead)) streamed++
                            !pageFull(streamed)
                        }
                    }

                    if (result.completed || pageFull(streamed)) break
                    nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: break
                }

                if (streamed == before && !transactionRunner.advanceAfterMiss(ranges, begin, end, false, prefix, prefixEnd)) break
                if (startKeyFilter != null) {
                    startKeyFilter = null
                    includeStartFilter = true
                }
            }
        }
        DESC -> {
            var emitted = 0u
            val startKeyFilter = scanRange.startKey
            val includeStartFilter = scanRange.includeStart
            var startUpperBoundApplied = false

            for (range in ranges) {
                if (pageFull(emitted)) break

                if (!startUpperBoundApplied && startKeyFilter != null &&
                    range.keyBeforeStart(startKeyFilter, 0, keySize)
                ) {
                    continue
                }

                val beginKey = range.getAscendingStartKey(null, true)
                val begin = if (beginKey.isEmpty()) {
                    prefix
                } else {
                    packKey(prefix, beginKey)
                }

                val end = if (!startUpperBoundApplied && startKeyFilter != null &&
                    !range.keyOutOfRange(startKeyFilter, 0, keySize)
                ) {
                    startUpperBoundApplied = true
                    packDescendingExclusiveEnd(includeStartFilter, prefix, startKeyFilter)
                } else {
                    when (val endExclusiveKey = range.getDescendingStartKey()) {
                        null -> prefixEnd
                        else -> if (endExclusiveKey.isEmpty()) prefix else packKey(prefix, endExclusiveKey)
                    }
                }

                val cmpLength = min(begin.size, end.size)
                val beginGteEnd = when (val cmp = begin.compareDefinedRange(end, 0, cmpLength)) {
                    0 -> begin.size >= end.size
                    else -> cmp > 0
                }
                if (beginGteEnd) continue

                val before = emitted
                var nextEnd = end
                while (!pageFull(emitted)) {
                    val result = transactionRunner.run { tr ->
                        tr.forEachTableBatch(Range(begin, nextEnd), true, batches.nextSize(), tableDirs, prefixSize,
                            keySize, filterQualifiers) { kv, filterRead ->
                            if (pageFull(emitted)) return@forEachTableBatch false
                            scanCapture?.visitRangeEntry()
                            val packedKey = kv.key

                            if (startKeyFilter != null) {
                                val cmp = startKeyFilter.compareToRange(packedKey, prefixSize, keySize)
                                if (cmp < 0) return@forEachTableBatch true
                                if (!includeStartFilter && cmp == 0) return@forEachTableBatch true
                            }

                            if (!scanRange.keyWithinRanges(packedKey, prefixSize)) return@forEachTableBatch true
                            if (!scanRange.matchesPartials(packedKey, prefixSize, keySize)) return@forEachTableBatch true

                            if (processCandidate(tr, kv, filterRead)) emitted++
                            !pageFull(emitted)
                        }
                    }

                    if (result.completed || pageFull(emitted)) break
                    nextEnd = result.lastKey ?: break
                }
                if (emitted == before && !transactionRunner.advanceAfterMiss(ranges, begin, end, true, prefix, prefixEnd)) break
            }
        }
    }

    return scanRange.tableScanFetchType(direction)
}

/** Start at most eight candidates' current filter reads, retaining table order. */
private fun Transaction.forEachTableBatch(
    range: Range,
    reverse: Boolean,
    batchSize: Int,
    directories: IsTableDirectories,
    prefixSize: Int,
    keySize: Int,
    qualifiers: List<ByteArray>,
    process: (KeyValue, PreparedFilterRead?) -> Boolean,
): RangeBatchResult {
    fun processKey(row: KeyValue, filter: PreparedFilterRead?) =
        row.key.size != prefixSize + keySize || process(row, filter)

    if (qualifiers.isEmpty()) return forEachInRangeBatch(range, reverse, batchSize) { processKey(it, null) }
    val filters = arrayOfNulls<PreparedFilterRead>(8)
    var batch: List<KeyValue> = emptyList()
    var position = 0
    fun prepare(index: Int) {
        val candidate = batch.getOrNull(index) ?: return
        if (candidate.key.size == prefixSize + keySize && candidate.value.readHLCTimestampIfExact() != null) {
            filters[index % filters.size] = PreparedFilterRead(
                this, directories, candidate.key.copyOfRange(prefixSize, candidate.key.size), qualifiers,
            )
        }
    }
    try {
        return forEachInRangeBatch(range, reverse, batchSize, prepareBatch = {
            batch = it
            for (index in filters.indices) prepare(index)
        }) { row ->
            // Refill each slot as soon as its filter is consumed. The next
            // filters can then finish while the current records are decoded.
            val slot = position % filters.size
            val more = processKey(row, filters[slot])
            filters[slot]?.cancel()
            filters[slot] = null
            if (more) prepare(position + filters.size)
            position++
            more
        }
    } finally {
        filters.forEach { it?.cancel() }
    }
}
