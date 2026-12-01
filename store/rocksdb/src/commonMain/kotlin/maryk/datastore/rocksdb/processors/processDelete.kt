package maryk.datastore.rocksdb.processors

import maryk.core.clock.HLC
import maryk.core.extensions.bytes.invert
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.properties.types.Bytes
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.properties.exceptions.InvalidValueException
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.deleteCurrentUniqueIndexEntryForKeyByScan
import maryk.datastore.rocksdb.processors.helpers.deleteIndexValue
import maryk.datastore.rocksdb.processors.helpers.HistoricUniqueRelease
import maryk.datastore.rocksdb.processors.helpers.historicUniquePrefix
import maryk.datastore.rocksdb.processors.helpers.isHistoricUniqueOwner
import maryk.datastore.rocksdb.processors.helpers.deleteUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.getLastVersion
import maryk.datastore.rocksdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.recordUnretainedWrite
import maryk.datastore.rocksdb.processors.helpers.requireVersionedValueSize
import maryk.datastore.rocksdb.processors.helpers.setLatestVersion
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.rocksdb.withTransaction
import maryk.datastore.rocksdb.writeRecordHistory
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.UpdateHistoryErasureRevisionKey
import maryk.datastore.shared.currentAtomicContext
import maryk.datastore.shared.Cache
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.Update.Deletion
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.rocksDBNotFound
import kotlin.uuid.Uuid
import maryk.datastore.shared.updateHistoryLifetimeKey
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey

internal suspend fun <DM : IsRootDataModel> RocksDBDataStore.processDelete(
    dataModel: DM,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    version: HLC,
    dbIndex: UInt,
    hardDelete: Boolean,
    historicStoreIndexValuesWalker: HistoricStoreIndexValuesWalker?,
    cache: Cache,
    lastVersion: ULong? = null,
    ignoreIfVersionNotNewer: Boolean = false,
): IsDeleteResponseStatus<DM> = try {
    val reader = currentAtomicContext(this)?.transaction as? Transaction ?: DBAccessor(this)
    val mayExist = reader is Transaction || db.keyMayExist(columnFamilies.keys, key.bytes, null)
    val history = historicStoreIndexValuesWalker?.columnFamilies

    val creationVersion = if (mayExist) {
        val valueLength = reader.get(columnFamilies.keys, defaultReadOptions, key.bytes, recyclableByteArray)
        recyclableByteArray.readVersionBytesIfExact(valueLength)
    } else null

    checkRecordDirectory(key.bytes, creationVersion != null, { hasPrimaryRecordRows(reader, columnFamilies, key.bytes) }) {
        return ServerFail(it)
    }

    val replayCurrentVersion = if (ignoreIfVersionNotNewer && creationVersion != null) {
        getLastVersion(reader, columnFamilies, defaultReadOptions, key, creationVersion)
    } else null
    if (ignoreIfVersionNotNewer) {
        val lastAppliedVersion = replayCurrentVersion
            ?: reader.get(columnFamilies.replicationTombstones, defaultReadOptions, key.bytes)?.readReplicationTombstoneVersion()
        if (lastAppliedVersion != null && version.timestamp <= lastAppliedVersion) {
            return DeleteSuccess(lastAppliedVersion)
        }
        if (creationVersion == null && hardDelete) {
            withTransaction { transaction ->
                val versionBytes = HLC.toStorageBytes(version)
                transaction.put(columnFamilies.replicationTombstones, key.bytes, versionBytes)
                recordUnretainedWrite(transaction, columnFamilies)
                transaction.recordHardDelete(columnFamilies, version.timestamp, key.bytes)
                if (columnFamilies.updateHistory != null) transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
                transaction.commit()
            }
            emitUpdate(Deletion(dataModel, key, version.timestamp, true))
            return DeleteSuccess(version.timestamp)
        }
    }

    when {
        creationVersion != null -> {
            val status: IsDeleteResponseStatus<DM> = withTransaction { transaction ->
                val currentVersion = replayCurrentVersion
                    ?: getLastVersion(transaction, columnFamilies, defaultReadOptions, key, creationVersion)
                if (lastVersion != null && currentVersion != lastVersion) {
                    return@withTransaction ValidationFail<DM>(InvalidValueException(null, "Expected version $lastVersion, found $currentVersion"))
                }
                // Create version bytes
                val versionBytes = HLC.toStorageBytes(version)

                for (reference in getUniqueIndices(
                    dbIndex, columnFamilies.unique, transaction
                )) {
                    val referenceAndKey = key.bytes + reference
                    val valueLength = transaction.get(
                        columnFamilies.table,
                        defaultReadOptions,
                        referenceAndKey,
                        recyclableByteArray
                    )

                    if (valueLength != rocksDBNotFound) {
                        requireVersionedValueSize(valueLength)
                        val value = if (valueLength > recyclableByteArray.size) {
                            // Large value which did not fit in recyclableByteArray
                            transaction.get(columnFamilies.table, defaultReadOptions, referenceAndKey)!!
                        } else recyclableByteArray

                        val uniqueValues = withDecryptedValueIfNeeded(
                            dbIndex,
                            key.bytes,
                            reference,
                            value,
                            VERSION_BYTE_SIZE,
                            valueLength - VERSION_BYTE_SIZE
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
                            val uniqueReference = reference + uniqueValue
                            val belongsToKey = transaction.getForUpdate(
                                defaultReadOptions,
                                columnFamilies.unique,
                                uniqueReference,
                            )?.let { storedValue ->
                                storedValue.size == VERSION_BYTE_SIZE + key.bytes.size &&
                                    storedValue.matchesRangePart(VERSION_BYTE_SIZE, key.bytes)
                            } == true
                            if (belongsToKey) {
                                deleteUniqueIndexValue(
                                    transaction,
                                    columnFamilies,
                                    reference,
                                    uniqueValue,
                                    0,
                                    uniqueValue.size,
                                    versionBytes,
                                    hardDelete,
                                )
                            }
                        }
                    }

                    if (hardDelete) {
                        deleteCurrentUniqueIndexEntryForKeyByScan(
                            transaction,
                            columnFamilies,
                            defaultReadOptions,
                            reference,
                            key.bytes,
                            versionBytes
                        )
                    }

                    // Delete it from history if it is a hard delete
                    if (history != null) {
                        hardDeleteHistoricalUniqueValues(
                            this,
                            dbIndex,
                            transaction,
                            history,
                            defaultReadOptions,
                            referenceAndKey,
                            reference,
                            key.bytes,
                        )
                    }
                }

                // Delete indexed values
                dataModel.Meta.indexes?.let { indexes ->
                    val valuesGetter = DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions)
                    valuesGetter.moveToKey(key.bytes, transaction)

                    indexes.forEach { indexable ->
                        val indexReference = indexable.referenceStorageByteArray.bytes
                        indexable.toStorageByteArraysForIndex(valuesGetter, key.bytes).forEach { valueAndKeyBytes ->
                            deleteIndexValue(
                                transaction,
                                columnFamilies,
                                indexReference,
                                valueAndKeyBytes,
                                versionBytes,
                                hardDelete,
                                historicValue = if (hardDelete) FALSE_ARRAY else TRUE_ARRAY
                            )
                        }

                        historicStoreIndexValuesWalker?.let { walker ->
                            val erasedHistory = mutableSetOf<Bytes>()
                            walker.walkHistoricalValuesForIndexKeys(key.bytes, transaction, indexable) { historicReference ->
                                // The value and record key identify every version, including removal markers.
                                val prefix = historicReference.copyOf(historicReference.size - VERSION_BYTE_SIZE)
                                if (erasedHistory.add(Bytes(prefix))) {
                                    transaction.deletePrefix(walker.columnFamilies.historic.index,
                                        prefix, exactKeySize = historicReference.size)
                                }
                            }
                        }
                    }
                }

                if (hardDelete) {
                    transaction.put(columnFamilies.model, UpdateHistoryErasureRevisionKey.bytes, Uuid.random().toByteArray())
                    transaction.delete(columnFamilies.model, updateHistoryLifetimeKey(key.bytes))
                    transaction.put(columnFamilies.replicationTombstones, key.bytes, versionBytes)
                    recordUnretainedWrite(transaction, columnFamilies)
                    transaction.deletePrefix(columnFamilies.model, incrementingMapWatermarkPrefix(columnFamilies.modelId, key.bytes))
                    transaction.deletePrefix(columnFamilies.model, incrementingMapHistoryPrefix(columnFamilies.modelId, key.bytes))
                    transaction.delete(columnFamilies.model, legacyIncrementingMapProofKey(columnFamilies.modelId, key.bytes))
                    transaction.delete(columnFamilies.keys, key.bytes)
                    transaction.deletePrefix(columnFamilies.table, key.bytes)
                    history?.let { transaction.deletePrefix(it.historic.table, key.bytes) }
                } else {
                    setLatestVersion(transaction, columnFamilies, key, versionBytes)

                    transaction.put(
                        columnFamilies.table,
                        key.bytes + SOFT_DELETE_INDICATOR,
                        versionBytes + TRUE
                    )

                    if (columnFamilies is HistoricTableColumnFamilies) {
                        val historicReference =
                            combineToByteArray(key.bytes, SOFT_DELETE_INDICATOR, versionBytes)
                        // Invert so the time is sorted in reverse order with newest on top
                        historicReference.invert(historicReference.size - versionBytes.size)

                        transaction.put(
                            columnFamilies.historic.table,
                            historicReference,
                            byteArrayOf(TRUE)
                        )
                    }

                }
                if (hardDelete) {
                    transaction.recordHardDelete(columnFamilies, version.timestamp, key.bytes)
                    if (ignoreIfVersionNotNewer && columnFamilies.updateHistory != null) transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
                } else if (columnFamilies.updateHistory != null) {
                    transaction.writeRecordHistory(columnFamilies, version.timestamp, key.bytes, EMPTY_ARRAY)
                    if (ignoreIfVersionNotNewer) transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
                }
                transaction.commit()
                DeleteSuccess(version.timestamp)
            }

            if (status !is DeleteSuccess) return status

            if (hardDelete) {
                cache.delete(dbIndex, key)
            }

            emitUpdate(Deletion(dataModel, key, version.timestamp, hardDelete))

            status
        }
        else -> DoesNotExist(key)
    }
} catch (e: Throwable) {
    e.rethrowIfFatal()
    ServerFail(e.toString(), e)
}

internal fun Transaction.recordHardDelete(families: TableColumnFamilies, version: ULong, key: ByteArray, repair: Boolean = false) {
    val historyKey = version.toReversedVersionBytes() + key
    val updateHistory = families.updateHistory
    val table = updateHistory ?: if (families is HistoricTableColumnFamilies) families.model else return
    retainRestoreDeletionVersion(families.model, key, version)
    val row = if (updateHistory == null) modelPendingHistoryDeletePrefix + historyKey else historyKey
    if (!repair || get(table, rocksDBDataStore.defaultReadOptions, row)?.singleOrNull() != 1.toByte()) {
        if (updateHistory == null) put(table, row, byteArrayOf(1)) else writeRecordHistory(families, version, key, byteArrayOf(1))
        if (repair && updateHistory != null) {
            put(families.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
        }
    }
}

internal fun Transaction.retainRestoreDeletionVersion(model: ColumnFamilyHandle, key: ByteArray, version: ULong) {
    val point = retainedRestoreDeletionKey(key)
    val before = getForUpdate(rocksDBDataStore.defaultReadOptions, model, point)?.readReplicationTombstoneVersion()
    if (before == null || version > before) put(model, point, HLC.toStorageBytes(HLC(version)))
}

/** Take care of hard deleting the historical unique values */
private fun hardDeleteHistoricalUniqueValues(
    dataStore: RocksDBDataStore,
    dbIndex: UInt,
    transaction: Transaction,
    columnFamilies: HistoricTableColumnFamilies,
    readOptions: ReadOptions,
    referenceAndKey: ByteArray,
    reference: ByteArray,
    key: ByteArray,
) {
    transaction.getIterator(readOptions, columnFamilies.historic.table).use { iterator ->
        // Add empty version so iterator works correctly
        iterator.seek(referenceAndKey.copyOf(referenceAndKey.size + VERSION_BYTE_SIZE))

        while (iterator.isValid()) {
            val qualifier = iterator.key()

            if (qualifier.matchesRangePart(0, referenceAndKey)) {
                val valueBytes = iterator.value()
                val plainValue = dataStore.decryptValueIfNeeded(dbIndex, key, reference, valueBytes)
                for (uniqueValue in dataStore.mapUniqueValueByteCandidates(dbIndex, reference, plainValue)) {
                    deleteHistoricUniqueEntriesForKey(
                        transaction,
                        columnFamilies,
                        readOptions,
                        historicUniquePrefix(reference, uniqueValue),
                        key,
                    )
                }
                iterator.next()
            } else {
                // Not same value anymore
                break
            }
        }
    }
}

private fun deleteHistoricUniqueEntriesForKey(
    transaction: Transaction,
    columnFamilies: HistoricTableColumnFamilies,
    readOptions: ReadOptions,
    uniqueReference: ByteArray,
    key: ByteArray,
) {
    transaction.getIterator(readOptions, columnFamilies.historic.unique).use { iterator ->
        iterator.seek(uniqueReference)
        val releases = mutableListOf<ByteArray>()
        var removedClaim: ByteArray? = null
        while (iterator.isValid()) {
            val historicReference = iterator.key()
            if (!historicReference.matchesRangePart(0, uniqueReference)) break

            val event = iterator.value()
            if (event.contentEquals(HistoricUniqueRelease)) {
                releases.add(historicReference)
                removedClaim = null
            } else {
                if (event.isHistoricUniqueOwner(key)) {
                    transaction.delete(columnFamilies.historic.unique, historicReference)
                    releases.forEach { transaction.delete(columnFamilies.historic.unique, it) }
                    removedClaim = historicReference
                } else {
                    // A transfer stores one claim for the new owner. Keep the old owner's
                    // interval closed when purging the new owner's record history.
                    removedClaim?.let { transaction.put(columnFamilies.historic.unique, it, HistoricUniqueRelease) }
                    removedClaim = null
                }
                releases.clear()
            }
            iterator.next()
        }
    }
}
