package maryk.datastore.indexeddb.processors

import maryk.core.aggregations.Aggregator
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.types.Key
import maryk.core.properties.types.Bytes
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.resolveCursor
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.IsValuesGetter
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.scanTableRanges
import maryk.datastore.shared.IndexScanPositions
import maryk.datastore.shared.OrderedIndexLookup
import maryk.datastore.shared.readPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.admitsOrderedSingleton
import maryk.datastore.shared.canSeekOrderedSingleton
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.indexeddb.advanceAfterMiss
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.shared.primaryStartInEqualityIndex
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.accepts
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.indexScanWindow
import maryk.datastore.shared.frozenIndexStart
import maryk.datastore.shared.matchesScanKey
import maryk.datastore.shared.planTableScan
import maryk.datastore.shared.orderToScanType
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.matchesRange
import maryk.lib.extensions.compare.matchesRangePart
import maryk.datastore.shared.ascendingIndexStartKey

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processScanRequest(
    storeAction: ScanStoreAction<DM>,
) {
    val request = storeAction.request
    storeAction.scanCapture?.measure(indexEntries = true, hydration = false, rangeEntries = true)
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, request.aggregations)
    request.checkToVersion(keepAllVersions)
    val continuation = request.resolveCursor()

    val keyScanRange = request.dataModel.createScanRange(
        request.where,
        continuation?.key?.bytes ?: request.startKey?.bytes,
        continuation == null && request.includeStart,
    )
    if (keyScanRange.ranges.isEmpty()) {
        storeAction.response.complete(
            ValuesResponse(
                dataModel = request.dataModel,
                values = emptyList(),
                dataFetchType = FetchByTableScan(ASC, null, null),
            )
        )
        return
    }

    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val uniqueStoreName = "u:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val historicUniqueStoreName = "hu:$modelId"
    val requestedScanType = request.dataModel.orderToScanType(request.order, keyScanRange.equalPairs)
    if (!request.filterSoftDeleted && requestedScanType is IndexScan) {
        throw RequestException("Scans including soft-deleted records require primary-key ordering; secondary-index ordering is not supported")
    }
    val aggregator = request.aggregations?.let(::Aggregator)
    val values = ArrayList<ValuesWithMetaData<DM>>(request.limit.coerceIn(4u, 256u).toInt())

    if (requestedScanType is TableScan && keyScanRange.isSingleKey()) {
        if (continuation != null) {
            storeAction.response.complete(
                ValuesResponse(
                    dataModel = request.dataModel,
                    values = emptyList(),
                    dataFetchType = FetchByKey,
                )
            )
            return
        }
        val keyBytes = keyScanRange.ranges.first().start
        val toVersion = request.toVersion
        val record = if (toVersion != null) {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
        } else {
            readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, keyBytes, readSelect)
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
        }
        if (
            record != null && keyScanRange.matchesScanKey(keyBytes, requestedScanType.direction) &&
            (!request.filterSoftDeleted || !record.isDeleted) &&
            valuesMatchFilter(record.values, request.where, request.toVersion)
        ) {
            values += record.copy(values = record.values.filterWithSelect(request.select))
            aggregator?.aggregate { reference -> record.values[reference] }
        }

        storeAction.response.complete(
            ValuesResponse(
                dataModel = request.dataModel,
                values = values,
                aggregations = aggregator?.toResponse(),
                dataFetchType = FetchByKey,
            )
        )
        return
    }

    var uniqueLookupMissed = false
    val exactKey = keyScanRange.isSingleKey()
    var orderedLookup = if (request.canSeekOrderedSingleton(requestedScanType, keyScanRange, continuation)) {
        OrderedIndexLookup(keyScanRange.ranges.first().start.takeIf { exactKey }?.let { request.dataModel.key(it) })
    } else null
    val orderedUnique = orderedLookup != null && !exactKey
    keyScanRange.uniques?.takeIf { (requestedScanType is TableScan || orderedUnique) && request.filterSoftDeleted }?.firstOrNull()?.let { uniqueToMatch ->
        if (!orderedUnique && continuation != null && !request.allowTableScan) {
            storeAction.response.complete(
                ValuesResponse(
                    dataModel = request.dataModel,
                    values = emptyList(),
                    dataFetchType = FetchByUniqueKey(uniqueToMatch.reference),
                )
            )
            return
        }
        @Suppress("UNCHECKED_CAST")
        val uniqueValue = Value.castDefinition(uniqueToMatch.definition).toStorageBytes(
            uniqueToMatch.value as Comparable<Any>,
            TypeIndicator.NoTypeIndicator.byte
        )
        val mappedUniqueValues = sensitiveFields.mapUniqueValueByteCandidates(
            modelId,
            uniqueToMatch.reference,
            uniqueValue,
        )
        if (orderedUnique && mappedUniqueValues.size != 1) {
            orderedLookup = null
            return@let
        }
        val toVersion = request.toVersion
        val keySize = request.dataModel.Meta.keyByteSize
        var foundOwner = false
        for (mappedUniqueValue in mappedUniqueValues) {
            val uniqueKey = createUniqueRowKey(uniqueToMatch.reference, mappedUniqueValue)
            val keyBytes = if (toVersion != null) {
                byteStore.readHistoricUniqueKey(historicUniqueStoreName, uniqueKey, toVersion, keySize)
            } else {
                byteStore.get(uniqueStoreName, uniqueKey)
            } ?: continue
            if (keyBytes.size != keySize) continue
            if (orderedUnique) {
                orderedLookup = OrderedIndexLookup(request.dataModel.key(keyBytes))
                break
            }
            foundOwner = true
            if (!keyScanRange.matchesScanKey(keyBytes, requestedScanType.direction)) continue

            val record = if (toVersion != null) {
                readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
            } else {
                readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, keyBytes, readSelect)
                    ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            }
            if (
                record != null &&
                (!request.filterSoftDeleted || !record.isDeleted) &&
                valuesMatchFilter(record.values, request.where, request.toVersion)
            ) {
                values += record.copy(values = record.values.filterWithSelect(request.select))
                aggregator?.aggregate { reference -> record.values[reference] }
                break
            }
        }

        if (orderedUnique) return@let
        if (foundOwner || !request.allowTableScan) {
            storeAction.response.complete(
                ValuesResponse(
                    dataModel = request.dataModel,
                    values = values,
                    aggregations = aggregator?.toResponse(),
                    dataFetchType = FetchByUniqueKey(uniqueToMatch.reference),
                )
            )
            return
        }
        uniqueLookupMissed = true
    }

    val scanType = if (requestedScanType is TableScan && !uniqueLookupMissed) {
        request.planTableScan(requestedScanType, keyScanRange)
    } else {
        requestedScanType
    }

    if (scanType is IndexScan) {
        storeAction.response.complete(
            processIndexScan(
                request = request,
                continuation = continuation,
                modelId = modelId,
                keyStoreName = keyStoreName,
                tableStoreName = tableStoreName,
                indexStoreName = "i:$modelId",
                historicTableStoreName = historicTableStoreName,
                historicIndexStoreName = "hi:$modelId",
                keyScanRange = keyScanRange,
                indexScan = scanType,
                aggregator = aggregator,
                orderedLookup = orderedLookup,
                scanCapture = storeAction.scanCapture,
            )
        )
        return
    }

    require(scanType is TableScan)

    val pageBudget = request.readPageBudget()
    var processed = 0u
    var lastEmittedKey: Key<DM>? = null
    // Unfiltered pages usually need only one physical row per result. A later
    // batch can still fill the page if the opening rows were deleted or absent.
    val firstBatchSize = request.limit.coerceAtLeast(1u)
    val hasSensitiveFields = sensitiveFields.hasSensitiveFields(modelId)
    byteStore.scanTableRanges(keyStoreName, keyScanRange, scanType.direction, firstBatchSize) { keyBytes, snapshotBytes ->
        storeAction.scanCapture?.visitRangeEntry()
        val toVersion = request.toVersion
        val record = if (toVersion != null) {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
        } else {
            decodeCurrentSnapshotRecord(
                request.dataModel,
                keyBytes,
                snapshotBytes,
                readSelect,
                decryptValue = if (hasSensitiveFields) {
                    { qualifier, value -> sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value) }
                } else null,
            )
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
        }
            ?: return@scanTableRanges true
        if (request.filterSoftDeleted && record.isDeleted) return@scanTableRanges true
        if (!valuesMatchFilter(record.values, request.where, request.toVersion)) return@scanTableRanges true

        if (values.size.toUInt() < request.limit) {
            values += if (readSelect == request.select) record else record.copy(values = record.values.filterWithSelect(request.select))
            lastEmittedKey = record.key
        }
        aggregator?.aggregate { reference -> record.values[reference] }
        ++processed < request.limit && pageBudget?.record(values.last()) != false
    }

    storeAction.response.complete(
        ValuesResponse(
            dataModel = request.dataModel,
            values = values,
            aggregations = aggregator?.toResponse(),
            dataFetchType = keyScanRange.tableScanFetchType(scanType.direction),
            nextCursor = lastEmittedKey
                ?.takeIf { values.size.toUInt() == request.limit || pageBudget?.isFull == true }
                ?.let { request.createCursor(it, null) },
        )
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processIndexScan(
    request: ScanRequest<DM>,
    continuation: ScanContinuation?,
    modelId: UInt,
    keyStoreName: String,
    tableStoreName: String,
    indexStoreName: String,
    historicTableStoreName: String,
    historicIndexStoreName: String,
    keyScanRange: KeyScanRanges,
    indexScan: IndexScan,
    aggregator: Aggregator?,
    orderedLookup: OrderedIndexLookup<DM>? = null,
    scanCapture: ScanPageCapture? = null,
): ValuesResponse<DM> {
    val readSelect = request.dataModel.requiredReadSelection(request.select, request.where, request.aggregations, indexScan.index)
    val values = ArrayList<ValuesWithMetaData<DM>>(request.limit.coerceIn(4u, 256u).toInt())
    val pageBudget = request.readPageBudget()
    var processed = 0u
    val seenKeys = IndexScanPositions<Bytes>(indexScan.direction, continuation?.orderKey)
    val keySize = request.dataModel.Meta.keyByteSize
    val indexReference = indexScan.index.referenceStorageByteArray.bytes
    val indexPrefix = createIndexKeyPrefix(indexReference)
    val valueOffset = indexPrefix.size
    val continuationKey = continuation?.key?.bytes
    val indexKeyScanRange = if (request.startKey == null && continuation == null) {
        keyScanRange
    } else {
        request.dataModel.createScanRange(request.where, null, request.includeStart)
    }
    val baseIndexRanges = indexScan.index.createScanRange(request.where, indexKeyScanRange)
    if (baseIndexRanges.ranges.isEmpty()) {
        return ValuesResponse(
            dataModel = request.dataModel,
            values = emptyList(),
            aggregations = aggregator?.toResponse(),
            dataFetchType = FetchByIndexScan(indexReference, indexScan.direction, null, null),
        )
    }

    fun selectCanonicalIndexValue(
        valuesGetter: IsValuesGetter,
        keyBytes: ByteArray,
        window: IndexScanWindow? = null,
    ): ByteArray? {
        val candidates = indexScan.index.toStorageByteArraysForIndex(valuesGetter, keyBytes)
            .filter { indexValue ->
                if (window != null && !window.accepts(indexValue, indexScan.direction)) return@filter false
                resolveIndexValueSize(indexValue, keySize, indexScan.index.indexPartCount)?.let { valueSize ->
                    baseIndexRanges.matchesPartials(indexValue, length = valueSize, sourceEnd = indexValue.size) &&
                        baseIndexRanges.containsIndexValue(indexValue, valueSize)
                } == true
            }
        return when (indexScan.direction) {
            ASC -> candidates.minWithOrNull { first, second -> first compareTo second }
            DESC -> candidates.maxWithOrNull { first, second -> first compareTo second }
        }
    }

    val frozenStart = request.frozenIndexStart
    val startIndexValue = if (frozenStart != null) frozenStart.window?.orderKey?.bytes else continuation?.let {
        it.orderKey?.bytes ?: throw RequestException("Scan cursor has no index ordering boundary")
    } ?: request.primaryStartInEqualityIndex(indexScan, baseIndexRanges) ?: request.startKey?.let { startKey ->
        val startSelect = request.dataModel.requiredIndexReadSelection(indexScan.index)
        val toVersion = request.toVersion
        val record = if (toVersion != null) {
            readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, startKey.bytes, toVersion, startSelect)
        } else {
            readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, startKey.bytes, startSelect)
                ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, startKey.bytes, startSelect)
        }
        record?.let {
            selectCanonicalIndexValue(it.values, startKey.bytes)
        }
    }
    val originalWindow = indexScanWindow(continuation, request, startIndexValue)
    val indexRanges = baseIndexRanges
    var lastEmittedKey: Key<DM>? = null
    var lastEmittedOrderKey: ByteArray? = null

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

    val restrictToPoint = orderedLookup != null && indexRanges.valueMatches.isNullOrEmpty()
    val point = orderedLookup?.key?.takeIf { restrictToPoint && continuation?.key != it && request.limit > 0u }
    val pointRecord = point?.let { key ->
        readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, key.bytes, readSelect)
            ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, key.bytes, readSelect)
    }
    val pointSortKey = pointRecord?.let { record ->
        selectCanonicalIndexValue(record.values, record.key.bytes)?.takeIf {
            continuation.admitsOrderedSingleton(record.key, it, indexScan.direction)
        }
    }
    val pointRow = pointSortKey?.let { createIndexKeyWithPrefix(indexPrefix, it) }
        ?.takeIf { byteStore.get(indexStoreName, it) != null }
    val rangeList = indexRanges.rangesForScan(indexScan.direction, startIndexValue)
    if (pointRow != null) rangeList.skipTo(pointRow, indexPrefix.size)
    val toVersion = request.toVersion
    val fixedHistoricBaseSize = if (
        toVersion != null && indexScan.direction == ASC && rangeList.remaining == 1 && request.limit > 0u
    ) request.dataModel.fixedHistoricIndexBaseSize(indexScan.index, indexPrefix.size) else null
    for (range in rangeList) {
        if (restrictToPoint && pointRow == null) break
        val before = processed
        val startKey = createIndexScanStart(indexPrefix, range, startIndexValue, keyScanRange.includeStart, indexScan.direction)
        val endKey = createIndexScanEnd(indexReference, indexPrefix, range, startIndexValue, indexScan.direction)

        suspend fun processIndexRow(rowKey: ByteArray, snapshot: PreparedCurrentSnapshot? = null, prefetched: Boolean = false): Boolean {
            if (!rowKey.matchesRangePart(0, indexPrefix, sourceLength = rowKey.size, length = indexPrefix.size)) return true
            scanCapture?.visitIndexEntry()
            val valueSize = resolveIndexValueSize(rowKey, keySize, indexScan.index.indexPartCount, valueOffset) ?: return true
            if (startIndexValue != null) {
                val comparison = startIndexValue.compareToRange(rowKey, valueOffset)
                if (indexScan.direction == ASC && (comparison > 0 || (comparison == 0 && !keyScanRange.includeStart))) return true
                if (indexScan.direction == DESC && (comparison < 0 || (comparison == 0 && !keyScanRange.includeStart))) return true
            }
            val rangeLength = indexRangeLength(indexRanges, range, valueSize)

            if (indexScan.direction == ASC && range.keyOutOfRange(rowKey, valueOffset, rangeLength)) return false
            if (indexScan.direction == DESC && startIndexValue == null && range.keyBeforeStart(rowKey, valueOffset, rangeLength)) return false
            if (!indexRanges.matchesPartials(rowKey, valueOffset, valueSize)) return true

            val keyOffset = rowKey.size - keySize
            if (!indexKeyScanRange.keyWithinRanges(rowKey, keyOffset) ||
                !indexKeyScanRange.matchesPartials(rowKey, keyOffset, keySize)) return true
            if (continuationKey != null && rowKey.matchesRange(keyOffset, continuationKey, sourceLength = keySize)) return true

            val keyBytes = rowKey.copyOfRange(keyOffset, rowKey.size)
            val dedupe = Bytes(keyBytes)
            if (dedupe in seenKeys) return true

            val record = pointRecord ?: (if (toVersion != null) {
                readHistoricRecordDecrypted(byteStore, request.dataModel, historicTableStoreName, keyBytes, toVersion, readSelect)
            } else if (prefetched) {
                if (snapshot == null) return true
                decodeCurrentSnapshotRecord(request.dataModel, keyBytes, snapshot, readSelect) { qualifier, value ->
                    sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
                } ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            } else {
                readCurrentSnapshotDecrypted(byteStore, request.dataModel, keyStoreName, keyBytes, readSelect)
                    ?: readRecordDecrypted(byteStore, request.dataModel, keyStoreName, tableStoreName, keyBytes, readSelect)
            })
                ?: return true
            if (request.filterSoftDeleted && record.isDeleted) return true
            if (!valuesMatchFilter(record.values, request.where, request.toVersion, indexScan.index)) return true

            val valueAndKey = rowKey.copyOfRange(valueOffset, rowKey.size)
            val validOrderingEntry = if (continuation == null) {
                indexScan.index.matchesIndexEntry(record.values, keyBytes, valueAndKey)
            } else {
                seenKeys.matches(dedupe, valueAndKey, 0, selectCanonicalIndexValue(record.values, keyBytes, originalWindow))
            }
            if (!validOrderingEntry) return true

            seenKeys.add(dedupe)
            if (values.size.toUInt() < request.limit) {
                values += if (readSelect == request.select) record else record.copy(values = record.values.filterWithSelect(request.select))
                lastEmittedKey = record.key
                lastEmittedOrderKey = valueAndKey
                scanCapture?.emitted(valueAndKey)
            }
            aggregator?.aggregate { reference -> record.values[reference] }
            return ++processed < request.limit && pageBudget?.record(values.last()) != false
        }

        if (pointRow != null) {
            val _ = processIndexRow(pointRow)
        } else if (toVersion != null) {
            if (fixedHistoricBaseSize != null) {
                val excludedAnchor = startIndexValue?.takeIf {
                    !keyScanRange.includeStart && it.size == fixedHistoricBaseSize - indexPrefix.size
                }
                // The ordinary exclusive start can still include revisions of its exact base.
                val afterAnchor = excludedAnchor?.let { keyPrefixUpperBound(createIndexKeyWithPrefix(indexPrefix, it)) }
                val historicStart = afterAnchor?.takeIf { it > startKey } ?: startKey
                byteStore.forEachHistoricIndexRowOfSize(
                    historicIndexStoreName, historicStart, endKey, fixedHistoricBaseSize, toVersion, request.limit,
                ) { processIndexRow(it) }
            } else {
                // The inclusive record boundary must also include its trailing historic version.
                val includesBoundary = indexScan.direction == DESC && startIndexValue != null && keyScanRange.includeStart &&
                    endKey.contentEquals(createIndexKeyWithPrefix(indexPrefix, startIndexValue))
                byteStore.forEachHistoricIndexRow(
                    storeName = historicIndexStoreName,
                    startKey = startKey,
                    endKey = if (includesBoundary) createHistoricVersionedRowKey(endKey, 0uL) else endKey,
                    includeEnd = includesBoundary,
                    toVersion = toVersion,
                    reverse = indexScan.direction == DESC,
                    minimumSize = indexPrefix.size + keySize,
                    fixedSize = request.dataModel.fixedHistoricIndexBaseSize(indexScan.index, indexPrefix.size),
                    firstBatchSize = request.limit - processed,
                ) { processIndexRow(it) }
            }
        } else if (supportsBatchedIndexReads && request.limit > 1u) {
            scanIndexSnapshots(
                indexStoreName, keyStoreName, indexPrefix, keySize, startKey, endKey,
                includeEnd = indexScan.direction == DESC && startIndexValue != null && keyScanRange.includeStart,
                reverse = indexScan.direction == DESC,
                remaining = { request.limit - processed },
                prepareSnapshot = { PreparedCurrentSnapshot.prepare(request.dataModel, it, readSelect) },
                processRow = ::processIndexRow,
            )
        } else {
            byteStore.scanInBatches(
                storeName = indexStoreName,
                startKey = startKey,
                includeStart = true,
                endKey = endKey,
                includeEnd = indexScan.direction == DESC && startIndexValue != null && keyScanRange.includeStart,
                reverse = indexScan.direction == DESC,
                targetLimit = UInt.MAX_VALUE,
                firstBatchSize = (request.limit - processed).coerceAtLeast(1u),
            ) { rowKey, _ ->
                processIndexRow(rowKey)
            }
        }
        if (processed == request.limit || pageBudget?.isFull == true) {
            return ValuesResponse(
                dataModel = request.dataModel,
                values = values,
                aggregations = aggregator?.toResponse(),
                dataFetchType = FetchByIndexScan(
                    index = indexReference,
                    direction = indexScan.direction,
                    startKey = overallStartKey,
                    stopKey = overallStopKey,
                    startKeyExclusive = startKeyExclusive,
                ).withOpeningIndexWindow(originalWindow),
                nextCursor = lastEmittedKey
                    ?.takeIf { values.size.toUInt() == request.limit || pageBudget?.isFull == true }
                    ?.let { request.createCursor(it, lastEmittedOrderKey, originalWindow) },
            )
        }
        if (pointRow != null) break
        if (processed == before && !byteStore.advanceAfterMiss(
                if (toVersion == null) indexStoreName else historicIndexStoreName,
                rangeList, startKey, endKey, indexScan.direction == DESC, prefix = indexPrefix,
            )
        ) break
    }

    return ValuesResponse(
        dataModel = request.dataModel,
        values = values,
        aggregations = aggregator?.toResponse(),
        dataFetchType = FetchByIndexScan(
            index = indexReference,
            direction = indexScan.direction,
            startKey = overallStartKey,
            stopKey = overallStopKey,
            startKeyExclusive = startKeyExclusive,
        ).withOpeningIndexWindow(originalWindow),
        nextCursor = lastEmittedKey
            ?.takeIf { values.size.toUInt() == request.limit || pageBudget?.isFull == true }
            ?.let { request.createCursor(it, lastEmittedOrderKey, originalWindow) },
    )
}
