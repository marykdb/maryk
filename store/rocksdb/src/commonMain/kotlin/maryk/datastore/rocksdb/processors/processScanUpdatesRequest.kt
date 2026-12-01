package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.IndexableScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.orders.Direction
import maryk.core.query.requests.IsUpdatesRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.appendOrderedOpeningSnapshots
import maryk.datastore.shared.updates.finishOrderedScanUpdates
import maryk.datastore.shared.updates.orderedDeparture
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBReadContext
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.canUseUpdateHistoryIndex
import maryk.datastore.shared.includesHardDeletesInTableWindow
import maryk.datastore.shared.Cache
import maryk.datastore.shared.HardDeleteScanWindow
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.findHardDeleteRevisions
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ReadOptions

internal typealias ScanUpdatesStoreAction<DM> = StoreAction<DM, ScanUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyScanUpdatesStoreAction = ScanUpdatesStoreAction<IsRootDataModel>

/** Processes a ScanUpdatesRequest in a [storeAction] into a [RocksDBDataStore] */
internal fun <DM : IsRootDataModel> RocksDBDataStore.processScanUpdatesRequest(
    storeAction: ScanUpdatesStoreAction<DM>,
    cache: Cache,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val sequentialReadOptions = readContext.sequentialReadOptions
    val scanRequest = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && scanRequest.orderedKeys != null
    val dbIndex = getDataModelId(scanRequest.dataModel)
    val columnFamilies = getColumnFamilies(dbIndex)

    if (scanRequest.canUseUpdateHistoryIndex() && canUseUpdateHistoryIndex(dbIndex) && columnFamilies.updateHistory != null) {
        processUpdateHistoryScanUpdates(storeAction, cache, dbIndex, columnFamilies, readContext)
        return
    }

    val expectedSize = scanRequest.limit.toInt().coerceAtLeast(4)
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val matchingVersions = mutableMapOf<Key<DM>, ULong>()
    val historicalSnapshots = if (scanRequest.toVersion != null && scanRequest.orderedKeys != null) {
        ArrayList<ValuesWithMetaData<DM>>(expectedSize)
    } else null
    val historicalSelection by lazy {
        if (historicalSnapshots == null) scanRequest.dataModel.graph { emptyList() } else scanRequest.select
    }
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val keyScanRange = scanRequest.dataModel.createScanRange(scanRequest.where, scanRequest.startKey?.bytes, scanRequest.includeStart)

    var lastResponseVersion = 0uL
    var orderedViewRows: List<ValuesWithMetaData<DM>>? = null

    var sortingKeys: MutableList<ByteArray>? = null
    var sortingIndex: IsIndexable? = null
    var sortingDirection: Direction? = null
    var sortingIndexScanRange: IndexableScanRanges? = null

    var insertionIndex = -1
    scanRequest.checkMaxVersions(keepAllVersions)

    DBAccessor(this).use { dbAccessor ->
        dbAccessor.getIterator(sequentialReadOptions, columnFamilies.table).use { currentIterator ->
        val historicReadIterator = (columnFamilies as? HistoricTableColumnFamilies)?.let {
            dbAccessor.getIterator(sequentialReadOptions, it.historic.table)
        }
        historicReadIterator.use { historicIterator ->
        val historicalReader = scanRequest.toVersion?.let { toVersion ->
            (columnFamilies as? HistoricTableColumnFamilies)?.let {
                HistoricalTableReader(dbAccessor, it, sequentialReadOptions, toVersion)
            }
        }
        historicalReader.use { reader ->
        val softDeleteCache = RequestKeySoftDeleteCache(
            dbAccessor,
            columnFamilies,
            defaultReadOptions,
            scanRequest.toVersion,
            reader
        )
        fun getSingleValues(
            key: Key<DM>,
            creationVersion: ULong,
            version: ULong?,
            cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
            select: RootPropRefGraph<DM>? = scanRequest.select,
        ): ValuesWithMetaData<DM>? {
            val readVersion = version.takeIf { columnFamilies is HistoricTableColumnFamilies }
            val deepIterator = if (readVersion != null) {
                requireNotNull(historicIterator)
            } else {
                currentIterator
            }

            return scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                deepIterator,
                this,
                creationVersion,
                columnFamilies,
                key,
                select,
                readVersion,
                cachedRead = cacheReader
            )?.let { values ->
                if (readVersion == null) {
                    values
                } else {
                    values.withHistoricalSoftDelete(softDeleteCache.getHistoricalState(key.bytes, readVersion, creationVersion))
                }
            }
        }
        fun selectSortingKey(getter: DBAccessorStoreValuesGetter, index: IsIndexable, keyBytes: ByteArray): ByteArray? {
            val allIndexValues = index.toStorageByteArraysForIndex(getter, keyBytes)
            return allIndexValues
                .filter { indexValue ->
                    sortingIndexScanRange?.let { scanRange ->
                        scanRange.keyWithinRanges(indexValue) && scanRange.matchesPartials(indexValue)
                    } ?: true
                }
                .ifEmpty { allIndexValues }
                .let { candidateIndexValues ->
                    when (sortingDirection) {
                        Direction.ASC -> candidateIndexValues.minWithOrNull { a, b -> a compareTo b }
                        Direction.DESC -> candidateIndexValues.maxWithOrNull { a, b -> a compareTo b }
                        null -> candidateIndexValues.firstOrNull()
                    }
                }
        }
        val objectIterator = if ((scanRequest.toVersion != null || scanRequest.maxVersions > 1u) && columnFamilies is HistoricTableColumnFamilies) {
            requireNotNull(historicIterator)
        } else {
            currentIterator
        }

        val dataFetchType = processScan(
            scanRequest,
            dbAccessor,
            columnFamilies,
            defaultReadOptions,
            includeSortingKey = true,
            softDeleteCache = softDeleteCache,
            historicalReader = reader,
            scanSetup = {
                (it as? IndexScan)?.let { indexScan ->
                    sortingKeys = mutableListOf()
                    sortingIndex = indexScan.index
                    sortingDirection = indexScan.direction
                    sortingIndexScanRange = indexScan.index.createScanRange(scanRequest.where, keyScanRange)
                }
            }
        ) { key, creationVersion, sortingKey ->
            insertionIndex++

            matchingKeys.add(key)

            // Add sorting index
            sortingIndex?.let {
                sortingKey?.let { indexableBytes ->
                    sortingKeys?.add(indexableBytes)
                } ?: DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions).use { storeGetter ->
                    storeGetter.moveToKey(key.bytes, dbAccessor, scanRequest.toVersion)

                    selectSortingKey(storeGetter, it, key.bytes)?.let { indexableBytes ->
                        sortingKeys?.add(indexableBytes)
                    }
                }
            }

            val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                cache.readValue(dbIndex, key, reference, version, valueReader)
            }
            val cutoff = scanRequest.toVersion
            val lastVersion = if (cutoff == null) {
                val latestKey = key.bytes + LAST_VERSION_INDICATOR
                val latestLength = dbAccessor.get(columnFamilies.table, defaultReadOptions, latestKey, recyclableByteArray)
                recyclableByteArray.readVersionBytesIfExact(latestLength) ?: return@processScan true
            } else {
                val row = getSingleValues(key, creationVersion, cutoff, cacheReader, historicalSelection)
                    ?: throw StorageException("Missing historical record $key during ordered update scan")
                historicalSnapshots?.add(row)
                row.lastVersion
            }
            matchingVersions[key] = lastVersion
            lastResponseVersion = maxOf(lastResponseVersion, lastVersion)
            if (reconcileOpening) return@processScan true
            if (scanRequest.orderedKeysSet?.contains(key) == false) return@processScan true

            val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                objectIterator,
                creationVersion,
                columnFamilies,
                key,
                scanRequest.select,
                scanRequest.fromVersion,
                scanRequest.toVersion,
                scanRequest.maxVersions,
                sortingKey,
                cacheReader,
                dataStore = this,
                dbAccessor = dbAccessor,
                readOptions = defaultReadOptions,
            )
            val updatedObjectChange = if (scanRequest.needsSoftDeleteFallback() && columnFamilies is HistoricTableColumnFamilies) {
                addSoftDeleteChangeIfMissing(
                    dbAccessor = dbAccessor,
                    columnFamilies = columnFamilies,
                    readOptions = defaultReadOptions,
                    key = key,
                    fromVersion = scanRequest.fromVersion,
                    toVersion = scanRequest.toVersion,
                    maxVersions = scanRequest.maxVersions,
                    objectChange = objectChange,
                    sortingKey = sortingKey
                )
            } else {
                objectChange
            }
            updatedObjectChange?.let { objectChange ->
                updates += objectChange.changes.mapNotNull { versionedChange ->
                    val changes = versionedChange.changes

                    if (changes.contains(ObjectCreate)) {
                        getSingleValues(key, creationVersion, versionedChange.version, cacheReader)?.let { valuesWithMeta ->
                            AdditionUpdate(
                                key = objectChange.key,
                                version = versionedChange.version,
                                firstVersion = valuesWithMeta.firstVersion,
                                insertionIndex = insertionIndex,
                                isDeleted = valuesWithMeta.isDeleted,
                                values = valuesWithMeta.values
                            )
                        }
                    } else {
                        ChangeUpdate(
                            key = objectChange.key,
                            version = versionedChange.version,
                            index = insertionIndex,
                            changes = changes
                        )
                    }
                }
            }
            true
        }

        val updateHistory = columnFamilies.updateHistory
        var primaryViewKeys: List<Key<DM>> = matchingKeys
        if (!reconcileOpening && dataFetchType is FetchByTableScan && scanRequest.includesHardDeletesInTableWindow() &&
            updateHistory != null && canUseUpdateHistoryIndex(dbIndex)) {
            if (scanRequest.orderedKeys != null) primaryViewKeys = matchingKeys.toList()
            val window = HardDeleteScanWindow(matchingKeys, keyScanRange, dataFetchType.direction, scanRequest.limit.toInt())
            dbAccessor.visitHardDeleteHistory(scanRequest, columnFamilies, sequentialReadOptions) { key, version ->
                window.offer(key, version)
                true
            }
            val mergedVersion = window.mergeInto(updates, matchingVersions)
            lastResponseVersion = if (scanRequest.orderedKeys != null) maxOf(lastResponseVersion, mergedVersion) else mergedVersion
        }
        lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)

        scanRequest.orderedKeys?.let { orderedKeys ->
            val matchingKeysSet = matchingKeys.toHashSet()
            val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let
            val deletedKeys = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }


            lastResponseVersion = reconcileRemovedKeys(
                dbAccessor, columnFamilies, scanRequest, readContext, softDeleteCache,
                orderedKeys.subtract(matchingKeysSet).filterNot { it in deletedKeys }, updates, lastResponseVersion,
            )

            val snapshots = historicalSnapshots ?: ArrayList<ValuesWithMetaData<DM>>(primaryViewKeys.size)
            if (historicalSnapshots == null) for (key in primaryViewKeys) {
                val creation = readCreationVersion(
                    dbAccessor, columnFamilies, defaultReadOptions, key.bytes, scanRequest.toVersion,
                ) ?: continue
                val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                    cache.readValue(dbIndex, key, reference, version, valueReader)
                }
                val row = getSingleValues(key, creation, scanRequest.toVersion, cacheReader) ?: continue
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

        updates.finishOrderedScanUpdates(
            matchingKeys, QueryCheckpoint(lastResponseVersion),
            sortingKeys = sortingKeys?.map { Bytes(it) },
        )

        storeAction.response.complete(
            UpdatesResponse(
                dataModel = scanRequest.dataModel,
                updates = updates,
                orderedView = orderedViewRows?.let { InitialValuesUpdate(lastResponseVersion, it) },
                dataFetchType = dataFetchType,
            )
        )
        }
        }
        }
    }
}

private fun <DM : IsRootDataModel> RocksDBDataStore.reconcileRemovedKeys(
    dbAccessor: DBAccessor,
    families: TableColumnFamilies,
    request: ScanUpdatesRequest<DM>,
    readContext: RocksDBReadContext,
    softDeleteCache: RequestKeySoftDeleteCache,
    removedKeys: List<Key<DM>>,
    updates: MutableList<IsUpdateResponse<DM>>,
    responseVersion: ULong,
): ULong {
    val reasons = removedKeys.associateWith { key ->
        when {
            softDeleteCache.getCreationVersion(key.bytes) == null -> {
                if (request.toVersion == null || readCreationVersion(dbAccessor, families, readContext.defaultReadOptions, key.bytes) == null) {
                    requireAbsentRecord(dbAccessor, families, key.bytes, readContext.sequentialReadOptions)
                }
                HardDelete
            }
            request.filterSoftDeleted && softDeleteCache.get(key.bytes) -> SoftDelete
            else -> NotInRange
        }
    }
    val candidates = reasons.filterValues { it == HardDelete }.keys
    val actual = findHardDeleteRevisions(
        candidates, request.fromVersion, request.toVersion,
        readLatest = { key -> dbAccessor.readPointHardDelete(families, readContext.sequentialReadOptions, key.bytes) },
        visitHistory = { visit ->
            dbAccessor.visitHardDeleteHistory(
                request, families, readContext.sequentialReadOptions,
                candidates = candidates, visit = visit,
            )
        },
        visitRetainedHistory = if (families.updateHistory == null) { visit ->
            dbAccessor.visitHardDeleteHistory(
                request, families, readContext.sequentialReadOptions, retainedIndex = true,
                candidates = candidates, visit = visit,
            )
        } else null,
    )
    val softDeletes = reasons.keys.mapNotNull { key ->
        if (reasons[key] != SoftDelete) null
        else dbAccessor.softDeletionRevision(families, readContext.sequentialReadOptions, key.bytes, request.fromVersion, request.toVersion)?.let { key to it }
    }.toMap()
    val watermark = maxOf(responseVersion, actual.values.maxOrNull() ?: 0uL, softDeletes.values.maxOrNull() ?: 0uL)
    for (key in reasons.keys) {
        updates += key.orderedDeparture(QueryCheckpoint(watermark), actual[key], softDeletes[key])
    }
    return watermark
}

internal fun DBAccessor.readPointHardDelete(
    families: TableColumnFamilies, readOptions: ReadOptions, key: ByteArray,
): ULong? {
    val version = get(families.replicationTombstones, readOptions, key)?.readReplicationTombstoneVersion() ?: return null
    val creation = readCreationVersion(this, families, readOptions, key)
    if (creation == null) dataStore.requireAbsentRecord(this, families, key, readOptions)
    return version.takeIf { creation == null || it < creation }
}

internal fun <DM : IsRootDataModel> DBAccessor.visitHardDeleteHistory(
    request: IsUpdatesRequest<DM, *>,
    families: TableColumnFamilies,
    readOptions: ReadOptions,
    retainedIndex: Boolean = false,
    candidates: Set<Key<DM>>? = null,
    visit: (Key<DM>, ULong) -> Boolean,
) {
    val indexedHistory = if (retainedIndex) {
        dataStore.retainedUpdateHistory(families.modelId) ?: return
    } else {
        families.updateHistory?.also {
            if (!dataStore.canUseUpdateHistoryIndex(families.modelId)) return
        }
    }
    val prefix = if (indexedHistory != null) byteArrayOf() else {
        if (families !is HistoricTableColumnFamilies) return
        modelPendingHistoryDeletePrefix
    }
    val upperVersion = request.toVersion ?: ULong.MAX_VALUE
    if (request.fromVersion > upperVersion) return
    val keyOffset = prefix.size + VERSION_BYTE_SIZE
    val keyLength = keyOffset + request.dataModel.Meta.keyByteSize
    getIterator(readOptions, indexedHistory ?: families.model).use { iterator ->
        iterator.seek(prefix + upperVersion.toReversedVersionBytes())
        while (iterator.isValid()) {
            val row = iterator.key()
            if (prefix.isNotEmpty() && !row.matchesRangePart(0, prefix, sourceLength = row.size, length = prefix.size)) break
            if (row.size == keyLength) {
                val version = row.readReversedVersionBytes(prefix.size)
                if (version < request.fromVersion) break
                if (iterator.value().singleOrNull() == 1.toByte()) {
                    val keyBytes = row.copyOfRange(keyOffset, keyLength)
                    val key = candidates?.let { keys -> request.dataModel.key(keyBytes).takeIf(keys::contains) }
                    if ((candidates == null || key != null) &&
                        readCreationVersion(this, families, readOptions, keyBytes, version) == null
                    ) {
                        if (readCreationVersion(this, families, readOptions, keyBytes) == null) {
                            dataStore.requireAbsentRecord(this, families, keyBytes, readOptions)
                        }
                        if (!visit(key ?: request.dataModel.key(keyBytes), version)) break
                    }
                }
            }
            iterator.next()
        }
    }
}

private fun <DM : IsRootDataModel> RocksDBDataStore.processUpdateHistoryScanUpdates(
    storeAction: ScanUpdatesStoreAction<DM>,
    cache: Cache,
    dbIndex: UInt,
    columnFamilies: TableColumnFamilies,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val sequentialReadOptions = readContext.sequentialReadOptions
    val scanRequest = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && scanRequest.orderedKeys != null
    val keySize = scanRequest.dataModel.Meta.keyByteSize
    val expectedSize = scanRequest.limit.toInt().coerceAtLeast(4)
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val matchingVersions = mutableMapOf<Key<DM>, ULong>()
    val matchingOrder = mutableMapOf<Key<DM>, Int>()
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val scanRange = scanRequest.dataModel.createScanRange(scanRequest.where, scanRequest.startKey?.bytes, scanRequest.includeStart)
    var lastResponseVersion = 0uL
    var lowestSelectedVersion: ULong? = null
    var orderedViewRows: List<ValuesWithMetaData<DM>>? = null

    DBAccessor(this).use { dbAccessor ->
        val currentReadIterator = dbAccessor.getIterator(sequentialReadOptions, columnFamilies.table)
        val historicReadIterator = (columnFamilies as? HistoricTableColumnFamilies)?.let {
            dbAccessor.getIterator(sequentialReadOptions, it.historic.table)
        }

        currentReadIterator.use { currentIterator ->
            historicReadIterator.use { historicIterator ->
                val historicalReader = scanRequest.toVersion?.let { toVersion ->
                    (columnFamilies as? HistoricTableColumnFamilies)?.let {
                        HistoricalTableReader(dbAccessor, it, sequentialReadOptions, toVersion)
                    }
                }
                historicalReader.use { reader ->
                val softDeleteCache = RequestKeySoftDeleteCache(
                    dbAccessor,
                    columnFamilies,
                    defaultReadOptions,
                    scanRequest.toVersion,
                    reader
                )
                fun getSingleValues(
                    key: Key<DM>,
                    creationVersion: ULong,
                    version: ULong?,
                    cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?
                ): ValuesWithMetaData<DM>? {
                    val readVersion = version.takeIf { columnFamilies is HistoricTableColumnFamilies }
                    val valueIterator = if (readVersion != null) {
                        requireNotNull(historicIterator)
                    } else {
                        currentIterator
                    }

                    return scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                        valueIterator,
                        this,
                        creationVersion,
                        columnFamilies,
                        key,
                        scanRequest.select,
                        readVersion,
                        cachedRead = cacheReader
                    )?.let { values ->
                        if (readVersion == null) {
                            values
                        } else {
                            values.withHistoricalSoftDelete(softDeleteCache.getHistoricalState(key.bytes, readVersion, creationVersion))
                        }
                    }
                }

                val objectIterator = if ((scanRequest.toVersion != null || scanRequest.maxVersions > 1u) && columnFamilies is HistoricTableColumnFamilies) {
                    requireNotNull(historicIterator)
                } else {
                    currentIterator
                }

                scanRequest.checkMaxVersions(keepAllVersions)
                dbAccessor.getIterator(defaultReadOptions, columnFamilies.updateHistory!!).use { historyIterator ->
                    val seenKeys = HashSet<Key<DM>>(expectedSize * 2)

                    when (val toVersion = scanRequest.toVersion) {
                        null -> historyIterator.seekToFirst()
                        else -> historyIterator.seek(toVersion.toReversedVersionBytes())
                    }

                    while (historyIterator.isValid()) {
                        val historyKey = historyIterator.key()
                        if (historyKey.size != VERSION_BYTE_SIZE + keySize) {
                            historyIterator.next()
                            continue
                        }
                        val version = historyKey.readReversedVersionBytes(0)
                        if (version < scanRequest.fromVersion) {
                            break
                        }
                        if (
                            matchingKeys.size.toUInt() >= scanRequest.limit &&
                            lowestSelectedVersion?.let { version < it } == true
                        ) {
                            break
                        }

                        var keyReadIndex = VERSION_BYTE_SIZE
                        val key = scanRequest.dataModel.key {
                            historyKey[keyReadIndex++]
                        }
                        if (key in seenKeys) {
                            historyIterator.next()
                            continue
                        }

                        val marker = historyIterator.value()
                        val creationVersion = readCreationVersion(
                            dbAccessor,
                            columnFamilies,
                            defaultReadOptions,
                            key.bytes,
                            scanRequest.toVersion
                        )
                        if (creationVersion == null) {
                            if (!reconcileOpening && marker.singleOrNull() == 1.toByte() && scanRequest.where == null &&
                                !scanRange.keyBeforeStart(key.bytes, 0) && scanRange.keyWithinRanges(key.bytes, 0) && scanRange.matchesPartials(key.bytes) &&
                                version >= scanRequest.fromVersion
                            ) {
                                if (scanRequest.toVersion == null || readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, key.bytes) == null) {
                                    requireAbsentRecord(dbAccessor, columnFamilies, key.bytes, sequentialReadOptions)
                                }
                                seenKeys.add(key)
                                updates += RemovalUpdate(
                                    key = key,
                                    version = version,
                                    reason = HardDelete
                                )
                                lastResponseVersion = maxOf(lastResponseVersion, version)
                            }
                            historyIterator.next()
                            continue
                        }
                        if (version < creationVersion) {
                            historyIterator.next()
                            continue
                        }

                        if (scanRequest.shouldBeFiltered(
                                dbAccessor,
                                columnFamilies,
                                defaultReadOptions,
                                key.bytes,
                                0,
                                key.size,
                                creationVersion,
                                scanRequest.toVersion,
                                historicalReader = reader,
                                softDeleteCache = softDeleteCache
                            )
                            || scanRange.keyBeforeStart(key.bytes, 0)
                            || !scanRange.keyWithinRanges(key.bytes, 0)
                            || !scanRange.matchesPartials(key.bytes)
                        ) {
                            seenKeys.add(key)
                            historyIterator.next()
                            continue
                        }

                        val latestKey = key.bytes + LAST_VERSION_INDICATOR
                        val latestLength = dbAccessor.get(columnFamilies.table, defaultReadOptions, latestKey, recyclableByteArray)
                        val head = recyclableByteArray.readVersionBytesIfExact(latestLength)
                        val lastVersion = head ?: scanRequest.toVersion
                        // A damaged marker may represent a real live revision. Confirm it before
                        // it can consume this key or displace another record in the window.
                        if (lastVersion == null || version > lastVersion ||
                            marker.isNotEmpty() && version != head && version != creationVersion
                        ) {
                            historyIterator.next()
                            continue
                        }
                        if (scanRequest.toVersion == null && version < lastVersion) {
                            throw StorageException("Update-history index is missing the latest revision $lastVersion for $key")
                        }

                        seenKeys.add(key)
                        matchingKeys += key
                        matchingVersions[key] = version
                        // The descending revision scan makes each accepted revision the new minimum.
                        lowestSelectedVersion = version
                        matchingOrder[key] = matchingKeys.lastIndex
                        lastResponseVersion = maxOf(lastResponseVersion, lastVersion)
                        if (reconcileOpening || scanRequest.orderedKeysSet?.contains(key) == false) {
                            historyIterator.next()
                            continue
                        }

                        val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, readVersion: ULong, valueReader: () -> Any? ->
                            cache.readValue(dbIndex, key, reference, readVersion, valueReader)
                        }

                        val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                            objectIterator,
                            creationVersion,
                            columnFamilies,
                            key,
                            scanRequest.select,
                            scanRequest.fromVersion,
                            scanRequest.toVersion,
                            scanRequest.maxVersions,
                            null,
                            cacheReader,
                            dataStore = this,
                            dbAccessor = dbAccessor,
                            readOptions = defaultReadOptions,
                        )
                        val updatedObjectChange = if (scanRequest.needsSoftDeleteFallback() && columnFamilies is HistoricTableColumnFamilies) {
                            addSoftDeleteChangeIfMissing(
                                dbAccessor = dbAccessor,
                                columnFamilies = columnFamilies,
                                readOptions = defaultReadOptions,
                                key = key,
                                fromVersion = scanRequest.fromVersion,
                                toVersion = scanRequest.toVersion,
                                maxVersions = scanRequest.maxVersions,
                                objectChange = objectChange
                            )
                        } else {
                            objectChange
                        }
                        updatedObjectChange?.let { objectChange ->
                            updates += objectChange.changes.mapNotNull { versionedChange ->
                                val changes = versionedChange.changes

                                if (changes.contains(ObjectCreate)) {
                                    getSingleValues(key, creationVersion, versionedChange.version, cacheReader)?.let { valuesWithMeta ->
                                        AdditionUpdate(
                                            key = objectChange.key,
                                            version = versionedChange.version,
                                            firstVersion = valuesWithMeta.firstVersion,
                                            insertionIndex = matchingKeys.lastIndex,
                                            isDeleted = valuesWithMeta.isDeleted,
                                            values = valuesWithMeta.values
                                        )
                                    }
                                } else {
                                    ChangeUpdate(
                                        key = objectChange.key,
                                        version = versionedChange.version,
                                        index = matchingKeys.lastIndex,
                                        changes = changes
                                    )
                                }
                            }
                        }
                        historyIterator.next()
                    }
                }

                matchingKeys.sortWith(
                    compareByDescending<Key<DM>> { matchingVersions[it] ?: 0uL }
                        .thenByDescending { matchingOrder[it] ?: -1 }
                )
                if (matchingKeys.size.toUInt() > scanRequest.limit) {
                    val keptKeys = matchingKeys.take(scanRequest.limit.toInt()).toHashSet()
                    matchingKeys.subList(scanRequest.limit.toInt(), matchingKeys.size).clear()
                    updates.removeAll { update ->
                        when (update) {
                            is AdditionUpdate<*> -> update.key !in keptKeys
                            is ChangeUpdate<*> -> update.key !in keptKeys
                            is RemovalUpdate<*> -> update.key !in keptKeys
                            else -> false
                        }
                    }
                }
                lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)

                scanRequest.orderedKeys?.let { orderedKeys ->
                    val matchingKeysSet = matchingKeys.toHashSet()
                    val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let
                    val deletedKeys = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }


                    lastResponseVersion = reconcileRemovedKeys(
                        dbAccessor, columnFamilies, scanRequest, readContext, softDeleteCache,
                        orderedKeys.subtract(matchingKeysSet).filterNot { it in deletedKeys }, updates, lastResponseVersion,
                    )

                    val snapshots = ArrayList<ValuesWithMetaData<DM>>(matchingKeys.size)
                    for (key in matchingKeys) {
                        val creation = readCreationVersion(
                            dbAccessor, columnFamilies, defaultReadOptions, key.bytes, scanRequest.toVersion,
                        ) ?: continue
                        val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                            cache.readValue(dbIndex, key, reference, version, valueReader)
                        }
                        val row = getSingleValues(key, creation, scanRequest.toVersion, cacheReader) ?: continue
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
                updates.finishOrderedScanUpdates(
                    matchingKeys, QueryCheckpoint(lastResponseVersion),
                    sortingKeys = matchingKeys.map { Bytes(matchingVersions.getValue(it).toByteArray()) },
                )
                }
            }
        }
    }

    storeAction.response.complete(
        UpdatesResponse(
            dataModel = scanRequest.dataModel,
            updates = updates,
            orderedView = orderedViewRows?.let { InitialValuesUpdate(lastResponseVersion, it) },
            dataFetchType = FetchByUpdateHistoryIndex(),
        )
    )
}


private fun ScanUpdatesRequest<*>.needsSoftDeleteFallback() =
    toVersion != null || maxVersions > 1u || !filterSoftDeleted
