package maryk.datastore.indexeddb

import maryk.datastore.indexeddb.processors.keyPrefixUpperBound

/** Optional native capability; custom adapters retain the ordered get fallback. */
internal interface IndexedDbBatchReadStore {
    suspend fun getBatchValues(storeName: String, keys: List<ByteArray>): List<ByteArray?>

    /** Native adapters can release raw results before retaining the rest of a batch. */
    suspend fun <T> mapBatchValues(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        getBatchValues(storeName, keys).mapIndexed(transform)

    /** A nonempty prefix for nonempty input. Only native readers can extend it within one transaction. */
    suspend fun <T> mapSnapshotWindow(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        mapBatchValues(storeName, keys.take(1), transform)
}

/** Queue a bounded group of reads together while preserving duplicates and missing keys. */
internal suspend fun IndexedDbByteStore.getBatch(storeName: String, keys: List<ByteArray>): List<ByteArray?> =
    if (keys.isEmpty()) emptyList()
    else if (this is IndexedDbBatchReadStore) {
        if (keys.size <= 256) getBatchValues(storeName, keys)
        else buildList(keys.size) {
            for (batch in keys.asSequence().chunked(256)) {
                addAll(getBatchValues(storeName, batch))
            }
        }
    }
    else keys.map { get(storeName, it) }

/** Native adapters can read two points from named stores in a single transaction. */
internal interface IndexedDbPairReadStore {
    suspend fun getPair(
        firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray,
    ): Pair<ByteArray?, ByteArray?>
}

internal suspend fun IndexedDbByteStore.getPair(
    firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray,
): Pair<ByteArray?, ByteArray?> = if (this is IndexedDbPairReadStore) getPair(firstStore, firstKey, secondStore, secondKey)
else get(firstStore, firstKey) to get(secondStore, secondKey)

internal data class IndexedDbAddTarget(val record: ByteArray?, val tombstone: ByteArray?, val hasPrimaryRows: Boolean)

/** Probe primary rows on a directory miss in the same browser read transaction. */
internal interface IndexedDbAddTargetReadStore {
    suspend fun readAddTarget(
        directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?,
    ): IndexedDbAddTarget
}

internal suspend fun IndexedDbByteStore.readAddTarget(
    directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray? = keyPrefixUpperBound(start),
): IndexedDbAddTarget = if (this is IndexedDbAddTargetReadStore) readAddTarget(directory, tombstones, primary, key, start, end)
else {
    val (record, tombstone) = getPair(directory, key, tombstones, key)
    IndexedDbAddTarget(record, tombstone, record == null && hasAnyKeyInRange(primary, start, end))
}

/** Validate each result on arrival so the whole batch of snapshots need not stay live. */
internal suspend fun IndexedDbByteStore.verifyBatchValues(
    storeName: String, keys: List<ByteArray>, verify: (Int, ByteArray?) -> Unit,
) {
    if (keys.isEmpty()) return
    if (this is IndexedDbBatchReadStore) {
        mapBatchValues(storeName, keys, verify)
    } else {
        keys.forEachIndexed { index, key -> verify(index, get(storeName, key)) }
    }
}
