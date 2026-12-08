package maryk.datastore.indexeddb.processors

import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.add
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbHistoryLogEvidence
import maryk.datastore.indexeddb.IndexedDbRecordMeta
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.indexeddb.firstRowOfSize
import maryk.datastore.indexeddb.scanTableRanges
import maryk.datastore.shared.canUseUpdateHistoryIndex
import maryk.datastore.shared.includesHardDeletesInTableWindow
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.appendOrderedOpeningSnapshots
import maryk.datastore.shared.updates.finishOrderedScanUpdates
import maryk.datastore.shared.updates.orderedDeparture
import maryk.datastore.shared.orderToScanType
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.datastore.shared.ascendingIndexStartKey
import maryk.datastore.shared.indexScanWindow

internal var hardDeleteHistoryRowReadObserver: (suspend (ByteArray) -> Unit)? = null

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processScanUpdatesRequest(
    storeAction: ScanUpdatesStoreAction<DM>,
) {
    val request = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && request.orderedKeys != null
    request.checkToVersion(keepAllVersions)
    if (!keepAllVersions && request.maxVersions > 1u) {
        throw RequestException("Cannot use maxVersions > 1 on a table which has keepAllVersions set to false")
    }

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val indexStoreName = "i:$modelId"
    val historicIndexStoreName = "hi:$modelId"
    val keyScanRange = request.dataModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart)
    val indexKeyScanRange = if (request.startKey == null) {
        keyScanRange
    } else {
        request.dataModel.createScanRange(request.where, null, request.includeStart)
    }
    val scanType = request.dataModel.orderToScanType(request.order, keyScanRange.equalPairs)
    if (!request.filterSoftDeleted && scanType is IndexScan) {
        throw RequestException("Scans including soft-deleted records require primary-key ordering; secondary-index ordering is not supported")
    }

    val includeHardDeletes = !reconcileOpening && keepUpdateHistoryIndex &&
        request.includesHardDeletesInTableWindow() &&
        scanType !is IndexScan
    val usesUpdateHistoryIndex = request.canUseUpdateHistoryIndex() && keepUpdateHistoryIndex
    val scanRows = when {
        usesUpdateHistoryIndex -> collectUpdateHistoryScanUpdateRows(
            request = request,
            keyStoreName = keyStoreName,
            tableStoreName = tableStoreName,
            keyScanRange = keyScanRange,
        )
        scanType is IndexScan -> collectIndexScanUpdateRows(
            request = request,
            keyStoreName = keyStoreName,
            tableStoreName = tableStoreName,
            indexStoreName = indexStoreName,
            historicTableStoreName = historicTableStoreName,
            historicIndexStoreName = historicIndexStoreName,
            keyScanRange = indexKeyScanRange,
            indexScan = scanType,
            limit = request.limit,
        )
        else -> collectTableScanUpdateRows(
            request = request,
            keyStoreName = keyStoreName,
            tableStoreName = tableStoreName,
            historicTableStoreName = historicTableStoreName,
            keyScanRange = keyScanRange,
            tableScan = scanType as? TableScan ?: TableScan(ASC),
            limit = request.limit,
        )
    }
    val hardDeletes = if (includeHardDeletes) {
        collectHardDeleteScanUpdates(
            request = request,
            modelId = modelId,
            keyScanRange = keyScanRange,
            direction = (scanType as? TableScan)?.direction ?: ASC,
        )
    } else {
        emptyList()
    }
    val selectedScanRows = selectScanUpdateCandidates(scanRows, hardDeletes, request.limit)

    val rows = selectedScanRows.rows
    val checkpointRows = if (request.orderedKeys != null) scanRows.rows else rows
    var highestVersion = request.responseCheckpoint(
        maxOf(
            checkpointRows.maxOfOrNull { it.lastVersion } ?: 0uL,
            selectedScanRows.hardDeletes.maxOfOrNull { it.version } ?: 0uL,
        ),
    )
    val updates = mutableListOf<IsUpdateResponse<DM>>()
    val matchingKeys = rows.map { it.key }
    val replaceChangedRows = !keepAllVersions && !storeAction.isFlowSnapshotRead &&
        request.fromVersion > 0uL && request.orderedKeys != null
    val prepareShortHistory = keepAllVersions && keepUpdateHistoryIndex && request.toVersion == null &&
        request.maxVersions == 1u && !reconcileOpening
    var historyWindow = emptyList<IndexedDbHistoryLogEvidence?>()
    var historyStart = -4
    rows.forEachIndexed { index, record ->
        if (reconcileOpening) return@forEachIndexed
        if (request.orderedKeysSet?.contains(record.key) == false) return@forEachIndexed
        // A limited or projected delta may omit fields or the row's latest revision.
        // The ordered finite response can replace a cached row with this scan's snapshot.
        if (replaceChangedRows && record.lastVersion >= request.fromVersion) return@forEachIndexed
        if (prepareShortHistory && index >= historyStart + 4) {
            historyStart = index
            val window = rows.subList(index, minOf(index + 4, rows.size))
            historyWindow = shortHistoryLogWindows(modelId, request.fromVersion, window.map { it.key.bytes }).orEmpty()
        }
        val versionedChanges = readChangeLog(
            dataModel = request.dataModel,
            record = record,
            fromVersion = request.fromVersion,
            toVersion = request.toVersion,
            maxVersions = request.maxVersions,
            preserveCreationValues = true,
            select = request.select,
            shortLog = historyWindow.getOrNull(index - historyStart),
        )
        for (versionedChange in versionedChanges) {
            if (versionedChange.changes.any { it is ObjectCreate }) {
                updates += creationUpdate(request.dataModel, historicTableStoreName, record, versionedChange, index, request.select)
            } else {
                updates += ChangeUpdate(
                    key = record.key,
                    version = versionedChange.version,
                    index = index,
                    changes = versionedChange.changes,
                )
            }
        }
    }
    updates += selectedScanRows.hardDeletes
    request.orderedKeys?.let { orderedKeys ->
        val matchingSet = matchingKeys.toSet()
        val orderedSet = request.orderedKeysSet ?: return@let
        val hardDeletedKeys = selectedScanRows.hardDeletes.mapTo(HashSet()) { it.key }
        for (removedKey in orderedKeys.subtract(matchingSet)) {
            if (removedKey in hardDeletedKeys) continue
            val toVersion = request.toVersion
            val snapshot = if (toVersion == null) byteStore.get(keyStoreName, removedKey.bytes)
                else byteStore.readHistoricSnapshotBytes(historicTableStoreName, removedKey.bytes, toVersion)
            val meta = snapshot?.let(::decodeRecordMeta)
            if (meta == null && (toVersion == null || byteStore.get(keyStoreName, removedKey.bytes) == null)) {
                requireAbsentRecord(byteStore, modelId, removedKey.bytes)
            }
            val hardDeleteVersion = if (meta == null) {
                findHardDeleteVersion(modelId, removedKey.bytes, request.fromVersion, request.toVersion)
            } else {
                null
            }
            val softDeleteVersion = meta?.takeIf { request.filterSoftDeleted && it.isDeleted }?.let {
                findSoftDeleteRevision(modelId, request.dataModel, removedKey, it, request.fromVersion)
            }
            val removal = removedKey.orderedDeparture(QueryCheckpoint(highestVersion), hardDeleteVersion, softDeleteVersion)
            highestVersion = maxOf(highestVersion, removal.version)
            updates += removal
        }
        if (reconcileOpening) {
            updates.appendOrderedOpeningSnapshots(orderedKeys, rows, highestVersion)
        } else {
            rows.forEachIndexed { index, record ->
                if (record.key !in orderedSet || replaceChangedRows && record.lastVersion >= request.fromVersion) {
                    updates += record.toAdditionUpdate(highestVersion, index)
                }
            }
        }
    }

    updates.finishOrderedScanUpdates(
        matchingKeys, QueryCheckpoint(highestVersion),
        sortingKeys = if (usesUpdateHistoryIndex) rows.map { Bytes(it.lastVersion.toByteArray()) }
        else selectedScanRows.sortingKeys,
        stampMembership = request.orderedKeys != null,
    )
    storeAction.response.complete(
        UpdatesResponse(
            dataModel = request.dataModel,
            updates = updates,
            dataFetchType = scanRows.dataFetchType,
            orderedView = if (!storeAction.isFlowSnapshotRead && request.orderedKeys != null) {
                InitialValuesUpdate(highestVersion, scanRows.rows)
            } else null,
        )
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectTableScanUpdateRows(
    request: ScanUpdatesRequest<DM>,
    keyStoreName: String,
    tableStoreName: String,
    historicTableStoreName: String,
    keyScanRange: KeyScanRanges,
    tableScan: TableScan,
    limit: UInt = request.limit,
): ScanUpdateRows<DM> {
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, null)
    val direction = tableScan.direction
    val rows = mutableListOf<ValuesWithMetaData<DM>>()
    byteStore.scanTableRanges(keyStoreName, keyScanRange, direction) { keyBytes, snapshotBytes ->
        val toVersion = request.toVersion
        val record = if (toVersion == null) {
            decodeCurrentSnapshotRecord(
                request.dataModel,
                keyBytes,
                snapshotBytes,
                readSelect,
                decryptValue = { qualifier, value -> sensitiveFields.decryptValueIfNeeded(getDataModelId(request.dataModel), keyBytes, qualifier, value) },
            )
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
        } else {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
        }
            ?: return@scanTableRanges true
        if (request.filterSoftDeleted && record.isDeleted) return@scanTableRanges true
        if (!valuesMatchFilter(record.values, request.where, request.toVersion)) return@scanTableRanges true

        rows += record.copy(values = record.values.filterWithSelect(request.select))
        rows.size.toUInt() < limit
    }

    return ScanUpdateRows(
        rows = rows,
        sortingKeys = null,
        dataFetchType = keyScanRange.tableScanFetchType(direction),
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectIndexScanUpdateRows(
    request: ScanUpdatesRequest<DM>,
    keyStoreName: String,
    tableStoreName: String,
    indexStoreName: String,
    historicTableStoreName: String,
    historicIndexStoreName: String,
    keyScanRange: KeyScanRanges,
    indexScan: IndexScan,
    limit: UInt = request.limit,
): ScanUpdateRows<DM> {
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, null, indexScan.index)
    val rows = ArrayList<ValuesWithMetaData<DM>>(request.limit.coerceIn(4u, 256u).toInt())
    val sortingKeys = ArrayList<Bytes>(request.limit.coerceIn(4u, 256u).toInt())
    val seenKeys = mutableSetOf<Bytes>()
    val keySize = request.dataModel.Meta.keyByteSize
    val indexPrefix = createIndexKeyPrefix(indexScan.index.referenceStorageByteArray.bytes)
    val indexKeyScanRange = if (request.startKey == null) {
        keyScanRange
    } else {
        request.dataModel.createScanRange(request.where, null, request.includeStart)
    }
    val baseIndexRanges = indexScan.index.createScanRange(request.where, indexKeyScanRange)
    if (baseIndexRanges.ranges.isEmpty()) {
        return ScanUpdateRows(
            rows = emptyList(),
            sortingKeys = emptyList(),
            dataFetchType = FetchByIndexScan(indexScan.index.referenceStorageByteArray.bytes, indexScan.direction, null, null),
        )
    }
    val startIndexValue = request.startKey?.let { startKey ->
        val startSelect = request.dataModel.requiredIndexReadSelection(indexScan.index)
        val toVersion = request.toVersion
        val record = if (toVersion != null) {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, startKey.bytes, toVersion, startSelect)
        } else {
            readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, startKey.bytes, startSelect)
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, startKey.bytes, startSelect)
        }
        record?.let {
            val allIndexValues = indexScan.index.toStorageByteArraysForIndex(it.values, startKey.bytes)
            val matchedIndexValues = allIndexValues.filter { indexValue ->
                resolveIndexValueSize(indexValue, keySize, indexScan.index.indexPartCount)?.let { valueSize ->
                    baseIndexRanges.matchesPartials(indexValue, length = valueSize, sourceEnd = indexValue.size) &&
                        baseIndexRanges.ranges.any { range ->
                            val rangeLength = indexRangeLength(baseIndexRanges, range, valueSize)
                            !range.keyBeforeStart(indexValue, length = rangeLength) &&
                                !range.keyOutOfRange(indexValue, length = rangeLength)
                        }
                } == true
            }
            when (indexScan.direction) {
                ASC -> matchedIndexValues.minWithOrNull { a, b -> a compareTo b }
                DESC -> matchedIndexValues.maxWithOrNull { a, b -> a compareTo b }
            }
        }
    }
    val indexRanges = baseIndexRanges
    val overallStartKey = when (indexScan.direction) {
        ASC -> startIndexValue?.let {
            indexRanges.ranges.first().ascendingIndexStartKey(it, keyScanRange.includeStart)
        } ?: indexRanges.ranges.first().start
        DESC -> indexRanges.ranges.last().getDescendingStartKey(startIndexValue)
    }
    val startKeyExclusive = indexScan.direction == DESC && startIndexValue != null &&
        overallStartKey === startIndexValue && !keyScanRange.includeStart
    val overallStopKey = when (indexScan.direction) {
        ASC -> indexRanges.ranges.last().getDescendingStartKey()
        DESC -> indexRanges.ranges.first().getAscendingStartKey()
    }

    val rangeList = if (indexScan.direction == ASC) indexRanges.ranges else indexRanges.ranges.asReversed()
    rangeLoop@ for (range in rangeList) {
        val startKey = when (indexScan.direction) {
            ASC -> createIndexKeyWithPrefix(
                indexPrefix,
                startIndexValue?.let { range.ascendingIndexStartKey(it, keyScanRange.includeStart) } ?: range.start
            )
            DESC -> indexPrefix
        }
        val endKey = when (indexScan.direction) {
            ASC -> when (val rangeEnd = range.getDescendingStartKey()) {
                null -> createIndexRangeEnd(indexScan.index.referenceStorageByteArray.bytes)
                else -> if (rangeEnd.isEmpty()) {
                    createIndexRangeEnd(indexScan.index.referenceStorageByteArray.bytes)
                } else {
                    createIndexKeyWithPrefix(indexPrefix, rangeEnd)
                }
            }
            DESC -> createIndexRangeEnd(indexScan.index.referenceStorageByteArray.bytes)
        }
        val historicRows = request.toVersion?.let { toVersion ->
            byteStore.readHistoricIndexRows(
                storeName = historicIndexStoreName,
                startKey = startKey,
                endKey = endKey,
                includeEnd = indexScan.direction == DESC && startIndexValue != null && request.includeStart,
                toVersion = toVersion,
                reverse = indexScan.direction == DESC,
            )
        }

        suspend fun processIndexRow(rowKey: ByteArray, snapshot: PreparedCurrentSnapshot? = null, prefetched: Boolean = false): Boolean {
            if (!rowKey.matchesRangePart(0, indexPrefix, sourceLength = rowKey.size, length = indexPrefix.size)) return true
            val valueAndKey = rowKey.copyOfRange(indexPrefix.size, rowKey.size)
            val valueSize = resolveIndexValueSize(valueAndKey, keySize, indexScan.index.indexPartCount) ?: return true
            val rangeLength = indexRangeLength(indexRanges, range, valueSize)

            // A historical physical key has revision bytes after the exact entry.
            // Apply the exclusive boundary again after those bytes have been stripped.
            if (startIndexValue != null && (indexScan.direction == DESC || historicRows != null)) {
                val startComparison = valueAndKey compareTo startIndexValue
                if (startComparison == 0 && !keyScanRange.includeStart) return true
                if (if (indexScan.direction == ASC) startComparison < 0 else startComparison > 0) return true
            }
            if (indexScan.direction == ASC && range.keyBeforeStart(valueAndKey, length = rangeLength)) return true
            if (indexScan.direction == ASC && range.keyOutOfRange(valueAndKey, length = rangeLength)) return false
            if (indexScan.direction == DESC && range.keyOutOfRange(valueAndKey, length = rangeLength)) return true
            if (indexScan.direction == DESC && request.startKey == null && range.keyBeforeStart(valueAndKey, length = rangeLength)) return false
            if (!indexRanges.matchesPartials(valueAndKey, length = valueSize, sourceEnd = valueAndKey.size)) return true

            val keyBytes = valueAndKey.copyOfRange(valueAndKey.size - keySize, valueAndKey.size)
            if (!keyScanRange.keyWithinRanges(keyBytes, 0) || !keyScanRange.matchesPartials(keyBytes, 0)) return true

            val dedupe = Bytes(keyBytes)
            if (dedupe in seenKeys) return true

            val toVersion = request.toVersion
            val record = (if (toVersion != null) {
                readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
            } else if (prefetched) {
                if (snapshot == null) return true
                decodeCurrentSnapshotRecord(request.dataModel, keyBytes, snapshot, readSelect) { qualifier, value ->
                    sensitiveFields.decryptValueIfNeeded(getDataModelId(request.dataModel), keyBytes, qualifier, value)
                } ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            } else {
                readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, keyBytes, readSelect)
                    ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            })
                ?: return true
            if (request.filterSoftDeleted && record.isDeleted) return true
            if (!indexScan.index.matchesIndexEntry(record.values, keyBytes, valueAndKey)) return true
            if (!valuesMatchFilter(record.values, request.where, request.toVersion, indexScan.index)) return true

            seenKeys.add(dedupe)
            rows += record.copy(values = record.values.filterWithSelect(request.select))
            sortingKeys += Bytes(valueAndKey)
            return rows.size.toUInt() < limit
        }

        if (historicRows == null && supportsBatchedIndexReads && limit > 1u) {
            scanIndexSnapshots(
                indexStoreName, keyStoreName, indexPrefix, keySize,
                createIndexScanStart(indexPrefix, range, startIndexValue, keyScanRange.includeStart, indexScan.direction),
                createIndexScanEnd(indexScan.index.referenceStorageByteArray.bytes, indexPrefix, range, startIndexValue, indexScan.direction),
                includeEnd = indexScan.direction == DESC && startIndexValue != null && request.includeStart,
                reverse = indexScan.direction == DESC,
                remaining = { limit - rows.size.toUInt() },
                prepareSnapshot = { PreparedCurrentSnapshot.prepare(request.dataModel, it, readSelect) },
                processRow = ::processIndexRow,
            )
        } else if (historicRows == null) {
            byteStore.scanInBatches(
                storeName = indexStoreName,
                startKey = startKey,
                includeStart = true,
                endKey = endKey,
                includeEnd = indexScan.direction == DESC && startIndexValue != null && request.includeStart,
                reverse = indexScan.direction == DESC,
                targetLimit = UInt.MAX_VALUE,
            ) { rowKey, _ ->
                processIndexRow(rowKey)
            }
        } else {
            for ((rowKey, _) in historicRows) {
                if (!processIndexRow(rowKey)) break
            }
        }
        if (rows.size.toUInt() == limit) break@rangeLoop
    }

    return ScanUpdateRows(
        rows = rows,
        sortingKeys = sortingKeys,
        dataFetchType = FetchByIndexScan(
            index = indexScan.index.referenceStorageByteArray.bytes,
            direction = indexScan.direction,
            startKey = overallStartKey,
            stopKey = overallStopKey,
            startKeyExclusive = startKeyExclusive,
        ).withOpeningIndexWindow(indexScanWindow(null, request, startIndexValue)),
    )
}

private suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectUpdateHistoryScanUpdateRows(
    request: ScanUpdatesRequest<DM>,
    keyStoreName: String,
    tableStoreName: String,
    keyScanRange: KeyScanRanges,
): ScanUpdateRows<DM> {
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, null)
    val rows = mutableListOf<ValuesWithMetaData<DM>>()
    val limit = request.limit.toInt()
    val newestFirst = Comparator<ValuesWithMetaData<DM>> { left, right ->
        val versionOrder = right.lastVersion.compareTo(left.lastVersion)
        if (versionOrder != 0) versionOrder else right.key.compareTo(left.key)
    }
    fun retainNewest() {
        rows.sortWith(newestFirst)
        if (rows.size > limit) rows.subList(limit, rows.size).clear()
    }
    byteStore.scanInBatches(storeName = keyStoreName, targetLimit = UInt.MAX_VALUE) { keyBytes, snapshotBytes ->
        if (keyBytes.size != keyScanRange.keySize || !keyScanRange.keyWithinRanges(keyBytes, 0) ||
            !keyScanRange.matchesPartials(keyBytes, 0)) return@scanInBatches true
        val record = decodeCurrentSnapshotRecord(
            request.dataModel, keyBytes, snapshotBytes, readSelect,
            decryptValue = { qualifier, value -> sensitiveFields.decryptValueIfNeeded(getDataModelId(request.dataModel), keyBytes, qualifier, value) },
        ) ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            ?: return@scanInBatches true
        if (request.filterSoftDeleted && record.isDeleted) return@scanInBatches true
        if (!valuesMatchFilter(record.values, request.where, request.toVersion)) return@scanInBatches true
        rows += record
        // Once a row falls outside the newest limit, later candidates cannot bring it back.
        if (rows.size == limit * 2) retainNewest()
        true
    }
    retainNewest()
    return ScanUpdateRows(
        rows = rows.map { it.copy(values = it.values.filterWithSelect(request.select)) },
        sortingKeys = null,
        dataFetchType = FetchByUpdateHistoryIndex(),
    )
}

private suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectHardDeleteScanUpdates(
    request: ScanUpdatesRequest<DM>,
    modelId: UInt,
    keyScanRange: KeyScanRanges,
    direction: Direction,
): List<RemovalUpdate<DM>> {
    val hardDeletes = mutableListOf<RemovalUpdate<DM>>()
    val rowSize = keyScanRange.keySize + ULong.SIZE_BYTES
    val toVersion = request.toVersion ?: ULong.MAX_VALUE
    val ranges = if (direction == ASC) keyScanRange.ranges else keyScanRange.ranges.asReversed()
    rangeLoop@ for (range in ranges) {
        val rangeStart = if (direction == ASC) {
            range.getAscendingStartKey(keyScanRange.startKey, keyScanRange.includeStart)
        } else {
            range.getAscendingStartKey()
        }
        val rangeEnd = if (direction == ASC) {
            range.getDescendingStartKey()
        } else {
            val configuredRangeEnd = range.end
            keyScanRange.startKey?.takeIf { startKey ->
                configuredRangeEnd == null || configuredRangeEnd.isEmpty() || startKey < configuredRangeEnd
            }?.let { startKey ->
                if (keyScanRange.includeStart) keyPrefixUpperBound(startKey) else startKey
            } ?: range.getDescendingStartKey()
        }
        var rawHistoryRow = byteStore.firstRowOfSize(
            storeName = "hdk:$modelId",
            rowSize = rowSize,
            startKey = rangeStart,
            endKey = rangeEnd,
            reverse = direction == DESC,
        )

        while (rawHistoryRow != null && hardDeletes.size.toUInt() < request.limit) {
            hardDeleteHistoryRowReadObserver?.invoke(rawHistoryRow.first)
            val keyBytes = rawHistoryRow.first.copyOfRange(0, rawHistoryRow.first.size - ULong.SIZE_BYTES)
            if (direction == ASC && range.keyOutOfRange(keyBytes)) break
            if (direction == DESC && range.keyBeforeStart(keyBytes)) break

            if (
                keyScanRange.keyWithinRanges(keyBytes, 0) &&
                keyScanRange.matchesPartials(keyBytes, 0) &&
                request.includesHardDeleteStartKey(keyBytes, direction)
            ) {
                val version = findHardDeleteVersion(modelId, keyBytes, request.fromVersion, toVersion)
                if (version != null) {
                    hardDeleteHistoryRowReadObserver?.invoke(createHardDeleteHistoryRowKey(keyBytes, version))
                    hardDeletes += RemovalUpdate(
                        key = request.dataModel.key(keyBytes),
                        version = version,
                        reason = HardDelete,
                    )
                }
            }

            rawHistoryRow = if (direction == ASC) {
                // The maximum key has no following prefix; a null start would restart the scan.
                val nextKey = keyPrefixUpperBound(keyBytes) ?: break
                byteStore.firstRowOfSize(
                    storeName = "hdk:$modelId",
                    rowSize = rowSize,
                    startKey = nextKey,
                    endKey = rangeEnd,
                )
            } else {
                byteStore.firstRowOfSize(
                    storeName = "hdk:$modelId",
                    rowSize = rowSize,
                    startKey = rangeStart,
                    endKey = keyBytes,
                    reverse = true,
                )
            }
        }
        if (hardDeletes.size.toUInt() == request.limit) break@rangeLoop
    }
    return hardDeletes
}

private fun ScanUpdatesRequest<*>.includesHardDeleteStartKey(keyBytes: ByteArray, direction: Direction): Boolean {
    val startKey = startKey?.bytes ?: return true
    val comparison = keyBytes.compareTo(startKey)
    return when (direction) {
        ASC -> comparison > 0 || (comparison == 0 && includeStart)
        DESC -> comparison < 0 || (comparison == 0 && includeStart)
    }
}

private suspend fun <DM : IsRootDataModel> IndexedDbDataStore.findSoftDeleteRevision(
    modelId: UInt, model: DM, key: Key<DM>, meta: IndexedDbRecordMeta, fromVersion: ULong,
): ULong? {
    if (fromVersion > meta.lastVersion) return null
    val keyBytes = key.bytes
    val lower = createChangeLogRowKey(keyBytes, maxOf(meta.firstVersion, fromVersion))
    val upper = createChangeLogRowKey(keyBytes, meta.lastVersion)
    var deletion: ULong? = null
    byteStore.scanInBatches(
        "c:$modelId", startKey = lower, endKey = upper, reverse = true, targetLimit = UInt.MAX_VALUE,
    ) { row, bytes ->
        if (row.size != upper.size) return@scanInBatches true
        val version = row.readTrailingVersion()
        if (bytes.isUnserializableChangeLogMarker()) {
            val creation = if (keepAllVersions && version == meta.firstVersion) {
                byteStore.readHistoricSnapshotBytes("ht:$modelId", keyBytes, version)?.let(::decodeRecordMeta)
            } else null
            if (creation?.firstVersion == version && creation.lastVersion == version && creation.isDeleted) deletion = version
            return@scanInBatches false
        }
        val payload = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, keyBytes, version, bytes)
        val change = decodeStoredVersionedChange(model, payload, keyBytes, version).changes.single()
        // State restore stores a creation image at the archive row's last revision.
        val stateBaseline = !keepAllVersions && version > meta.firstVersion && ObjectCreate in change.changes
        if (!stateBaseline) change.checkCreationRevision(key, meta.firstVersion)
        val transition = change.changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull() ?: return@scanInBatches true
        if (keepAllVersions) validateHistoryPayloadAgainstSnapshots(byteStore, modelId, keyBytes, version, bytes, requireSnapshot = false)
        if (transition.isDeleted) deletion = version
        false
    }
    return deletion
}

internal suspend fun IndexedDbDataStore.findHardDeleteVersion(
    modelId: UInt,
    keyBytes: ByteArray,
    fromVersion: ULong,
    toVersion: ULong?,
): ULong? {
    val firstVersion = byteStore.get("k:$modelId", keyBytes)?.let(::decodeRecordMeta)?.firstVersion
    if (firstVersion == 0uL) return null
    val upper = minOf(toVersion ?: ULong.MAX_VALUE, firstVersion?.let { it - 1uL } ?: ULong.MAX_VALUE)
    if (upper < fromVersion) return null
    val point = byteStore.get("hd:$modelId", keyBytes)?.readTombstoneVersion()
    if (point != null && point in fromVersion..upper) {
        if (firstVersion == null) requireAbsentRecord(byteStore, modelId, keyBytes)
        return point
    }
    if (!keepUpdateHistoryIndex) return null
    val version = byteStore.firstRowOfSize(
        storeName = "hdk:$modelId",
        rowSize = keyBytes.size + ULong.SIZE_BYTES,
        startKey = createHardDeleteHistoryRowKey(keyBytes, upper),
        endKey = keyPrefixUpperBound(keyBytes),
        acceptValue = { it.isHardDeleteTombstone() },
    )?.first?.readTrailingInvertedVersion()?.takeIf { it >= fromVersion }
    if (version != null && firstVersion == null) requireAbsentRecord(byteStore, modelId, keyBytes)
    return version
}

private data class ScanUpdateCandidates<DM : IsRootDataModel>(
    val rows: List<ValuesWithMetaData<DM>>,
    val sortingKeys: List<Bytes>?,
    val hardDeletes: List<RemovalUpdate<DM>>,
)

private fun <DM : IsRootDataModel> selectScanUpdateCandidates(
    scanRows: ScanUpdateRows<DM>,
    hardDeletes: List<RemovalUpdate<DM>>,
    limit: UInt,
): ScanUpdateCandidates<DM> {
    if (hardDeletes.isEmpty()) return ScanUpdateCandidates(scanRows.rows, scanRows.sortingKeys, hardDeletes)

    val rowsByKey = scanRows.rows.associateBy { it.key }
    val deletionsByKey = hardDeletes.groupBy { it.key }
    val selectedKeys = rowsByKey.keys.union(deletionsByKey.keys)
        .sortedWith { first, second ->
            if (scanRows.dataFetchType is FetchByTableScan) {
                val comparison = first.bytes.compareTo(second.bytes)
                return@sortedWith if (scanRows.dataFetchType.direction == ASC) comparison else -comparison
            }
            val firstVersion = maxOf(
                rowsByKey[first]?.lastVersion ?: 0uL,
                deletionsByKey[first]?.maxOf { it.version } ?: 0uL,
            )
            val secondVersion = maxOf(
                rowsByKey[second]?.lastVersion ?: 0uL,
                deletionsByKey[second]?.maxOf { it.version } ?: 0uL,
            )
            val versionComparison = secondVersion.compareTo(firstVersion)
            if (versionComparison != 0) versionComparison else second.bytes.compareTo(first.bytes)
        }
        .take(limit.toInt())
        .toSet()

    val selectedRows = scanRows.rows.withIndex().filter { it.value.key in selectedKeys }
    return ScanUpdateCandidates(
        rows = selectedRows.map { it.value },
        sortingKeys = scanRows.sortingKeys?.let { sortingKeys -> selectedRows.map { sortingKeys[it.index] } },
        hardDeletes = hardDeletes.filter { it.key in selectedKeys },
    )
}
