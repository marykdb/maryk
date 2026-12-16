package maryk.datastore.rocksdb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.exceptions.RequestException
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.types.Key
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.resolveCursor
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.historicIndexPrefixBound
import maryk.datastore.rocksdb.processors.helpers.getKeyByUniqueValue
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.shared.OrderedIndexLookup
import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.ScanType
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.ScanType.UpdateHistoryScan
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.canSeekOrderedSingleton
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.matchesScanKey
import maryk.datastore.shared.planTableScan
import maryk.datastore.shared.orderToScanType
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions

/** Walk with [scanRequest] on [RocksDBDataStore] and do [processRecord] */
internal fun <DM : IsRootDataModel> RocksDBDataStore.processScan(
    scanRequest: IsScanRequest<DM, *>,
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    includeSortingKey: Boolean = false,
    softDeleteCache: RequestKeySoftDeleteCache? = null,
    historicalReader: HistoricalTableReader? = null,
    scanSetup: ((ScanType) -> Unit)? = null,
    onIndexWindow: ((IndexScanWindow) -> Unit)? = null,
    predicateValue: IndexPredicateValue? = null,
    scanCapture: ScanPageCapture? = null,
    pageBudget: ReadPageBudget? = null,
    filterOnRead: Boolean = false,
    processRecord: (Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
    val dataModelId = getDataModelId(scanRequest.dataModel)
    val continuation = (scanRequest as? ScanRequest<*>)?.resolveCursor()
    val keyScanRange = scanRequest.dataModel.createScanRange(
        scanRequest.where,
        continuation?.key?.bytes ?: scanRequest.startKey?.bytes,
        continuation == null && scanRequest.includeStart,
    )

    scanRequest.checkToVersion(keepAllVersions)

    if (keyScanRange.ranges.isEmpty()) {
        return FetchByTableScan(ASC, null, null)
    }

    val scanIndex = scanRequest.dataModel.orderToScanType(scanRequest.order, keyScanRange.equalPairs)
    if (!scanRequest.filterSoftDeleted && scanIndex is ScanType.IndexScan) {
        throw RequestException("Secondary-index ordering cannot include soft-deleted records; use primary-key ordering")
    }

    when {
        // If hard key match then quit with direct record
        scanIndex is ScanType.TableScan && keyScanRange.isSingleKey() -> {
            val key = scanRequest.dataModel.key(keyScanRange.ranges.first().start)
            val createdVersion = readCreationVersion(
                dbAccessor,
                columnFamilies,
                readOptions,
                key.bytes,
                scanRequest.toVersion
            )
            if (createdVersion != null) {
                if (shouldProcessRecord(dbAccessor, columnFamilies, readOptions, key, createdVersion, scanRequest, keyScanRange, scanIndex.direction, softDeleteCache, historicalReader)) {
                    val _ = processRecord(key, createdVersion, null)
                }
            }
            return FetchByKey
        }
        else -> {
            var uniqueLookupMissed = false
            val exactKey = keyScanRange.isSingleKey()
            var orderedLookup = if (scanRequest.canSeekOrderedSingleton(scanIndex, keyScanRange, continuation)) {
                OrderedIndexLookup(keyScanRange.ranges.first().start.takeIf { exactKey }?.let(scanRequest.dataModel::key))
            } else null
            val orderedUnique = orderedLookup != null && !exactKey
            // Process uniques as a fast path
            keyScanRange.uniques?.takeIf { (scanIndex is TableScan || orderedUnique) && scanRequest.filterSoftDeleted && it.isNotEmpty() }?.let { uniqueMatchers ->
                // Only process the first unique since it has to match every found unique matcher
                // and if first is set it can go to direct key to match further
                val firstMatcher = uniqueMatchers.first()
                @Suppress("UNCHECKED_CAST")
                val valueBytes = (firstMatcher.definition as IsComparableDefinition<Comparable<Any>, IsPropertyContext>)
                    .toStorageBytes(firstMatcher.value as Comparable<Any>)
                val rawUniqueValue = ByteArray(1 + valueBytes.size).apply {
                    this[0] = TypeIndicator.NoTypeIndicator.byte
                    valueBytes.copyInto(this, 1)
                }
                val uniqueValues = mapUniqueValueByteCandidates(
                    dataModelId,
                    firstMatcher.reference,
                    rawUniqueValue,
                )
                if (orderedUnique && uniqueValues.size != 1) {
                    orderedLookup = null
                    return@let
                }

                var foundOwner = false
                for (uniqueValue in uniqueValues) {
                    val reference = ByteArray(firstMatcher.reference.size + uniqueValue.size).apply {
                        firstMatcher.reference.copyInto(this)
                        uniqueValue.copyInto(this, firstMatcher.reference.size)
                    }

                    var matched = false
                    val hasOwner = getKeyByUniqueValue(
                        dbAccessor = dbAccessor,
                        columnFamilies = columnFamilies,
                        readOptions = readOptions,
                        reference = reference,
                        keySize = scanRequest.dataModel.Meta.keyByteSize,
                        toVersion = scanRequest.toVersion,
                        referenceSize = firstMatcher.reference.size,
                    ) { keyReader, setAtVersion ->
                        val key = scanRequest.dataModel.key(keyReader)

                        if (orderedUnique) {
                            orderedLookup = OrderedIndexLookup(key)
                            return@getKeyByUniqueValue
                        }
                        if (shouldProcessRecord(dbAccessor, columnFamilies, readOptions, key, setAtVersion, scanRequest, keyScanRange, scanIndex.direction, softDeleteCache, historicalReader)) {
                            (softDeleteCache?.getCreationVersion(key.bytes)
                                ?: readCreationVersion(
                                    dbAccessor,
                                    columnFamilies,
                                    readOptions,
                                    key.bytes,
                                    scanRequest.toVersion
                                ))?.let { createdVersion ->
                                matched = true
                                val _ = processRecord(key, createdVersion, null)
                            }
                        }
                    }
                    foundOwner = foundOwner || hasOwner
                    if (matched) break
                }
                if (orderedUnique) return@let
                if (foundOwner || !scanRequest.allowTableScan) return FetchByUniqueKey(firstMatcher.reference)
                uniqueLookupMissed = true
            }

            // A missing owner may mean the derived row was lost. Use the primary range the caller allowed.
            val processedScanIndex = if (scanIndex is TableScan && !uniqueLookupMissed) {
                scanRequest.planTableScan(scanIndex, keyScanRange)
            } else scanIndex

            scanSetup?.invoke(processedScanIndex)

            return when (processedScanIndex) {
                is TableScan -> {
                    scanStore(
                        dbAccessor,
                        columnFamilies,
                        scanRequest,
                        processedScanIndex.direction,
                        keyScanRange,
                        readOptions,
                        historicalReader,
                        scanCapture,
                        pageBudget,
                        processRecord,
                        filterOnRead = filterOnRead,
                    )
                }
                is IndexScan -> {
                    if (
                        continuation?.orderKey == null &&
                        continuation != null &&
                        scanRequest.allowTableScan
                    ) {
                        return scanStore(
                            dbAccessor,
                            columnFamilies,
                            scanRequest,
                            processedScanIndex.direction,
                            keyScanRange,
                            readOptions,
                            historicalReader,
                            scanCapture,
                            pageBudget,
                            processRecord,
                        )
                    }

                    var processedRecords = 0u
                    val dataFetchType = scanIndex(
                        dbAccessor,
                        columnFamilies,
                        scanRequest,
                        processedScanIndex,
                        keyScanRange,
                        continuation,
                        includeSortingKey,
                        readOptions,
                        softDeleteCache,
                        historicalReader,
                        onIndexWindow,
                        orderedLookup,
                        predicateValue,
                        scanCapture,
                        pageBudget,
                    ) { key, createdVersion, sortingKey ->
                        processedRecords++
                        processRecord(key, createdVersion, sortingKey)
                    }

                    if (
                        processedRecords == 0u &&
                        continuation == null &&
                        scanRequest.allowTableScan &&
                        isIndexUnavailableForReference(
                            dbAccessor = dbAccessor,
                            columnFamilies = columnFamilies,
                            readOptions = readOptions,
                            indexReference = processedScanIndex.index.referenceStorageByteArray.bytes,
                            toVersion = scanRequest.toVersion
                        )
                    ) {
                        scanStore(
                            dbAccessor,
                            columnFamilies,
                            scanRequest,
                            processedScanIndex.direction,
                            keyScanRange,
                            readOptions,
                            historicalReader,
                            scanCapture,
                            pageBudget,
                            processRecord
                        )
                    } else {
                        dataFetchType
                    }
                }
                is UpdateHistoryScan -> throw IllegalStateException("UpdateHistoryScan is only supported by scanUpdates")
            }
        }
    }
}

internal fun <DM: IsRootDataModel> shouldProcessRecord(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    key: Key<*>,
    createdVersion: ULong?,
    scanRequest: IsScanRequest<DM, *>,
    scanRange: KeyScanRanges,
    direction: Direction,
    softDeleteCache: RequestKeySoftDeleteCache? = null,
    historicalReader: HistoricalTableReader? = null
): Boolean {
    if (createdVersion == null) {
        // record was not created
        return false
    } else if (!scanRange.matchesScanKey(key.bytes, direction)) {
        return false
    }

    return !scanRequest.shouldBeFiltered(
        dbAccessor,
        columnFamilies,
        readOptions,
        key.bytes,
        0,
        key.size,
        createdVersion,
        scanRequest.toVersion,
        historicalReader = historicalReader,
        softDeleteCache = softDeleteCache
    )
}

private fun isIndexUnavailableForReference(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    indexReference: ByteArray,
    toVersion: ULong?
): Boolean {
    val columnFamily = if (toVersion == null) {
        columnFamilies.index
    } else {
        (columnFamilies as? HistoricTableColumnFamilies)?.historic?.index ?: return false
    }
    val indexKeyPrefix = createIndexKeyPrefix(indexReference)

    dbAccessor.getIterator(readOptions, columnFamily).use { iterator ->
        iterator.seek(if (toVersion == null) indexKeyPrefix else historicIndexPrefixBound(indexKeyPrefix))
        return !iterator.isValid() || !iterator.key().matchesRangePart(0, indexKeyPrefix, length = indexKeyPrefix.size)
    }
}
