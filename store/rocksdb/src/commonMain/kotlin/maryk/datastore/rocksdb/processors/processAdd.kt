package maryk.datastore.rocksdb.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.extensions.bytes.invert
import maryk.core.models.IsRootDataModel
import maryk.core.models.validateRecordIdentity
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.Key
import maryk.core.query.changes.IsChange
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.getLastVersion
import maryk.datastore.rocksdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.setCreatedVersion
import maryk.datastore.rocksdb.processors.helpers.setIndexValue
import maryk.datastore.rocksdb.processors.helpers.setLatestVersion
import maryk.datastore.rocksdb.processors.helpers.setTypedValue
import maryk.datastore.rocksdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.setValue
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.Update.Addition
import kotlin.uuid.Uuid
import maryk.datastore.shared.updateHistoryLifetimeKey
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey

internal fun <DM : IsRootDataModel> RocksDBDataStore.processAdd(
    dataModel: DM,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    dbIndex: UInt,
    key: Key<DM>,
    version: HLC,
    objectToAdd: Values<DM>,
    isDeleted: Boolean = false,
    ignoreIfVersionNotNewer: Boolean = false,
    recordAccessor: DBAccessor = transaction,
    updateHandler: ((Update<DM>) -> Unit)? = null,
): IsAddResponseStatus<DM> {
    val keyBytes = key.bytes
    var savePointSet = false
    fun rollbackToAddSavePoint() {
        if (savePointSet) {
            transaction.rollbackToSavePoint()
            savePointSet = false
        }
    }

    return try {
        objectToAdd.validate()
        dataModel.validateRecordIdentity(key, objectToAdd)

        val exists = recordAccessor.keyExists(columnFamilies.keys, defaultReadOptions, keyBytes)
        val tombstoneVersion = transaction.getForUpdate(
            defaultReadOptions,
            columnFamilies.replicationTombstones,
            keyBytes,
        )?.readReplicationTombstoneVersion()
        checkRecordDirectory(keyBytes, exists, { hasPrimaryRecordRows(recordAccessor, columnFamilies, keyBytes) }) {
            return ServerFail(it)
        }
        if (ignoreIfVersionNotNewer) {
            val currentVersion = if (exists) {
                val creationVersion = transaction.get(columnFamilies.keys, defaultReadOptions, keyBytes)?.readVersionBytesIfExact()
                    ?: throw StorageException("Invalid stored creation version for $key")
                getLastVersion(transaction, columnFamilies, defaultReadOptions, key, creationVersion)
            } else null
            val lastAppliedVersion = currentVersion ?: tombstoneVersion
            if (lastAppliedVersion != null && version.timestamp <= lastAppliedVersion) {
                return AddSuccess(key, version.timestamp, emptyList())
            }
        }

        if (!exists) {
            val checksBeforeWrite = mutableListOf<() -> Unit>()

            // Create version bytes and last version ref
            val versionBytes = HLC.toStorageBytes(version)

            transaction.setSavePoint()
            savePointSet = true

            if (tombstoneVersion != null) {
                transaction.recordHardDelete(columnFamilies, tombstoneVersion, keyBytes, repair = true)
                transaction.delete(columnFamilies.replicationTombstones, keyBytes)
            }

            // Store first and last version
            setCreatedVersion(transaction, columnFamilies, key, versionBytes)
            if (keepAllVersions) {
                transaction.put(columnFamilies.model, updateHistoryLifetimeKey(keyBytes), Uuid.random().toByteArray())
            }
            setLatestVersion(transaction, columnFamilies, key, versionBytes)
            columnFamilies.updateHistory?.let {
                transaction.put(it, version.timestamp.toReversedVersionBytes() + keyBytes, EMPTY_ARRAY)
                if (ignoreIfVersionNotNewer) transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
            }

            // Find new index values to write
            if (!isDeleted) {
                dataModel.Meta.indexes?.forEach { indexDefinition ->
                    val indexReference = indexDefinition.referenceStorageByteArray.bytes
                    indexDefinition.toStorageByteArraysForIndex(objectToAdd, keyBytes.copyOf()).forEach { valueAndKeyBytes ->
                        setIndexValue(transaction, columnFamilies, indexReference, valueAndKeyBytes, versionBytes)
                    }
                }
            }

            objectToAdd.writeToStorage { type, reference, definition, value ->
                when (type) {
                    ObjectDelete -> Unit // Cannot happen on new add
                    Value -> {
                        val storableDefinition = Value.castDefinition(definition)
                        val valueBytes = storableDefinition.toStorageBytes(value, TypeIndicator.NoTypeIndicator.byte)

                        // If a unique index, check if exists, and then write
                        if (!isDeleted && (definition is IsComparableDefinition<*, *>) && definition.unique) {
                            val uniqueReferences = mapUniqueValueByteCandidates(dbIndex, reference, valueBytes)
                                .map { uniqueValue -> reference + uniqueValue }
                            val uniqueReference = uniqueReferences.first()

                            val checkUnique = {
                                for (candidateReference in uniqueReferences) {
                                    val owner = if (transaction.atomicOwner) {
                                        transaction.get(columnFamilies.unique, defaultReadOptions, candidateReference)
                                    } else {
                                        db.get(columnFamilies.unique, candidateReference)
                                    }
                                    if (owner != null && owner.size == VERSION_BYTE_SIZE + key.size) {
                                        throw UniqueException(reference, Key<DM>(owner.copyOfRange(VERSION_BYTE_SIZE, owner.size)))
                                    }
                                }
                            }

                            // Atomic reads include staged writes, so check before staging this claim.
                            if (transaction.atomicOwner) checkUnique() else checksBeforeWrite.add(checkUnique)

                            // Creates index reference on the table if it not exists so delete can find
                            // what values to delete from the unique indexes.
                            createUniqueIndexIfNotExists(dbIndex, columnFamilies.unique, reference, transaction)
                            setUniqueIndexValue(columnFamilies, transaction, uniqueReference, reference.size, versionBytes, key)
                        }

                        val encryptedValue = encryptValueIfSensitive(dbIndex, keyBytes, reference, valueBytes)
                        setValue(transaction, columnFamilies, keyBytes, reference, versionBytes, encryptedValue)
                    }
                    ListSize,
                    SetSize,
                    MapSize -> setValue(
                        transaction,
                        columnFamilies,
                        keyBytes,
                        reference,
                        versionBytes,
                        (value as Int).toVarBytes()
                    )
                    TypeValue -> setTypedValue(
                        value,
                        definition,
                        transaction,
                        columnFamilies,
                        key,
                        reference,
                        versionBytes
                    )
                    Embed -> {
                        // Indicates value exists and is an embedded value object
                        // Is for the root of embed
                        val valueBytes = byteArrayOf(TypeIndicator.EmbedIndicator.byte, TRUE)
                        setValue(transaction, columnFamilies, keyBytes, reference, versionBytes, valueBytes)
                    }
                }
            }

            if (isDeleted) {
                transaction.put(columnFamilies.table, keyBytes + SOFT_DELETE_INDICATOR, versionBytes + TRUE)
                if (columnFamilies is HistoricTableColumnFamilies) {
                    val historicReference = keyBytes + SOFT_DELETE_INDICATOR + versionBytes
                    historicReference.invert(historicReference.size - versionBytes.size)
                    transaction.put(columnFamilies.historic.table, historicReference, byteArrayOf(TRUE))
                }
            }

            for (check in checksBeforeWrite) {
                check()
            }

            val changes = listOf<IsChange>()

            updateHandler?.invoke(Addition(dataModel, key, version.timestamp, objectToAdd.change(changes), isDeleted))

            AddSuccess(key, version.timestamp, changes)
        } else {
            AlreadyExists(key)
        }
    } catch (ve: ValidationUmbrellaException) {
        rollbackToAddSavePoint()
        ValidationFail(ve)
    } catch (ve: ValidationException) {
        rollbackToAddSavePoint()
        ValidationFail(listOf(ve))
    } catch (ue: UniqueException) {
        rollbackToAddSavePoint()
        var index = 0
        val ref = dataModel.getPropertyReferenceByStorageBytes(
            ue.reference.size,
            { ue.reference[index++] }
        )

        ValidationFail(
            listOf(
                AlreadyExistsException(ref, ue.key)
            )
        )
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        rollbackToAddSavePoint()
        ServerFail(e.toString(), e)
    }
}
