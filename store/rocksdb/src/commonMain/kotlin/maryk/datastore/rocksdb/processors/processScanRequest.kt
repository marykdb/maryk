package maryk.datastore.rocksdb.processors

import maryk.core.aggregations.Aggregator
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.createCursor
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBReadContext
import maryk.datastore.rocksdb.processors.helpers.prepareProjectedQualifiers
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.getValue
import maryk.datastore.shared.Cache
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.scanResultBuffer
import maryk.datastore.shared.helpers.convertToAggregationValue

internal typealias ScanStoreAction<DM> = StoreAction<DM, ScanRequest<DM>, ValuesResponse<DM>>
internal typealias AnyScanStoreAction = ScanStoreAction<IsRootDataModel>

/** Processes a ScanRequest in a [storeAction] into a [RocksDBDataStore] */
internal fun <DM : IsRootDataModel> RocksDBDataStore.processScanRequest(
    storeAction: ScanStoreAction<DM>,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val sequentialReadOptions = readContext.sequentialReadOptions
    val scanRequest = storeAction.request
    val result = storeAction.scanResultBuffer()
    val pageBudget = result.budget
    storeAction.scanCapture?.measure(indexEntries = true, hydration = true, decoding = true, rangeEntries = true)
    val valuesWithMeta = ArrayList<ValuesWithMetaData<DM>>(scanRequest.limit.coerceIn(4u, 256u).toInt())
    val dbIndex = getDataModelId(scanRequest.dataModel)
    val columnFamilies = getColumnFamilies(dbIndex)
    // Each full row is decoded once from the request snapshot.
    val cache = if (scanRequest.select == null && readContext.usesStoreAccessor) null else Cache.forRequest(scanRequest)
    val predicateValue = if (cache == null && scanRequest.toVersion == null && scanRequest.where != null) {
        IndexPredicateValue()
    } else null

    val aggregator = scanRequest.aggregations?.let {
        Aggregator(it)
    }
    var lastEmittedKey: Key<DM>? = null
    var lastEmittedOrderKey: ByteArray? = null
    var originalWindow: IndexScanWindow? = null

    readContext.withAccessor(this) { transaction ->
        val columnToScan = if (scanRequest.toVersion != null && columnFamilies is HistoricTableColumnFamilies) {
            columnFamilies.historic.table
        } else columnFamilies.table
        val historicalReader = scanRequest.toVersion?.let { toVersion ->
            (columnFamilies as? HistoricTableColumnFamilies)?.let {
                HistoricalTableReader(transaction, it, sequentialReadOptions, toVersion)
            }
        }
        val softDeleteCache = RequestKeySoftDeleteCache(
            transaction,
            columnFamilies,
            defaultReadOptions,
            scanRequest.toVersion,
            historicalReader
        )
        var projectionPrepared = false
        var projectionQualifiers: List<ByteArray>? = null
        var rowIterator: DBIterator? = null
        var cellBuffer: ScanCellBuffer? = null
        val reuseCells = cache == null && scanRequest.toVersion == null && !hasSensitiveFields(dbIndex)
        try {
            historicalReader.use { reader ->
                // Full current reads see the exact deletion marker first in the
                // same snapshot. Transactional point reads also track conflicts.
                val filterOnRead = readContext.usesStoreAccessor && scanRequest.filterSoftDeleted &&
                    scanRequest.toVersion == null && scanRequest.select == null && scanRequest.where == null &&
                    scanRequest.order == null && aggregator == null && storeAction.scanCapture == null
                val dataFetchType = processScan(
                    scanRequest,
                    transaction,
                    columnFamilies,
                    defaultReadOptions,
                    includeSortingKey = true,
                    softDeleteCache = softDeleteCache,
                    historicalReader = reader,
                    onIndexWindow = { originalWindow = it },
                    scanCapture = storeAction.scanCapture,
                    predicateValue = predicateValue,
                    pageBudget = pageBudget,
                    filterOnRead = filterOnRead,
                ) { key, creationVersion, orderKey ->
                    storeAction.scanCapture?.hydrateRecord()
                    val cacheReader = if (cache == null) readWithoutCache else
                        { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                            cache.readValue(dbIndex, key, reference, version, valueReader)
                        }

                    if (!projectionPrepared) {
                        projectionQualifiers = if (scanRequest.toVersion == null) scanRequest.dataModel.prepareProjectedQualifiers(scanRequest.select) else null
                        projectionPrepared = true
                    }
                    val iterator = rowIterator ?: transaction.getIterator(sequentialReadOptions, columnToScan)
                        .also {
                            rowIterator = it
                            if (reuseCells) cellBuffer = ScanCellBuffer(it)
                        }
                    // Index order may jump across many primary rows in either direction.
                    // Keep the sequential walk for primary-key scans.
                    if (orderKey != null) iterator.seek(key.bytes)
                    val valuesWithMetaData = scanRequest.dataModel.readTransactionIntoValuesWithMetaDataPrepared(
                        iterator,
                        this,
                        creationVersion,
                        columnFamilies,
                        key,
                        scanRequest.select,
                        scanRequest.toVersion,
                        projectionQualifiers,
                        filterCurrentSoftDeleted = filterOnRead,
                        predicateValue = if (orderKey == null) null else predicateValue?.forRow(key.bytes),
                        cellBuffer = cellBuffer,
                        scanCapture = storeAction.scanCapture,
                        cachedRead = cacheReader
                    )?.let { values ->
                        if (scanRequest.toVersion == null) {
                            values
                        } else {
                            values.withHistoricalSoftDelete(softDeleteCache.getHistoricalState(key.bytes, creationVersion = creationVersion))
                        }
                    }
                    if (filterOnRead && valuesWithMetaData == null) return@processScan false
                    if (result.count < scanRequest.limit && valuesWithMetaData != null) {
                        valuesWithMeta.add(valuesWithMetaData)
                        result.added(valuesWithMeta)
                        lastEmittedKey = key
                        lastEmittedOrderKey = orderKey
                        storeAction.scanCapture?.emitted(orderKey)
                    }

                    aggregator?.aggregate {
                        @Suppress("UNCHECKED_CAST")
                        valuesWithMetaData?.values?.get(it as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>)
                            ?: transaction.getValue(
                                columnFamilies,
                                defaultReadOptions,
                                scanRequest.toVersion,
                                it.toStorageByteArray(key.bytes),
                                reader
                            ) { valueBytes, offset, length ->
                                valueBytes.convertToAggregationValue(it, offset, length)
                            }
                    }
                    true
                }

                storeAction.response.complete(
                    ValuesResponse(
                        dataModel = scanRequest.dataModel,
                        values = valuesWithMeta,
                        aggregations = aggregator?.toResponse(),
                        dataFetchType = dataFetchType,
                        nextCursor = lastEmittedKey
                            ?.takeIf { result.count == scanRequest.limit || pageBudget?.isFull == true }
                            ?.let {
                                scanRequest.createCursor(
                                    it,
                                    lastEmittedOrderKey,
                                    originalWindow.takeIf { dataFetchType is FetchByIndexScan },
                                )
                            },
                    )
                )
            }
        } finally {
            rowIterator?.close()
        }
    }
}
