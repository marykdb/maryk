package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.orders.Direction
import maryk.core.query.requests.IsUpdatesRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.values.IsValuesGetter
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBReadContext
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.forEachInRangeBatch
import maryk.datastore.foundationdb.processors.helpers.getValue
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.readFilterStructure
import maryk.datastore.foundationdb.processors.helpers.readMapByReference
import maryk.datastore.foundationdb.processors.helpers.readSetByReference
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.canUseUpdateHistoryIndex
import maryk.datastore.shared.includesHardDeletesInTableWindow
import maryk.datastore.shared.Cache
import maryk.datastore.shared.HardDeleteScanWindow
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.findHardDeleteRevisions
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.appendOrderedOpeningSnapshots
import maryk.datastore.shared.updates.finishOrderedScanUpdates
import maryk.datastore.shared.updates.orderedDeparture
import maryk.foundationdb.Transaction
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.nextByteInSameLength
import maryk.foundationdb.Range as FDBRange

internal typealias ScanUpdatesStoreAction<DM> = StoreAction<DM, ScanUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyScanUpdatesStoreAction = ScanUpdatesStoreAction<IsRootDataModel>
private val nextKeySuffix = byteArrayOf(0)

/** Processes a ScanUpdatesRequest in a [storeAction] into a [FoundationDBDataStore] */
internal fun <DM : IsRootDataModel> FoundationDBDataStore.processScanUpdatesRequest(
    storeAction: ScanUpdatesStoreAction<DM>,
    cache: Cache,
    readContext: FoundationDBReadContext,
) {
    val scanRequest = storeAction.request
    val reconcileOpening = storeAction.isFlowSnapshotRead && scanRequest.orderedKeys != null
    val dbIndex = getDataModelId(scanRequest.dataModel)
    val tableDirs = getTableDirs(dbIndex)

    if (scanRequest.canUseUpdateHistoryIndex() && canUseUpdateHistoryIndex(dbIndex) && tableDirs.updateHistoryPrefix != null) {
        processUpdateHistoryScanUpdates(storeAction, cache, dbIndex, tableDirs, readContext)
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
    var sortingIndexScanRange: maryk.core.processors.datastore.scanRange.IndexableScanRanges? = null

    var insertionIndex = -1

    scanRequest.checkMaxVersions(keepAllVersions)

    fun getSingleValues(
        tr: Transaction,
        key: Key<DM>,
        creationVersion: ULong,
        version: ULong?,
        cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
        select: RootPropRefGraph<DM>? = scanRequest.select,
    ): ValuesWithMetaData<DM>? {
        val readVersion = version.takeIf { tableDirs is HistoricTableDirectories }
        return scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
            tr = tr,
            creationVersion = creationVersion,
            tableDirs = tableDirs,
            key = key,
            select = select,
            toVersion = readVersion,
            cachedRead = cacheReader,
            decryptValue = valueDecryptor,
            readBudget = readContext.readBudget,
        )?.withSoftDeleteState(tr, tableDirs, key.bytes, readVersion)
    }

    fun selectSortingKey(getter: IsValuesGetter, index: IsIndexable, keyBytes: ByteArray): ByteArray? {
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

    val dataFetchType = this.processScan(
        scanRequest = scanRequest,
        tableDirs = tableDirs,
        readContext = readContext,
        scanSetup = {
            (it as? IndexScan)?.let { indexScan ->
                sortingKeys = mutableListOf()
                sortingIndex = indexScan.index
                sortingDirection = indexScan.direction
                sortingIndexScanRange = indexScan.index.createScanRange(scanRequest.where, keyScanRange)
            }
        },
    ) { tr, key, creationVersion, sortingKey ->
            insertionIndex++

            matchingKeys.add(key)

            // Add sorting index if requested
            sortingIndex?.let { idx ->
                sortingKey?.let { indexableBytes ->
                    sortingKeys?.add(indexableBytes)
                } ?: run {
                    val getter = StoreValuesGetter(tr, tableDirs, valueDecryptor)
                    getter.moveToKey(key.bytes, scanRequest.toVersion)
                    selectSortingKey(getter, idx, key.bytes)?.let { indexableBytes ->
                        sortingKeys?.add(indexableBytes)
                    }
                }
            }

            val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                cache.readValue(dbIndex, key, reference, version, valueReader)
            }
            val cutoff = scanRequest.toVersion
            val last = if (cutoff == null) {
                tr.get(packKey(tableDirs.tablePrefix, key.bytes)).awaitResult()
                    ?.readHLCTimestampIfExact() ?: return@processScan true
            } else {
                val row = getSingleValues(tr, key, creationVersion, cutoff, cacheReader, historicalSelection)
                    ?: throw StorageException("Missing historical record $key during ordered update scan")
                historicalSnapshots?.add(row)
                row.lastVersion
            }
            matchingVersions[key] = last
            lastResponseVersion = maxOf(lastResponseVersion, last)
            if (reconcileOpening) return@processScan true
            if (scanRequest.orderedKeysSet?.contains(key) == false) return@processScan true
            if (scanRequest.toVersion == null && last < scanRequest.fromVersion) return@processScan true

            if (tableDirs !is HistoricTableDirectories && scanRequest.orderedKeys != null &&
                scanRequest.fromVersion > 0uL
            ) {
                // A current-only row cannot describe qualifiers that were removed.
                // The ordered replay helper replaces the cached row with this snapshot.
                val values = getSingleValues(tr, key, creationVersion, null, cacheReader)
                    ?: throw StorageException("Missing current record $key during ordered update replay")
                updates += values.toAdditionUpdate(last, insertionIndex)
                return@processScan true
            }

            val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                tr = tr,
                creationVersion = creationVersion,
                tableDirs = tableDirs,
                key = key,
                select = scanRequest.select,
                fromVersion = scanRequest.fromVersion,
                toVersion = scanRequest.toVersion,
                maxVersions = scanRequest.maxVersions,
                sortingKey = sortingKey,
                cachedRead = cacheReader,
                decryptValue = valueDecryptor,
                readBudget = readContext.readBudget,
            )
            val updatedObjectChange = if (scanRequest.needsSoftDeleteFallback() && tableDirs is HistoricTableDirectories) {
                addSoftDeleteChangeIfMissing(
                    tr = tr,
                    tableDirs = tableDirs,
                    key = key,
                    fromVersion = scanRequest.fromVersion,
                    objectChange = objectChange,
                    sortingKey = sortingKey,
                    toVersion = scanRequest.toVersion,
                    maxVersions = scanRequest.maxVersions,
                )
            } else {
                objectChange
            }

            updatedObjectChange?.let { oc ->
                for (versionedChange in oc.changes) {
                    val changes = versionedChange.changes
                    val update = if (changes.find { it is ObjectCreate } != null) {
                        (scanRequest.dataModel.singleCreationValues(oc, creationVersion)
                            ?: getSingleValues(tr, key, creationVersion, versionedChange.version, cacheReader))?.let { valuesWithMeta ->
                            AdditionUpdate(
                                key = oc.key,
                                version = versionedChange.version,
                                firstVersion = valuesWithMeta.firstVersion,
                                insertionIndex = insertionIndex,
                                isDeleted = valuesWithMeta.isDeleted,
                                values = valuesWithMeta.values
                            )
                        }
                    } else {
                        ChangeUpdate(
                            key = oc.key,
                            version = versionedChange.version,
                            index = insertionIndex,
                            changes = changes
                        )
                    }
                    update?.also { updates += it }
                }
            }
            true
        }

    val historyPrefix = tableDirs.updateHistoryPrefix
    var primaryViewKeys: List<Key<DM>> = matchingKeys
    if (!reconcileOpening && dataFetchType is FetchByTableScan && scanRequest.includesHardDeletesInTableWindow() &&
        historyPrefix != null && canUseUpdateHistoryIndex(dbIndex)) {
        if (scanRequest.orderedKeys != null) primaryViewKeys = matchingKeys.toList()
        val window = HardDeleteScanWindow(matchingKeys, keyScanRange, dataFetchType.direction, scanRequest.limit.toInt())
        visitHardDeleteHistory(scanRequest, tableDirs, readContext) { key, version ->
            window.offer(key, version)
            true
        }
        val mergedVersion = window.mergeInto(updates, matchingVersions)
        lastResponseVersion = if (scanRequest.orderedKeys != null) maxOf(lastResponseVersion, mergedVersion) else mergedVersion
    }
    lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)

    if (scanRequest.orderedKeys != null) runReadTransaction(readContext, dbIndex) { tr ->
        // orderedKeys reconciliation
        scanRequest.orderedKeys?.let { orderedKeys ->
            val matchingKeysSet = matchingKeys.toHashSet()
            val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let
            val deletedKeys = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }


            lastResponseVersion = reconcileRemovedKeys(
                tr, tableDirs, scanRequest, readContext, orderedKeys.subtract(matchingKeysSet).filterNot { it in deletedKeys },
                updates, lastResponseVersion,
            )

            val snapshots = historicalSnapshots ?: ArrayList<ValuesWithMetaData<DM>>(primaryViewKeys.size)
            if (historicalSnapshots == null) for (key in primaryViewKeys) {
                val creation = tr.readCreationVersion(tableDirs, key.bytes, scanRequest.toVersion) ?: continue
                val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                    cache.readValue(dbIndex, key, reference, version, valueReader)
                }
                val row = getSingleValues(tr, key, creation, scanRequest.toVersion, cacheReader) ?: continue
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

private fun <DM : IsRootDataModel> FoundationDBDataStore.reconcileRemovedKeys(
    tr: Transaction,
    directories: IsTableDirectories,
    request: ScanUpdatesRequest<DM>,
    readContext: FoundationDBReadContext,
    removedKeys: List<Key<DM>>,
    updates: MutableList<IsUpdateResponse<DM>>,
    responseVersion: ULong,
): ULong {
    val reasons = removedKeys.associateWith { key ->
        when {
            tr.readCreationVersion(directories, key.bytes, request.toVersion) == null -> {
                if (request.toVersion == null || tr.readCreationVersion(directories, key.bytes, null) == null) {
                    requireAbsentRecord(tr, directories, key.bytes)
                }
                HardDelete
            }
            request.filterSoftDeleted && isSoftDeleted(tr, directories, request.toVersion, key.bytes) -> SoftDelete
            else -> NotInRange
        }
    }
    val candidates = reasons.filterValues { it == HardDelete }.keys
    val actual = findHardDeleteRevisions(
        candidates, request.fromVersion, request.toVersion,
        readLatest = { key -> tr.readPointHardDelete(directories, key.bytes) },
        visitHistory = { visit ->
            visitHardDeleteHistory(
                request, directories, readContext,
                candidates = candidates, visit = visit,
            )
        },
        visitRetainedHistory = if (directories.updateHistoryPrefix == null) { visit ->
            visitHardDeleteHistory(
                request, directories, readContext, retainedIndex = true,
                candidates = candidates, visit = visit,
            )
        } else null,
    )
    val softDeletes = reasons.keys.mapNotNull { key ->
        if (reasons[key] != SoftDelete) null
        else tr.softDeletionRevision(directories, key, request.fromVersion, request.toVersion)?.let { key to it }
    }.toMap()
    val watermark = maxOf(responseVersion, actual.values.maxOrNull() ?: 0uL, softDeletes.values.maxOrNull() ?: 0uL)
    for (key in reasons.keys) {
        updates += key.orderedDeparture(QueryCheckpoint(watermark), actual[key], softDeletes[key])
    }
    return watermark
}

internal fun Transaction.readPointHardDelete(directories: IsTableDirectories, key: ByteArray): ULong? {
    val version = get(packKey(directories.replicationTombstonePrefix, key)).awaitResult()
        ?.readReplicationTombstoneVersion() ?: return null
    val creation = readCreationVersion(directories, key, toVersion = null)
    if (creation == null) directories.dataStore.requireAbsentRecord(this, directories, key)
    return version.takeIf { creation == null || it < creation }
}

internal fun <DM : IsRootDataModel> FoundationDBDataStore.visitHardDeleteHistory(
    request: IsUpdatesRequest<DM, *>,
    directories: IsTableDirectories,
    readContext: FoundationDBReadContext,
    retainedIndex: Boolean = false,
    candidates: Set<Key<DM>>? = null,
    visit: (Key<DM>, ULong) -> Boolean,
) {
    val indexedHistory = directories.updateHistoryPrefix
    val historyPrefix = when {
        retainedIndex -> runReadTransaction(readContext, directories.modelId) { tr ->
            retainedUpdateHistoryPrefix(tr, directories.modelId)
        } ?: return
        indexedHistory != null -> {
            if (!canUseUpdateHistoryIndex(directories.modelId)) return
            indexedHistory
        }
        directories is HistoricTableDirectories -> packKey(directories.modelPrefix, modelPendingHistoryDeletePrefix)
        else -> return
    }
    val upperVersion = request.toVersion ?: ULong.MAX_VALUE
    if (request.fromVersion > upperVersion) return
    val versionOffset = historyPrefix.size
    val keyOffset = versionOffset + VERSION_BYTE_SIZE
    val keyLength = keyOffset + request.dataModel.Meta.keyByteSize
    var start = packKey(historyPrefix, upperVersion.toReversedVersionBytes())
    val end = if (request.fromVersion == 0uL) historyPrefix.nextByteInSameLength()
        else packKey(historyPrefix, request.fromVersion.toReversedVersionBytes().nextByteInSameLength())
    while (true) {
        val batch = runReadTransaction(readContext, directories.modelId) { tr ->
            tr.forEachInRangeBatch(FDBRange(start, end), false) { row ->
                if (row.key.size == keyLength && row.value.singleOrNull() == 1.toByte()) {
                    val keyBytes = row.key.copyOfRange(keyOffset, keyLength)
                    val key = candidates?.let { keys -> request.dataModel.key(keyBytes).takeIf(keys::contains) }
                    if (candidates != null && key == null) return@forEachInRangeBatch true
                    val version = row.key.readReversedVersionBytes(versionOffset)
                    if (tr.readCreationVersion(directories, keyBytes, version) == null) {
                        if (tr.readCreationVersion(directories, keyBytes, null) == null) {
                            requireAbsentRecord(tr, directories, keyBytes)
                        }
                        return@forEachInRangeBatch visit(key ?: request.dataModel.key(keyBytes), version)
                    }
                }
                true
            }
        }
        if (batch.completed || batch.stoppedByCallback) break
        start = batch.lastKey?.let { it + nextKeySuffix } ?: break
    }
}

private fun <DM : IsRootDataModel> FoundationDBDataStore.processUpdateHistoryScanUpdates(
    storeAction: ScanUpdatesStoreAction<DM>,
    cache: Cache,
    dbIndex: UInt,
    tableDirs: IsTableDirectories,
    readContext: FoundationDBReadContext,
) {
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

    scanRequest.checkMaxVersions(keepAllVersions)

    val seenKeys = HashSet<Key<DM>>(expectedSize * 2)
    val historyPrefix = tableDirs.updateHistoryPrefix!!
    val historyStart = scanRequest.toVersion?.let { packKey(historyPrefix, it.toReversedVersionBytes()) } ?: historyPrefix
    val historyEnd = if (scanRequest.fromVersion == 0uL) {
        historyPrefix.nextByteInSameLength()
    } else {
        packKey(historyPrefix, scanRequest.fromVersion.toReversedVersionBytes().nextByteInSameLength())
    }
    fun <T> runScanTransaction(block: (Transaction) -> T): T =
        runReadTransaction(readContext, dbIndex) { tr ->
            block(tr)
        }

    fun processEntry(tr: Transaction, key: Key<DM>, version: ULong, marker: ByteArray) {
            val creationVersion = tr.readCreationVersion(tableDirs, key.bytes, scanRequest.toVersion)
            if (creationVersion == null) {
                if (!reconcileOpening && marker.singleOrNull() == 1.toByte() && scanRequest.where == null &&
                    !scanRange.keyBeforeStart(key.bytes, 0) && scanRange.keyWithinRanges(key.bytes, 0) && scanRange.matchesPartials(key.bytes) &&
                    version >= scanRequest.fromVersion
                ) {
                    if (scanRequest.toVersion == null || tr.readCreationVersion(tableDirs, key.bytes, null) == null) {
                        requireAbsentRecord(tr, tableDirs, key.bytes)
                    }
                    seenKeys.add(key)
                    updates += RemovalUpdate(
                        key = key,
                        version = version,
                        reason = HardDelete
                    )
                    lastResponseVersion = maxOf(lastResponseVersion, version)
                }
                return
            }
            if (version < creationVersion) return

            if (scanRequest.shouldBeFiltered(tr, tableDirs, key.bytes, 0, key.size, creationVersion, scanRequest.toVersion, valueDecryptor)
                || scanRange.keyBeforeStart(key.bytes, 0)
                || !scanRange.keyWithinRanges(key.bytes, 0)
                || !scanRange.matchesPartials(key.bytes)
            ) {
                seenKeys.add(key)
                return
            }

            val head = tr.get(packKey(tableDirs.tablePrefix, key.bytes)).awaitResult()?.readHLCTimestampIfExact()
            val last = head ?: scanRequest.toVersion ?: return
            // A damaged marker may represent a real live revision. Confirm it before
            // it can consume this key or displace another record in the window.
            if (version > last || marker.isNotEmpty() && version != head && version != creationVersion) return
            if (scanRequest.toVersion == null && version < last) {
                throw StorageException("Update-history index is missing the latest revision $last for $key")
            }

            seenKeys.add(key)
            matchingKeys += key
            matchingVersions[key] = version
            // The descending revision scan makes each accepted revision the new minimum.
            lowestSelectedVersion = version
            matchingOrder[key] = matchingKeys.lastIndex
            lastResponseVersion = maxOf(lastResponseVersion, last)
            if (reconcileOpening || scanRequest.orderedKeysSet?.contains(key) == false) return

            val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, readVersion: ULong, valueReader: () -> Any? ->
                cache.readValue(dbIndex, key, reference, readVersion, valueReader)
            }
            val readVersion = scanRequest.toVersion.takeIf { tableDirs is HistoricTableDirectories }

            val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                tr = tr,
                creationVersion = creationVersion,
                tableDirs = tableDirs,
                key = key,
                select = scanRequest.select,
                fromVersion = scanRequest.fromVersion,
                toVersion = scanRequest.toVersion,
                maxVersions = scanRequest.maxVersions,
                sortingKey = null,
                cachedRead = cacheReader,
                decryptValue = valueDecryptor,
                readBudget = readContext.readBudget,
            )
            val updatedObjectChange = if (scanRequest.needsSoftDeleteFallback() && tableDirs is HistoricTableDirectories) {
                addSoftDeleteChangeIfMissing(
                    tr = tr,
                    tableDirs = tableDirs,
                    key = key,
                    fromVersion = scanRequest.fromVersion,
                    objectChange = objectChange,
                    toVersion = scanRequest.toVersion,
                    maxVersions = scanRequest.maxVersions,
                )
            } else {
                objectChange
            }
            updatedObjectChange?.let { objectChange ->
                updates += objectChange.changes.mapNotNull { versionedChange ->
                    val changes = versionedChange.changes

                    if (changes.contains(ObjectCreate)) {
                        val readChangeVersion = versionedChange.version.takeIf { tableDirs is HistoricTableDirectories }
                        (scanRequest.dataModel.singleCreationValues(objectChange, creationVersion)
                            ?: scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                            tr = tr,
                            creationVersion = creationVersion,
                            tableDirs = tableDirs,
                            key = key,
                            select = scanRequest.select,
                            toVersion = readChangeVersion,
                            cachedRead = cacheReader,
                            decryptValue = valueDecryptor,
                            readBudget = readContext.readBudget,
                        )?.withSoftDeleteState(
                            tr,
                            tableDirs,
                            key.bytes,
                            readChangeVersion
                        ))?.let { valuesWithMeta ->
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
    }

    var nextStart = historyStart
    while (true) {
        val result = runScanTransaction { tr ->
            tr.forEachInRangeBatch(FDBRange(nextStart, historyEnd), false) { historyEntry ->
                val historyKey = historyEntry.key
                val versionOffset = historyPrefix.size
                if (historyKey.size != versionOffset + VERSION_BYTE_SIZE + keySize) return@forEachInRangeBatch true
                val version = historyKey.readReversedVersionBytes(versionOffset)
                if (version < scanRequest.fromVersion) return@forEachInRangeBatch false
                if (
                    matchingKeys.size.toUInt() >= scanRequest.limit &&
                    lowestSelectedVersion?.let { version < it } == true
                ) return@forEachInRangeBatch false

                val keyOffset = versionOffset + VERSION_BYTE_SIZE
                var keyReadIndex = keyOffset
                val key = scanRequest.dataModel.key {
                    historyKey[keyReadIndex++]
                }
                if (key in seenKeys) return@forEachInRangeBatch true

                processEntry(tr, key, version, historyEntry.value)
                true
            }
        }

        if (result.completed || result.stoppedByCallback) break
        nextStart = result.lastKey?.let { it + nextKeySuffix } ?: break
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

    if (scanRequest.orderedKeys != null) runReadTransaction(readContext, dbIndex) { tr ->
        scanRequest.orderedKeys?.let { orderedKeys ->
            val matchingKeysSet = matchingKeys.toHashSet()
            val orderedKeysSet = scanRequest.orderedKeysSet ?: return@let
            val deletedKeys = updates.filterIsInstance<RemovalUpdate<DM>>().mapTo(HashSet()) { it.key }


            lastResponseVersion = reconcileRemovedKeys(
                tr, tableDirs, scanRequest, readContext, orderedKeys.subtract(matchingKeysSet).filterNot { it in deletedKeys },
                updates, lastResponseVersion,
            )

            val snapshots = ArrayList<ValuesWithMetaData<DM>>(matchingKeys.size)
            for (key in matchingKeys) {
                val creation = tr.readCreationVersion(tableDirs, key.bytes, scanRequest.toVersion) ?: continue
                val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, version: ULong, valueReader: () -> Any? ->
                    cache.readValue(dbIndex, key, reference, version, valueReader)
                }
                val row = scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                    tr = tr,
                    creationVersion = creation,
                    tableDirs = tableDirs,
                    key = key,
                    select = scanRequest.select,
                    toVersion = scanRequest.toVersion,
                    cachedRead = cacheReader,
                    decryptValue = valueDecryptor,
                    readBudget = readContext.readBudget,
                )?.withSoftDeleteState(tr, tableDirs, key.bytes, scanRequest.toVersion) ?: continue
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
    }

    lastResponseVersion = scanRequest.responseCheckpoint(lastResponseVersion)
    updates.finishOrderedScanUpdates(
        matchingKeys, QueryCheckpoint(lastResponseVersion),
        sortingKeys = matchingKeys.map { Bytes(matchingVersions.getValue(it).toByteArray()) },
    )

    storeAction.response.complete(
        UpdatesResponse(
            dataModel = scanRequest.dataModel,
            updates = updates,
            orderedView = orderedViewRows?.let { InitialValuesUpdate(lastResponseVersion, it) },
            dataFetchType = FetchByUpdateHistoryIndex(),
        )
    )
}

/** A sole creation contains every selected value; mixed histories still reread that version. */
private fun <DM : IsRootDataModel> DM.singleCreationValues(
    objectChange: DataObjectVersionedChange<DM>,
    creationVersion: ULong,
): ValuesWithMetaData<DM>? {
    val creation = objectChange.changes.singleOrNull()
        ?.takeIf { it.version == creationVersion && ObjectCreate in it.changes } ?: return null
    return ValuesWithMetaData(
        key = objectChange.key,
        values = fromReplicationChanges(null, creation.changes),
        isDeleted = creation.changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: false,
        firstVersion = creationVersion,
        lastVersion = creationVersion,
    )
}


private fun ScanUpdatesRequest<*>.needsSoftDeleteFallback() =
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

/** Simple getter to compute index values for current key within a single transaction */
private class StoreValuesGetter(
    private val tr: Transaction,
    private val tableDirs: IsTableDirectories,
    private val decryptValue: DecryptValue? = null
) : IsValuesGetter {
    private lateinit var keyBytes: ByteArray
    private val cache = HashMap<IsPropertyReference<*, *, *>, Any?>(8)

    fun moveToKey(keyBytes: ByteArray, toVersion: ULong?) {
        this.keyBytes = keyBytes
        this.toVersion = toVersion
        cache.clear()
    }

    private var toVersion: ULong? = null

    override fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(
        propertyReference: IsPropertyReference<T, D, C>
    ): T? {
        if (cache.containsKey(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            return cache[propertyReference] as T?
        }

        val value = if (propertyReference is IsMapReference<*, *, *, *>) {
            @Suppress("UNCHECKED_CAST")
            tr.readMapByReference(
                tableDirs,
                keyBytes,
                propertyReference as IsMapReference<Any, Any, IsPropertyContext, *>,
                decryptValue, toVersion
            ) as T?
        } else if (toVersion == null && propertyReference is SetReference<*, *>) {
            @Suppress("UNCHECKED_CAST")
            tr.readSetByReference(
                tableDirs.tablePrefix,
                keyBytes,
                propertyReference as SetReference<Any, IsPropertyContext>
            ) as T?
        } else if (requiresStoredReferenceStructure(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            tr.readFilterStructure(tableDirs, keyBytes, propertyReference, toVersion, decryptValue) as T?
        } else {
            tr.getValue(
                tableDirs,
                toVersion,
                keyBytes,
                propertyReference.toStorageByteArray(),
                decryptValue = decryptValue
            ) { valueBytes, offset, length ->
                valueBytes.convertToValue(propertyReference, offset, length) as T?
            }
        }

        cache[propertyReference] = value
        return value
    }
}
