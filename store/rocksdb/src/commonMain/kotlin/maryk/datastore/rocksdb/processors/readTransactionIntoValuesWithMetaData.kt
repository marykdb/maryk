package maryk.datastore.rocksdb.processors

import maryk.datastore.shared.decodeStoredSoftDeleteFlag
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
import maryk.core.processors.datastore.readStorageToValues
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.checkExistence
import maryk.datastore.rocksdb.processors.helpers.historicQualifierRetriever
import maryk.datastore.rocksdb.processors.helpers.isHistoricDeleteMarker
import maryk.datastore.rocksdb.processors.helpers.nonHistoricQualifierRetriever
import maryk.datastore.rocksdb.processors.helpers.prepareProjectedQualifiers
import maryk.datastore.rocksdb.processors.helpers.projectedQualifierRetriever
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.requireStoredLatestVersion
import maryk.datastore.shared.readStoredValue
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.rethrowIfFatal

/**
 * Read values for [key] from an [iterator] to a ValuesWithMeta object.
 * Filter results on [select] and use [toVersion]
 */
internal fun <DM : IsRootDataModel> DM.readTransactionIntoValuesWithMetaData(
    iterator: DBIterator,
    dataStore: RocksDBDataStore,
    creationVersion: ULong,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    stagedVersion: ULong? = null,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?
): ValuesWithMetaData<DM>? = readTransactionIntoValuesWithMetaDataPrepared(
    iterator, dataStore, creationVersion, columnFamilies, key, select, toVersion,
    if (toVersion == null) prepareProjectedQualifiers(select) else null, stagedVersion, cachedRead,
)

internal fun <DM : IsRootDataModel> DM.readTransactionIntoValuesWithMetaDataPrepared(
    iterator: DBIterator,
    dataStore: RocksDBDataStore,
    creationVersion: ULong,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    projectionQualifiers: List<ByteArray>?,
    stagedVersion: ULong? = null,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?
): ValuesWithMetaData<DM>? {
    if (toVersion != null && creationVersion > toVersion) return null
    var maxVersion = creationVersion
    var isDeleted = false

    val values: Values<DM> = if (toVersion == null) {
        checkExistence(iterator, key)

        // Will start by going to next key so will miss the creation timestamp
        val getQualifier = projectedQualifierRetriever(iterator, key, projectionQualifiers)
            ?: iterator.nonHistoricQualifierRetriever(key)

        var storedLatestVersion: ULong? = null
        var index: Int
        this.readStorageToValues(
            getQualifier = getQualifier,
            select = select,
            processValue = { storageType, reference ->
                val currentVersion: ULong
                when (storageType) {
                    ObjectDelete -> {
                        val storedKey = iterator.key()
                        if (storedKey.size == key.size + 1 && storedKey.last() == LAST_VERSION_INDICATOR) {
                            currentVersion = iterator.value().requireStoredLatestVersion(key, creationVersion)
                            storedLatestVersion = currentVersion
                            false
                        } else if (storedKey.size == key.size + 1 && storedKey.last() == SOFT_DELETE_INDICATOR) {
                            val value = iterator.value()
                            isDeleted = value.currentSoftDeleteFlag()
                            currentVersion = maxOf(value.readVersionBytes(), maxVersion)
                            true
                        } else {
                            currentVersion = 0uL
                            false
                        }
                    }
                    Value -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        dataStore.withDecryptedValueIfNeeded(
                            columnFamilies.modelId,
                            { key.bytes },
                            { requireNotNull(reference as? IsPropertyReference<*, *, *>).toStorageByteArray() },
                            valueBytes,
                            VERSION_BYTE_SIZE,
                            valueBytes.size - VERSION_BYTE_SIZE,
                        ) { payload, offset, length ->
                            cachedRead(reference, currentVersion) {
                                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                    ?: reference.propertyDefinition
                                readStoredValue(definition, payload, offset, length)
                            }
                        }
                    }
                    ListSize -> {
                        val valueBytes = iterator.value()

                        currentVersion = valueBytes.readVersionBytes()
                        index = VERSION_BYTE_SIZE

                        cachedRead(reference, currentVersion) {
                            readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                        }
                    }
                    SetSize -> {
                        val valueBytes = iterator.value()

                        currentVersion = valueBytes.readVersionBytes()
                        index = VERSION_BYTE_SIZE

                        cachedRead(reference, currentVersion) {
                            readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                        }
                    }
                    MapSize -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()

                        index = VERSION_BYTE_SIZE
                        cachedRead(reference, currentVersion) {
                            readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                        }
                    }
                    Embed -> {
                        val valueBytes = iterator.value()
                        currentVersion = valueBytes.readVersionBytes()
                        if (hasStoredValuePayload(reference.propertyDefinition, valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)) Unit else null
                    }
                    TypeValue -> throw StorageException("Not used in direct encoding")
                }.also {
                    // A check inside a change can see this transaction's cells before it publishes their revision.
                    if (stagedVersion == null || currentVersion != stagedVersion) {
                        maxVersion = maxOf(currentVersion, maxVersion)
                    }
                }
            }
        ).also {
            val latest = storedLatestVersion ?: throw StorageException("Latest version is missing for $key")
            if (maxVersion > latest) {
                throw StorageException("Stored cell revision $maxVersion exceeds the latest version $latest for $key")
            }
            maxVersion = latest
        }
    } else {
        if (columnFamilies !is HistoricTableColumnFamilies) {
            throw RequestException("No historic table present so cannot use `toVersion` on get")
        }

        checkExistence(iterator, key)

        var currentVersion = 0uL
        // Walk every visible qualifier for the row revision, including with an empty projection.
        val getQualifier = iterator.historicQualifierRetriever(key, toVersion, 1u, canSkipQualifier = { bytes, offset, length ->
            if (length == 1 && bytes[offset] == SOFT_DELETE_INDICATOR) {
                true
            } else {
                try {
                    var qualifierIndex = offset
                    val reference = getPropertyReferenceByStorageBytes(length, { bytes[qualifierIndex++] })
                    val definition = reference.propertyDefinition
                    ((definition as? IsDefinitionWrapper<*, *, *, *>)?.definition ?: definition) is IsSimpleValueDefinition<*, *>
                } catch (cause: Throwable) {
                    cause.rethrowIfFatal()
                    false
                }
            }
        }) { version ->
            currentVersion = version
            maxVersion = maxOf(currentVersion, maxVersion)
        }

        var index: Int
        this.readStorageToValues(
            getQualifier = getQualifier,
            select = select,
            processValue = { storageType, reference ->
                if (storageType == ObjectDelete) {
                    val cached = cachedRead(reference, currentVersion) {
                        if (iterator.key()[key.size] == 0.toByte()) {
                            val value = iterator.value()
                            if (value.isNotEmpty()) decodeStoredSoftDeleteFlag(value[0]) else true
                        } else null
                    }
                    if (cached is Boolean) {
                        isDeleted = cached
                    }
                    cached
                } else {
                    cachedRead(reference, currentVersion) {
                        when (storageType) {
                            Value -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker()) {
                                    return@cachedRead null
                                }
                                val propertyReference = reference as? IsPropertyReference<*, *, *> ?: return@cachedRead null
                                dataStore.withDecryptedValueIfNeeded(
                                    columnFamilies.modelId,
                                    { key.bytes },
                                    { propertyReference.toStorageByteArray() },
                                    valueBytes,
                                ) { payload, offset, length ->
                                    val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                        ?: reference.propertyDefinition
                                    readStoredValue(definition, payload, offset, length)
                                }
                            }
                            ListSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                index = 0
                                readStoredCount(valueBytes)
                            }
                            SetSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                index = 0
                                readStoredCount(valueBytes)
                            }
                            MapSize -> {
                                val valueBytes = iterator.value()
                                if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                    return@cachedRead null
                                }
                                index = 0
                                readStoredCount(valueBytes)
                            }
                            Embed -> if (iterator.value().isHistoricDeleteMarker(allowLegacyMarker = true)) null else Unit
                            TypeValue -> throw StorageException("Not used in direct encoding")
                            ObjectDelete -> null
                        }
                    }
                }
            }
        )
    }

    // The existence marker, rather than the presence of property values, identifies the row.

    return ValuesWithMetaData(
        key = key,
        values = values,
        isDeleted = isDeleted,
        firstVersion = creationVersion,
        lastVersion = maxVersion
    )
}
