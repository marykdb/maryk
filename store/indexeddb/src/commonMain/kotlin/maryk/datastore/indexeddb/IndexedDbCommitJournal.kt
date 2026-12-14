package maryk.datastore.indexeddb

import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.exceptions.StorageException
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexDelete
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.IsChange
import maryk.datastore.indexeddb.processors.decodeStoredVersionedChange
import maryk.datastore.indexeddb.processors.decodeCurrentSnapshotRecord
import maryk.datastore.indexeddb.processors.encodeVersionedChange
import maryk.datastore.indexeddb.processors.isUnserializableChangeLogMarker
import maryk.datastore.indexeddb.processors.toBigEndianBytes
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.VersionedChanges
import maryk.datastore.shared.updates.Update
import maryk.lib.bytes.combineToByteArray

internal const val CommitJournalStoreName = "__maryk_commit_journal"
internal const val CommitConsumerStoreName = "__maryk_commit_consumers"
internal val CommitClockMetadataKey = "commit-clock".encodeToByteArray()
internal val CommitJournalFloorMetadataKey = "commit-journal-floor".encodeToByteArray()
internal const val JournalPollIntervalMillis = 250L
internal const val JournalConsumerTimeoutMillis = 120_000uL
internal var indexedDbMaxRetainedJournalEntries = 4096
internal var indexedDbJournalPollingPausedForTests = false
private const val CommitJournalKeySize = ULong.SIZE_BYTES + UInt.SIZE_BYTES
internal val CommitJournalStartCursor = ByteArray(CommitJournalKeySize)

internal data class JournalConsumer(
    val heartbeatMillis: ULong,
    val cursor: ByteArray?,
)

internal fun encodeJournalConsumer(heartbeatMillis: ULong, cursor: ByteArray?): ByteArray =
    heartbeatMillis.toBigEndianBytes() + (cursor ?: byteArrayOf())

internal fun decodeJournalConsumer(bytes: ByteArray): JournalConsumer {
    require(bytes.size == ULong.SIZE_BYTES || bytes.size == ULong.SIZE_BYTES + CommitJournalKeySize) {
        "Invalid IndexedDB journal consumer"
    }
    return JournalConsumer(
        heartbeatMillis = bytes.readBigEndianULong(),
        cursor = bytes.copyOfRange(ULong.SIZE_BYTES, bytes.size).takeUnless { it.isEmpty() },
    )
}

internal suspend fun encodeChangeJournalPayload(
    dataModel: IsRootDataModel,
    modelId: UInt,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    key: ByteArray,
    version: ULong,
    changePayload: ByteArray?,
    changes: List<IsChange>,
): ByteArray {
    val ordinaryPayload = when {
        changePayload == null -> sensitiveFields.encryptChangeLogPayload(
            modelId,
            key,
            version,
            encodeVersionedChange(
                dataModel,
                DataObjectVersionedChange(
                    key = dataModel.key(key),
                    changes = listOf(VersionedChanges(version, emptyList())),
                ),
            ),
        )
        changePayload.isUnserializableChangeLogMarker() -> null
        else -> changePayload
    }
    if (ordinaryPayload == null) return byteArrayOf(UnavailableChangePayload)

    // Keep length prefixes and data separate until the final journal allocation.
    val parts = mutableListOf<ByteArray>()
    fun addBytes(bytes: ByteArray) {
        parts += bytes.size.toUInt().toBigEndianBytes()
        parts += bytes
    }
    parts += byteArrayOf(ReplayableChangePayload)
    addBytes(ordinaryPayload)
    val indexCount = changes.sumOf { if (it is IndexChange) it.changes.size else 0 }
    parts += indexCount.toUInt().toBigEndianBytes()
    for (group in changes) {
        if (group !is IndexChange) continue
        for (change in group.changes) {
            parts += byteArrayOf(if (change is IndexUpdate) 1 else 2)
            addBytes(change.index.bytes)
            when (change) {
                is IndexUpdate -> {
                    addBytes(change.indexKey.bytes)
                    val previous = change.previousIndexKey
                    if (previous == null) parts += UInt.MAX_VALUE.toBigEndianBytes() else addBytes(previous.bytes)
                }
                is IndexDelete -> addBytes(change.indexKey.bytes)
            }
        }
    }
    return combineToByteArray(*parts.toTypedArray())
}

private suspend fun decodeChangeJournalPayload(
    dataModel: IsRootDataModel,
    modelId: UInt,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    key: ByteArray,
    version: ULong,
    payload: ByteArray,
    start: Int,
): List<IsChange> {
    var offset = start + 1
    fun readSize(): UInt {
        if (payload.size - offset < UInt.SIZE_BYTES) throw StorageException("Truncated IndexedDB journal change payload")
        return payload.readBigEndianUInt(offset).also { offset += UInt.SIZE_BYTES }
    }
    fun readBytes(size: UInt = readSize()): ByteArray {
        if (size > (payload.size - offset).toUInt()) throw StorageException("Invalid IndexedDB journal change payload length")
        return payload.copyOfRange(offset, offset + size.toInt()).also { offset += size.toInt() }
    }
    when (payload.getOrNull(start)) {
        ReplayableChangePayload -> Unit
        UnavailableChangePayload -> throw StorageException(
            "IndexedDB committed changes could not be serialized for cross-context replay; " +
                "resubscribe to obtain a fresh snapshot"
        )
        else -> throw StorageException("Invalid IndexedDB journal change payload type")
    }
    val ordinary = readBytes()
    val changes = decodeStoredVersionedChange(
        dataModel,
        sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, key, version, ordinary),
        key,
        version,
    ).changes.single().changes.toMutableList()
    val indexUpdates = buildList {
        val count = readSize()
        if (count > ((payload.size - offset) / (1 + 2 * UInt.SIZE_BYTES)).toUInt()) {
            throw StorageException("Invalid IndexedDB journal index change count")
        }
        repeat(count.toInt()) {
            if (offset == payload.size) throw StorageException("Truncated IndexedDB journal index change")
            val type = payload[offset++]
            val index = Bytes(readBytes())
            when (type.toInt()) {
                1 -> {
                    val indexKey = Bytes(readBytes())
                    val previousSize = readSize()
                    val previous = if (previousSize == UInt.MAX_VALUE) null else {
                        Bytes(readBytes(previousSize))
                    }
                    add(IndexUpdate(index, indexKey, previous))
                }
                2 -> add(IndexDelete(index, Bytes(readBytes())))
                else -> throw StorageException("Unknown IndexedDB journal index update type $type")
            }
        }
    }
    if (offset != payload.size) throw StorageException("Extra bytes in IndexedDB journal change payload")
    if (indexUpdates.isNotEmpty()) changes += IndexChange(indexUpdates)
    return changes
}

private const val AdditionJournalEntry: Byte = 1
private const val ChangeJournalEntry: Byte = 2
private const val SoftDeleteJournalEntry: Byte = 3
private const val HardDeleteJournalEntry: Byte = 4
private const val UnavailableChangePayload: Byte = 0
private const val ReplayableChangePayload: Byte = 1

internal fun createCommitJournalKey(version: ULong, sequence: UInt): ByteArray =
    version.toBigEndianBytes() + sequence.toBigEndianBytes()

internal fun encodeCommitJournalEntry(
    modelId: UInt,
    update: Update<out IsRootDataModel>,
    payload: ByteArray?,
): ByteArray {
    val type: Byte
    when (update) {
        is Update.Addition -> {
            if (payload == null || payload.size < JournalRecordMetaSize) {
                throw StorageException("Missing IndexedDB journal addition snapshot")
            }
            val snapshot = decodeRecordMeta(payload)
            if (snapshot.firstVersion != update.firstVersion || snapshot.lastVersion != update.version ||
                snapshot.isDeleted != update.isDeleted
            ) {
                throw StorageException("IndexedDB journal addition snapshot does not match its event metadata")
            }
            type = AdditionJournalEntry
        }
        is Update.Change -> {
            type = ChangeJournalEntry
        }
        is Update.Deletion -> {
            type = if (update.isHardDelete) HardDeleteJournalEntry else SoftDeleteJournalEntry
        }
    }
    return byteArrayOf(type) + modelId.toBigEndianBytes() + update.version.toBigEndianBytes() +
        update.key.bytes + (payload ?: byteArrayOf())
}

internal suspend fun migrateLegacyCommitJournalEntry(
    dataModelsById: Map<UInt, IsRootDataModel>,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    targetModelId: UInt,
    value: ByteArray,
): ByteArray? {
    require(value.size >= JournalHeaderSize) { "Invalid IndexedDB commit journal entry" }
    if (value[0] != ChangeJournalEntry) return null

    val modelId = value.readBigEndianUInt(1)
    if (modelId != targetModelId) return null
    val version = value.readBigEndianULong(1 + UInt.SIZE_BYTES)
    val dataModel = dataModelsById.getValue(modelId)
    val keyStart = JournalHeaderSize
    val keyEnd = keyStart + dataModel.Meta.keyByteSize
    require(value.size > keyEnd) { "Invalid IndexedDB change journal entry" }
    val key = value.copyOfRange(keyStart, keyEnd)
    val payloadOffset = keyEnd
    if (value[payloadOffset] == UnavailableChangePayload) return null
    require(value[payloadOffset] == ReplayableChangePayload && value.size >= payloadOffset + 1 + UInt.SIZE_BYTES) {
        "Invalid IndexedDB change journal payload"
    }

    val ordinarySizeOffset = payloadOffset + 1
    val ordinarySize = value.readBigEndianUInt(ordinarySizeOffset).toInt()
    val ordinaryOffset = ordinarySizeOffset + UInt.SIZE_BYTES
    val ordinaryEnd = ordinaryOffset + ordinarySize
    require(ordinaryEnd <= value.size) { "Invalid IndexedDB change journal payload size" }
    val ordinary = value.copyOfRange(ordinaryOffset, ordinaryEnd)
    if (sensitiveFields.isEncryptedChangeLogPayload(ordinary)) return null

    val encrypted = sensitiveFields.encryptChangeLogPayload(modelId, key, version, ordinary)
    return value.copyOfRange(0, ordinarySizeOffset) +
        encrypted.size.toUInt().toBigEndianBytes() +
        encrypted +
        value.copyOfRange(ordinaryEnd, value.size)
}

internal suspend fun decodeCommitJournalEntry(
    dataModelsById: Map<UInt, IsRootDataModel>,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    key: ByteArray,
    value: ByteArray,
): Update<out IsRootDataModel>? {
    if (key.size != CommitJournalKeySize || value.size < JournalHeaderSize) {
        throw StorageException("Invalid IndexedDB commit journal identity or header")
    }
    val version = value.readBigEndianULong(1 + UInt.SIZE_BYTES)
    if (version > key.readBigEndianULong()) {
        throw StorageException("IndexedDB journal event version exceeds its committed clock")
    }
    val type = value[0]
    val modelId = value.readBigEndianUInt(1)
    val dataModel = dataModelsById[modelId] ?: return null
    val keyEnd = JournalHeaderSize + dataModel.Meta.keyByteSize
    if (value.size < keyEnd) throw StorageException("Invalid IndexedDB commit journal record key")
    val objectKey = dataModel.key(value.copyOfRange(JournalHeaderSize, keyEnd))
    return when (type) {
        AdditionJournalEntry -> {
            val snapshot = requireNotNull(
                decodeCurrentSnapshotRecord(
                    dataModel,
                    objectKey.bytes,
                    value.copyOfRange(keyEnd, value.size),
                    select = null,
                    allowEmptyDeletedSnapshot = true,
                    decryptValue = { qualifier, encoded ->
                        sensitiveFields.decryptValueIfNeeded(modelId, objectKey.bytes, qualifier, encoded)
                    },
                )
            ) { "Invalid IndexedDB addition journal snapshot" }
            if (snapshot.firstVersion > version || snapshot.lastVersion != version) {
                throw StorageException("IndexedDB journal addition snapshot does not match its event version")
            }
            Update.Addition(dataModel, objectKey, version, snapshot.values, snapshot.isDeleted, snapshot.firstVersion)
        }
        ChangeJournalEntry -> Update.Change(
            dataModel,
            objectKey,
            version,
            decodeChangeJournalPayload(dataModel, modelId, sensitiveFields, objectKey.bytes, version, value, keyEnd),
        )
        SoftDeleteJournalEntry, HardDeleteJournalEntry -> {
            if (value.size != keyEnd) throw StorageException("Extra bytes in IndexedDB journal deletion")
            Update.Deletion(dataModel, objectKey, version, type == HardDeleteJournalEntry)
        }
        else -> throw StorageException("Unknown IndexedDB commit journal entry type $type")
    }
}

internal fun ByteArray.readBigEndianULong(offset: Int = 0): ULong {
    var value = 0uL
    repeat(ULong.SIZE_BYTES) { index ->
        value = (value shl Byte.SIZE_BITS) or this[offset + index].toUByte().toULong()
    }
    return value
}

private fun UInt.toBigEndianBytes(): ByteArray = ByteArray(UInt.SIZE_BYTES) { index ->
    (this shr ((UInt.SIZE_BYTES - 1 - index) * Byte.SIZE_BITS)).toByte()
}

private fun ByteArray.readBigEndianUInt(offset: Int): UInt {
    var value = 0u
    repeat(UInt.SIZE_BYTES) { index ->
        value = (value shl Byte.SIZE_BITS) or this[offset + index].toUByte().toUInt()
    }
    return value
}

private const val JournalHeaderSize = 1 + UInt.SIZE_BYTES + ULong.SIZE_BYTES
private const val JournalRecordMetaSize = 2 * ULong.SIZE_BYTES + 1
