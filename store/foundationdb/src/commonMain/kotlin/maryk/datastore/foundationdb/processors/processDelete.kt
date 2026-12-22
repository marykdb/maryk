package maryk.datastore.foundationdb.processors

import kotlinx.coroutines.currentCoroutineContext
import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.fieldChunks
import maryk.datastore.foundationdb.transactionReceiptFloorKey

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.core.values.IsValuesGetter
import maryk.datastore.foundationdb.FoundationDBBulkMutationContext
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBInitialDeleteState
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.clusterlog.ClusterLogDeletion
import maryk.datastore.foundationdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.foundationdb.processors.helpers.ByteArrayKey
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.asByteArrayKey
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.getValue
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readFilterStructure
import maryk.datastore.foundationdb.processors.helpers.readMapByReference
import maryk.datastore.foundationdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.requireStoredLatestVersion
import maryk.datastore.foundationdb.processors.helpers.readSetByReference
import maryk.datastore.foundationdb.processors.helpers.requireVersionedValue
import maryk.datastore.foundationdb.processors.helpers.setLatestVersion
import maryk.datastore.foundationdb.processors.helpers.setValue
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.unwrapFdb
import maryk.datastore.foundationdb.processors.helpers.writeHistoricIndex
import maryk.datastore.foundationdb.processors.helpers.writeHistoricUniqueRelease
import maryk.datastore.foundationdb.processors.helpers.historicQualifierRange
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.UpdateHistoryErasureRevisionKey
import maryk.datastore.shared.Cache
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.matchesRangePart
import maryk.foundationdb.Transaction
import maryk.foundationdb.Range as FDBRange
import kotlin.uuid.Uuid
import maryk.datastore.foundationdb.model.modelUpdateHistoryLifetimePrefix

/** Process the deletion of the value at [key]/[version] from FoundationDB */
internal suspend fun <DM : IsRootDataModel> FoundationDBDataStore.processDelete(
    tableDirs: IsTableDirectories,
    dataModel: DM,
    key: Key<DM>,
    version: HLC,
    dbIndex: UInt,
    hardDelete: Boolean,
    lastVersion: ULong? = null,
    cache: Cache,
    ignoreIfVersionNotNewer: Boolean = false,
): IsDeleteResponseStatus<DM> = try {
    var updateToEmit: Update<DM>? = null
    val initialState = currentCoroutineContext()[FoundationDBBulkMutationContext]
        ?.takeIf { it.owner === this && !ignoreIfVersionNotNewer && !hardDelete }
        ?.initialDeletes?.remove(dbIndex to key)
    runRequestTransaction(dbIndex) { tr ->
        updateToEmit = null
        val keyBytes = key.bytes
        val tombstoneKey = packKey(tableDirs.replicationTombstonePrefix, keyBytes)
        val (tombstoneVersion, creationVersion, latest, acknowledged) = initialState ?: run {
            val tombstoneRead = tr.get(tombstoneKey)
            val existsRead = tr.get(packKey(tableDirs.keysPrefix, keyBytes))
            val versionRead = tr.get(packKey(tableDirs.tablePrefix, keyBytes))
            val receiptFloor = if (ignoreIfVersionNotNewer) null else tr.get(transactionReceiptFloorKey(tableDirs.modelPrefix, keyBytes))
            try {
                val tombstone = tombstoneRead.awaitResult()?.readReplicationTombstoneVersion()
                val creation = existsRead.awaitResult()?.readHLCTimestampIfExact()
                val acknowledged = receiptFloor?.awaitResult()?.readReplicationTombstoneVersion() ?: 0uL
                FoundationDBInitialDeleteState(tombstone, creation, versionRead.awaitResult(), acknowledged)
            } finally {
                tombstoneRead.cancel()
                existsRead.cancel()
                versionRead.cancel()
                receiptFloor?.cancel()
            }
        }
        val exists = creationVersion != null
        checkRecordDirectory(keyBytes, exists, { latest != null || hasPrimaryRecordRows(tr, tableDirs, keyBytes) }) {
            return@runRequestTransaction ServerFail(it)
        }
        val currentVersion = creationVersion?.let { latest.requireStoredLatestVersion(key, it) }
        val lastAppliedVersion = currentVersion ?: tombstoneVersion
        if (lastVersion != null) {
            if (currentVersion == null) return@runRequestTransaction DoesNotExist(key)
            if (currentVersion != lastVersion) {
                return@runRequestTransaction ValidationFail(
                    VersionMismatch(lastVersion, currentVersion),
                    "Expected version $lastVersion, found $currentVersion",
                )
            }
        }
        if (ignoreIfVersionNotNewer) {
            if (lastAppliedVersion != null && version.timestamp <= lastAppliedVersion) {
                return@runRequestTransaction DeleteSuccess(lastAppliedVersion)
            }

            if (!exists && hardDelete) {
                tr.set(tombstoneKey, HLC.toStorageBytes(version))
                tr.recordHardDelete(tableDirs, version.timestamp, keyBytes)
                if (tableDirs.updateHistoryPrefix != null) tr.set(packKey(tableDirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
                persistDurableClockWatermark(tr, dbIndex, tableDirs, keyBytes, version)
                updateToEmit = Update.Deletion(dataModel, key, version.timestamp, true)
                afterDeleteUpdatePrepared.value?.invoke(tr)
                clusterUpdateLog?.append(
                    tr = tr,
                    modelId = dbIndex,
                    update = ClusterLogDeletion(Bytes(key.bytes), version.timestamp, true),
                    replayed = ignoreIfVersionNotNewer,
                )
                return@runRequestTransaction DeleteSuccess(version.timestamp)
            }
        }

        if (!exists) {
            return@runRequestTransaction DoesNotExist(key)
        }
        val history = if (hardDelete) retainedHistoryDirectories(tr, tableDirs) else null

        val writeFloor = maxOf(lastAppliedVersion ?: 0uL, acknowledged)
        val writeVersion = if (!ignoreIfVersionNotNewer && version.timestamp <= writeFloor) {
            HLC(writeFloor).increment()
        } else version
        requireSafeUpdateVersion(writeVersion.timestamp)
        val versionBytes = HLC.toStorageBytes(writeVersion)

        // Values getter to read current values by property reference for index computation
        val valuesGetter = object : IsValuesGetter {
            private val valueCache = HashMap<IsPropertyReference<*, *, *>, Any?>(8)

            override fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(
                propertyReference: IsPropertyReference<T, D, C>
            ): T? {
                if (valueCache.containsKey(propertyReference)) {
                    @Suppress("UNCHECKED_CAST")
                    return valueCache[propertyReference] as T?
                }

                val value = if (propertyReference is IsMapReference<*, *, *, *>) {
                    @Suppress("UNCHECKED_CAST")
                    tr.readMapByReference(
                        tableDirs,
                        keyBytes,
                        propertyReference as IsMapReference<Any, Any, IsPropertyContext, *>,
                        valueDecryptor
                    ) as T?
                } else if (propertyReference is SetReference<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    tr.readSetByReference(
                        tableDirs.tablePrefix,
                        keyBytes,
                        propertyReference as SetReference<Any, IsPropertyContext>
                    ) as T?
                } else if (requiresStoredReferenceStructure(propertyReference)) {
                    @Suppress("UNCHECKED_CAST")
                    tr.readFilterStructure(tableDirs, keyBytes, propertyReference, null, valueDecryptor) as T?
                } else {
                    @Suppress("UNCHECKED_CAST")
                    tr.getValue(
                        tableDirs,
                        null,
                        keyBytes,
                        propertyReference.toStorageByteArray(),
                        decryptValue = valueDecryptor
                    ) { valueBytes, offset, length ->
                        valueBytes.convertToValue(propertyReference, offset, length) as T?
                    }
                }

                valueCache[propertyReference] = value
                return value
            }
        }

        // Remove unique index values: scan current stored values for this key and delete uniques
        run {
            val prefix = packKey(tableDirs.tablePrefix, key.bytes)
            val range = FDBRange.startsWith(prefix)
            val iterator = tr.getRange(range).iterator()
            while (iterator.hasNext()) {
                val kv = iterator.nextBlocking()
                val fullKey = kv.key
                // Skip meta latest-version entry
                if (fullKey.size == prefix.size) continue
                val referenceLength = fullKey.size - prefix.size

                // Skip soft delete indicator entries here; they are handled below
                if (referenceLength == 1 && fullKey[prefix.size] == SOFT_DELETE_INDICATOR) continue

                // Map reference bytes to property reference; if unique -> delete unique index
                var idx = 0
                val propRef = dataModel.getPropertyReferenceByStorageBytes(
                    referenceLength,
                    { fullKey[prefix.size + idx++] }
                )
                val def = propRef.comparablePropertyDefinition
                if (def is IsComparableDefinition<*, *> && def.unique) {
                    val reference = propRef.toStorageByteArray()
                    val value = tr.expandField(tableDirs, key.bytes, reference, kv.value)
                    // Stored as (version || value)
                    requireVersionedValue(value)
                    val uniqueValues = withDecryptedValueIfNeeded(
                        dbIndex,
                        key.bytes,
                        reference,
                        value,
                        VERSION_BYTE_SIZE,
                        value.size - VERSION_BYTE_SIZE
                    ) { plainValue, offset, length ->
                        mapUniqueValueByteCandidates(
                            dbIndex,
                            reference,
                            plainValue,
                            offset,
                            length,
                        )
                    }
                    for (uniqueValue in uniqueValues) {
                        val uniqueRef = combineToByteArray(reference, uniqueValue)
                        val uniqueKey = packKey(tableDirs.uniquePrefix, uniqueRef)
                        val storedValue = tr.get(uniqueKey).awaitResult()
                        val belongsToKey = storedValue?.let {
                            it.size == VERSION_BYTE_SIZE + key.bytes.size &&
                                it.matchesRangePart(VERSION_BYTE_SIZE, key.bytes)
                        } == true
                        if (belongsToKey) {
                            tr.clear(uniqueKey)

                            if (tableDirs is HistoricTableDirectories) {
                                if (!hardDelete) {
                                    writeHistoricUniqueRelease(tr, tableDirs, uniqueRef, versionBytes)
                                }
                            }
                        }
                    }
                }
            }

            if (hardDelete) {
                for (reference in getUniqueIndices(dbIndex, tableDirs.uniquePrefix, tr)) {
                    deleteCurrentUniqueIndexEntryForKey(
                        tr,
                        tableDirs,
                        reference,
                        key.bytes,
                    )
                }

                if (history != null) {
                    val historicUniqueReferences = mutableListOf<ByteArray>()
                    for (reference in getUniqueIndices(dbIndex, tableDirs.uniquePrefix, tr)) {
                        collectHistoricUniqueReferencesForHistoricalValues(
                            tr,
                            history,
                            dbIndex,
                            key.bytes,
                            reference,
                            historicUniqueReferences,
                        )
                    }
                    for (uniqueRef in distinctHistoricUniqueReferences(historicUniqueReferences)) {
                        deleteHistoricUniqueEntriesForKey(tr, history, uniqueRef, key.bytes)
                    }
                }
            }
        }

        // Delete indexed values
        dataModel.Meta.indexes?.let { indexes ->
            val historicWalker = history?.let(::HistoricStoreIndexValuesWalker)

            indexes.forEach { indexable ->
                val indexReference = indexable.referenceStorageByteArray.bytes
                indexable.toStorageByteArraysForIndex(valuesGetter, key.bytes).forEach { valueAndKey ->
                    // Delete current index entry
                    tr.clear(packKey(tableDirs.indexPrefix, indexReference, valueAndKey))

                    if (!hardDelete && tableDirs is HistoricTableDirectories) {
                        // Non-hard delete: write a deletion marker into historic index
                        writeHistoricIndex(tr, tableDirs, indexReference, valueAndKey, versionBytes, EMPTY_BYTEARRAY)
                    }
                }

                if (history != null && historicWalker != null) {
                    val erasedHistory = mutableSetOf<Bytes>()
                    historicWalker.walkHistoricalValuesForIndexKeys(key.bytes, tr, indexable) { valueAndKey, _ ->
                        if (erasedHistory.add(Bytes(valueAndKey))) {
                            val encodedQualifier = encodeZeroFreeUsing01(combineToByteArray(indexReference, valueAndKey))
                            val versionGroup = packKey(history.historicIndexPrefix, encodedQualifier, byteArrayOf(0))
                            tr.clear(FDBRange.startsWith(versionGroup))
                        }
                    }
                }
            }
        }

        if (hardDelete) {
            tr.set(packKey(tableDirs.modelPrefix, UpdateHistoryErasureRevisionKey.bytes), Uuid.random().toByteArray())
            tr.clear(packKey(tableDirs.modelPrefix, modelUpdateHistoryLifetimePrefix, keyBytes))
            tr.clear(FDBRange.startsWith(packKey(tableDirs.modelPrefix, incrementingMapWatermarkPrefix(tableDirs.modelId, key.bytes))))
            tr.clear(FDBRange.startsWith(packKey(tableDirs.modelPrefix, incrementingMapHistoryPrefix(tableDirs.modelId, key.bytes))))
            tr.clear(packKey(tableDirs.modelPrefix, legacyIncrementingMapProofKey(tableDirs.modelId, key.bytes)))
            tr.set(tombstoneKey, versionBytes)
            cache.delete(dbIndex, key)

            // Delete key and all values under it (including historic if present)
            tr.clear(packKey(tableDirs.keysPrefix, key.bytes))
            tr.clear(FDBRange.startsWith(tableDirs.fieldChunks(key.bytes)))
            tr.clear(FDBRange.startsWith(packKey(tableDirs.tablePrefix, key.bytes)))
            history?.let { tr.clear(FDBRange.startsWith(packKey(it.historicTablePrefix, key.bytes))) }
        } else {
            // Soft delete: mark latest version and set soft-delete indicator
            setLatestVersion(tr, tableDirs, key.bytes, versionBytes)
            setValue(
                tr,
                tableDirs,
                key.bytes,
                byteArrayOf(SOFT_DELETE_INDICATOR),
                versionBytes,
                byteArrayOf(TRUE)
            )
        }

        if (hardDelete) {
            tr.recordHardDelete(tableDirs, writeVersion.timestamp, keyBytes)
            if (ignoreIfVersionNotNewer && tableDirs.updateHistoryPrefix != null) tr.set(packKey(tableDirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
        } else tableDirs.updateHistoryPrefix?.let { prefix ->
            tr.set(packKey(prefix, writeVersion.timestamp.toReversedVersionBytes(), keyBytes), EMPTY_BYTEARRAY)
            if (ignoreIfVersionNotNewer) tr.set(packKey(tableDirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
        }

        persistDurableClockWatermark(tr, dbIndex, tableDirs, keyBytes, writeVersion)
        updateToEmit = Update.Deletion(dataModel, key, writeVersion.timestamp, hardDelete)
        afterDeleteUpdatePrepared.value?.invoke(tr)

        clusterUpdateLog?.append(
            tr = tr,
            modelId = dbIndex,
            update = ClusterLogDeletion(Bytes(key.bytes), writeVersion.timestamp, hardDelete),
            replayed = ignoreIfVersionNotNewer,
        )

        DeleteSuccess(writeVersion.timestamp)
    }.also { status ->
        if (status is DeleteSuccess<*>) {
            emitUpdate(updateToEmit)
        }
    }
} catch (e: Throwable) {
    e.rethrowIfFatal()
    val cause = e.unwrapFdb()
    ServerFail(cause.toString(), cause)
}

internal fun Transaction.recordHardDelete(directories: IsTableDirectories, version: ULong, key: ByteArray, repair: Boolean = false) {
    val updateHistory = directories.updateHistoryPrefix
    val prefix = updateHistory ?: if (directories is HistoricTableDirectories) {
        packKey(directories.modelPrefix, modelPendingHistoryDeletePrefix)
    } else return
    retainRestoreDeletionVersion(directories.modelPrefix, key, version)
    val row = packKey(prefix, version.toReversedVersionBytes(), key)
    if (!repair || get(row).awaitResult()?.singleOrNull() != 1.toByte()) {
        set(row, byteArrayOf(1))
        if (repair && updateHistory != null) {
            set(packKey(directories.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
        }
    }
}

internal fun Transaction.retainRestoreDeletionVersion(modelPrefix: ByteArray, key: ByteArray, version: ULong) {
    val point = packKey(modelPrefix, retainedRestoreDeletionKey(key))
    val before = get(point).awaitResult()?.readReplicationTombstoneVersion()
    if (before == null || version > before) set(point, HLC.toStorageBytes(HLC(version)))
}

private fun deleteCurrentUniqueIndexEntryForKey(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    reference: ByteArray,
    key: ByteArray,
) {
    val prefix = packKey(tableDirs.uniquePrefix, reference)
    val iterator = tr.getRange(FDBRange.startsWith(prefix)).iterator()
    try {
        while (iterator.hasNext()) {
            val kv = iterator.nextBlocking()
            if (kv.value.size == VERSION_BYTE_SIZE + key.size && kv.value.matchesRangePart(VERSION_BYTE_SIZE, key)) {
                tr.clear(kv.key)
                break
            }
        }
    } finally {
        iterator.cancel()
    }
}

private fun deleteHistoricUniqueEntriesForKey(
    tr: Transaction,
    tableDirs: HistoricTableDirectories,
    uniqueRef: ByteArray,
    key: ByteArray,
) {
    val prefix = packKey(tableDirs.historicUniquePrefix, encodeZeroFreeUsing01(uniqueRef))
    val iterator = tr.getRange(historicQualifierRange(prefix, ULong.MAX_VALUE.toReversedVersionBytes())).iterator()
    val releases = mutableListOf<ByteArray>()
    var removedClaim: ByteArray? = null
    try {
        while (iterator.hasNext()) {
            val entry = iterator.nextBlocking()
            if (entry.key.size != prefix.size + 1 + VERSION_BYTE_SIZE) continue
            when {
                entry.value.isEmpty() -> {
                    releases += entry.key
                    removedClaim = null
                }
                entry.value.contentEquals(key) -> {
                    tr.clear(entry.key)
                    releases.forEach { tr.clear(it) }
                    releases.clear()
                    removedClaim = entry.key
                }
                entry.value.size == key.size -> {
                    // Erasing a transfer must leave the previous surviving owner's interval closed.
                    removedClaim?.let { tr.set(it, EMPTY_BYTEARRAY) }
                    removedClaim = null
                    releases.clear()
                }
            }
        }
    } finally {
        iterator.cancel()
    }
}

private fun FoundationDBDataStore.collectHistoricUniqueReferencesForHistoricalValues(
    tr: Transaction,
    tableDirs: HistoricTableDirectories,
    dbIndex: UInt,
    key: ByteArray,
    reference: ByteArray,
    historicUniqueReferences: MutableList<ByteArray>,
) {
    val prefix = packKey(tableDirs.historicTablePrefix, key, encodeZeroFreeUsing01(reference))
    val iterator = tr.getRange(FDBRange.startsWith(prefix)).iterator()
    while (iterator.hasNext()) {
        val row = iterator.nextBlocking()
        val historicValue = tr.expandField(tableDirs, key, reference, row.value, 0,
            historicVersion = row.key.readReversedVersionBytes(row.key.size - VERSION_BYTE_SIZE))
        val uniqueValues = withDecryptedValueIfNeeded(dbIndex, key, reference, historicValue) { value, offset, length ->
            mapUniqueValueByteCandidates(
                dbIndex,
                reference,
                value,
                offset,
                length,
            )
        }
        for (uniqueValue in uniqueValues) {
            historicUniqueReferences += combineToByteArray(reference, uniqueValue)
        }
    }
}

internal fun distinctHistoricUniqueReferences(references: Iterable<ByteArray>): List<ByteArray> {
    val referencesByContent = LinkedHashMap<ByteArrayKey, ByteArray>()
    for (reference in references) {
        val _ = referencesByContent.getOrPut(reference.asByteArrayKey(copy = true)) { reference }
    }
    return referencesByContent.values.toList()
}
