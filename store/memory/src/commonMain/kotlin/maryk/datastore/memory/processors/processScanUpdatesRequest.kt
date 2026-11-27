package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.memory.IsStoreFetcher
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.memory.records.DataStore
import maryk.datastore.memory.records.firstHistoryIndexAtOrBefore
import maryk.datastore.shared.HardDeleteScanWindow
import maryk.datastore.shared.canUseUpdateHistoryIndex
import maryk.datastore.shared.includesHardDeletesInTableWindow
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.sortChronologicalUpdates
import maryk.datastore.shared.stampMembershipRemovals
import maryk.datastore.shared.updates.appendOrderedOpeningSnapshots

internal typealias ScanUpdatesStoreAction<DM> = StoreAction<DM, ScanUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyScanUpdatesStoreAction = ScanUpdatesStoreAction<IsRootDataModel>

/** Processes a ScanUpdatesRequest in a [storeAction] into a dataStore from [dataStoreFetcher] */
internal fun <DM : IsRootDataModel> processScanUpdatesRequest(
    storeAction: ScanUpdatesStoreAction<DM>,
    dataStoreFetcher: IsStoreFetcher<DM>
) {
    val scanRequest = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && scanRequest.orderedKeys != null

    val cutoff = scanRequest.toVersion?.let(::HLC)
    val recordFetcher = createStoreRecordFetcher(dataStoreFetcher, cutoff)

    val dataStore = dataStoreFetcher.invoke(scanRequest.dataModel)
    scanRequest.checkMaxVersions(dataStore.keepAllVersions)

    if (scanRequest.canUseUpdateHistoryIndex() && dataStore.keepUpdateHistoryIndex) {
        processScanUpdatesByUpdateHistory(storeAction, dataStoreFetcher, dataStore, recordFetcher)
        return
    }

    val projection = scanRequest.select?.let { ScanProjection(scanRequest.dataModel, it) }
    val expectedSize = scanRequest.limit.coerceIn(4u, 256u).toInt()
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)

    var lastResponseVersion = 0uL
    var orderedViewRows: List<ValuesWithMetaData<DM>>? = null
    val matchingVersions = if (!reconcileOpening && dataStore.keepUpdateHistoryIndex && scanRequest.includesHardDeletesInTableWindow()) {
        mutableMapOf<Key<DM>, ULong>()
    } else null

    var sortingKeys: MutableList<ByteArray>? = null

    var insertionIndex = -1

    val dataFetchType = processScan(
        scanRequest = scanRequest,
        dataStore = dataStore,
        recordFetcher = recordFetcher,
        scanSetup = {
            (it as? IndexScan)?.let { _ ->
                sortingKeys = ArrayList(expectedSize)
            }
        },
        allowTableScanOverride = true
    ) { record, sortingKey ->
        val historyRecords = dataStore.getRecordHistoryByKey(record.key.bytes, cutoff)
        insertionIndex++

        matchingKeys.add(record.key)

        // Add sorting index
        sortingKey?.let {
            sortingKeys?.add(it)
        }

        val rowVersion = (cutoff?.let(record::historicalVersionAt) ?: record.lastVersion).timestamp
        matchingVersions?.set(record.key, rowVersion)
        lastResponseVersion = maxOf(lastResponseVersion, rowVersion)
        if (scanRequest.orderedKeysSet?.contains(record.key) == false) return@processScan true
        if (reconcileOpening) {
            for (version in dataStore.deletionsBetweenLifetimes(historyRecords, scanRequest.fromVersion, null)) {
                updates += RemovalUpdate(record.key, version, HardDelete)
            }
        } else {
            updates.appendRetainedUpdates(scanRequest, dataStore, historyRecords, insertionIndex, sortingKey, projection)
        }
        true
    }

    var primaryViewKeys: List<Key<DM>> = matchingKeys
    if (dataFetchType is FetchByTableScan && matchingVersions != null) {
        if (scanRequest.orderedKeys != null) primaryViewKeys = matchingKeys.toList()
        val range = scanRequest.dataModel.createScanRange(null, scanRequest.startKey?.bytes, scanRequest.includeStart)
        val window = HardDeleteScanWindow(matchingKeys, range, dataFetchType.direction, scanRequest.limit.toInt())
        val history = dataStore.updateHistory
        val start = scanRequest.toVersion?.let(history::firstHistoryIndexAtOrBefore) ?: 0
        for (index in start until history.size) {
            val entry = history[index]
            if (entry.version < scanRequest.fromVersion) break
            if (!entry.isHardDelete) continue
            if (dataStore.getByKeyAtVersion(entry.keyBytes, HLC(entry.version)) != null) continue
            window.offer(Key(entry.keyBytes), entry.version)
        }
        val mergedVersion = window.mergeInto(updates, matchingVersions)
        lastResponseVersion = if (scanRequest.orderedKeys != null) maxOf(lastResponseVersion, mergedVersion) else mergedVersion
    }
    lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)

    scanRequest.orderedKeys?.let { orderedKeys ->
        // Remove values which should or should not be there from passed orderedKeys
        // This so the requester is up to date with any in between filtered values
        val matchingKeysSet = matchingKeys.toHashSet()
        val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let

        val reportedDeletes = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }
        orderedKeys.subtract(matchingKeysSet).let { removedKeys ->
            for (removedKey in removedKeys) {
                if (removedKey in reportedDeletes) continue
                val record = recordFetcher(scanRequest.dataModel, removedKey)
                val hardDelete = if (record == null) dataStore.retainedHardDelete(removedKey, scanRequest.fromVersion, scanRequest.toVersion)
                    else null
                val softDelete = if (scanRequest.filterSoftDeleted) {
                    record?.softDeletionRevision(scanRequest.fromVersion, scanRequest.toVersion)
                } else null
                val deletion = hardDelete ?: softDelete
                if (deletion != null) lastResponseVersion = maxOf(lastResponseVersion, deletion)
                updates += RemovalUpdate(
                    key = removedKey,
                    version = deletion ?: lastResponseVersion,
                    reason = when {
                        hardDelete != null -> HardDelete
                        softDelete != null -> SoftDelete
                        else -> NotInRange
                    }
                )
            }
        }

        val snapshots = ArrayList<ValuesWithMetaData<DM>>(primaryViewKeys.size)
        for (key in primaryViewKeys) {
            @Suppress("UNCHECKED_CAST")
            val record = recordFetcher(scanRequest.dataModel, key) as DataRecord<DM>? ?: continue
            val row = scanRequest.dataModel.recordToValueWithMeta(
                scanRequest.select,
                scanRequest.toVersion?.let(::HLC),
                record,
                projection?.qualifiers(record.values.size),
            ) ?: continue
            snapshots.add(row)
        }
        if (snapshots.size != primaryViewKeys.size) throw StorageException("Ordered scan lost a selected primary row")
        if (reconcileOpening) {
            updates.appendOrderedOpeningSnapshots(orderedKeys, snapshots, lastResponseVersion)
        } else {
            orderedViewRows = snapshots
            for (index in matchingKeys.indices) {
                val row = snapshots[index]
                if (row.key !in orderedKeysSet) updates += row.toAdditionUpdate(lastResponseVersion, index)
            }
        }
    }

    if (scanRequest.orderedKeys != null) updates.stampMembershipRemovals(lastResponseVersion)
    updates.sortChronologicalUpdates()
    updates.add(0, OrderedKeysUpdate(
        version = lastResponseVersion,
        keys = matchingKeys,
        sortingKeys = sortingKeys?.map { Bytes(it) },
    ))
    storeAction.response.complete(
        UpdatesResponse(
            dataModel = scanRequest.dataModel,
            updates = updates,
            orderedView = orderedViewRows?.let { InitialValuesUpdate(lastResponseVersion, it) },
            dataFetchType = dataFetchType,
        )
    )
}

private fun <DM : IsRootDataModel> processScanUpdatesByUpdateHistory(
    storeAction: ScanUpdatesStoreAction<DM>,
    dataStoreFetcher: IsStoreFetcher<DM>,
    dataStore: DataStore<DM>,
    recordFetcher: (IsRootDataModel, Key<*>) -> DataRecord<*>?
) {
    val scanRequest = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && scanRequest.orderedKeys != null
    val projection = scanRequest.select?.let { ScanProjection(scanRequest.dataModel, it) }
    val expectedSize = scanRequest.limit.coerceIn(4u, 256u).toInt()
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val matchingVersions = mutableMapOf<Key<DM>, ULong>()
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val seenKeys = HashSet<Key<DM>>(expectedSize * 2)
    val scanRange = scanRequest.dataModel.createScanRange(scanRequest.where, scanRequest.startKey?.bytes, scanRequest.includeStart)
    val toVersion = scanRequest.toVersion ?: ULong.MAX_VALUE

    var lastResponseVersion = 0uL
    var orderedViewRows: List<ValuesWithMetaData<DM>>? = null

    for (entry in dataStore.updateHistory) {
        if (entry.version > toVersion) continue
        val key = Key<DM>(entry.keyBytes)
        if (!seenKeys.add(key)) continue

        @Suppress("UNCHECKED_CAST")
        val record = recordFetcher(scanRequest.dataModel, key) as DataRecord<DM>?
        if (record == null) {
            if (reconcileOpening) continue
            val keyBytes = key.bytes
            val preDeleteVersion = entry.version.takeIf { it > 0uL }?.let { HLC(it - 1uL) }
            val shouldEmitHardDelete = if (entry.isHardDelete &&
                !scanRange.keyBeforeStart(keyBytes, 0) &&
                scanRange.keyWithinRanges(keyBytes, 0) &&
                scanRange.matchesPartials(keyBytes) &&
                entry.version >= scanRequest.fromVersion
            ) {
                when {
                    scanRequest.where == null -> true
                    preDeleteVersion == null -> false
                    else -> {
                        val preDeleteRecordFetcher = createStoreRecordFetcher(dataStoreFetcher, preDeleteVersion)
                        @Suppress("UNCHECKED_CAST")
                        val preDeleteRecord = preDeleteRecordFetcher(scanRequest.dataModel, key) as DataRecord<DM>?
                        preDeleteRecord != null && shouldProcessRecord(preDeleteRecord, scanRequest, scanRange, preDeleteRecordFetcher)
                    }
                }
            } else {
                false
            }

            if (shouldEmitHardDelete) {
                updates += RemovalUpdate(
                    key = key,
                    version = entry.version,
                    reason = HardDelete
                )
                lastResponseVersion = maxOf(lastResponseVersion, entry.version)
            }
            continue
        }
        if (!shouldProcessRecord(record, scanRequest, scanRange, recordFetcher)) continue

        matchingKeys += key
        matchingVersions[key] = record.lastVersion.timestamp
        lastResponseVersion = maxOf(lastResponseVersion, record.lastVersion.timestamp)

        if (reconcileOpening && key in scanRequest.orderedKeysSet.orEmpty()) {
            for (version in dataStore.deletionsBetweenLifetimes(dataStore.getRecordHistoryByKey(key.bytes, null), scanRequest.fromVersion, null)) {
                updates += RemovalUpdate(key, version, HardDelete)
            }
        } else if (!reconcileOpening && scanRequest.orderedKeysSet?.contains(key) != false) {
            // An announcement-only subscription starts with the current lifetime. Explicit
            // catch-up and finite replay also need the retained creations and intervening deletes.
            val replayHistory = !storeAction.isFlowSnapshotRead || scanRequest.orderedKeys != null
            if (replayHistory && dataStore.hasArchivedLifetime(key)) {
                updates.appendRetainedUpdates(scanRequest, dataStore, dataStore.getRecordHistoryByKey(key.bytes, null),
                    matchingKeys.lastIndex, null, projection)
            } else {
                scanRequest.dataModel.recordToObjectChanges(
                    scanRequest.select, scanRequest.fromVersion, scanRequest.toVersion, scanRequest.maxVersions,
                    null, record, dataStore.keepAllVersions, projection?.qualifiers(record.values.size),
                )?.changes?.forEach { change ->
                    updates.appendRecordUpdate(scanRequest, dataStore, record, change, matchingKeys.lastIndex, projection)
                }
            }
        }

        if (matchingKeys.size.toUInt() >= scanRequest.limit) break
    }

    lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)

    scanRequest.orderedKeys?.let { orderedKeys ->
        val matchingKeysSet = matchingKeys.toHashSet()
        val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let
        val reportedDeletes = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }

        orderedKeys.subtract(matchingKeysSet).forEach { removedKey ->
            if (removedKey in reportedDeletes) return@forEach
            @Suppress("UNCHECKED_CAST")
            val record = recordFetcher(scanRequest.dataModel, removedKey) as DataRecord<DM>?
            val hardDelete = if (record == null) dataStore.retainedHardDelete(removedKey, scanRequest.fromVersion, scanRequest.toVersion)
                else null
            val softDelete = if (scanRequest.filterSoftDeleted) {
                record?.softDeletionRevision(scanRequest.fromVersion, scanRequest.toVersion)
            } else null
            val deletion = hardDelete ?: softDelete
            if (deletion != null) lastResponseVersion = maxOf(lastResponseVersion, deletion)
            updates += RemovalUpdate(
                key = removedKey,
                version = deletion ?: lastResponseVersion,
                reason = when {
                    hardDelete != null -> HardDelete
                    softDelete != null -> SoftDelete
                    else -> NotInRange
                }
            )
        }

        val snapshots = ArrayList<ValuesWithMetaData<DM>>(matchingKeys.size)
        for (key in matchingKeys) {
            @Suppress("UNCHECKED_CAST")
            val record = recordFetcher(scanRequest.dataModel, key) as DataRecord<DM>? ?: continue
            val row = scanRequest.dataModel.recordToValueWithMeta(
                scanRequest.select,
                scanRequest.toVersion?.let(::HLC),
                record,
                projection?.qualifiers(record.values.size),
            ) ?: continue
            snapshots.add(row)
        }
        if (snapshots.size != matchingKeys.size) throw StorageException("Ordered scan lost a selected primary row")
        if (reconcileOpening) {
            updates.appendOrderedOpeningSnapshots(orderedKeys, snapshots, lastResponseVersion)
        } else {
            orderedViewRows = snapshots
            snapshots.forEachIndexed { index, row ->
                if (row.key !in orderedKeysSet) updates += row.toAdditionUpdate(lastResponseVersion, index)
            }
        }
    }

    if (scanRequest.orderedKeys != null) updates.stampMembershipRemovals(lastResponseVersion)
    updates.sortChronologicalUpdates()
    updates.add(0, OrderedKeysUpdate(
        version = lastResponseVersion,
        keys = matchingKeys,
        sortingKeys = matchingKeys.map { Bytes(matchingVersions.getValue(it).toByteArray()) },
    ))
    storeAction.response.complete(
        UpdatesResponse(
            dataModel = scanRequest.dataModel,
            updates = updates,
            orderedView = orderedViewRows?.let { InitialValuesUpdate(lastResponseVersion, it) },
            dataFetchType = FetchByUpdateHistoryIndex(),
        )
    )
}


private fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendRetainedUpdates(
    scanRequest: ScanUpdatesRequest<DM>, dataStore: DataStore<DM>, historyRecords: List<DataRecord<DM>>,
    insertionIndex: Int, sortingKey: ByteArray?, projection: ScanProjection<DM>?,
) {
    for (version in dataStore.deletionsBetweenLifetimes(historyRecords, scanRequest.fromVersion, scanRequest.toVersion)) {
        this += RemovalUpdate(historyRecords.last().key, version, HardDelete)
    }

    scanRequest.dataModel.recordHistoryToVersionedChanges(
        select = scanRequest.select,
        fromVersion = scanRequest.fromVersion,
        toVersion = scanRequest.toVersion,
        maxVersions = scanRequest.maxVersions,
        sortingKey = sortingKey,
        historyRecords = historyRecords,
        keepAllVersions = dataStore.keepAllVersions,
        projectedQualifiers = projection?.qualifiers(historyRecords.last().values.size),
    ).forEach { (record, change) ->
        appendRecordUpdate(scanRequest, dataStore, record, change, insertionIndex, projection)
    }
}

private fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendRecordUpdate(
    request: ScanUpdatesRequest<DM>, store: DataStore<DM>, record: DataRecord<DM>, change: VersionedChanges,
    index: Int, projection: ScanProjection<DM>?,
) {
    if (ObjectCreate in change.changes) {
        val row = request.dataModel.recordToValueWithMeta(
            request.select, record.creationSnapshotReadVersion(change.version, store.keepAllVersions, request.select == null),
            record, projection?.qualifiers(record.values.size),
        ) ?: return
        add(AdditionUpdate(record.key, change.version, row.firstVersion, index, row.isDeleted, row.values))
    } else {
        add(ChangeUpdate(record.key, change.version, index, change.changes))
    }
}

/** Current readers are equivalent only while the committed cells still describe this full creation. */
private fun DataRecord<*>.creationSnapshotReadVersion(version: ULong, keepAllVersions: Boolean, fullRead: Boolean): HLC? {
    if (!keepAllVersions) return null
    if (fullRead && values.size >= 32 && firstVersion.timestamp == version && lastVersion.timestamp <= version &&
        currentVersion().timestamp == version &&
        values.none { it is DataRecordHistoricValues<*> && it.toAdd != null }
    ) return null
    return HLC(version)
}
