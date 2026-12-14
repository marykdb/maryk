package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.rocksdb.TransactionRevisionKey
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBReadContext
import maryk.datastore.rocksdb.recordHistoryPrefix
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.firstHistoricQualifierWithoutDeleteMarker
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.processors.helpers.readHistoricalMetadata
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.Cache
import maryk.datastore.shared.UpdateHistoryErasureRevisionKey
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.datastore.shared.UpdateHistoryIndexRows
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Excluded
import maryk.datastore.shared.UpdateHistoryIndexEligibility.HardDelete as EligibleHardDelete
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Record
import maryk.datastore.shared.updateHistoryLifetimeKey
import maryk.datastore.shared.usesReferencedHistoryFilter
import maryk.datastore.shared.UpdateHistoryPaging
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.lib.extensions.compare.compareTo
import maryk.datastore.shared.StoreAction
import maryk.rocksdb.rocksDBNotFound

internal typealias ScanUpdateHistoryStoreAction<DM> = StoreAction<DM, IsUpdateHistoryRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyScanUpdateHistoryStoreAction = ScanUpdateHistoryStoreAction<IsRootDataModel>

internal suspend fun <DM : IsRootDataModel> RocksDBDataStore.processScanUpdateHistoryRequest(
    storeAction: ScanUpdateHistoryStoreAction<DM>,
    cache: Cache,
    readContext: RocksDBReadContext,
) {
    val defaultReadOptions = readContext.defaultReadOptions
    val sequentialReadOptions = readContext.sequentialReadOptions
    val verification = storeAction.request as? VerifiedUpdateHistoryRequest<DM>
    val scanRequest = verification?.query ?: storeAction.request
    val paging = UpdateHistoryPaging(scanRequest, requiresIndexVerification = verification != null)
    val dbIndex = getDataModelId(scanRequest.dataModel)
    val columnFamilies = getColumnFamilies(dbIndex)
    val historicColumnFamilies = columnFamilies as? HistoricTableColumnFamilies
        ?: throw updateHistoryNotAvailable()

    if (!canUseUpdateHistoryIndex(dbIndex) || columnFamilies.updateHistory == null) {
        throw updateHistoryNotAvailable()
    }

    fun matchesHistoryFilter(
        accessor: DBAccessor, key: ByteArray, version: ULong, creationVersion: ULong, checkSoftDelete: Boolean = true,
    ): Boolean = !scanRequest.shouldBeFiltered(
        accessor, historicColumnFamilies, defaultReadOptions, key, 0, key.size, creationVersion, version,
        checkSoftDelete = checkSoftDelete,
    )

    val readIndex: UpdateHistoryIndexRows = { start, end, checkEligibility, visit ->
        DBAccessor(this).use { accessor ->
            accessor.getIterator(sequentialReadOptions, columnFamilies.updateHistory).use { rows ->
                if (start == null) rows.seekToFirst() else rows.seek(start)
                while (rows.isValid()) {
                    val row = rows.key()
                    if (end != null && row >= end) break
                    val hardDeleteMarker = rows.value().singleOrNull() == 1.toByte()
                    var lifetime: ByteArray? = null
                    val eligibility = if (checkEligibility?.invoke(row) == true) {
                        val key = row.copyOfRange(VERSION_BYTE_SIZE, row.size)
                        val version = row.readReversedVersionBytes(0)
                        val creation = readCreationVersion(accessor, historicColumnFamilies, defaultReadOptions, key, version)
                        when {
                            creation != null && matchesHistoryFilter(accessor, key, version, creation) -> {
                                lifetime = accessor.get(columnFamilies.model, defaultReadOptions, updateHistoryLifetimeKey(key))
                                Record
                            }
                            creation != null -> Excluded
                            scanRequest.where == null && hardDeleteMarker -> EligibleHardDelete
                            else -> Excluded
                        }
                    } else Excluded
                    visit(row, hardDeleteMarker, eligibility, lifetime)
                    rows.next()
                }
            }
        }
    }
    val erasureRevision = db.get(columnFamilies.model, defaultReadOptions, UpdateHistoryErasureRevisionKey.bytes)?.let(::Bytes)
    val replayRevision = db.get(columnFamilies.model, defaultReadOptions, UpdateHistoryReplayRevisionKey.bytes)?.let(::Bytes)
    val filterRevision = if (scanRequest.usesReferencedHistoryFilter()) {
        Bytes(db.get(transactionMetadataHandle, defaultReadOptions, TransactionRevisionKey) ?: byteArrayOf())
    } else null
    val verified = if (paging.requiresIndexVerification) {
        updateHistoryScanIntegrity.prepare(dbIndex, scanRequest, paging, erasureRevision, filterRevision, replayRevision, readIndex) {
            checkUpdateHistoryIndex(dbIndex, repair = false, readOptions = defaultReadOptions, scope = it)
        }
    } else null
    val readFence = if (verified == null) paging.readFence(erasureRevision, filterRevision, replayRevision) else null
    val expectedSize = scanRequest.limit.coerceIn(4u, 256u).toInt()
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val keySize = scanRequest.dataModel.Meta.keyByteSize
    val pointKey = scanRequest.historyKey.takeUnless { paging.requiresIndexVerification }

    DBAccessor(this).use { dbAccessor ->
        val historicalReader = scanRequest.toVersion?.takeIf { pointKey == null }?.let { toVersion ->
            HistoricalTableReader(dbAccessor, historicColumnFamilies, sequentialReadOptions, toVersion)
        }
        val softDeleteCache = RequestKeySoftDeleteCache(
            dbAccessor,
            historicColumnFamilies,
            defaultReadOptions,
            scanRequest.toVersion,
            historicalReader
        )
        historicalReader.use {
        dbAccessor.getIterator(sequentialReadOptions, historicColumnFamilies.historic.table).use { valuesIterator ->
        val pointSoftDeleteQualifier = pointKey?.bytes?.plus(SOFT_DELETE_INDICATOR)
        val pointHasCurrentMarker by lazy(LazyThreadSafetyMode.NONE) {
            pointSoftDeleteQualifier?.let { dbAccessor.keyExists(columnFamilies.table, defaultReadOptions, it) } == true
        }
        val pointHasNoSoftDelete by lazy(LazyThreadSafetyMode.NONE) {
            val keyBytes = pointKey?.bytes ?: return@lazy false
            if (pointHasCurrentMarker) return@lazy false
            valuesIterator.seek(keyBytes)
            // The creation marker and first qualifier also rule out an archived marker.
            val atMarker = valuesIterator.isValid() && valuesIterator.key().contentEquals(keyBytes)
            valuesIterator.firstHistoricQualifierWithoutDeleteMarker(keyBytes, atMarker) != null
        }
        val pointCurrentMarker by lazy(LazyThreadSafetyMode.NONE) {
            if (!pointHasCurrentMarker) return@lazy null
            val bytes = ByteArray(VERSION_BYTE_SIZE + 1)
            val size = dbAccessor.get(columnFamilies.table, defaultReadOptions, requireNotNull(pointSoftDeleteQualifier), bytes)
            if (size == rocksDBNotFound) null else bytes to size
        }
        var pointStateCutoff: ULong? = null
        var pointStateCreation: ULong? = null
        var pointState: HistoricalSoftDeleteState? = null
        fun pointSoftDeleteState(version: ULong, creationVersion: ULong): HistoricalSoftDeleteState? {
            if (pointHasNoSoftDelete) return null
            val cutoff = pointStateCutoff
            val state = pointState
            // Within one lifetime, the resolved marker also applies to cutoffs
            // between its own revision and the cutoff that found it.
            if (cutoff != null && pointStateCreation == creationVersion &&
                version <= cutoff && (state == null || version >= state.version)
            ) return state

            // Row decoding positions the iterator from scratch, so metadata can use it
            // between revisions without opening another iterator for each cutoff.
            val marker = pointCurrentMarker
            return mergeHistoricalSoftDeleteState(marker?.first, version, creationVersion, marker?.second ?: rocksDBNotFound) { read ->
                valuesIterator.readHistoricalMetadata(requireNotNull(pointSoftDeleteQualifier), version, read)
            }.also {
                pointStateCutoff = version
                pointStateCreation = creationVersion
                pointState = it
            }
        }

        fun getSingleValues(
            key: Key<DM>,
            creationVersion: ULong,
            version: ULong,
            cacheReader: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?
        ): ValuesWithMetaData<DM>? =
            scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                iterator = valuesIterator,
                dataStore = this,
                creationVersion = creationVersion,
                columnFamilies = historicColumnFamilies,
                key = key,
                select = scanRequest.select,
                toVersion = version,
                cachedRead = cacheReader
            )?.let { values ->
                if (scanRequest.filterSoftDeleted || pointHasNoSoftDelete) {
                    values
                } else {
                    val state = if (pointKey == null) softDeleteCache.getHistoricalState(key.bytes, version, values.firstVersion)
                    else pointSoftDeleteState(version, values.firstVersion)
                    values.withHistoricalSoftDelete(state)
                }
            }

        val pointCreation = pointKey?.let { key ->
            readCreationVersion(dbAccessor, historicColumnFamilies, defaultReadOptions, key.bytes, ULong.MAX_VALUE).also {
                if (it == null) requireAbsentRecord(dbAccessor, historicColumnFamilies, key.bytes, sequentialReadOptions)
            }
        }
        val pointPrefix = pointKey?.bytes?.let(::recordHistoryPrefix)
        val historyFamily = if (pointPrefix == null) columnFamilies.updateHistory else columnFamilies.model
        dbAccessor.getIterator(sequentialReadOptions, historyFamily).use { historyIterator ->
        val continuation = paging.continuation
        val upperBound = paging.toVersion
        if (pointPrefix != null) {
            val start = when {
                continuation != null -> pointPrefix + continuation.version.toReversedVersionBytes() + byteArrayOf(0)
                upperBound != null -> pointPrefix + upperBound.toReversedVersionBytes()
                else -> pointPrefix
            }
            historyIterator.seek(start)
        } else when {
            continuation != null -> historyIterator.seek(
                continuation.version.toReversedVersionBytes() + continuation.key.bytes + byteArrayOf(0)
            )
            upperBound != null -> historyIterator.seek(upperBound.toReversedVersionBytes())
            else -> historyIterator.seekToFirst()
        }

        while (historyIterator.isValid() && updates.size.toUInt() < paging.scanLimit) {
            val historyKey = historyIterator.key()
            if (pointPrefix != null && !pointPrefix.indices.all { it < historyKey.size && historyKey[it] == pointPrefix[it] }) break
            if (historyKey.size != VERSION_BYTE_SIZE + (pointPrefix?.size ?: keySize)) {
                historyIterator.next()
                continue
            }
            val version = historyKey.readReversedVersionBytes(pointPrefix?.size ?: 0)
            if (version < scanRequest.fromVersion) break

            var keyReadIndex = VERSION_BYTE_SIZE
            val key = pointKey ?: scanRequest.dataModel.key {
                historyKey[keyReadIndex++]
            }
            if (!paging.accepts(version, key)) {
                historyIterator.next()
                continue
            }
            val historyValue = if (pointPrefix != null) {
                // Point rows select candidates. The version-first row remains the source of truth.
                dbAccessor.get(columnFamilies.updateHistory, defaultReadOptions, version.toReversedVersionBytes() + key.bytes)
            } else null
            if (pointPrefix != null && historyValue == null) {
                historyIterator.next()
                continue
            }
            val latestCreationVersion = if (pointKey != null) pointCreation else readCreationVersion(
                dbAccessor,
                historicColumnFamilies,
                defaultReadOptions,
                key.bytes,
                ULong.MAX_VALUE
            )
            val creationVersion = latestCreationVersion?.takeIf { it <= version }
            val isHardDelete = creationVersion == null && (historyValue ?: historyIterator.value()).singleOrNull() == 1.toByte()
            // A tombstone belongs to this event, even if the key now identifies a newer record.
            if (isHardDelete) {
                if (scanRequest.where == null) {
                    if (latestCreationVersion == null && pointKey == null) {
                        requireAbsentRecord(dbAccessor, historicColumnFamilies, key.bytes, sequentialReadOptions)
                    }
                    updates += RemovalUpdate(key = key, version = version, reason = HardDelete)
                }
                historyIterator.next()
                continue
            }
            if (creationVersion == null) {
                historyIterator.next()
                continue
            }
            val pointSoftDeleted = pointKey != null && scanRequest.filterSoftDeleted &&
                pointSoftDeleteState(version, creationVersion)?.isDeleted == true
            if (pointSoftDeleted ||
                !matchesHistoryFilter(dbAccessor, key.bytes, version, creationVersion, checkSoftDelete = pointKey == null)
            ) {
                historyIterator.next()
                continue
            }

            val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, readVersion: ULong, valueReader: () -> Any? ->
                cache.readValue(dbIndex, key, reference, readVersion, valueReader)
            }

            fun addCreation(creationEventVersion: ULong) {
                getSingleValues(key, creationVersion, creationEventVersion, cacheReader)?.let { valuesWithMeta ->
                    updates += AdditionUpdate(
                        key = key,
                        version = creationEventVersion,
                        firstVersion = valuesWithMeta.firstVersion,
                        insertionIndex = updates.size,
                        isDeleted = valuesWithMeta.isDeleted,
                        values = valuesWithMeta.values
                    )
                }
            }
            if (creationVersion == version) {
                addCreation(version)
                historyIterator.next()
                continue
            }

            var hasRetainedVersion = false
            val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                iterator = valuesIterator,
                creationVersion = creationVersion,
                columnFamilies = historicColumnFamilies,
                key = key,
                select = scanRequest.select,
                fromVersion = version,
                toVersion = version,
                maxVersions = 1u,
                sortingKey = null,
                cachedRead = cacheReader,
                dataStore = this,
                dbAccessor = dbAccessor,
                readOptions = defaultReadOptions,
                onRetainedVersion = { if (it == version) hasRetainedVersion = true },
            )
            val updatedObjectChange = if (pointKey == null) {
                addSoftDeleteChangeIfMissing(
                    dbAccessor = dbAccessor,
                    columnFamilies = historicColumnFamilies,
                    readOptions = defaultReadOptions,
                    key = key,
                    fromVersion = version,
                    toVersion = version,
                    maxVersions = 1u,
                    objectChange = objectChange,
                )
            } else if (pointHasNoSoftDelete) {
                objectChange
            } else {
                val marker = pointCurrentMarker
                if (marker == null) objectChange
                else addCurrentSoftDeleteChangeIfMissing(key, version, version, 1u, objectChange, marker.first, marker.second)
            }
            if (updatedObjectChange == null && scanRequest.select == null && !hasRetainedVersion && historyIterator.value().isEmpty()) {
                throw StorageException("Indexed update-history revision $version for $key is missing from primary history")
            }
            updatedObjectChange?.changes?.forEach { versionedChange ->
                val changes = versionedChange.changes
                if (changes.contains(ObjectCreate)) {
                    addCreation(versionedChange.version)
                } else {
                    updates += ChangeUpdate(
                        key = key,
                        version = versionedChange.version,
                        index = updates.size,
                        changes = changes
                    )
                }
            }

            historyIterator.next()
        }

        }
        }
        }
    }

    storeAction.response.complete(
        if (verified == null) paging.fencedResponse(updates, checkNotNull(readFence))
        else updateHistoryScanIntegrity.completePage(scanRequest, paging, verified, updates, erasureRevision, filterRevision, replayRevision, readIndex)
    )
}

private fun updateHistoryNotAvailable() =
    RequestException("Update history queries require keepAllVersions and a ready update history index")
