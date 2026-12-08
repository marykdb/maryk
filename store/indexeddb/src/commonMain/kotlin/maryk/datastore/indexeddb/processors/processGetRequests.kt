package maryk.datastore.indexeddb.processors

import maryk.core.aggregations.Aggregator
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.indexeddb.getBatch
import maryk.datastore.indexeddb.IndexedDbBatchReadStore
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbPreparedHistoryPage
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.updates.buildPointUpdates
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.datastore.shared.RequestRecordCache

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processGetRequest(
    storeAction: GetStoreAction<DM>,
    prefetchedSnapshots: List<ByteArray?>? = null,
    preparedSnapshots: MutableMap<Int, DecodedIndexedDbSnapshot>? = null,
): Boolean {
    val request = storeAction.request
    request.checkToVersion(keepAllVersions)

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val aggregator = request.aggregations?.let(::Aggregator)
    val values = ArrayList<ValuesWithMetaData<DM>>(request.keys.size.coerceAtLeast(4))
    // Referenced filters fetch other records outside the co-read native snapshot.
    val hasPrefetchedSnapshots = prefetchedSnapshots != null || preparedSnapshots != null
    var usedOnlyPrefetchedSnapshots = hasPrefetchedSnapshots && request.where?.hasReferencedQualifier() != true

    // Filter and project the same record version instead of fetching it twice.
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, request.aggregations)
    // Only co-read native heads prove a shared view. Legacy row fallbacks and
    // filters retain their original paths, including schema validation.
    var records = if (hasPrefetchedSnapshots && request.where == null) {
        if (request.toVersion == null && request.aggregations == null && request.select == null) {
            RequestRecordCache.create(request.keys, maxValueNodes = 16_384)
        } else RequestRecordCache.create(request.keys)
    } else null
    for (keys in request.keys.asSequence().chunked(256)) {
        var selectedRows = preparedSnapshots
        val snapshots = prefetchedSnapshots ?: if (preparedSnapshots == null && request.toVersion == null && keys.size > 1) {
            val batchStore = byteStore
            if (readSelect != null && isNarrowSnapshotSelection(request.dataModel, readSelect) && batchStore is IndexedDbBatchReadStore) {
                batchStore.mapBatchValues(keyStoreName, keys.map { it.bytes }) { index, bytes ->
                    if (bytes != null && bytes.size >= PREPARED_SNAPSHOT_MIN_BYTES) {
                        val selected = prepareNarrowSnapshot(request.dataModel, bytes, readSelect)
                        if (selected == null) bytes else {
                            val rows = selectedRows ?: HashMap<Int, DecodedIndexedDbSnapshot>().also { selectedRows = it }
                            rows[index] = selected
                            null
                        }
                    } else bytes
                }
            } else batchStore.getBatch(keyStoreName, keys.map { it.bytes })
        } else null
        for ((keyIndex, key) in keys.withIndex()) {
            val toVersion = request.toVersion
            val prepared = selectedRows?.remove(keyIndex)
            val record = (if (records?.contains(key) == true) records.get(key) else (if (toVersion != null) {
                readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, key.bytes, toVersion, readSelect)
            } else {
                if (prepared != null) {
                    val snapshot = prepared
                    decodeCurrentSnapshotRecord(request.dataModel, key.bytes, snapshot, readSelect) { qualifier, value ->
                        sensitiveFields.decryptValueIfNeeded(modelId, key.bytes, qualifier, value)
                    } ?: run {
                        usedOnlyPrefetchedSnapshots = false
                        records = null
                        readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, key.bytes, readSelect)
                    }
                } else if (snapshots != null) {
                    val snapshot = snapshots[keyIndex] ?: continue
                    decodeCurrentSnapshotRecord(request.dataModel, key.bytes, snapshot, readSelect) { qualifier, value ->
                        sensitiveFields.decryptValueIfNeeded(modelId, key.bytes, qualifier, value)
                    } ?: run {
                        usedOnlyPrefetchedSnapshots = false
                        records = null
                        readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, key.bytes, readSelect)
                    }
                } else {
                    readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, key.bytes, readSelect)
                        ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, key.bytes, readSelect)
                }
            }).also { records?.put(key, it) })
                ?: continue
            if (request.filterSoftDeleted && record.isDeleted) continue
            if (!valuesMatchFilter(record.values, request.where, request.toVersion)) continue

            val selectedRecord = if (readSelect == request.select) record
                else record.copy(values = record.values.filterWithSelect(request.select))
            values += selectedRecord
            aggregator?.aggregate { reference -> record.values[reference] }

        }
    }

    storeAction.response.complete(
        ValuesResponse(
            dataModel = request.dataModel,
            values = values,
            aggregations = aggregator?.toResponse(),
            dataFetchType = FetchByKey,
        )
    )
    return usedOnlyPrefetchedSnapshots
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processGetChangesRequest(
    storeAction: GetChangesStoreAction<DM>,
    firstPage: IndexedDbPreparedHistoryPage? = null,
) {
    val request = storeAction.request
    request.checkToVersion(keepAllVersions)
    if (!keepAllVersions && request.maxVersions > 1u) {
        throw RequestException("Cannot use maxVersions > 1 on a table which has keepAllVersions set to false")
    }

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val changes = mutableListOf<DataObjectVersionedChange<DM>>()
    // History comes from the change log. Without a filter, the anchor only
    // supplies revisions and deletion state. Creation still reads its exact snapshot.
    val anchorSelect = if (keepAllVersions && request.where == null) request.dataModel.graph { emptyList() } else null

    for (key in request.keys) {
        val toVersion = request.toVersion
        val keyBytes = key.bytes
        val record = (if (toVersion != null) {
            if (firstPage == null) {
                readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, anchorSelect)
            } else {
                val (row, snapshot) = firstPage.anchor ?: continue
                if (row.size != createHistoricSnapshotRowKey(keyBytes, toVersion).size) {
                    // This neighbor can precede a canonical snapshot.
                    readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, anchorSelect)
                } else {
                    checkSnapshotRevision(row, snapshot)
                    decodeHistoricRecord(request.dataModel, keyBytes, snapshot, anchorSelect) { qualifier, value ->
                        sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
                    }
                }
            }
        } else {
            readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, keyBytes, anchorSelect)
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, "t:$modelId", keyBytes, anchorSelect)
        }) ?: continue
        if (request.filterSoftDeleted && record.isDeleted) continue
        if (!valuesMatchFilter(record.values, request.where, toVersion)) continue

        val versionedChanges = readChangeLog(
            dataModel = request.dataModel,
            record = record,
            fromVersion = request.fromVersion,
            toVersion = request.toVersion,
            maxVersions = request.maxVersions,
            select = request.select,
            firstPage = firstPage,
        )

        if (versionedChanges.isEmpty() && !storeAction.isFlowSnapshotRead) continue

        changes += DataObjectVersionedChange(
            key = key,
            changes = versionedChanges,
        )
    }

    storeAction.response.complete(
        ChangesResponse(
            dataModel = request.dataModel,
            changes = changes,
            dataFetchType = FetchByKey,
        )
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processGetUpdatesRequest(
    storeAction: GetUpdatesStoreAction<DM>,
) {
    val request = storeAction.request
    request.checkToVersion(keepAllVersions)
    if (!keepAllVersions && request.maxVersions > 1u) {
        throw RequestException("Cannot use maxVersions > 1 on a table which has keepAllVersions set to false")
    }

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val updates = mutableListOf<IsUpdateResponse<DM>>()
    val viewRows = ArrayList<ValuesWithMetaData<DM>>(request.keys.size)
    val keys = mutableListOf<Key<DM>>()
    var highestVersion = 0uL
    val includeHardDeletes = request.where == null && request.fromVersion > 0uL

    for (key in request.keys.distinct()) {
        val toVersion = request.toVersion
        val record = if (toVersion != null) {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, key.bytes, toVersion, null)
        } else {
            readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, key.bytes, null)
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, key.bytes, null)
        }
        if (includeHardDeletes && (record == null || record.firstVersion > request.fromVersion)) {
            val deletedAt = findHardDeleteVersion(modelId, key.bytes, request.fromVersion, toVersion)
            if (deletedAt != null) {
                updates += RemovalUpdate(key, deletedAt, HardDelete)
                highestVersion = maxOf(highestVersion, deletedAt)
            }
        }
        if (record == null) continue
        if (request.filterSoftDeleted && record.isDeleted) continue
        if (!valuesMatchFilter(record.values, request.where, request.toVersion)) continue

        keys += key
        highestVersion = maxOf(highestVersion, record.lastVersion)
        viewRows += record.copy(values = record.values.filterWithSelect(request.select))
        if (storeAction.isFlowSnapshotRead) continue

        val versionedChanges = readChangeLog(
            dataModel = request.dataModel,
            record = record,
            fromVersion = request.fromVersion,
            toVersion = request.toVersion,
            maxVersions = request.maxVersions,
            preserveCreationValues = true,
            select = request.select,
        )

        for (versionedChange in versionedChanges) {
            if (versionedChange.changes.any { it is ObjectCreate }) {
                updates += creationUpdate(request.dataModel, historicTableStoreName, record, versionedChange, keys.lastIndex, request.select)
            } else {
                updates += ChangeUpdate(
                    key = key,
                    version = versionedChange.version,
                    index = keys.lastIndex,
                    changes = versionedChange.changes,
                )
            }
        }
    }

    storeAction.response.complete(
        request.buildPointUpdates(viewRows, updates, highestVersion, liveOpening = storeAction.isFlowSnapshotRead)
    )
}


/** Both point and scan update responses must describe the row at the creation event's revision. */
internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.creationUpdate(
    model: DM,
    historicTableStoreName: String,
    record: ValuesWithMetaData<DM>,
    change: VersionedChanges,
    insertionIndex: Int,
    select: RootPropRefGraph<DM>?,
): AdditionUpdate<DM> {
    val snapshot = if (record.lastVersion == change.version) {
        record
    } else if (keepAllVersions) {
        readHistoricRecordDecrypted(byteStore, model, historicTableStoreName, record.key.bytes, change.version, select)
            ?.takeIf { it.lastVersion == change.version }
    } else null
    return AdditionUpdate(
        key = record.key,
        version = change.version,
        firstVersion = snapshot?.firstVersion ?: change.version,
        insertionIndex = insertionIndex,
        isDeleted = snapshot?.isDeleted ?: (change.changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted == true),
        values = snapshot?.values?.filterWithSelect(select) ?: model.fromReplicationChanges(null, normalizeReplicationChanges(change.changes)),
    )
}
