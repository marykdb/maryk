package maryk.datastore.indexeddb

/** Native key enumeration avoids cloning values when callers only need row identities. */
internal interface IndexedDbKeyReadStore {
    suspend fun getAllKeys(storeName: String, startKey: ByteArray? = null, endKey: ByteArray? = null): List<ByteArray>
}

internal interface IndexedDbKeyRangeProbe {
    suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray, endExclusive: ByteArray?): Boolean
}

internal suspend fun IndexedDbByteStore.hasAnyKeyInRange(
    stores: List<String>, start: ByteArray, endExclusive: ByteArray?,
): Boolean = if (this is IndexedDbKeyRangeProbe) hasAnyKeyInRange(stores, start, endExclusive)
else stores.any { scan(it, startKey = start, endKey = endExclusive, includeEnd = false, limit = 1u).isNotEmpty() }

internal suspend fun IndexedDbByteStore.getAllKeys(
    storeName: String, startKey: ByteArray? = null, endKey: ByteArray? = null,
): List<ByteArray> = if (this is IndexedDbKeyReadStore) getAllKeys(storeName, startKey, endKey)
    else scan(storeName, startKey = startKey, endKey = endKey).map { it.first }
