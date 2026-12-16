package maryk.datastore.indexeddb.processors

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.ScanChangesRequest
import maryk.core.query.requests.add
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.FetchByIndexScan
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbHistoryLogEvidence
import maryk.datastore.indexeddb.scanTableRanges
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.indexeddb.advanceAfterMiss
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanLookupCache
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.orderToScanType
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.datastore.shared.ascendingIndexStartKey

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processScanChangesRequest(
    storeAction: ScanChangesStoreAction<DM>,
) {
    val request = storeAction.request
    request.checkToVersion(keepAllVersions)
    if (!keepAllVersions && request.maxVersions > 1u) {
        throw RequestException("Cannot use maxVersions > 1 on a table which has keepAllVersions set to false")
    }

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val indexStoreName = "i:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val historicIndexStoreName = "hi:$modelId"
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, null)
    val keyScanRange = request.dataModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart)
    val changes = mutableListOf<DataObjectVersionedChange<DM>>()
    val scanType = request.dataModel.orderToScanType(request.order, keyScanRange.equalPairs)
    if (!request.filterSoftDeleted && scanType is IndexScan) {
        throw RequestException("Scans including soft-deleted records require primary-key ordering; secondary-index ordering is not supported")
    }
    if (scanType is IndexScan) {
        storeAction.response.complete(
            processIndexScanChanges(
                request = request,
                keyStoreName = keyStoreName,
                tableStoreName = tableStoreName,
                indexStoreName = indexStoreName,
                historicTableStoreName = historicTableStoreName,
                historicIndexStoreName = historicIndexStoreName,
                keyScanRange = keyScanRange,
                indexScan = scanType,
                includeEmptyMembers = storeAction.isFlowSnapshotRead,
            )
        )
        return
    }

    val direction = scanType as? TableScan
    val scanDirection = direction?.direction ?: ASC
    byteStore.scanTableRanges(keyStoreName, keyScanRange, scanDirection, request.limit.coerceAtLeast(1u)) { keyBytes, rowValue ->
        val toVersion = request.toVersion
        val record = if (toVersion == null) {
            decodeCurrentSnapshotRecord(request.dataModel, keyBytes, rowValue, readSelect) { qualifier, value ->
                sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
            }
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
        } else {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
        }
            ?: return@scanTableRanges true
        if (request.filterSoftDeleted && record.isDeleted) return@scanTableRanges true
        if (!valuesMatchFilter(record.values, request.where, request.toVersion)) return@scanTableRanges true

        val versionedChanges = readChangeLog(
            dataModel = request.dataModel,
            record = record,
            fromVersion = request.fromVersion,
            toVersion = request.toVersion,
            maxVersions = request.maxVersions,
            select = request.select,
        )
        if (versionedChanges.isEmpty() && !storeAction.isFlowSnapshotRead) return@scanTableRanges true

        changes += DataObjectVersionedChange(
            key = request.dataModel.key(keyBytes),
            changes = versionedChanges,
        )
        changes.size.toUInt() < request.limit
    }

    storeAction.response.complete(
        ChangesResponse(
            dataModel = request.dataModel,
            changes = changes,
            dataFetchType = keyScanRange.tableScanFetchType(scanDirection),
        )
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processIndexScanChanges(
    request: ScanChangesRequest<DM>,
    keyStoreName: String,
    tableStoreName: String,
    indexStoreName: String,
    historicTableStoreName: String,
    historicIndexStoreName: String,
    keyScanRange: KeyScanRanges,
    indexScan: IndexScan,
    includeEmptyMembers: Boolean,
): ChangesResponse<DM> {
    val changes = ArrayList<DataObjectVersionedChange<DM>>(request.limit.coerceIn(4u, 256u).toInt())
    val seenKeys = mutableSetOf<Bytes>()
    val emptyKeys = ScanLookupCache<Bytes, Unit>()
    val keySize = request.dataModel.Meta.keyByteSize
    val indexPrefix = createIndexKeyPrefix(indexScan.index.referenceStorageByteArray.bytes)
    val toVersion = request.toVersion
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, null, indexScan.index)
    val indexKeyScanRange = if (request.startKey == null) {
        keyScanRange
    } else {
        request.dataModel.createScanRange(request.where, null, request.includeStart)
    }
    val baseIndexRanges = indexScan.index.createScanRange(request.where, indexKeyScanRange)
    if (baseIndexRanges.ranges.isEmpty()) {
        return ChangesResponse(
            dataModel = request.dataModel,
            changes = emptyList(),
            dataFetchType = FetchByIndexScan(indexScan.index.referenceStorageByteArray.bytes, indexScan.direction, null, null),
        )
    }
    val startIndexValue = request.startKey?.let { startKey ->
        val startSelect = request.dataModel.requiredIndexReadSelection(indexScan.index)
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
                        baseIndexRanges.containsIndexValue(indexValue, valueSize)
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

    val rangeList = indexRanges.rangesForScan(indexScan.direction, startIndexValue)
    rangeLoop@ for (range in rangeList) {
        val before = changes.size
        val startKey = createIndexScanStart(indexPrefix, range, startIndexValue, keyScanRange.includeStart, indexScan.direction)
        val endKey = createIndexScanEnd(indexScan.index.referenceStorageByteArray.bytes, indexPrefix, range, startIndexValue, indexScan.direction)
        val includeEnd = indexScan.direction == DESC && startIndexValue != null && keyScanRange.includeStart &&
            endKey.contentEquals(createIndexKeyWithPrefix(indexPrefix, startIndexValue))


        suspend fun processIndexChangeRow(
            rowKey: ByteArray, snapshot: PreparedCurrentSnapshot? = null, prefetched: Boolean = false,
            history: IndexedDbHistoryLogEvidence? = null,
        ): Boolean {
            if (!rowKey.matchesRangePart(0, indexPrefix, sourceLength = rowKey.size, length = indexPrefix.size)) return true
            val valueAndKey = rowKey.copyOfRange(indexPrefix.size, rowKey.size)
            val valueSize = resolveIndexValueSize(valueAndKey, keySize, indexScan.index.indexPartCount) ?: return true
            if (startIndexValue != null) {
                val comparison = valueAndKey compareTo startIndexValue
                if (indexScan.direction == ASC && (comparison < 0 || (comparison == 0 && !request.includeStart))) return true
                if (indexScan.direction == DESC && (comparison > 0 || (comparison == 0 && !request.includeStart))) return true
            }
            val rangeLength = indexRangeLength(indexRanges, range, valueSize)
            if (indexScan.direction == ASC && range.keyOutOfRange(valueAndKey, length = rangeLength)) return false
            if (indexScan.direction == DESC && startIndexValue == null && range.keyBeforeStart(valueAndKey, length = rangeLength)) return false
            if (!indexRanges.matchesPartials(valueAndKey, length = valueSize, sourceEnd = valueAndKey.size)) return true

            val keyBytes = valueAndKey.copyOfRange(valueAndKey.size - keySize, valueAndKey.size)
            if (!indexKeyScanRange.keyWithinRanges(keyBytes, 0) || !indexKeyScanRange.matchesPartials(keyBytes, 0)) return true

            val dedupe = Bytes(keyBytes)
            if (dedupe in seenKeys || dedupe in emptyKeys) return true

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
            }) ?: return true
            if (request.filterSoftDeleted && record.isDeleted) return true
            if (!indexScan.index.matchesIndexEntry(record.values, keyBytes, valueAndKey)) return true
            if (!valuesMatchFilter(record.values, request.where, request.toVersion, indexScan.index)) return true

            val versionedChanges = readChangeLog(
                dataModel = request.dataModel,
                record = record,
                fromVersion = request.fromVersion,
                toVersion = request.toVersion,
                maxVersions = request.maxVersions,
                select = request.select,
                shortLog = history,
            ).ifEmpty {
                val creationVersion = record.firstVersion
                if (keepAllVersions || creationVersion < request.fromVersion || (toVersion != null && creationVersion > toVersion)) {
                    emptyList()
                } else {
                    val creationRecord = record.takeIf { it.lastVersion == creationVersion }
                        ?: throw RequestException(
                            "Cannot reconstruct IndexedDB creation for ${request.dataModel.Meta.name} " +
                                "at version $creationVersion without an exact stored snapshot"
                        )
                    creationRecord.toCreationChanges(request.fromVersion, toVersion, request.select)
                }
            }
            if (versionedChanges.isEmpty() && !includeEmptyMembers) {
                emptyKeys[dedupe] = Unit
                return true
            }

            seenKeys.add(dedupe)
            changes += DataObjectVersionedChange(
                key = request.dataModel.key(keyBytes),
                sortingKey = Bytes(valueAndKey),
                changes = versionedChanges,
            )
            return changes.size.toUInt() < request.limit
        }

        if (toVersion == null && supportsBatchedIndexReads && request.limit > 1u) {
            scanIndexSnapshots(
                indexStoreName, keyStoreName, indexPrefix, keySize, startKey, endKey,
                includeEnd = includeEnd,
                reverse = indexScan.direction == DESC,
                remaining = { request.limit - changes.size.toUInt() },
                prepareSnapshot = { PreparedCurrentSnapshot.prepare(request.dataModel, it, readSelect) },
                processRow = { row, head, prefetched -> processIndexChangeRow(row, head, prefetched) },
                prepareHistory = if (keepAllVersions && keepUpdateHistoryIndex && request.where == null && request.maxVersions == 1u) {
                    { keys ->
                        keys.chunked(4).flatMap { window ->
                            shortHistoryLogWindows(getDataModelId(request.dataModel), request.fromVersion, window)
                                ?: List(window.size) { null }
                        }
                    }
                } else null,
                processHistoryRow = ::processIndexChangeRow,
            )
        } else if (toVersion == null) {
            byteStore.scanInBatches(
                storeName = indexStoreName,
                startKey = startKey,
                includeStart = true,
                endKey = endKey,
                includeEnd = includeEnd,
                reverse = indexScan.direction == DESC,
                targetLimit = UInt.MAX_VALUE,
                firstBatchSize = (request.limit - changes.size.toUInt()).coerceAtLeast(1u),
            ) { rowKey, _ ->
                processIndexChangeRow(rowKey)
            }
        } else {
            byteStore.forEachHistoricIndexRow(
                historicIndexStoreName, startKey, if (includeEnd) createHistoricVersionedRowKey(endKey, 0uL) else endKey,
                includeEnd, toVersion, indexScan.direction == DESC, indexPrefix.size + keySize,
                request.dataModel.fixedHistoricIndexBaseSize(indexScan.index, indexPrefix.size), request.limit - changes.size.toUInt(),
            ) { processIndexChangeRow(it) }
        }
        if (changes.size.toUInt() == request.limit) break@rangeLoop
        if (changes.size == before && !byteStore.advanceAfterMiss(
                if (toVersion == null) indexStoreName else historicIndexStoreName,
                rangeList, startKey, endKey, indexScan.direction == DESC, prefix = indexPrefix,
            )
        ) break
    }

    return ChangesResponse(
        dataModel = request.dataModel,
        changes = changes,
        dataFetchType = FetchByIndexScan(
            index = indexScan.index.referenceStorageByteArray.bytes,
            direction = indexScan.direction,
            startKey = overallStartKey,
            stopKey = overallStopKey,
            startKeyExclusive = startKeyExclusive,
        ),
    )
}
