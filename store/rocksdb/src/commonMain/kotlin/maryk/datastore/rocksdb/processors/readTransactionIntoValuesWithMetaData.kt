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
import maryk.core.processors.datastore.readStorageToValues
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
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
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.readStoredValue
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.hasStoredValuePayload
import maryk.lib.extensions.compare.matchesRangePart

internal val readWithoutCache: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any? = { _, _, read -> read() }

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
    if (toVersion == null) prepareProjectedQualifiers(select) else null, stagedVersion, cachedRead = cachedRead,
)

/** One synchronous plaintext scan owns the buffer. Decoders see only the current cell's bytes. */
internal class ScanCellBuffer(private val iterator: DBIterator) {
    private var boundary: ByteArray? = null
    val rememberBoundary: (ByteArray) -> Unit = { boundary = it }

    fun positionAt(key: ByteArray) {
        // The last qualifier probe already read and validated the next key
        // at this iterator position. Only an exact match can reuse it.
        val current = boundary
        boundary = null
        if (!key.contentEquals(current)) checkExistence(iterator, key)
    }

    private var scratch: ByteArray? = null
    var size = 0
        private set

    fun read(): ByteArray {
        val buffer = scratch
        if (buffer != null) {
            size = iterator.readValue(buffer)
            if (size in VERSION_BYTE_SIZE..buffer.size) return buffer
        }
        // The iterator reports the full length even when the target is too small.
        // Oversized cells are decoded whole without pinning them for the rest of the scan.
        val bytes = iterator.value()
        size = bytes.size
        if (size in 1024..262144) scratch = bytes
        return bytes
    }
}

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
    filterCurrentSoftDeleted: Boolean = false,
    firstHistoricQualifier: ByteArray? = null,
    predicateValue: IndexPredicateValue? = null,
    scanCapture: ScanPageCapture? = null,
    cellBuffer: ScanCellBuffer? = null,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?
): ValuesWithMetaData<DM>? {
    if (toVersion == null) {
        val keyBytes = key.bytes
        if (cellBuffer != null && filterCurrentSoftDeleted) cellBuffer.positionAt(keyBytes)
        else checkExistence(iterator, keyBytes)
        var currentQualifier: ByteArray? = null
        val rememberQualifier: (ByteArray) -> Unit = { currentQualifier = it }
        val getQualifier = if (filterCurrentSoftDeleted && projectionQualifiers == null) {
            iterator.next()
            val first = if (iterator.isValid()) iterator.key() else null
            if (first == null || !first.matchesRangePart(0, keyBytes)) {
                throw StorageException("Latest version is missing for $key")
            }
            // The exact soft-delete cell sorts before every other qualifier.
            if (first.size == key.size + 1 && first.last() == SOFT_DELETE_INDICATOR &&
                iterator.value().currentSoftDeleteFlag()
            ) return null
            iterator.nonHistoricQualifierRetriever(keyBytes, first, rememberQualifier, cellBuffer?.rememberBoundary)
        } else {
            projectedQualifierRetriever(iterator, keyBytes, projectionQualifiers, rememberQualifier)
                ?: iterator.nonHistoricQualifierRetriever(keyBytes, onQualifier = rememberQualifier)
        }
        return readCurrentRecord(
            dataStore, creationVersion, columnFamilies, key, select,
            getQualifier,
            metadataQualifier = { currentQualifier?.takeIf { it.size == key.size + 1 }?.last() },
            readCell = iterator::value,
            cellBuffer = cellBuffer,
            filterSoftDeleted = filterCurrentSoftDeleted && projectionQualifiers != null,
            stagedVersion = stagedVersion,
            predicateValue = predicateValue,
            scanCapture = scanCapture,
            cachedRead = cachedRead,
        )
    }
    if (creationVersion > toVersion) return null
    if (columnFamilies !is HistoricTableColumnFamilies) {
        throw RequestException("No historic table present so cannot use `toVersion` on get")
    }

    if (firstHistoricQualifier == null) checkExistence(iterator, key)

    var maxVersion = creationVersion
    var isDeleted = false
    var currentVersion = 0uL
    // Walk every visible qualifier for the row revision, including with an empty projection.
    val getQualifier = iterator.historicQualifierRetriever(key, toVersion, 1u, firstHistoricQualifier) { version ->
        currentVersion = version
        maxVersion = maxOf(currentVersion, maxVersion)
    }

    val values = readStorageToValues(
        getQualifier = measuredQualifiers(getQualifier, scanCapture),
        select = select,
        processValue = { storageType, reference ->
            if (storageType == ObjectDelete) {
                if (currentVersion >= creationVersion && iterator.key()[key.size] == SOFT_DELETE_INDICATOR) {
                    iterator.value().historicalSoftDeleteFlag().also { isDeleted = it }
                } else null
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
                                scanCapture?.decodeValue(length)
                                readStoredValue(definition, payload, offset, length)
                            }
                        }
                        ListSize, SetSize, MapSize -> {
                            val valueBytes = iterator.value()
                            if (valueBytes.isHistoricDeleteMarker(allowLegacyMarker = false)) {
                                return@cachedRead null
                            }
                            scanCapture?.decodeValue(valueBytes.size)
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
    // The existence marker, rather than the presence of property values, identifies the row.

    return ValuesWithMetaData(
        key = key,
        values = values,
        isDeleted = isDeleted,
        firstVersion = creationVersion,
        lastVersion = maxVersion
    )
}

internal fun <DM : IsRootDataModel> DM.readCurrentRecord(
    dataStore: RocksDBDataStore,
    creationVersion: ULong,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    metadataQualifier: () -> Byte?,
    readCell: () -> ByteArray,
    filterSoftDeleted: Boolean,
    cellBuffer: ScanCellBuffer? = null,
    stagedVersion: ULong? = null,
    predicateValue: IndexPredicateValue? = null,
    scanCapture: ScanPageCapture? = null,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
): ValuesWithMetaData<DM>? {
    var maxVersion = creationVersion
    var isDeleted = false
    var storedLatestVersion: ULong? = null
    val values = readStorageToValues(
        getQualifier = measuredQualifiers(
            if (filterSoftDeleted) { result -> !isDeleted && getQualifier(result) } else getQualifier, scanCapture,
        ),
        select = select,
        processValue = { storageType, reference ->
            val currentVersion: ULong
            when (storageType) {
                ObjectDelete -> {
                    val marker = metadataQualifier()
                    if (marker == LAST_VERSION_INDICATOR) {
                        currentVersion = readCell().requireStoredLatestVersion(key, creationVersion)
                        storedLatestVersion = currentVersion
                        false
                    } else if (marker == SOFT_DELETE_INDICATOR) {
                        val value = readCell()
                        isDeleted = value.currentSoftDeleteFlag()
                        currentVersion = maxOf(value.readVersionBytes(), maxVersion)
                        true
                    } else {
                        currentVersion = 0uL
                        false
                    }
                }
                Value -> {
                    if (predicateValue?.matches(reference) == true) {
                        currentVersion = predicateValue.version
                        predicateValue.value
                    } else {
                        val valueBytes = cellBuffer?.read() ?: readCell()
                        val valueSize = cellBuffer?.size ?: valueBytes.size
                        currentVersion = valueBytes.readVersionBytes()

                        dataStore.withDecryptedValueIfNeeded(
                            columnFamilies.modelId,
                            { key.bytes },
                            { requireNotNull(reference as? IsPropertyReference<*, *, *>).toStorageByteArray() },
                            valueBytes,
                            VERSION_BYTE_SIZE,
                            valueSize - VERSION_BYTE_SIZE,
                        ) { payload, offset, length ->
                            cachedRead(reference, currentVersion) {
                                val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                    ?: reference.propertyDefinition
                                scanCapture?.decodeValue(length)
                                readStoredValue(definition, payload, offset, length)
                            }
                        }
                    }
                }
                ListSize, SetSize, MapSize -> {
                    val valueBytes = readCell()
                    currentVersion = valueBytes.readVersionBytes()

                    cachedRead(reference, currentVersion) {
                        scanCapture?.decodeValue(valueBytes.size - VERSION_BYTE_SIZE)
                        readStoredCount(valueBytes, VERSION_BYTE_SIZE, valueBytes.size - VERSION_BYTE_SIZE)
                    }
                }
                Embed -> {
                    val valueBytes = readCell()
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
    )
    if (filterSoftDeleted && isDeleted) return null
    val latest = storedLatestVersion ?: throw StorageException("Latest version is missing for $key")
    if (maxVersion > latest) {
        throw StorageException("Stored cell revision $maxVersion exceeds the latest version $latest for $key")
    }
    return ValuesWithMetaData(
        key = key,
        values = values,
        isDeleted = isDeleted,
        firstVersion = creationVersion,
        lastVersion = latest,
    )
}

private fun measuredQualifiers(
    next: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    capture: ScanPageCapture?,
): (((Int) -> Byte, Int) -> Unit) -> Boolean = if (capture == null) next else { result ->
    next(result).also { if (it) capture.visitQualifier() }
}
