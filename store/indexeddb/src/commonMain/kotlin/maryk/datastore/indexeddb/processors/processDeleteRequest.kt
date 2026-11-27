package maryk.datastore.indexeddb.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.requests.delete
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.properties.exceptions.InvalidValueException
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbRecordMeta
import maryk.datastore.indexeddb.IndexedDbTransactionMode
import maryk.datastore.indexeddb.IndexedDbWriteOperation
import maryk.datastore.indexeddb.createObjectRowKeyPrefix
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.indexeddb.getBatch
import maryk.datastore.indexeddb.tableQualifierFromRowKey
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.updates.Update
import maryk.lib.extensions.compare.matchesRangePart
import kotlin.uuid.Uuid

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processDeleteRequest(
    version: HLC,
    storeAction: DeleteStoreAction<DM>,
    ignoreIfVersionNotNewer: Boolean = false,
) {
    val request = storeAction.request
    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val indexStoreName = "i:$modelId"
    val uniqueStoreName = "u:$modelId"
    val changeStoreName = "c:$modelId"
    val updateHistoryStoreName = "uh:$modelId"
    val hardDeleteStoreName = "hd:$modelId"
    val hardDeleteHistoryStoreName = "hdk:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val historicIndexStoreName = "hi:$modelId"
    val historicUniqueStoreName = "hu:$modelId"
    val historicIndexCleanupStoreName = "hik:$modelId"
    val historicUniqueCleanupStoreName = "huk:$modelId"
    val statuses = ArrayList<IsDeleteResponseStatus<DM>>(request.keys.size.coerceAtLeast(4))
    val writeStoreNames = modelWriteStoreNames(
        keyStoreName = keyStoreName,
        tableStoreName = tableStoreName,
        indexStoreName = indexStoreName,
        uniqueStoreName = uniqueStoreName,
        changeStoreName = changeStoreName,
        updateHistoryStoreName = updateHistoryStoreName,
        historicTableStoreName = historicTableStoreName,
        historicIndexStoreName = historicIndexStoreName,
        historicUniqueStoreName = historicUniqueStoreName,
        historicIndexCleanupStoreName = historicIndexCleanupStoreName,
        historicUniqueCleanupStoreName = historicUniqueCleanupStoreName,
    )

    for (key in request.keys) {
        byteStore.transaction(writeStoreNames, IndexedDbTransactionMode.READWRITE) { byteStore ->
            val tombstoneVersion = byteStore.get(hardDeleteStoreName, key.bytes)?.readTombstoneVersion()
            val currentMeta = byteStore.get(keyStoreName, key.bytes)?.let(::decodeRecordMeta)
            checkRecordDirectory(key.bytes, currentMeta != null, { hasPrimaryRecordRows(byteStore, modelId, key.bytes) }) {
                statuses += ServerFail(it)
                return@transaction
            }
            if (request.lastVersion != null && currentMeta == null) {
                statuses += DoesNotExist(key)
                return@transaction
            }
            request.lastVersion?.let { expectedVersion ->
                if (currentMeta?.lastVersion != expectedVersion) {
                    statuses += ValidationFail(InvalidValueException(null, "Expected version $expectedVersion, found ${currentMeta?.lastVersion}"))
                    return@transaction
                }
            }
            if (ignoreIfVersionNotNewer) {
                val lastAppliedVersion = currentMeta?.lastVersion ?: tombstoneVersion
                if (lastAppliedVersion != null && version.timestamp <= lastAppliedVersion) {
                    statuses += DeleteSuccess(lastAppliedVersion)
                    return@transaction
                }
                if (currentMeta == null && request.hardDelete) {
                    val operations = mutableListOf<IndexedDbWriteOperation>()
                    operations.put(hardDeleteStoreName, key.bytes, version.timestamp.toBigEndianBytes())
                    if (keepUpdateHistoryIndex) {
                        operations.put(updateHistoryStoreName, createUpdateHistoryRowKey(version.timestamp, key.bytes), byteArrayOf(1))
                        operations.put(hardDeleteHistoryStoreName, createHardDeleteHistoryRowKey(key.bytes, version.timestamp), byteArrayOf(1))
                    }
                    commitIndexedDbUpdate(
                        operations,
                        Update.Deletion(request.dataModel, key, version.timestamp, true),
                    )
                    statuses += DeleteSuccess(version.timestamp)
                    return@transaction
                }
            }
            if (currentMeta == null) {
                statuses += DoesNotExist(key)
                return@transaction
            }

            val oldTableRows = if (!request.hardDelete) {
                scanTableRows(tableStoreName, key.bytes)
            } else {
                emptyList()
            }
            val oldIndexRows = collectCurrentIndexRows(request.dataModel, key.bytes)
            val oldUniqueRows = collectCurrentUniqueRows(
                request.dataModel,
                modelId,
                tableStoreName,
                uniqueStoreName,
                key.bytes,
                byteStore,
            )
            val operations = mutableListOf<IndexedDbWriteOperation>()
            for (indexRow in oldIndexRows) {
                operations.delete(indexStoreName, indexRow)
            }
            for (row in oldUniqueRows) {
                for (candidateKey in row.candidateKeys) {
                    if (byteStore.get(uniqueStoreName, candidateKey)?.contentEquals(row.keyBytes) == true) {
                        operations.delete(uniqueStoreName, candidateKey)
                    }
                }
            }

            if (request.hardDelete) {
                operations.put("meta", updateHistoryErasureRevisionKey(modelId), Uuid.random().toByteArray())
                operations.delete("meta", updateHistoryLifetimeKey(modelId, key.bytes))
                deleteIncrementingMapWatermarks(byteStore, operations, modelId, key.bytes)
                operations.put(hardDeleteStoreName, key.bytes, version.timestamp.toBigEndianBytes())
                operations.delete(keyStoreName, key.bytes)
                for ((rowKey, _) in scanTableRows(tableStoreName, key.bytes)) {
                    operations.delete(tableStoreName, rowKey)
                }
                val revisionRowSize = createObjectRowKeyPrefix(key.bytes).size + ULong.SIZE_BYTES
                val erasedRevisions = if (keepUpdateHistoryIndex) mutableSetOf<ULong>() else null
                if (keepAllVersions) {
                    for ((rowKey, _) in byteStore.scanObjectScopedRows(historicTableStoreName, key.bytes)) {
                        operations.delete(historicTableStoreName, rowKey)
                        if (rowKey.size == revisionRowSize) {
                            erasedRevisions?.add(ULong.MAX_VALUE - rowKey.readTrailingVersion())
                        }
                    }
                    for ((cleanupRowKey, historicRowKey) in byteStore.historicCleanupRowsForKey(historicIndexCleanupStoreName, key.bytes)) {
                        val ownerOffset = historicRowKey.size - ULong.SIZE_BYTES - key.size
                        if (ownerOffset > 0 && historicRowKey.matchesRangePart(ownerOffset, key.bytes)) {
                            operations.delete(historicIndexStoreName, historicRowKey)
                        }
                        operations.delete(historicIndexCleanupStoreName, cleanupRowKey)
                    }
                    val uniqueCleanupRows = byteStore.historicCleanupRowsForKey(historicUniqueCleanupStoreName, key.bytes)
                    val owners = byteStore.getBatch(historicUniqueStoreName, uniqueCleanupRows.map { it.second })
                    for ((index, row) in uniqueCleanupRows.withIndex()) {
                        val (cleanupRowKey, historicRowKey) = row
                        // A different record can claim the same unique value at exactly this revision.
                        val owner = owners[index]
                        if (owner != null && (owner.contentEquals(key.bytes) || owner.isEmpty() &&
                            byteStore.ownsHistoricUniqueRelease(historicUniqueStoreName, historicRowKey, key.bytes))) {
                            operations.delete(historicUniqueStoreName, historicRowKey)
                        }
                        operations.delete(historicUniqueCleanupStoreName, cleanupRowKey)
                    }
                }
                for ((rowKey, _) in byteStore.scanObjectScopedRows(changeStoreName, key.bytes)) {
                    operations.delete(changeStoreName, rowKey)
                    if (rowKey.size == revisionRowSize) {
                        erasedRevisions?.add(rowKey.readTrailingVersion())
                    }
                }
                if (erasedRevisions != null) {
                    for (erasedVersion in erasedRevisions) {
                        operations.delete(updateHistoryStoreName, createUpdateHistoryRowKey(erasedVersion, key.bytes))
                    }
                    operations.put(updateHistoryStoreName, createUpdateHistoryRowKey(version.timestamp, key.bytes), byteArrayOf(1))
                    operations.put(hardDeleteHistoryStoreName, createHardDeleteHistoryRowKey(key.bytes, version.timestamp), byteArrayOf(1))
                }
            } else {
                operations.put(
                    keyStoreName,
                    key.bytes,
                    encodeCurrentSnapshot(
                        IndexedDbRecordMeta(currentMeta.firstVersion, version.timestamp, true),
                        oldTableRows.map { (rowKey, rowValue) -> tableQualifierFromRowKey(rowKey, key.bytes) to rowValue },
                    )
                )
                if (keepAllVersions) {
                    operations.addHistoricSnapshot(
                        historicTableStoreName,
                        key.bytes,
                        version.timestamp,
                        IndexedDbRecordMeta(currentMeta.firstVersion, version.timestamp, true),
                        oldTableRows.map { (rowKey, rowValue) -> tableQualifierFromRowKey(rowKey, key.bytes) to rowValue },
                    )
                    operations.addHistoricIndexRows(historicIndexStoreName, historicIndexCleanupStoreName, key.bytes, oldIndexRows, version.timestamp, active = true)
                    operations.addHistoricUniqueRows(historicUniqueStoreName, historicUniqueCleanupStoreName, oldUniqueRows, version.timestamp, active = true)
                }
                val changePayload = operations.addChangeLog(
                    dataModel = request.dataModel,
                    modelId = modelId,
                    sensitiveFields = sensitiveFields,
                    changeStoreName = changeStoreName,
                    keyBytes = key.bytes,
                    version = version.timestamp,
                    changes = listOf(ObjectSoftDeleteChange(true))
                )
                if (keepUpdateHistoryIndex && changePayload != null) {
                    operations.put(updateHistoryStoreName, createUpdateHistoryRowKey(version.timestamp, key.bytes), changePayload)
                }
            }

            val update = Update.Deletion(request.dataModel, key, version.timestamp, request.hardDelete)
            commitIndexedDbUpdate(operations, update)
            statuses += DeleteSuccess(version.timestamp)
        }
    }

    storeAction.response.complete(
        DeleteResponse(
            dataModel = request.dataModel,
            statuses = statuses
        )
    )
}
