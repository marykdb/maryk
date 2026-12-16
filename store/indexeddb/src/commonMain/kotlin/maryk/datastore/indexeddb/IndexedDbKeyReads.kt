package maryk.datastore.indexeddb

/** Native key enumeration avoids cloning values when callers only need row identities. */
internal interface IndexedDbKeyReadStore {
    suspend fun getAllKeys(
        storeName: String,
        startKey: ByteArray? = null,
        endKey: ByteArray? = null,
        includeStart: Boolean = true,
        limit: Int? = null,
    ): List<ByteArray>
}

/** Read the deletable prefix from one native snapshot while the caller holds the writer fence. */
internal interface IndexedDbJournalPruneReadStore {
    suspend fun readJournalPrunePrefix(acknowledgedThrough: ByteArray?, retentionLimit: Int): JournalPrunePrefix
}

internal data class JournalPrunePrefix(val keys: List<ByteArray>, val remaining: Int)

internal interface IndexedDbKeyRangeProbe {
    suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray?, endExclusive: ByteArray?): Boolean
}

internal class IndexedDbKeyProbe(val start: ByteArray, val endExclusive: ByteArray? = null, val exact: Boolean = false)

/** Queue key-only probes together so snapshot bodies never cross the browser boundary. */
internal interface IndexedDbBatchKeyProbe {
    suspend fun probeKeys(stores: List<String>, probes: List<IndexedDbKeyProbe>): BooleanArray
}

internal suspend fun IndexedDbByteStore.probeKeys(stores: List<String>, probes: List<IndexedDbKeyProbe>): BooleanArray =
    if (stores.isEmpty() || probes.isEmpty()) BooleanArray(probes.size)
    else if (this is IndexedDbBatchKeyProbe) probeKeys(stores, probes)
    else BooleanArray(probes.size).also { results ->
        for ((index, probe) in probes.withIndex()) {
            results[index] = if (probe.exact) stores.any { get(it, probe.start) != null }
            else hasAnyKeyInRange(stores, probe.start, probe.endExclusive)
        }
    }

internal suspend fun IndexedDbByteStore.hasAnyKeyInRange(
    stores: List<String>, start: ByteArray?, endExclusive: ByteArray?,
): Boolean = if (stores.isEmpty()) false
else if (this is IndexedDbKeyRangeProbe) hasAnyKeyInRange(stores, start, endExclusive)
else stores.any { scan(it, startKey = start, endKey = endExclusive, includeEnd = false, limit = 1u).isNotEmpty() }

internal suspend fun IndexedDbByteStore.getAllKeys(
    storeName: String,
    startKey: ByteArray? = null,
    endKey: ByteArray? = null,
    includeStart: Boolean = true,
    limit: Int? = null,
): List<ByteArray> = if (this is IndexedDbKeyReadStore) getAllKeys(storeName, startKey, endKey, includeStart, limit)
    else scan(storeName, startKey = startKey, includeStart = includeStart, endKey = endKey,
        limit = limit?.toUInt() ?: UInt.MAX_VALUE).map { it.first }

/** Walk [startKey, endExclusive) without fetching change or index payloads on native stores. */
internal suspend fun IndexedDbByteStore.scanKeyRange(
    storeName: String,
    startKey: ByteArray? = null,
    endExclusive: ByteArray? = null,
    process: suspend (ByteArray) -> Boolean,
) {
    if (this is IndexedDbKeyReadStore && (this !is AtomicAwareIndexedDbByteStore || supportsKeyOnlyReads())) {
        // getAllKeys has an inclusive upper bound.
        scanKeyPages(storeName, startKey, includeStart = true, pageSize = 256, endKey = endExclusive) { key ->
            !key.contentEquals(endExclusive) && process(key)
        }
    } else {
        scanInBatches(storeName, startKey = startKey, endKey = endExclusive, includeEnd = false,
            targetLimit = UInt.MAX_VALUE, batchSize = 16u) { key, _ -> process(key) }
    }
}

internal suspend fun IndexedDbKeyReadStore.scanKeyPages(
    storeName: String,
    startKey: ByteArray?,
    includeStart: Boolean,
    pageSize: Int,
    firstBatchSize: Int = minOf(256, pageSize),
    endKey: ByteArray? = null,
    process: suspend (ByteArray) -> Boolean,
) {
    var cursor = startKey
    var inclusive = includeStart
    require(firstBatchSize > 0 && pageSize > 0)
    var limit = minOf(firstBatchSize, pageSize)
    while (true) {
        val keys = getAllKeys(storeName, startKey = cursor, endKey = endKey, includeStart = inclusive, limit = limit)
        for (key in keys) if (!process(key)) return
        if (keys.size < limit || keys.last().contentEquals(endKey)) return
        cursor = keys.last()
        inclusive = false
        limit = pageSize
    }
}
