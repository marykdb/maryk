package maryk.datastore.indexeddb.processors

import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbHistoryLogEvidence
import maryk.datastore.indexeddb.IndexedDbBatchReadStore
import maryk.datastore.indexeddb.getAllKeys
import maryk.datastore.indexeddb.getBatch
import maryk.lib.extensions.compare.matchesRangePart
import maryk.datastore.shared.ascendingIndexStartKey

/** Bound live current snapshot blobs while consuming rows in native index order. */
internal suspend fun IndexedDbDataStore.scanIndexSnapshots(
    indexStoreName: String,
    keyStoreName: String,
    indexPrefix: ByteArray,
    keySize: Int,
    startKey: ByteArray?,
    endKey: ByteArray?,
    includeEnd: Boolean,
    reverse: Boolean,
    remaining: () -> UInt,
    prepareSnapshot: (ByteArray) -> PreparedCurrentSnapshot,
    processRow: suspend (ByteArray, PreparedCurrentSnapshot?, Boolean) -> Boolean,
    prepareHistory: (suspend (List<ByteArray>) -> List<IndexedDbHistoryLogEvidence?>?)? = null,
    processHistoryRow: (suspend (ByteArray, PreparedCurrentSnapshot?, Boolean, IndexedDbHistoryLogEvidence?) -> Boolean)? = null,
) {
    var pageStart = startKey
    var pageEnd = endKey
    var includePageStart = true
    var includePageEnd = includeEnd
    while (true) {
        val page = if (reverse) {
            byteStore.scan(indexStoreName, pageStart, includePageStart, pageEnd, includePageEnd,
                reverse = true, limit = 256u).map { it.first }
        } else {
            // Index scans only use row keys. The inclusive key query can only
            // return the exclusive upper endpoint as its last result.
            val keys = byteStore.getAllKeys(indexStoreName, pageStart, pageEnd, includePageStart, limit = 256)
            if (!includePageEnd && keys.lastOrNull()?.contentEquals(pageEnd) == true) keys.dropLast(1) else keys
        }
        if (page.isEmpty()) return
        var offset = 0
        while (offset < page.size) {
            val count = minOf(8u, remaining(), (page.size - offset).toUInt()).toInt()
            if (count == 0) return
            val window = page.subList(offset, offset + count)
            val keys = window.map { rowKey ->
                if (rowKey.size >= indexPrefix.size + keySize && rowKey.matchesRangePart(0, indexPrefix))
                    rowKey.copyOfRange(rowKey.size - keySize, rowKey.size) else null
            }
            val batchStore = byteStore
            val targets = keys.filterNotNull()
            val heads = if (batchStore is IndexedDbBatchReadStore) {
                batchStore.mapSnapshotWindow(keyStoreName, targets) { _, bytes -> bytes?.let(prepareSnapshot) }
            } else batchStore.getBatch(keyStoreName, targets.take(1)).map { it?.let(prepareSnapshot) }
            check(heads.isNotEmpty() || targets.isEmpty())
            var headIndex = 0
            try {
                val histories = prepareHistory?.invoke(targets.subList(0, heads.size))
                for (index in window.indices) {
                    val prefetched = keys[index] != null
                    if (prefetched && headIndex == heads.size) break
                    offset++
                    val position = headIndex
                    val head = if (prefetched) heads[headIndex++] else null
                    val keepReading = try {
                        if (processHistoryRow != null) processHistoryRow(window[index], head, prefetched, histories?.getOrNull(position).takeIf { prefetched })
                        else processRow(window[index], head, prefetched)
                    } finally { head?.release() }
                    if (!keepReading) return
                }
            } finally {
                heads.forEach { it?.release() }
            }
        }
        if (page.size < 256) return
        if (reverse) {
            pageEnd = page.last()
            includePageEnd = false
        } else {
            pageStart = page.last()
            includePageStart = false
        }
    }
}

internal fun createIndexScanStart(
    indexPrefix: ByteArray,
    range: ScanRange,
    startIndexValue: ByteArray?,
    includeStart: Boolean,
    direction: Direction,
): ByteArray = when (direction) {
    ASC -> createIndexKeyWithPrefix(indexPrefix,
        startIndexValue?.let { range.ascendingIndexStartKey(it, includeStart) } ?: range.start)
    DESC -> createIndexKeyWithPrefix(indexPrefix, range.getAscendingStartKey())
}

internal fun createIndexScanEnd(
    indexReference: ByteArray,
    indexPrefix: ByteArray,
    range: ScanRange,
    startIndexValue: ByteArray?,
    direction: Direction,
): ByteArray {
    // Native cursor inclusivity applies to the actual row boundary, not its predecessor.
    val end = when (direction) {
        ASC -> range.getDescendingStartKey()
        DESC -> range.getDescendingStartKey(startIndexValue, inclusiveStartKey = true)
    }
    return if (end == null || end.isEmpty()) createIndexRangeEnd(indexReference)
        else createIndexKeyWithPrefix(indexPrefix, end)
}
