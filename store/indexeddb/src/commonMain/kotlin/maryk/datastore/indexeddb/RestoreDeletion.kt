package maryk.datastore.indexeddb

import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Key
import maryk.datastore.indexeddb.processors.isHardDeleteTombstone
import maryk.datastore.indexeddb.processors.keyPrefixUpperBound
import maryk.datastore.indexeddb.processors.readTombstoneVersion
import maryk.datastore.indexeddb.processors.readTrailingInvertedVersion
import maryk.datastore.indexeddb.processors.toBigEndianBytes

internal fun restoreDeletionKey(modelId: UInt, key: ByteArray): ByteArray =
    "restore-deletion:$modelId/".encodeToByteArray() + key

/** Persist the deletion floor in the same commit as the erase or tombstone compaction. */
internal suspend fun IndexedDbByteStore.retainRestoreDeletion(
    operations: MutableList<IndexedDbWriteOperation>, modelId: UInt, key: ByteArray, version: ULong,
) {
    val metadataKey = restoreDeletionKey(modelId, key)
    val retained = get("meta", metadataKey)?.readTombstoneVersion()
    if (retained == null || version > retained) {
        operations += IndexedDbWriteOperation.Put("meta", metadataKey, version.toBigEndianBytes())
    }
}

internal suspend fun IndexedDbByteStore.readRestoreDeletion(
    modelId: UInt, key: ByteArray, retainsRestoreDeletions: Boolean, keepUpdateHistoryIndex: Boolean,
): ULong? {
    if (!retainsRestoreDeletions) return get("hd:$modelId", key)?.readTombstoneVersion()
    val (latest, retained) = getPair("hd:$modelId", key, "meta", restoreDeletionKey(modelId, key))
    val legacy = if (keepUpdateHistoryIndex) readLegacyRestoreDeletion(modelId, key) else null
    return maxRestoreDeletion(latest, retained, legacy)
}

internal suspend fun IndexedDbByteStore.readRestoreDeletions(
    modelId: UInt, keys: List<Key<*>>, retainsRestoreDeletions: Boolean, keepUpdateHistoryIndex: Boolean,
): Map<Key<*>, ULong?> {
    val keyBytes = keys.map { it.bytes }
    val latest = getBatch("hd:$modelId", keyBytes)
    if (!retainsRestoreDeletions) return keys.withIndex().associate { it.value to latest[it.index]?.readTombstoneVersion() }
    val retained = getBatch("meta", keyBytes.map { restoreDeletionKey(modelId, it) })
    val legacy = if (keepUpdateHistoryIndex) probeKeys(listOf("hdk:$modelId"), keyBytes.map {
        IndexedDbKeyProbe(it, keyPrefixUpperBound(it))
    }) else null
    return buildMap {
        for ((index, key) in keys.withIndex()) {
            val legacyVersion = if (legacy?.get(index) == true) readLegacyRestoreDeletion(modelId, keyBytes[index]) else null
            put(key, maxRestoreDeletion(latest[index], retained[index], legacyVersion))
        }
    }
}

private suspend fun IndexedDbByteStore.readLegacyRestoreDeletion(modelId: UInt, key: ByteArray): ULong? =
    firstRowOfSize("hdk:$modelId", key.size + ULong.SIZE_BYTES, startKey = key, endKey = keyPrefixUpperBound(key))
        ?.let { (row, value) ->
            if (!value.isHardDeleteTombstone()) throw StorageException("Invalid retained IndexedDB hard-delete entry")
            row.readTrailingInvertedVersion()
        }

private fun maxRestoreDeletion(latest: ByteArray?, retained: ByteArray?, legacy: ULong?): ULong? {
    val latestVersion = latest?.readTombstoneVersion()
    val retainedVersion = retained?.readTombstoneVersion()
    return maxOf(latestVersion ?: 0uL, retainedVersion ?: 0uL, legacy ?: 0uL)
        .takeIf { latestVersion != null || retainedVersion != null || legacy != null }
}
