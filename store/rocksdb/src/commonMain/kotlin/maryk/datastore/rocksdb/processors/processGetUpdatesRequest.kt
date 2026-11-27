package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBReadContext
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.shared.Cache
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.findHardDeleteRevisions
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.sortChronologicalUpdates
import maryk.datastore.shared.updates.appendPointOpening
import maryk.datastore.shared.checkToVersion

internal typealias GetUpdatesStoreAction<DM> = StoreAction<DM, GetUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyGetUpdatesStoreAction = GetUpdatesStoreAction<IsRootDataModel>

/** Processes a GetUpdatesRequest in a [storeAction] into a [RocksDBDataStore] */
internal fun <DM : IsRootDataModel> RocksDBDataStore.processGetUpdatesRequest(
    storeAction: GetUpdatesStoreAction<DM>,
    cache: Cache,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val sequentialReadOptions = readContext.sequentialReadOptions
    val getRequest = storeAction.request

    getRequest.checkToVersion(keepAllVersions)
    getRequest.checkMaxVersions(keepAllVersions)

    val expectedSize = getRequest.keys.size.coerceAtLeast(4)
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val viewRows = ArrayList<ValuesWithMetaData<DM>>(expectedSize)
    var lastResponseVersion = 0uL
    var insertionIndex = -1

    DBAccessor(this).use { dbAccessor ->
        val dbIndex = this.getDataModelId(getRequest.dataModel)
        val columnFamilies = this.getColumnFamilies(dbIndex)
        val includeHardDeletes = getRequest.where == null && getRequest.fromVersion > 0uL
        val hardDeleteCandidates = mutableSetOf<Key<DM>>()

        val readHistory = !storeAction.isFlowSnapshotRead && (getRequest.toVersion != null || getRequest.maxVersions > 1u)
        dbAccessor.getIterator(sequentialReadOptions, columnFamilies.table).use { currentIterator ->
            val historicReadIterator = (columnFamilies as? HistoricTableColumnFamilies)
                ?.takeIf { !storeAction.isFlowSnapshotRead || getRequest.toVersion != null }
                ?.let { dbAccessor.getIterator(sequentialReadOptions, it.historic.table) }
            historicReadIterator.use { historicIterator ->
                val historicalReader = getRequest.toVersion?.let { toVersion ->
                    (columnFamilies as? HistoricTableColumnFamilies)?.let {
                        HistoricalTableReader(dbAccessor, it, sequentialReadOptions, toVersion)
                    }
                }
                historicalReader.use { reader ->
                    val softDeleteCache = RequestKeySoftDeleteCache(
                        dbAccessor,
                        columnFamilies,
                        defaultReadOptions,
                        getRequest.toVersion,
                        reader
                    )
                    val objectIterator = if (readHistory && columnFamilies is HistoricTableColumnFamilies) {
                        requireNotNull(historicIterator)
                    } else {
                        currentIterator
                    }
                    keyWalk@ for (key in getRequest.keys.distinct()) {
                        val creation = readCreationVersion(
                            dbAccessor,
                            columnFamilies,
                            defaultReadOptions,
                            key.bytes,
                            getRequest.toVersion
                        )
                        if (includeHardDeletes && (creation == null || creation > getRequest.fromVersion)) {
                            hardDeleteCandidates += key
                        }
                        creation?.let { creationVersion ->
                                if (getRequest.shouldBeFiltered(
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
                                    continue@keyWalk
                                }

                                insertionIndex++

                                matchingKeys.add(key)

                                val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                                    cache.readValue(dbIndex, key, reference, version, valueReader)
                                }

                                fun getSingleValues(version: ULong?) =
                                    run {
                                        val readVersion = version.takeIf { columnFamilies is HistoricTableColumnFamilies }
                                        val deepIterator = if (readVersion == null) {
                                            currentIterator
                                        } else {
                                            requireNotNull(historicIterator)
                                        }
                                        getRequest.dataModel.readTransactionIntoValuesWithMetaData(
                                            deepIterator,
                                            this,
                                            creationVersion,
                                            columnFamilies,
                                            key,
                                            getRequest.select,
                                            readVersion,
                                            cacheReader
                                        )?.let { values ->
                                            if (readVersion == null) values
                                            else values.withHistoricalSoftDelete(
                                                softDeleteCache.getHistoricalState(key.bytes, readVersion)
                                            )
                                        }
                                    }

                                val snapshot = getSingleValues(getRequest.toVersion)
                                    ?: throw StorageException("Missing primary record $key during point update read")
                                viewRows += snapshot
                                lastResponseVersion = maxOf(lastResponseVersion, snapshot.lastVersion)
                                if (storeAction.isFlowSnapshotRead) continue@keyWalk

                                val objectChange = getRequest.dataModel.readTransactionIntoObjectChanges(
                                    objectIterator,
                                    creationVersion,
                                    columnFamilies,
                                    key,
                                    getRequest.select,
                                    getRequest.fromVersion,
                                    getRequest.toVersion,
                                    getRequest.maxVersions,
                                    null,
                                    cacheReader,
                                    dataStore = this,
                                    dbAccessor = dbAccessor,
                                    readOptions = defaultReadOptions,
                                )
                                val updatedObjectChange = if (getRequest.needsSoftDeleteFallback() && columnFamilies is HistoricTableColumnFamilies) {
                                    addSoftDeleteChangeIfMissing(
                                        dbAccessor = dbAccessor,
                                        columnFamilies = columnFamilies,
                                        readOptions = defaultReadOptions,
                                        key = key,
                                        fromVersion = getRequest.fromVersion,
                                        toVersion = getRequest.toVersion,
                                        maxVersions = getRequest.maxVersions,
                                        objectChange = objectChange
                                    )
                                } else {
                                    objectChange
                                }
                                updatedObjectChange?.also { objectChange ->
                                    for (versionedChange in objectChange.changes) {
                                        val changes = versionedChange.changes

                                        if (changes.contains(ObjectCreate)) {
                                            getSingleValues(versionedChange.version)?.let { valuesWithMeta ->
                                                updates += AdditionUpdate(
                                                    objectChange.key,
                                                    versionedChange.version,
                                                    valuesWithMeta.firstVersion,
                                                    insertionIndex,
                                                    valuesWithMeta.isDeleted,
                                                    valuesWithMeta.values
                                                )
                                            }
                                        } else {
                                            updates += ChangeUpdate(
                                                objectChange.key,
                                                versionedChange.version,
                                                insertionIndex,
                                                changes
                                            )
                                        }
                                    }
                                }
                            }
                        }
                }
            }
        }
        val deletions = findHardDeleteRevisions(
            hardDeleteCandidates, getRequest.fromVersion, getRequest.toVersion,
            readLatest = { key -> dbAccessor.readPointHardDelete(columnFamilies, sequentialReadOptions, key.bytes) },
            visitHistory = { visit ->
                dbAccessor.visitHardDeleteHistory(getRequest, columnFamilies, sequentialReadOptions, visit = visit)
            },
            visitRetainedHistory = if (columnFamilies.updateHistory == null) { visit ->
                dbAccessor.visitHardDeleteHistory(
                    getRequest, columnFamilies, sequentialReadOptions, retainedIndex = true, visit = visit,
                )
            } else null,
        )
        for ((key, version) in deletions) {
            updates += RemovalUpdate(key, version, HardDelete)
            lastResponseVersion = maxOf(lastResponseVersion, version)
        }
    }

    // Sort all updates on version, they are before sorted on data object order and then version
    updates.sortChronologicalUpdates()

    lastResponseVersion = getRequest.responseCheckpoint(lastResponseVersion)
    if (storeAction.isFlowSnapshotRead) updates.appendPointOpening(viewRows, lastResponseVersion)

    updates.add(0,
        OrderedKeysUpdate(
            version = lastResponseVersion,
            keys = matchingKeys
        )
    )

    storeAction.response.complete(
        UpdatesResponse(
            dataModel = getRequest.dataModel,
            updates = updates,
            dataFetchType = FetchByKey,
            orderedView = if (storeAction.isFlowSnapshotRead) null else InitialValuesUpdate(lastResponseVersion, viewRows),
        )
    )
}

private fun GetUpdatesRequest<*>.needsSoftDeleteFallback() =
    toVersion != null || maxVersions > 1u || !filterSoftDeleted
