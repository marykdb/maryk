package maryk.datastore.foundationdb.processors

import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.datastore.foundationdb.processors.helpers.isFieldManifest
import maryk.foundationdb.Transaction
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
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.datastore.foundationdb.FoundationDBReadBudget
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.PreparedRecordRead
import maryk.datastore.foundationdb.processors.helpers.prepareRecordRead
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01OrNull
import maryk.datastore.foundationdb.processors.helpers.FDBIterator
import maryk.datastore.foundationdb.processors.helpers.checkExistence
import maryk.datastore.foundationdb.processors.helpers.historicQualifierRetriever
import maryk.datastore.foundationdb.processors.helpers.isHistoricDeleteMarker
import maryk.datastore.foundationdb.processors.helpers.nonHistoricQualifierRetriever
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readVersionBytes
import maryk.datastore.foundationdb.processors.helpers.requireStoredLatestVersion
import maryk.datastore.foundationdb.processors.helpers.withCurrentPayload
import maryk.datastore.foundationdb.processors.helpers.readStoredValue
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.hasStoredValuePayload

/**
 * Read values for [key] from a FoundationDB [tr] into a ValuesWithMeta object.
 * Filters results on [select] and uses [toVersion] if provided.
 *
 * - Build a getQualifier lambda that advances an underlying iterator
 * - Expose the current KV through captured state for processValue
 * - Use AsyncIterable directly; no custom walker class
 */
internal fun <DM : IsRootDataModel> DM.readTransactionIntoValuesWithMetaData(
    tr: Transaction,
    creationVersion: ULong,
    tableDirs: IsTableDirectories,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
    decryptValue: DecryptValue? = null,
    preparedRead: PreparedRecordRead? = null,
    readBudget: FoundationDBReadBudget? = null,
    stagedVersion: ULong? = null,
    preparedHistoricalDeletion: HistoricalSoftDeleteState? = null,
): ValuesWithMetaData<DM>? {
    if (toVersion != null && creationVersion > toVersion) return null
    var maxVersion = creationVersion
    var isDeleted = false

    val values: Values<DM> = if (toVersion == null) {
        val prefixWithKeyRange = packKey(tableDirs.tablePrefix, key.bytes)

        val read = preparedRead ?: prepareRecordRead(tr, tableDirs, key.bytes, select, toVersion, readBudget)
        val rows = read.awaitRows()
        val iterator = FDBIterator(rows.iterator())

        checkExistence(iterator, prefixWithKeyRange)

        // The current record marker contains the latest version, including property removals.
        val latest = iterator.current.value.requireStoredLatestVersion(key, creationVersion)

        // Will start by going to next key so will miss the creation timestamp
        val getQualifier = iterator.nonHistoricQualifierRetriever(prefixWithKeyRange)

        this.readStorageToValues(
            getQualifier = getQualifier,
            select = select,
            qualifierCount = rows.size,
            processValue = { storageType, reference ->
                val currentVersion: ULong
                val value = iterator.current.value

                when (storageType) {
                    ObjectDelete -> {
                        val qualifierOffset = prefixWithKeyRange.size
                        val storedKey = iterator.current.key
                        if (storedKey.size == qualifierOffset + 1 && storedKey[qualifierOffset] == SOFT_DELETE_INDICATOR) {
                            isDeleted = value.requireCurrentSoftDeleteFlag()
                            currentVersion = value.readVersionBytes()
                            true
                        } else {
                            currentVersion = 0uL
                            false
                        }
                    }
                    Value -> {
                        currentVersion = value.readVersionBytes()
                        cachedRead(reference, currentVersion) {
                            val expanded = if (value.isFieldManifest(VERSION_BYTE_SIZE)) {
                                tr.expandField(tableDirs, key.bytes, iterator.current.key.copyOfRange(prefixWithKeyRange.size, iterator.current.key.size), value, budget = read.readBudget)
                            } else value
                            expanded.withCurrentPayload(decryptValue, tableDirs.modelId, { key.bytes }, { iterator.current.key.copyOfRange(prefixWithKeyRange.size, iterator.current.key.size) }) { payload, offset, length ->
                                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                    ?: reference.propertyDefinition

                                readStoredValue(definition, payload, offset, length)
                            }
                        }
                    }
                    ListSize -> {
                        currentVersion = value.readVersionBytes()
                        cachedRead(reference, currentVersion) {
                            value.withCurrentPayload(decryptValue, tableDirs.modelId, { key.bytes }, { iterator.current.key.copyOfRange(prefixWithKeyRange.size, iterator.current.key.size) }) { payload, offset, length ->
                                readStoredCount(payload, offset, length)
                            }
                        }
                    }
                    SetSize -> {
                        currentVersion = value.readVersionBytes()
                        cachedRead(reference, currentVersion) {
                            value.withCurrentPayload(decryptValue, tableDirs.modelId, { key.bytes }, { iterator.current.key.copyOfRange(prefixWithKeyRange.size, iterator.current.key.size) }) { payload, offset, length ->
                                readStoredCount(payload, offset, length)
                            }
                        }
                    }
                    MapSize -> {
                        currentVersion = value.readVersionBytes()
                        cachedRead(reference, currentVersion) {
                            value.withCurrentPayload(decryptValue, tableDirs.modelId, { key.bytes }, { iterator.current.key.copyOfRange(prefixWithKeyRange.size, iterator.current.key.size) }) { payload, offset, length ->
                                readStoredCount(payload, offset, length)
                            }
                        }
                    }
                    Embed -> {
                        currentVersion = value.readVersionBytes()
                        if (hasStoredValuePayload(reference.propertyDefinition, value, VERSION_BYTE_SIZE, value.size - VERSION_BYTE_SIZE)) Unit else null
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
            if (maxVersion > latest) {
                throw StorageException("Stored cell revision $maxVersion exceeds the latest version $latest for $key")
            }
            maxVersion = latest
        }
    } else {
        if (tableDirs !is HistoricTableDirectories) {
            throw RequestException("No historic table present so cannot use `toVersion` on get")
        }
        // A legacy transition can be present in current storage only.
        val deletion = preparedHistoricalDeletion
            ?: tr.readHistoricalSoftDeleteState(tableDirs, key.bytes, creationVersion, toVersion)
        isDeleted = deletion.isDeleted
        maxVersion = maxOf(creationVersion, deletion.version)

        val prefixWithKeyRange = packKey(tableDirs.historicTablePrefix, key.bytes)

        val read = preparedRead ?: prepareRecordRead(tr, tableDirs, key.bytes, select, toVersion, readBudget)
        try {
            val iterator = FDBIterator(read.awaitRows().iterator())
            checkExistence(iterator, prefixWithKeyRange)
            read.historicQualifierReader(tr, prefixWithKeyRange, toVersion, prefetchNext = select == null).use { qualifiers ->
                var currentVersion = 0uL
                val getQualifier = if (qualifiers == null) {
                    iterator.historicQualifierRetriever(prefixWithKeyRange, toVersion, 1u) { version ->
                        currentVersion = version
                        maxVersion = maxOf(maxVersion, version)
                    }
                } else {
                    { emit: ((Int) -> Byte, Int) -> Unit ->
                        qualifiers.next(emit).also { found ->
                            if (found) {
                                currentVersion = qualifiers.version
                                maxVersion = maxOf(maxVersion, currentVersion)
                            }
                        }
                    }
                }
                readHistoricStorageValues(
                    getQualifier, select, prefixWithKeyRange.size, tableDirs.modelId, key, cachedRead, decryptValue,
                    currentVersion = { currentVersion },
                    currentKey = { qualifiers?.key ?: iterator.current.key },
                    currentValue = { qualifier ->
                        tr.expandField(tableDirs, key.bytes, qualifier, qualifiers?.value() ?: iterator.current.value,
                            0, read.readBudget, currentVersion)
                    },
                )
            }
        } finally {
            if (preparedRead == null) read.release()
        }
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

private fun <DM : IsRootDataModel> DM.readHistoricStorageValues(
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    select: RootPropRefGraph<DM>?,
    prefixSize: Int,
    modelId: UInt,
    key: Key<DM>,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
    decryptValue: DecryptValue?,
    currentVersion: () -> ULong,
    currentKey: () -> ByteArray,
    currentValue: (ByteArray) -> ByteArray,
): Values<DM> = readStorageToValues(getQualifier, select) { storageType, reference ->
    if (storageType == ObjectDelete) return@readStorageToValues null
    val storedKey = currentKey()
    val qualifierEnd = storedKey.size - VERSION_BYTE_SIZE - 1
    val qualifier = decodeZeroFreeUsing01OrNull(storedKey, prefixSize, qualifierEnd - prefixSize)
        ?: return@readStorageToValues false
    cachedRead(reference, currentVersion()) {
        val raw = currentValue(qualifier)
        val value = decryptValue?.invoke(modelId, raw, 0, raw.size, key.bytes, qualifier) ?: raw
        if (value.isHistoricDeleteMarker()) return@cachedRead null
        when (storageType) {
            Value -> {
                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                    ?: reference.propertyDefinition
                readStoredValue(definition, value, 0, value.size)
            }
            ListSize, SetSize, MapSize -> readStoredCount(value)
            Embed -> if (value.isHistoricDeleteMarker(allowLegacyMarker = true)) null else Unit
            TypeValue -> throw StorageException("Not used in direct encoding")
            ObjectDelete -> null
        }
    }
}
