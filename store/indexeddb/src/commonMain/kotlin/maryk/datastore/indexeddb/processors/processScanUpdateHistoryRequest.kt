package maryk.datastore.indexeddb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.indexeddb.TransactionRevisionKey
import maryk.datastore.shared.UpdateHistoryIndexRows
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Excluded
import maryk.datastore.shared.UpdateHistoryIndexEligibility.HardDelete as EligibleHardDelete
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Record
import maryk.datastore.shared.UpdateHistoryPaging
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.shared.usesReferencedHistoryFilter

internal fun updateHistoryErasureRevisionKey(modelId: UInt) = "update-history-erasure:$modelId".encodeToByteArray()

internal fun updateHistoryLifetimeKey(modelId: UInt, key: ByteArray): ByteArray =
    "update-history-lifetime:$modelId:".encodeToByteArray() + key

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processScanUpdateHistoryRequest(
    storeAction: ScanUpdateHistoryStoreAction<DM>,
    publishCursorProof: (suspend () -> Unit) -> Unit,
) {
    val verification = storeAction.request as? VerifiedUpdateHistoryRequest<DM>
    val request = verification?.query ?: storeAction.request
    val paging = UpdateHistoryPaging(request, requiresIndexVerification = verification != null)
    if (!(keepAllVersions && keepUpdateHistoryIndex)) {
        throw RequestException("Update history queries require keepAllVersions and keepUpdateHistoryIndex")
    }

    val modelId = getDataModelId(request.dataModel)
    val historicTableStoreName = "ht:$modelId"
    val select = request.select
    val readSelect = request.dataModel.requiredReadSelection(select, request.where, null)
    suspend fun matchesHistoryFilter(record: ValuesWithMetaData<DM>, version: ULong): Boolean =
        (!request.filterSoftDeleted || !record.isDeleted) &&
            valuesMatchFilter(request.dataModel, record.values, request.where, version)
    suspend fun readSnapshot(key: ByteArray, version: ULong): ValuesWithMetaData<DM>? =
        readHistoricRecordDecrypted(
            byteStore, request.dataModel, historicTableStoreName, key, version, readSelect, requireExactVersion = true,
        )

    val readIndex: UpdateHistoryIndexRows = { start, end, checkEligibility, visit ->
        byteStore.scanInBatches(
            "uh:$modelId", startKey = start, endKey = end, includeEnd = false, targetLimit = UInt.MAX_VALUE,
        ) { row, payload ->
            val hardDeleteMarker = payload.isHardDeleteTombstone()
            var lifetime: ByteArray? = null
            val eligibility = if (checkEligibility?.invoke(row) == true) {
                val version = row.readInvertedVersion()
                val key = row.copyOfRange(ULong.SIZE_BYTES, row.size)
                val snapshot = readSnapshot(key, version)
                when {
                    snapshot != null && matchesHistoryFilter(snapshot, version) -> {
                        lifetime = byteStore.get("meta", updateHistoryLifetimeKey(modelId, key))
                        Record
                    }
                    snapshot != null -> Excluded
                    request.where == null && hardDeleteMarker -> EligibleHardDelete
                    else -> Excluded
                }
            } else Excluded
            visit(row, hardDeleteMarker, eligibility, lifetime)
            true
        }
    }
    val erasureRevision = byteStore.get("meta", updateHistoryErasureRevisionKey(modelId))?.let(::Bytes)
    val filterRevision = if (request.usesReferencedHistoryFilter()) {
        Bytes(byteStore.get("meta", TransactionRevisionKey) ?: byteArrayOf())
    } else null
    val verified = if (paging.requiresIndexVerification) {
        updateHistoryScanIntegrity.prepare(modelId, request, paging, erasureRevision, filterRevision, readIndex) {
            checkUpdateHistoryIndex(modelId, repair = false, scope = it)
        }
    } else null
    val readFence = if (verified == null) paging.readFence(erasureRevision, filterRevision) else null
    val updates = mutableListOf<IsUpdateResponse<DM>>()

    byteStore.scanInBatches(
        storeName = "uh:$modelId",
        startKey = paging.continuation?.let { createUpdateHistoryRowKey(it.version, it.key.bytes) }
            ?: paging.toVersion?.let { (ULong.MAX_VALUE - it).toBigEndianBytes() },
        includeStart = paging.continuation == null,
        targetLimit = UInt.MAX_VALUE,
    ) { rowKey, rowValue ->
        if (!rowKey.isUpdateHistoryRowKey(request.dataModel.Meta.keyByteSize)) return@scanInBatches true
        val version = rowKey.readInvertedVersion()
        val toVersion = paging.toVersion
        if (version < request.fromVersion) return@scanInBatches false
        if (toVersion != null && version > toVersion) return@scanInBatches true

        val keyBytes = rowKey.copyOfRange(rowKey.size - request.dataModel.Meta.keyByteSize, rowKey.size)
        val key = request.dataModel.key(keyBytes)
        if (!paging.accepts(version, key)) return@scanInBatches true
        val hardDeleteMarker = rowValue.isHardDeleteTombstone()
        val payload = if (hardDeleteMarker) {
            // Hard delete erases the change log and snapshots of the deleted lifetime.
            val change = byteStore.get("c:$modelId", createChangeLogRowKey(keyBytes, version))
            if (change == null) {
                val current = byteStore.get("k:$modelId", keyBytes)?.let(::decodeRecordMeta)
                val historic = byteStore.readHistoricSnapshotBytes(
                    historicTableStoreName, keyBytes, if (current == null) ULong.MAX_VALUE else version,
                )?.let(::decodeRecordMeta)
                if (current?.let { it.firstVersion <= version } == true || historic?.let { it.firstVersion <= version } == true) {
                    throw StorageException("Update-history deletion conflicts with a retained record at version $version")
                }
                if (request.where == null) {
                    if (current == null && historic == null) requireAbsentRecord(byteStore, modelId, keyBytes)
                    updates += RemovalUpdate(
                        key = key,
                        version = version,
                        reason = HardDelete,
                    )
                }
                return@scanInBatches updates.size.toUInt() < paging.scanLimit
            }
            change
        } else rowValue

        if (payload.isUnserializableChangeLogMarker()) {
            val historicRecord = readSnapshot(keyBytes, version)
            if (historicRecord?.firstVersion != version || historicRecord.lastVersion != version) {
                throw RequestException(
                    "Cannot reconstruct IndexedDB update-history marker for ${request.dataModel.Meta.name} " +
                        "at version $version without an exact creation snapshot"
                )
            }

            if (!matchesHistoryFilter(historicRecord, version)) return@scanInBatches true

            val selectedValues = if (readSelect === select) historicRecord.values else historicRecord.values.filterWithSelect(select)
            val changes = (listOf(ObjectCreate) + selectedValues.toChanges().toList()).mapNotNull { change ->
                if (select == null) change else change.filterWithSelect(select)
            }
            if (changes.isEmpty()) return@scanInBatches true

            updates += AdditionUpdate(
                key = historicRecord.key,
                version = version,
                firstVersion = historicRecord.firstVersion,
                insertionIndex = updates.size,
                isDeleted = historicRecord.isDeleted,
                values = selectedValues,
            )
            return@scanInBatches updates.size.toUInt() < paging.scanLimit
        }

        val decoded = decodeStoredVersionedChange(
            request.dataModel,
            sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, keyBytes, version, payload),
            keyBytes,
            version,
        )
        val historicRecord = readSnapshot(decoded.key.bytes, version)
            ?: throw StorageException("IndexedDB update-history event for $key is missing its snapshot at version $version")
        if (!matchesHistoryFilter(historicRecord, version)) return@scanInBatches true

        val versionedChanges = decoded.changes.firstOrNull() ?: return@scanInBatches true
        versionedChanges.checkCreationRevision(key, historicRecord.firstVersion)
        val retained = if (hardDeleteMarker) null else byteStore.get("c:$modelId", createChangeLogRowKey(keyBytes, version))
        if (retained == null) {
            if (historicRecord.firstVersion != version) {
                validateHistoryPayloadAgainstSnapshots(byteStore, modelId, keyBytes, version, payload)
            }
        } else if (!(retained.isUnserializableChangeLogMarker() && historicRecord.firstVersion == version) &&
            !sameHistoryPayload(modelId, keyBytes, version, payload, retained)
        ) {
            throw StorageException("IndexedDB update-history payload conflicts with the change log for $key at version $version")
        }
        val filteredChanges = if (select == null) versionedChanges.changes else {
            versionedChanges.changes.projectHistoryChanges(select, version) { boundary, exact ->
                if (exact) {
                    if (readSelect === select) historicRecord
                    else historicRecord.copy(values = historicRecord.values.filterWithSelect(select))
                } else {
                    readHistoricRecordDecrypted(
                        byteStore, request.dataModel, historicTableStoreName, keyBytes, boundary, select,
                    )
                }
            }
        }
        if (filteredChanges.isEmpty() && (select != null || versionedChanges.changes.isNotEmpty())) return@scanInBatches true

        if (filteredChanges.any { it is ObjectCreate }) {
            val selectedValues = if (readSelect === select) historicRecord.values else historicRecord.values.filterWithSelect(select)
            updates += AdditionUpdate(
                key = decoded.key,
                version = versionedChanges.version,
                firstVersion = historicRecord.firstVersion,
                insertionIndex = updates.size,
                isDeleted = historicRecord.isDeleted,
                values = selectedValues,
            )
        } else {
            updates += ChangeUpdate(
                key = decoded.key,
                version = versionedChanges.version,
                index = updates.size,
                changes = filteredChanges,
            )
        }
        updates.size.toUInt() < paging.scanLimit
    }

    if (verified != null) beforeUpdateHistoryPageVerification?.invoke()
    storeAction.response.complete(
        if (verified == null) paging.fencedResponse(updates, checkNotNull(readFence))
        else updateHistoryScanIntegrity.completePage(request, paging, verified, updates, erasureRevision, filterRevision, readIndex) {
            publishCursorProof(it)
        }
    )
}
