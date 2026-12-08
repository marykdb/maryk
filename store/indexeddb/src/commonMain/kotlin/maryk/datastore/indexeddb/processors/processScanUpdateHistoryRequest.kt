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
import maryk.datastore.indexeddb.getBatch
import maryk.datastore.indexeddb.getPair
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.indexeddb.scanKeyPages
import maryk.datastore.indexeddb.TransactionRevisionKey
import maryk.datastore.shared.UpdateHistoryIndexRows
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Excluded
import maryk.datastore.shared.UpdateHistoryIndexEligibility.HardDelete as EligibleHardDelete
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Record
import maryk.datastore.shared.UpdateHistoryPaging
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.shared.usesReferencedHistoryFilter

internal fun updateHistoryReplayRevisionKey(modelId: UInt) = "update-history-replay:$modelId".encodeToByteArray()

internal fun updateHistoryErasureRevisionKey(modelId: UInt) = "update-history-erasure:$modelId".encodeToByteArray()

internal fun updateHistoryLifetimeKey(modelId: UInt, key: ByteArray): ByteArray =
    "update-history-lifetime:$modelId:".encodeToByteArray() + key

internal class IndexedDbHistoryReadRevisions(
    val erasure: ByteArray?,
    val replay: ByteArray?,
    val transaction: ByteArray?,
)

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processScanUpdateHistoryRequest(
    storeAction: ScanUpdateHistoryStoreAction<DM>,
    openingRevisions: IndexedDbHistoryReadRevisions?,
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
    val changeLogStoreName = "c:$modelId"
    val historyStoreName = "uh:$modelId"
    val select = request.select
    val readSelect = request.dataModel.requiredReadSelection(select, request.where, null)
    suspend fun matchesHistoryFilter(record: ValuesWithMetaData<DM>, version: ULong): Boolean =
        (!request.filterSoftDeleted || !record.isDeleted) &&
            valuesMatchFilter(record.values, request.where, version)
    suspend fun readSnapshot(key: ByteArray, version: ULong): ValuesWithMetaData<DM>? =
        readHistoricRecordDecrypted(
            byteStore, request.dataModel, historicTableStoreName, key, version, readSelect, requireExactVersion = true,
        )

    val readIndex: UpdateHistoryIndexRows = { start, end, checkEligibility, visit ->
        byteStore.scanInBatches(
            historyStoreName, startKey = start, endKey = end, includeEnd = false, targetLimit = UInt.MAX_VALUE,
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
    val followsReferences = request.usesReferencedHistoryFilter()
    val revisions = openingRevisions ?: run {
        val revisionKeys = buildList {
            add(updateHistoryErasureRevisionKey(modelId))
            add(updateHistoryReplayRevisionKey(modelId))
            if (followsReferences) add(TransactionRevisionKey)
        }
        val values = byteStore.getBatch("meta", revisionKeys)
        IndexedDbHistoryReadRevisions(values[0], values[1], values.getOrNull(2))
    }
    val erasureRevision = revisions.erasure?.let(::Bytes)
    val replayRevision = revisions.replay?.let(::Bytes)
    val filterRevision = if (followsReferences) Bytes(revisions.transaction ?: byteArrayOf()) else null
    val verified = if (paging.requiresIndexVerification) {
        updateHistoryScanIntegrity.prepare(modelId, request, paging, erasureRevision, filterRevision, replayRevision, readIndex) {
            checkUpdateHistoryIndex(modelId, repair = false, scope = it)
        }
    } else null
    val readFence = if (verified == null) paging.readFence(erasureRevision, filterRevision, replayRevision) else null
    val updates = mutableListOf<IsUpdateResponse<DM>>()

    val batchReader = if (request.where == null) null else retainedHistoryBatchReader()
    class PendingLog(val key: ByteArray, val complete: suspend (ByteArray?) -> Boolean)
    val pendingLogs = mutableListOf<PendingLog>()
    val maxRetainedInputBytes = 256L * 1024
    var pendingInputBytes = 0L

    suspend fun flushRetainedLogs(): Boolean {
        if (pendingLogs.isEmpty()) return true
        val rows = pendingLogs.toList()
        pendingLogs.clear()
        pendingInputBytes = 0
        val retained = try {
            checkNotNull(batchReader).getBatchValues(changeLogStoreName, rows.map { it.key })
        } catch (failure: Throwable) {
            failure.rethrowIfFatal()
            // Preserve row ordering and error reporting on an abnormal native read.
            null
        }
        for ((index, row) in rows.withIndex()) {
            val value = if (retained == null) byteStore.get(changeLogStoreName, row.key) else retained[index]
            if (!row.complete(value)) return false
        }
        return true
    }

    suspend fun processEvent(rowKey: ByteArray, prefetchedValue: ByteArray?): Boolean {
        if (!rowKey.isUpdateHistoryRowKey(request.dataModel.Meta.keyByteSize)) return true
        val version = rowKey.readInvertedVersion()
        val toVersion = paging.toVersion
        if (version < request.fromVersion) return false
        if (toVersion != null && version > toVersion) return true

        val keyBytes = rowKey.copyOfRange(rowKey.size - request.dataModel.Meta.keyByteSize, rowKey.size)
        val key = request.dataModel.key(keyBytes)
        if (!paging.accepts(version, key)) return true
        val rowValue = prefetchedValue ?: byteStore.get(historyStoreName, rowKey)
            ?: throw StorageException("IndexedDB update-history event for $key disappeared at version $version")
        val hardDeleteMarker = rowValue.isHardDeleteTombstone()
        val payload = if (hardDeleteMarker) {
            if (!flushRetainedLogs()) return false
            // Hard delete erases the change log and snapshots of the deleted lifetime.
            val change = byteStore.get(changeLogStoreName, createChangeLogRowKey(keyBytes, version))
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
                return updates.size.toUInt() < paging.scanLimit
            }
            change
        } else rowValue

        if (payload.isUnserializableChangeLogMarker()) {
            if (!flushRetainedLogs()) return false
            val historicRecord = readSnapshot(keyBytes, version)
            if (historicRecord?.firstVersion != version || historicRecord.lastVersion != version) {
                throw RequestException(
                    "Cannot reconstruct IndexedDB update-history marker for ${request.dataModel.Meta.name} " +
                        "at version $version without an exact creation snapshot"
                )
            }

            if (!matchesHistoryFilter(historicRecord, version)) return true

            val selectedValues = if (readSelect === select) historicRecord.values else historicRecord.values.filterWithSelect(select)
            val changes = (listOf(ObjectCreate) + selectedValues.toChanges().toList()).mapNotNull { change ->
                if (select == null) change else change.filterWithSelect(select)
            }
            if (changes.isEmpty()) return true

            updates += AdditionUpdate(
                key = historicRecord.key,
                version = version,
                firstVersion = historicRecord.firstVersion,
                insertionIndex = updates.size,
                isDeleted = historicRecord.isDeleted,
                values = selectedValues,
            )
            return updates.size.toUInt() < paging.scanLimit
        }

        val decoded = decodeStoredVersionedChange(
            request.dataModel,
            sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, keyBytes, version, payload),
            keyBytes,
            version,
        )
        // A predicate can exclude the event before we need its retained log.
        val readTogether = !hardDeleteMarker && request.where == null
        val historicSnapshot: ValuesWithMetaData<DM>?
        val retainedChange: ByteArray?
        val snapshotRow = createHistoricSnapshotRowKey(keyBytes, version)
        suspend fun decodeExactSnapshot(bytes: ByteArray): ValuesWithMetaData<DM> {
            checkSnapshotRevision(snapshotRow, bytes)
            return decodeHistoricRecord(request.dataModel, keyBytes, bytes, readSelect) { qualifier, value ->
                sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
            }
        }
        var snapshotSize = 0
        if (readTogether) {
            val (snapshot, retained) = byteStore.getPair(
                historicTableStoreName, snapshotRow, changeLogStoreName, createChangeLogRowKey(keyBytes, version),
            )
            historicSnapshot = snapshot?.let { decodeExactSnapshot(it) }
            retainedChange = retained
        } else {
            historicSnapshot = if (batchReader != null && !hardDeleteMarker) {
                val snapshot = byteStore.get(historicTableStoreName, snapshotRow)
                snapshotSize = snapshot?.size ?: 0
                snapshot?.let { decodeExactSnapshot(it) }
            } else readSnapshot(keyBytes, version)
            retainedChange = null
        }
        val historicRecord = historicSnapshot
            ?: throw StorageException("IndexedDB update-history event for $key is missing its snapshot at version $version")
        if (!matchesHistoryFilter(historicRecord, version)) return true

        val versionedChanges = decoded.changes.firstOrNull() ?: return true
        versionedChanges.checkCreationRevision(key, historicRecord.firstVersion)
        suspend fun completeEvent(retained: ByteArray?): Boolean {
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
            if (filteredChanges.isEmpty() && (select != null || versionedChanges.changes.isNotEmpty())) return true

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
            return updates.size.toUInt() < paging.scanLimit
        }

        if (hardDeleteMarker) return completeEvent(null)
        if (readTogether) return completeEvent(retainedChange)
        val retainedKey = createChangeLogRowKey(keyBytes, version)
        if (batchReader == null) return completeEvent(byteStore.get(changeLogStoreName, retainedKey))
        val retainedInputBytes = snapshotSize.toLong() + payload.size
        // A wide row retains its single-event behavior. The estimate bounds
        // input retained by prepared events, including values needed by projection.
        if (pendingInputBytes + retainedInputBytes > maxRetainedInputBytes && !flushRetainedLogs()) return false
        if (retainedInputBytes > maxRetainedInputBytes) {
            return completeEvent(byteStore.get(changeLogStoreName, retainedKey))
        }
        pendingInputBytes += retainedInputBytes
        pendingLogs += PendingLog(retainedKey, ::completeEvent)
        return true

    }

    suspend fun processBufferedEvent(row: ByteArray, value: ByteArray?): Boolean {
        val keepScanning = try {
            processEvent(row, value)
        } catch (failure: Throwable) {
            failure.rethrowIfFatal()
            if (!flushRetainedLogs()) return false
            throw failure
        }
        // Never prepare more accepted rows than could fit before and including lookahead.
        val capacity = minOf(16u, paging.scanLimit - updates.size.toUInt()).toInt()
        return if (!keepScanning || pendingLogs.size >= capacity) {
            flushRetainedLogs() && keepScanning
        } else true
    }

    val point = request.historyKey.takeIf { verified == null }
    val continuation = paging.continuation
    val toVersion = paging.toVersion
    val startKey = continuation?.let { createUpdateHistoryRowKey(it.version, it.key.bytes) }
        ?: toVersion?.let { (ULong.MAX_VALUE - it).toBigEndianBytes() }
    // A single unfiltered result usually needs only its payload and one
    // lookahead. Filtered and wider pages reuse the bulk value reads.
    val reader = if (point != null && request.limit == 1u && request.where == null && select == null) {
        historyKeyReader()
    } else null
    if (point != null && continuation == null && toVersion != null && toVersion == request.fromVersion) {
        val row = createUpdateHistoryRowKey(toVersion, point.bytes)
        byteStore.get(historyStoreName, row)?.let { processEvent(row, it) }
    } else if (reader != null) {
        // Keep the authoritative index order for the cursor watermark and
        // avoid copying payloads for other keys.
        reader.scanKeyPages(historyStoreName, startKey, continuation == null, pageSize = 1024) { row ->
            processEvent(row, null)
        }
    } else {
        // Start with the page and one lookahead. Later batches fill the page
        // when the opening rows are excluded, for example by soft deletion.
        val firstBatchSize = if (verified == null && point == null && request.where == null && select == null) {
            paging.scanLimit
        } else UInt.MAX_VALUE
        byteStore.scanInBatches(
            storeName = historyStoreName,
            startKey = startKey,
            includeStart = continuation == null,
            targetLimit = UInt.MAX_VALUE,
            firstBatchSize = firstBatchSize,
            process = if (batchReader == null) ::processEvent else ::processBufferedEvent,
        )
    }

    flushRetainedLogs()
    if (verified != null) beforeUpdateHistoryPageVerification?.invoke()
    storeAction.response.complete(
        if (verified == null) paging.fencedResponse(updates, checkNotNull(readFence))
        else updateHistoryScanIntegrity.completePage(request, paging, verified, updates, erasureRevision, filterRevision, replayRevision, readIndex) {
            publishCursorProof(it)
        }
    )
}
