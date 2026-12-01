package maryk.datastore.indexeddb

import maryk.core.exceptions.StorageException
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
    val latest = get("hd:$modelId", key)?.readTombstoneVersion()
    if (!retainsRestoreDeletions) return latest
    val retained = get("meta", restoreDeletionKey(modelId, key))?.readTombstoneVersion()
    val legacy = if (keepUpdateHistoryIndex) {
        firstRowOfSize("hdk:$modelId", key.size + ULong.SIZE_BYTES, startKey = key, endKey = keyPrefixUpperBound(key))
            ?.let { (row, value) ->
                if (!value.isHardDeleteTombstone()) throw StorageException("Invalid retained IndexedDB hard-delete entry")
                row.readTrailingInvertedVersion()
            }
    } else null
    return maxOf(latest ?: 0uL, retained ?: 0uL, legacy ?: 0uL).takeIf { latest != null || retained != null || legacy != null }
}
