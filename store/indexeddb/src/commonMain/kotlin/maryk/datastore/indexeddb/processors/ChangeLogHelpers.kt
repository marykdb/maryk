package maryk.datastore.indexeddb.processors

import maryk.core.properties.types.Bytes
import maryk.core.models.IsRootDataModel
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.types.Key
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.changes.decodeStoredChange
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.datastore.indexeddb.IndexedDbRecordMeta
import maryk.datastore.indexeddb.IndexedDbSensitiveFieldSupport
import maryk.datastore.indexeddb.IndexedDbByteStore
import maryk.datastore.indexeddb.IndexedDbWriteOperation
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.shared.rethrowIfFatal

internal fun VersionedChanges.checkCreationRevision(key: Key<*>, creationVersion: ULong) {
    if ((ObjectCreate in changes) != (version == creationVersion)) {
        throw StorageException("IndexedDB change kind conflicts with the retained lifetime for $key at version $version")
    }
}


internal fun <DM : IsRootDataModel> encodeVersionedChange(
    dataModel: DM,
    change: DataObjectVersionedChange<DM>,
): ByteArray {
    val requestContext = changeLogContext(dataModel)
    val cache = WriteCache()
    val byteLength = DataObjectVersionedChange.Serializer.calculateObjectProtoBufLength(change, cache, requestContext)
    val bytes = ByteArray(byteLength)
    var index = 0
    DataObjectVersionedChange.Serializer.writeObjectProtoBuf(change, cache, { bytes[index++] = it }, requestContext)
    return bytes
}

internal fun <DM : IsRootDataModel> decodeVersionedChange(
    dataModel: DM,
    bytes: ByteArray,
): DataObjectVersionedChange<DM> = decodeVersionedChange(bytes, changeLogContext(dataModel))

internal fun <DM : IsRootDataModel> decodeVersionedChange(
    bytes: ByteArray,
    requestContext: RequestContext,
): DataObjectVersionedChange<DM> {
    var index = 0
    @Suppress("UNCHECKED_CAST")
    return DataObjectVersionedChange.Serializer.readProtoBuf(bytes.size, { bytes[index++] }, requestContext)
        .toDataObject() as DataObjectVersionedChange<DM>
}

internal fun changeLogContext(dataModel: IsRootDataModel) =
    requireNotNull(DataObjectVersionedChange.Serializer.transformContext(requestContextFor(dataModel)))

/** Stored log rows represent exactly one revision of their key and version. */
internal fun <DM : IsRootDataModel> decodeStoredVersionedChange(
    dataModel: DM,
    bytes: ByteArray,
    keyBytes: ByteArray,
    version: ULong,
): DataObjectVersionedChange<DM> {
    val decoded = dataModel.decodeStoredChange(bytes, changeLogContext(dataModel))
    if (!decoded.key.bytes.contentEquals(keyBytes) || decoded.changes.singleOrNull()?.version != version) {
        throw StorageException("Stored IndexedDB history payload does not match its record key and version")
    }
    return decoded
}

internal fun requestContextFor(dataModel: IsRootDataModel): RequestContext =
    RequestContext(
        DefinitionsContext(
            mutableMapOf(dataModel.Meta.name to DataModelReference(dataModel))
        ),
        dataModel = dataModel,
    )

internal fun MutableList<IndexedDbWriteOperation>.put(
    storeName: String,
    key: ByteArray,
    value: ByteArray,
) {
    add(IndexedDbWriteOperation.Put(storeName, key, value))
}

internal fun MutableList<IndexedDbWriteOperation>.delete(
    storeName: String,
    key: ByteArray,
) {
    add(IndexedDbWriteOperation.Delete(storeName, key))
}

internal class ChangeHistoryEncodingException(message: String, cause: Throwable) : IllegalStateException(message, cause)

internal suspend fun <DM : IsRootDataModel> MutableList<IndexedDbWriteOperation>.addChangeLog(
    dataModel: DM,
    modelId: UInt,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    changeStoreName: String,
    keyBytes: ByteArray,
    version: ULong,
    changes: List<IsChange>,
    retainWatermark: Boolean = false,
    allowCreationSnapshotFallback: Boolean = false,
): ByteArray? {
    if (changes.isEmpty() && !retainWatermark) return null

    val encoded = encodeChangeLogPayload(dataModel, modelId, sensitiveFields, keyBytes, version, changes, allowCreationSnapshotFallback)
    put(
        storeName = changeStoreName,
        key = createChangeLogRowKey(keyBytes, version),
        value = encoded,
    )
    return encoded
}
internal suspend fun <DM : IsRootDataModel> encodeChangeLogPayload(
    dataModel: DM,
    modelId: UInt,
    sensitiveFields: IndexedDbSensitiveFieldSupport,
    keyBytes: ByteArray,
    version: ULong,
    changes: List<IsChange>,
    allowCreationSnapshotFallback: Boolean = false,
): ByteArray {
    val versionedChange = DataObjectVersionedChange(
        key = dataModel.key(keyBytes),
        changes = listOf(
            VersionedChanges(
                version = version,
                changes = changes,
            )
        )
    )

    val plainEncoded = try {
        encodeVersionedChange(dataModel, versionedChange)
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        if (!allowCreationSnapshotFallback) {
            throw ChangeHistoryEncodingException(
                "Cannot serialize IndexedDB change history for ${dataModel.Meta.name} at version $version",
                e,
            )
        }
        unserializableChangeLogMarker
    }
    return if (plainEncoded.isUnserializableChangeLogMarker()) {
        plainEncoded
    } else {
        sensitiveFields.encryptChangeLogPayload(modelId, keyBytes, version, plainEncoded)
    }

}

internal fun MutableList<IndexedDbWriteOperation>.addHistoricSnapshot(
    storeName: String,
    keyBytes: ByteArray,
    version: ULong,
    meta: IndexedDbRecordMeta,
    rows: List<Pair<ByteArray, ByteArray>>,
) {
    put(storeName, createHistoricSnapshotRowKey(keyBytes, version), encodeHistoricSnapshot(meta, rows))
}

internal fun MutableList<IndexedDbWriteOperation>.addHistoricIndexRows(
    storeName: String,
    cleanupStoreName: String,
    keyBytes: ByteArray,
    indexRows: List<ByteArray>,
    version: ULong,
    active: Boolean,
) {
    val value = byteArrayOf(if (active) 1 else 0)
    for (row in indexRows) {
        val historicRowKey = createHistoricVersionedRowKey(row, version)
        put(storeName, historicRowKey, value)
        put(cleanupStoreName, createHistoricCleanupRowKey(keyBytes, historicRowKey), historicRowKey)
    }
}

internal fun MutableList<IndexedDbWriteOperation>.addHistoricUniqueRows(
    storeName: String,
    cleanupStoreName: String,
    uniqueRows: List<IndexedDbUniqueRow>,
    version: ULong,
    active: Boolean,
) {
    for (row in uniqueRows) {
        for (uniqueKey in row.existingKeys) {
            val historicRowKey = createHistoricVersionedRowKey(uniqueKey, version)
            put(storeName, historicRowKey, if (active) row.keyBytes else byteArrayOf())
            put(cleanupStoreName, createHistoricCleanupRowKey(row.keyBytes, historicRowKey), historicRowKey)
        }
    }
}

/** Remove the record's claims, retaining a release only where a surviving older claim needs one. */
internal suspend fun MutableList<IndexedDbWriteOperation>.eraseHistoricUniqueRows(
    byteStore: IndexedDbByteStore,
    storeName: String,
    cleanupStoreName: String,
    recordKey: ByteArray,
) {
    val affectedValues = mutableSetOf<Bytes>()
    for ((cleanupKey, rowKey) in byteStore.historicCleanupRowsForKey(cleanupStoreName, recordKey)) {
        delete(cleanupStoreName, cleanupKey)
        if (rowKey.size > ULong.SIZE_BYTES) {
            affectedValues += Bytes(rowKey.copyOfRange(0, rowKey.size - ULong.SIZE_BYTES))
        }
    }

    for (value in affectedValues) {
        val uniqueKey = value.bytes
        // Reversed revisions scan oldest first. A same-revision transfer stores a single
        // claim, so an erased claim must still close any preceding owner's interval.
        var hasOwner = false
        byteStore.scanInBatches(
            storeName,
            startKey = createHistoricVersionedRowKey(uniqueKey, ULong.MAX_VALUE),
            endKey = createHistoricVersionedRowKey(uniqueKey, 0uL),
            reverse = true,
            targetLimit = UInt.MAX_VALUE,
        ) { rowKey, owner ->
            if (rowKey.size == uniqueKey.size + ULong.SIZE_BYTES) {
                val erasedClaim = owner.contentEquals(recordKey)
                if (erasedClaim || owner.isEmpty()) {
                    if (!hasOwner) {
                        delete(storeName, rowKey)
                    } else if (erasedClaim) {
                        put(storeName, rowKey, byteArrayOf())
                    }
                    hasOwner = false
                } else if (owner.size == recordKey.size) {
                    hasOwner = true
                }
            }
            true
        }
    }
}
