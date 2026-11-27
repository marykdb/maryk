package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBReadContext
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.shared.Cache
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.findHardDeleteRevisions
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.sortChronologicalUpdates
import maryk.datastore.shared.updates.appendPointOpening
import maryk.datastore.shared.checkToVersion
import maryk.foundationdb.Transaction

internal typealias GetUpdatesStoreAction<DM> = StoreAction<DM, GetUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyGetUpdatesStoreAction = GetUpdatesStoreAction<IsRootDataModel>

/** Processes a GetUpdatesRequest in a [storeAction] into a [FoundationDBDataStore] */
internal fun <DM : IsRootDataModel> FoundationDBDataStore.processGetUpdatesRequest(
    storeAction: GetUpdatesStoreAction<DM>,
    cache: Cache,
    readContext: FoundationDBReadContext,
) {
    val getRequest = storeAction.request

    getRequest.checkToVersion(keepAllVersions)
    getRequest.checkMaxVersions(keepAllVersions)

    val dbIndex = getDataModelId(getRequest.dataModel)
    val tableDirs = getTableDirs(dbIndex)

    val expectedSize = getRequest.keys.size.coerceAtLeast(4)
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val viewRows = ArrayList<ValuesWithMetaData<DM>>(expectedSize)
    val includeHardDeletes = getRequest.where == null && getRequest.fromVersion > 0uL
    val hardDeleteCandidates = mutableSetOf<Key<DM>>()

    var lastResponseVersion = 0uL
    var insertionIndex = -1

    this.runReadTransaction(readContext, dbIndex) { tr ->
        keyWalk@ for (key in getRequest.keys.distinct()) {
            var getSingleValues: ((ULong?) -> ValuesWithMetaData<DM>?)? = null
            val result = run {
                val creationVersion = tr.readCreationVersion(tableDirs, key.bytes, getRequest.toVersion)
                if (includeHardDeletes && (creationVersion == null || creationVersion > getRequest.fromVersion)) {
                    hardDeleteCandidates += key
                }
                if (creationVersion == null) {
                    Pair<ULong?, DataObjectVersionedChange<DM>?>(null, null)
                } else {
                    if (getRequest.shouldBeFiltered(
                            transaction = tr,
                            tableDirs = tableDirs,
                            key = key.bytes,
                            keyOffset = 0,
                            keyLength = key.size,
                            createdVersion = creationVersion,
                            toVersion = getRequest.toVersion,
                            decryptValue = valueDecryptor
                        )
                    ) {
                        Pair<ULong?, DataObjectVersionedChange<DM>?>(null, null)
                    } else {
                        val cacheReader =
                            { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                                cache.readValue(dbIndex, key, reference, version, valueReader)
                            }

                        getSingleValues = { version ->
                            val readVersion = version.takeIf { tableDirs is HistoricTableDirectories }
                            getRequest.dataModel.readTransactionIntoValuesWithMetaData(
                                tr = tr,
                                creationVersion = creationVersion,
                                tableDirs = tableDirs,
                                key = key,
                                select = getRequest.select,
                                toVersion = readVersion,
                                cachedRead = cacheReader,
                                decryptValue = valueDecryptor,
                                readBudget = readContext.readBudget,
                            )?.withSoftDeleteState(tr, tableDirs, key.bytes, readVersion)
                        }

                        val snapshot = getSingleValues.invoke(getRequest.toVersion)
                            ?: throw StorageException("Missing primary record $key during point update read")
                        viewRows += snapshot
                        val last = snapshot.lastVersion
                        if (storeAction.isFlowSnapshotRead || getRequest.toVersion == null && last < getRequest.fromVersion) {
                            return@run Pair(last, null)
                        }

                        if (tableDirs !is HistoricTableDirectories && getRequest.fromVersion > 0uL) {
                            updates += snapshot.toAdditionUpdate(last, matchingKeys.size)
                            return@run Pair(last, null)
                        }

                        val objChanges = getRequest.dataModel.readTransactionIntoObjectChanges(
                            tr = tr,
                            creationVersion = creationVersion,
                            tableDirs = tableDirs,
                            key = key,
                            select = getRequest.select,
                            fromVersion = getRequest.fromVersion,
                            toVersion = getRequest.toVersion,
                            maxVersions = getRequest.maxVersions,
                            sortingKey = null,
                            cachedRead = cacheReader,
                            decryptValue = valueDecryptor,
                            readBudget = readContext.readBudget,
                        )

                        val fallbackChanges = if (getRequest.needsSoftDeleteFallback() && tableDirs is HistoricTableDirectories) {
                            addSoftDeleteChangeIfMissing(
                                tr = tr,
                                tableDirs = tableDirs,
                                key = key,
                                fromVersion = getRequest.fromVersion,
                                objectChange = objChanges,
                                toVersion = getRequest.toVersion,
                                maxVersions = getRequest.maxVersions,
                            )
                        } else {
                            objChanges
                        }

                        Pair(last, fallbackChanges)
                    }
                }
            }

            val (keyLastVersion, changes) = result
            if (keyLastVersion != null) {
                // Track ordered keys and response version regardless of initial changes
                lastResponseVersion = maxOf(lastResponseVersion, keyLastVersion)
                insertionIndex++
                matchingKeys.add(key)
            }

            changes?.let { oc ->
                for (versionedChange in oc.changes) {
                    val ch = versionedChange.changes
                    if (ch.contains(ObjectCreate)) {
                        getSingleValues?.invoke(versionedChange.version)?.let { valuesWithMeta ->
                            updates += AdditionUpdate(
                                key = oc.key,
                                version = versionedChange.version,
                                firstVersion = valuesWithMeta.firstVersion,
                                insertionIndex = insertionIndex,
                                isDeleted = valuesWithMeta.isDeleted,
                                values = valuesWithMeta.values
                            )
                        }
                    } else {
                        updates += ChangeUpdate(
                            key = oc.key,
                            version = versionedChange.version,
                            index = insertionIndex,
                            changes = ch
                        )
                    }
                }
            }
        }
    }
    if (hardDeleteCandidates.isNotEmpty()) {
        val deletions = runReadTransaction(readContext, dbIndex) { tr ->
            findHardDeleteRevisions(
                hardDeleteCandidates, getRequest.fromVersion, getRequest.toVersion,
                readLatest = { key -> tr.readPointHardDelete(tableDirs, key.bytes) },
                visitHistory = { visit ->
                    visitHardDeleteHistory(getRequest, tableDirs, readContext, visit = visit)
                },
                visitRetainedHistory = if (tableDirs.updateHistoryPrefix == null) { visit ->
                    visitHardDeleteHistory(getRequest, tableDirs, readContext, retainedIndex = true, visit = visit)
                } else null,
            )
        }
        for ((key, version) in deletions) {
            updates += RemovalUpdate(key, version, HardDelete)
            lastResponseVersion = maxOf(lastResponseVersion, version)
        }
    }

    updates.sortChronologicalUpdates()
    lastResponseVersion = getRequest.responseCheckpoint(lastResponseVersion)
    if (storeAction.isFlowSnapshotRead) updates.appendPointOpening(viewRows, lastResponseVersion)
    updates.add(0, OrderedKeysUpdate(
        version = lastResponseVersion,
        keys = matchingKeys,
    ))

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

private fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.withSoftDeleteState(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: ByteArray,
    toVersion: ULong?
): ValuesWithMetaData<DM> {
    if (toVersion == null) {
        return this
    }

    val deleted = isSoftDeleted(tr, tableDirs, toVersion, key)
    return if (isDeleted == deleted) this else copy(isDeleted = deleted)
}
