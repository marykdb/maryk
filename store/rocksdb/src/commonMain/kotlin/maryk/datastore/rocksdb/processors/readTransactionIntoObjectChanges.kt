package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.readStorageToChanges
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.IsChangesRequest
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.checkExistence
import maryk.datastore.rocksdb.processors.helpers.historicQualifierRetriever
import maryk.datastore.rocksdb.processors.helpers.isHistoricDeleteMarker
import maryk.datastore.rocksdb.processors.helpers.nonHistoricQualifierRetriever
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.rocksdb.ReadOptions
import maryk.datastore.shared.readStoredValue
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.withReplayWatermarks

// Current qualifiers no longer contain deleted fields. For an incremental
// request use retained markers up to the iterator's snapshot, even at depth one.
internal fun IsChangesRequest<*, *>.changeReadVersion(families: TableColumnFamilies): ULong? =
    if (toVersion == null && fromVersion > 0uL && families is HistoricTableColumnFamilies) ULong.MAX_VALUE
    else toVersion

/** Process values for [key] from transaction to a DataObjectWithChanges object */
internal fun <DM : IsRootDataModel> DM.readTransactionIntoObjectChanges(
    iterator: DBIterator,
    creationVersion: ULong,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    sortingKey: ByteArray?,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
    dataStore: RocksDBDataStore,
    dbAccessor: DBAccessor,
    readOptions: ReadOptions,
    onRetainedVersion: ((ULong) -> Unit)? = null,
): DataObjectVersionedChange<DM>? {
    val changes: List<VersionedChanges>
    val watermarks = mutableListOf<ULong>()
    val readValuesAtVersion = { version: ULong, snapshotSelect: RootPropRefGraph<DM> ->
        val snapshotVersion = if (columnFamilies is HistoricTableColumnFamilies) version else null
        val family = if (snapshotVersion != null) (columnFamilies as HistoricTableColumnFamilies).historic.table else columnFamilies.table
        dbAccessor.getIterator(readOptions, family).use { valueIterator ->
            requireNotNull(readTransactionIntoValuesWithMetaData(
                valueIterator, dataStore, creationVersion, columnFamilies, key, snapshotSelect, snapshotVersion,
                cachedRead = { _, _, reader -> reader() },
            )).values
        }
    }

    if (toVersion == null && maxVersions == 1u) {
        checkExistence(iterator, key)

        // Will start by going to next key so will miss the creation timestamp
        val getQualifier = iterator.nonHistoricQualifierRetriever(key.bytes)
        var recordHead: ULong? = null

        changes = this.readStorageToChanges(
            getQualifier = getQualifier,
            select = select,
            creationVersion = if (creationVersion >= fromVersion) creationVersion else null,
            readSelectedValuesAtVersion = readValuesAtVersion,
            processValue = { storageType, reference, valueWithVersionReader ->
                val currentVersion: ULong
                val value = when (storageType) {
                    ObjectDelete -> {
                        val valueBytes = iterator.value()
                        val qualifier = iterator.key()[key.size]
                        if (qualifier == SOFT_DELETE_INDICATOR) {
                            val deleted = valueBytes.currentSoftDeleteFlag()
                            currentVersion = valueBytes.readVersionBytes()
                            if (currentVersion >= fromVersion) deleted else null
                        } else {
                            if (qualifier == LAST_VERSION_INDICATOR) {
                                recordHead = valueBytes.readVersionBytesIfExact()
                            }
                            currentVersion = 0uL
                            null
                        }
                    }
                    Value -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        if (currentVersion >= fromVersion) {
                            cachedRead(reference, currentVersion) {
                                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                    ?: reference.propertyDefinition

                                dataStore.withDecryptedValueIfNeeded(
                                    columnFamilies.modelId, { key.bytes },
                                    { (reference as IsPropertyReference<*, *, *>).toStorageByteArray() },
                                    valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE,
                                ) { payload, offset, length ->
                                    readStoredValue(definition, payload, offset, length)
                                }
                            }
                        } else null
                    }
                    ListSize -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        if (currentVersion >= fromVersion) {
                            cachedRead(reference, currentVersion) {
                                readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                            }
                        } else null
                    }
                    SetSize -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        if (currentVersion >= fromVersion) {
                            cachedRead(reference, currentVersion) {
                                readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                            }
                        } else null
                    }
                    MapSize -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        if (currentVersion >= fromVersion) {
                            cachedRead(reference, currentVersion) {
                                readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                            }
                        } else null
                    }
                    Embed -> {
                        currentVersion = iterator.value().readVersionBytes()
                        null
                    }
                    TypeValue -> throw StorageException("Not used in direct encoding")
                }
                if (currentVersion >= fromVersion) {
                    valueWithVersionReader(currentVersion, value)
                }
            }
        )
        val head = recordHead
        if (select == null && columnFamilies is HistoricTableColumnFamilies && head != null &&
            head >= fromVersion && head > (changes.lastOrNull()?.version ?: creationVersion)
        ) {
            // An acknowledged no-op has a head but no current property cell at that revision.
            val watermarkKey = key.bytes + LAST_VERSION_INDICATOR + head.toReversedVersionBytes()
            if (dbAccessor.get(columnFamilies.historic.table, readOptions, watermarkKey)?.isEmpty() == true) {
                watermarks += head
            }
        }
    } else {
        if (columnFamilies !is HistoricTableColumnFamilies) {
            throw RequestException("No historic table present so cannot use `toVersion` on get changes")
        }

        checkExistence(iterator, key)

        var currentVersion: ULong = creationVersion

        // Will start by going to next key so will miss the creation timestamp
        val getQualifier = iterator.historicQualifierRetriever(key, toVersion ?: ULong.MAX_VALUE, maxVersions) { version ->
            currentVersion = version
            onRetainedVersion?.invoke(version)
        }

        changes = this.readStorageToChanges(
            getQualifier = getQualifier,
            select = select,
            creationVersion = if (creationVersion >= fromVersion) creationVersion else null,
            readSelectedValuesAtVersion = readValuesAtVersion,
            processValue = { storageType, reference, valueWithVersionReader ->
                if (currentVersion >= fromVersion) {
                    if (storageType == ObjectDelete) {
                        val storedKey = iterator.key()
                        if (storedKey.size == key.size + 1 + VERSION_BYTE_SIZE && storedKey[key.size] == LAST_VERSION_INDICATOR) {
                            if (select == null) watermarks += currentVersion
                            return@readStorageToChanges
                        }
                    }
                    val value = if (storageType == ObjectDelete) {
                        if (iterator.key()[key.size] == SOFT_DELETE_INDICATOR) {
                            iterator.value().historicalSoftDeleteFlag()
                        } else null
                    } else cachedRead(reference, currentVersion) {
                        when (storageType) {
                            ObjectDelete -> null
                            Value -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker()) {
                                    return@cachedRead null
                                }
                                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                    ?: reference.propertyDefinition
                                dataStore.withDecryptedValueIfNeeded(
                                    columnFamilies.modelId, { key.bytes },
                                    { (reference as IsPropertyReference<*, *, *>).toStorageByteArray() },
                                    valueBytes, 0, valueBytes.size,
                                ) { payload, offset, length ->
                                    readStoredValue(definition, payload, offset, length)
                                }
                            }
                            ListSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                readStoredCount(valueBytes)
                            }
                            SetSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                readStoredCount(valueBytes)
                            }
                            MapSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                readStoredCount(valueBytes)
                            }
                            Embed -> {}
                            TypeValue -> throw StorageException("Not used in direct encoding")
                        }
                    }
                    valueWithVersionReader(currentVersion, value)
                }
            }
        )
    }

    val retainedChanges = changes.withReplayWatermarks(watermarks)
    if (retainedChanges.isEmpty()) {
        // Return null if no ValueItems were found
        return null
    }
    return DataObjectVersionedChange(
        key = key,
        sortingKey = sortingKey?.let(::Bytes),
        changes = retainedChanges
    )
}
