package maryk.datastore.rocksdb.processors

import maryk.core.aggregations.Aggregator
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.GetRequest
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBReadContext
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.prepareProjectedQualifiers
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.getValue
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.shared.RequestRecordCache
import maryk.datastore.shared.Cache
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.helpers.convertToAggregationValue
import maryk.rocksdb.ReadOptions

internal typealias GetStoreAction<DM> = StoreAction<DM, GetRequest<DM>, ValuesResponse<DM>>
private const val CREATION_READ_BATCH_SIZE = 32

internal typealias AnyGetStoreAction = GetStoreAction<IsRootDataModel>

/** Processes a GetRequest in a [storeAction] into a [RocksDBDataStore] */
internal fun <DM : IsRootDataModel> RocksDBDataStore.processGetRequest(
    storeAction: GetStoreAction<DM>,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val getRequest = storeAction.request
    val dbIndex = getDataModelId(getRequest.dataModel)
    val columnFamilies = getColumnFamilies(dbIndex)

    val aggregator = getRequest.aggregations?.let {
        Aggregator(it)
    }

    getRequest.checkToVersion(keepAllVersions)

    val valuesWithMeta = readContext.withAccessor(this) { dbAccessor ->
        val singleKey = getRequest.keys.singleOrNull()
        if (singleKey != null && getRequest.where == null && aggregator == null && readContext.usesStoreAccessor) {
            return@withAccessor listOfNotNull(readSingleRecord(getRequest, singleKey, columnFamilies, defaultReadOptions))
        }
        val singleCreation = singleKey?.let {
            readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, it.bytes, getRequest.toVersion)
        }
        if (singleKey != null && singleCreation == null) return@withAccessor emptyList()
        val valuesWithMeta = ArrayList<ValuesWithMetaData<DM>>(getRequest.keys.size.coerceAtLeast(4))
        val fullRecordGet = getRequest.where == null && aggregator == null && getRequest.select == null
        val records = if (getRequest.keys.size > 1 && getRequest.toVersion == null && fullRecordGet) {
            RequestRecordCache.create(getRequest.keys, maxValueNodes = 16_384)
        } else RequestRecordCache.create(getRequest.keys)
        val distinctFullRecords = fullRecordGet && records == null && getRequest.keys.size <= RequestRecordCache.MAX_KEYS
        val directHistoricalReads = getRequest.where == null && aggregator == null &&
            getRequest.filterSoftDeleted && readContext.usesStoreAccessor
        val directCurrentReads = getRequest.toVersion == null && fullRecordGet && getRequest.filterSoftDeleted &&
            readContext.usesStoreAccessor && getRequest.keys.size <= RequestRecordCache.MAX_KEYS
        val columnToScan = if (getRequest.toVersion != null && columnFamilies is HistoricTableColumnFamilies) {
            columnFamilies.historic.table
        } else columnFamilies.table
        val historicalReader = getRequest.toVersion?.let { toVersion ->
            (columnFamilies as? HistoricTableColumnFamilies)?.let {
                HistoricalTableReader(dbAccessor, it, readContext.sequentialReadOptions, toVersion)
            }
        }
        val softDeleteCache = when {
            historicalReader != null && directHistoricalReads -> null
            directCurrentReads || getRequest.toVersion == null && distinctFullRecords -> null
            else -> RequestKeySoftDeleteCache(dbAccessor, columnFamilies, defaultReadOptions, getRequest.toVersion, historicalReader)
        }
        val cache by lazy(LazyThreadSafetyMode.NONE) { Cache.forRequest(getRequest) }
        fun valueReaderFor(key: Key<DM>): (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any? =
            if (distinctFullRecords) readWithoutCache else { reference, version, valueReader ->
                cache.readValue(dbIndex, key, reference, version, valueReader)
            }
        var projectionPrepared = false
        var projectionQualifiers: List<ByteArray>? = null
        var iterator: DBIterator? = null
        fun recordIterator() = iterator
            ?: dbAccessor.getIterator(readContext.sequentialReadOptions, columnToScan).also { iterator = it }
        // The Native binding benefits from array MultiGet for small metadata values.
        // Use the request snapshot and leave transaction reads on the accessor so they track conflicts.
        val batchCreations = prefersBatchedCreationReads && readContext.usesStoreAccessor &&
            getRequest.toVersion == null && getRequest.keys.size >= CREATION_READ_BATCH_SIZE
        var batchStart = 0
        var creationBatch = emptyList<ByteArray?>()
        fun creationVersionAt(index: Int, key: Key<DM>): ULong? {
            if (!batchCreations) {
                return readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, key.bytes, getRequest.toVersion)
            }
            if (index >= batchStart + creationBatch.size) {
                batchStart = index
                val end = minOf(index + CREATION_READ_BATCH_SIZE, getRequest.keys.size)
                val keys = getRequest.keys.subList(index, end).map { it.bytes }
                creationBatch = db.multiGetAsList(defaultReadOptions, List(keys.size) { columnFamilies.keys }, keys)
            }
            return creationBatch[index - batchStart]?.readVersionBytesIfExact()
        }
        try {
            historicalReader.use { reader ->
                keyWalk@ for ((index, key) in getRequest.keys.withIndex()) {
                    val valuesWithMetaData = if (records?.contains(key) == true) {
                        records.get(key) ?: continue@keyWalk
                    } else {
                        val creationVersion = (if (singleKey != null) singleCreation else creationVersionAt(index, key)) ?: run { records?.put(key, null); continue@keyWalk }
                        if (reader != null && directHistoricalReads) {
                            readHistoricalRecord(
                                getRequest, key, creationVersion, columnFamilies as HistoricTableColumnFamilies,
                                defaultReadOptions, reader, valueReaderFor(key),
                            ).also { records?.put(key, it) }
                        } else if (directCurrentReads && iterator != null) {
                            readCurrentRecordFromIterator(
                                getRequest, key, creationVersion, columnFamilies, defaultReadOptions,
                                recordIterator(), valueReaderFor(key),
                            ).also { records?.put(key, it) }
                        } else {
                            // Check the first visible row before opening a record iterator.
                            if (
                                getRequest.shouldBeFiltered(
                                    dbAccessor,
                                    columnFamilies,
                                    defaultReadOptions,
                                    key.bytes,
                                    0,
                                    key.size,
                                    creationVersion,
                                    getRequest.toVersion,
                                    historicalReader = reader,
                                    softDeleteCache = softDeleteCache
                                )
                            ) {
                                records?.put(key, null)
                                continue@keyWalk
                            }

                            // Seek directly rather than advancing through unrelated collection cells.
                            val rowIterator = recordIterator()
                            rowIterator.seek(key.bytes)
                            if (!projectionPrepared) {
                                projectionQualifiers = if (getRequest.toVersion == null) getRequest.dataModel.prepareProjectedQualifiers(getRequest.select) else null
                                projectionPrepared = true
                            }
                            getRequest.dataModel.readTransactionIntoValuesWithMetaDataPrepared(
                                rowIterator,
                                this,
                                creationVersion,
                                columnFamilies,
                                key,
                                getRequest.select,
                                getRequest.toVersion,
                                projectionQualifiers,
                                cachedRead = valueReaderFor(key)
                            )?.let { values ->
                                if (getRequest.toVersion == null) {
                                    values
                                } else {
                                    values.withHistoricalSoftDelete(
                                        requireNotNull(softDeleteCache).getHistoricalState(key.bytes, creationVersion = creationVersion)
                                    )
                                }
                            }?.also { records?.put(key, it) }
                        }
                    }
                    valuesWithMetaData?.let { valuesWithMeta.add(it) }

                    aggregator?.aggregate {
                        @Suppress("UNCHECKED_CAST")
                        valuesWithMetaData?.values?.get(it as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>)
                            ?: dbAccessor.getValue(
                                columnFamilies,
                                defaultReadOptions,
                                getRequest.toVersion,
                                it.toStorageByteArray(key.bytes),
                                reader
                            ) { valueBytes, offset, length ->
                                valueBytes.convertToAggregationValue(it, offset, length)
                            }
                    }
                }
            }
        } finally {
            iterator?.close()
        }
        valuesWithMeta
    }

    storeAction.response.complete(
        ValuesResponse(
            dataModel = getRequest.dataModel,
            values = valuesWithMeta,
            aggregations = aggregator?.toResponse(),
            dataFetchType = FetchByKey,
        )
    )
}

private fun <DM : IsRootDataModel> RocksDBDataStore.readSingleRecord(
    request: GetRequest<DM>,
    key: Key<DM>,
    families: TableColumnFamilies,
    options: ReadOptions,
): ValuesWithMetaData<DM>? {
    val model = request.dataModel
    val cutoff = request.toVersion
    val keyBytes = key.bytes
    if (cutoff != null) {
        val historical = families as HistoricTableColumnFamilies
        return HistoricalTableReader(readAccessor, historical, options, cutoff).use { reader ->
            // The row seek also finds the retained creation marker on the same snapshot.
            val atMarker = reader.seekRecordMarker(keyBytes)
            val creationVersion = (if (atMarker) reader.iterator.value().readVersionBytesIfExact() else null)
                ?: readCreationVersion(readAccessor, families, options, keyBytes)
                ?: return@use null
            if (creationVersion > cutoff) return@use null
            readHistoricalRecord(request, key, creationVersion, historical, options, reader, readWithoutCache, atMarker)
        }
    }

    val creationVersion = readCreationVersion(readAccessor, families, options, keyBytes) ?: return null
    val qualifiers = model.prepareProjectedQualifiers(request.select)
    if (qualifiers != null) {
        val deleteCell = readAccessor.get(families.table, options, keyBytes + SOFT_DELETE_INDICATOR)
        if (request.filterSoftDeleted && deleteCell?.currentSoftDeleteFlag() == true) return null
        if (!readAccessor.keyExists(families.table, options, keyBytes)) {
            throw StorageException("Key does not exist while it should have existed")
        }
        var cell = -1
        var cellValue: ByteArray? = null
        return model.readCurrentRecord(
            this, creationVersion, families, key, request.select,
            getQualifier = next@{ result ->
                while (++cell < qualifiers.size) {
                    val qualifier = qualifiers[cell]
                    // The soft-delete qualifier is first in storage order.
                    cellValue = if (cell == 0) deleteCell else readAccessor.get(families.table, options, keyBytes + qualifier)
                    if (cellValue == null) continue
                    result({ qualifier[it] }, qualifier.size)
                    return@next true
                }
                false
            },
            metadataQualifier = { qualifiers[cell].singleOrNull() },
            readCell = { requireNotNull(cellValue) },
            filterSoftDeleted = false,
            cachedRead = readWithoutCache,
        )
    }

    // This single-record read owns its options and the current table has a fixed record prefix.
    options.setTotalOrderSeek(false).setPrefixSameAsStart(true)
    return readAccessor.getIterator(options, families.table).use { iterator ->
        readCurrentRecordFromIterator(request, key, creationVersion, families, options, iterator, readWithoutCache)
    }
}

private fun <DM : IsRootDataModel> RocksDBDataStore.readCurrentRecordFromIterator(
    request: GetRequest<DM>,
    key: Key<DM>,
    creationVersion: ULong,
    families: TableColumnFamilies,
    options: ReadOptions,
    iterator: DBIterator,
    cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
): ValuesWithMetaData<DM>? {
    val keyBytes = key.bytes
    iterator.seek(keyBytes)
    return try {
        request.dataModel.readTransactionIntoValuesWithMetaDataPrepared(
            iterator, this, creationVersion, families, key, request.select, null, projectionQualifiers = null,
            filterCurrentSoftDeleted = request.filterSoftDeleted,
            cachedRead = cacheReader,
        )
    } catch (error: StorageException) {
        // A deleted row may still need to be filtered when its table marker is missing.
        if (request.filterSoftDeleted && isSoftDeleted(readAccessor, families, options, null, keyBytes)) null
        else throw error
    }
}

private fun <DM : IsRootDataModel> RocksDBDataStore.readHistoricalRecord(
    request: GetRequest<DM>,
    key: Key<DM>,
    creationVersion: ULong,
    families: HistoricTableColumnFamilies,
    options: ReadOptions,
    reader: HistoricalTableReader,
    cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
    atRecordMarker: Boolean = false,
): ValuesWithMetaData<DM>? {
    val cutoff = requireNotNull(request.toVersion)
    val keyBytes = key.bytes
    var firstQualifier: ByteArray? = null
    val state = readAccessor.historicalSoftDeleteState(
        families, options, cutoff, keyBytes + SOFT_DELETE_INDICATOR, reader, creationVersion,
    ) {
        firstQualifier = reader.firstQualifierWithoutDeleteMarker(keyBytes, atRecordMarker)
        firstQualifier != null
    }
    if (request.filterSoftDeleted && state?.isDeleted == true) return null
    // When the archive lookup found no visible delete marker, it can already
    // be at the first property. The single read has verified the row marker.
    if (firstQualifier == null && atRecordMarker) firstQualifier = reader.currentQualifierWithoutDeleteMarker(keyBytes)
    if (firstQualifier == null) reader.iterator.seek(keyBytes)
    return request.dataModel.readTransactionIntoValuesWithMetaDataPrepared(
        reader.iterator, this, creationVersion, families, key, request.select, cutoff, projectionQualifiers = null,
        firstHistoricQualifier = firstQualifier,
        cachedRead = cacheReader,
    )?.withHistoricalSoftDelete(state)
}
