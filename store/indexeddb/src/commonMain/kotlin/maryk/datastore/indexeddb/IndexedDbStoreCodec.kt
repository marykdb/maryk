package maryk.datastore.indexeddb

import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.datastore.shared.readStoredCount
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.initIntByVar
import maryk.core.extensions.bytes.initULong
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.extensions.bytes.writeBytes
import maryk.core.extensions.bytes.writeVarIntWithExtraInfo
import maryk.core.models.IsRootDataModel
import maryk.core.models.emptyValues
import maryk.core.models.key
import maryk.core.processors.datastore.StorageTypeEnum
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.readStorageToValues
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.references.decodeStorageIndex
import maryk.core.properties.references.getRetainedPropertyReference
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.datastore.indexeddb.processors.scanObjectScopedRows
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.readValue
import maryk.lib.bytes.decodeUtf8Strict
import maryk.lib.extensions.compare.matchesRangePart

internal data class IndexedDbRecordMeta(
    val firstVersion: ULong,
    val lastVersion: ULong,
    val isDeleted: Boolean,
)

internal fun encodeRecordMeta(meta: IndexedDbRecordMeta): ByteArray {
    val bytes = ByteArray(17)
    var index = 0
    meta.firstVersion.writeBytes({ bytes[index++] = it })
    meta.lastVersion.writeBytes({ bytes[index++] = it })
    bytes[index] = if (meta.isDeleted) 1 else 0
    return bytes
}

internal fun decodeRecordMeta(bytes: ByteArray): IndexedDbRecordMeta {
    require(bytes.size >= 17) { "Invalid IndexedDB meta size ${bytes.size}" }

    var index = 0
    val firstVersion = initULong(reader = { bytes[index++] })
    val lastVersion = initULong(reader = { bytes[index++] })
    val isDeleted = decodeStoredSoftDeleteFlag(bytes[index])
    if (lastVersion < firstVersion) {
        throw StorageException("Stored latest version $lastVersion precedes creation version $firstVersion")
    }
    return IndexedDbRecordMeta(firstVersion, lastVersion, isDeleted)
}

internal fun encodeStorageValue(
    type: StorageTypeEnum<IsPropertyDefinition<*>>,
    definition: IsPropertyDefinition<*>,
    value: Any,
): ByteArray = when (type) {
    ObjectDelete -> byteArrayOf(TypeIndicator.DeletedIndicator.byte)
    Value -> Value.castDefinition(definition).toStorageBytes(value, TypeIndicator.NoTypeIndicator.byte)
    ListSize, SetSize, MapSize -> (value as Int).toVarBytes()
    Embed -> byteArrayOf(TypeIndicator.EmbedIndicator.byte, 1)
    TypeValue -> encodeTypedStorageValue(value, definition)
}

private fun encodeTypedStorageValue(
    value: Any,
    definition: IsPropertyDefinition<*>,
): ByteArray {
    val properValue = if (value is MultiTypeEnum<*>) value.invoke(Unit) else value
    val typedValue = properValue as TypedValue<TypeEnum<*>, *>
    val typeDefinition = TypeValue.castDefinition(definition)
    val bytes = mutableListOf<Byte>()

    typedValue.type.index.writeVarIntWithExtraInfo(
        if (typedValue.value == Unit) {
            TypeIndicator.ComplexTypeIndicator.byte
        } else {
            TypeIndicator.SimpleTypeIndicator.byte
        }
    ) { bytes.add(it) }

    if (typedValue.value != Unit) {
        @Suppress("UNCHECKED_CAST")
        val valueDefinition = typeDefinition.definition(typedValue.type) as IsSimpleValueDefinition<Any, *>
        valueDefinition.writeStorageBytes(typedValue.value) { bytes.add(it) }
    }

    return bytes.toByteArray()
}

internal suspend fun <DM : IsRootDataModel> IndexedDbByteStore.readRecord(
    dataModel: DM,
    keyStoreName: String,
    tableStoreName: String,
    keyBytes: ByteArray,
    select: RootPropRefGraph<DM>?,
    decryptValue: suspend (ByteArray, ByteArray) -> ByteArray = { _, value -> value },
): ValuesWithMetaData<DM>? {
    repeat(maxLegacyRecordReadAttempts) {
        val metaBytes = get(keyStoreName, keyBytes) ?: return null
        val meta = decodeRecordMeta(metaBytes)
        val values = readCurrentValues(dataModel, tableStoreName, keyBytes, select, decryptValue)
        if (get(keyStoreName, keyBytes)?.contentEquals(metaBytes) != true) return@repeat

        return values?.let {
            ValuesWithMetaData(
                key = dataModel.key(keyBytes),
                values = it,
                firstVersion = meta.firstVersion,
                lastVersion = meta.lastVersion,
                isDeleted = meta.isDeleted,
            )
        }
    }
    throw IllegalStateException("IndexedDB record changed while it was being read")
}

/** Legacy records store metadata and table rows separately; retry if a commit crossed those reads. */
private const val maxLegacyRecordReadAttempts = 3

internal suspend fun <DM : IsRootDataModel> IndexedDbByteStore.readCurrentValues(
    dataModel: DM,
    tableStoreName: String,
    keyBytes: ByteArray,
    select: RootPropRefGraph<DM>?,
    decryptValue: suspend (ByteArray, ByteArray) -> ByteArray = { _, value -> value },
): Values<DM>? {
    if (select != null && select.properties.isEmpty()) {
        return dataModel.emptyValues()
    }

    return decodeCurrentTableRows(dataModel, keyBytes, scanObjectScopedRows(tableStoreName, keyBytes), select, decryptValue)
}

internal suspend fun <DM : IsRootDataModel> decodeCurrentTableRows(
    dataModel: DM,
    keyBytes: ByteArray,
    rows: List<Pair<ByteArray, ByteArray>>,
    select: RootPropRefGraph<DM>?,
    decryptValue: suspend (ByteArray, ByteArray) -> ByteArray,
): Values<DM>? {
    if (rows.isEmpty()) {
        return dataModel.emptyValues()
    }

    return decodeStorageRowsToValues(
        dataModel = dataModel,
        rows = decryptSelectedStorageRows(dataModel, rows.map { (rowKey, rowValue) ->
            tableQualifierFromRowKey(rowKey, keyBytes) to rowValue
        }, select, decryptValue),
        select = select,
    )
}

internal fun <DM : IsRootDataModel> decodeStorageRowsToValues(
    dataModel: DM,
    rows: List<Pair<ByteArray, ByteArray>>,
    select: RootPropRefGraph<DM>?,
): Values<DM>? {
    if (select != null && select.properties.isEmpty()) {
        return dataModel.emptyValues()
    }

    var rowIndex = 0
    var currentValue: ByteArray? = null

    val values = dataModel.readStorageToValues(
        getQualifier = { processQualifier ->
            val (rowKey, rowValue) = rows.getOrNull(rowIndex++) ?: return@readStorageToValues false
            currentValue = rowValue
            processQualifier({ rowKey[it] }, rowKey.size)
            true
        },
        select = select,
        processValue = { storageType, reference ->
            val valueBytes = currentValue ?: return@readStorageToValues null
            decodeStorageCell(storageType, reference, valueBytes, 0, valueBytes.size)
        }
    )

    // Record metadata establishes existence even when every optional property is absent.
    return values
}

internal fun decodeStorageCell(
    type: StorageTypeEnum<*>,
    reference: IsPropertyReferenceForCache<*, *>,
    bytes: ByteArray,
    offset: Int,
    length: Int,
): Any? = when (type) {
    ObjectDelete -> null
    Embed -> Unit
    Value -> decodeStorageValue(reference, bytes, offset, length)
    ListSize, SetSize, MapSize -> readStoredCount(bytes, offset, length)
    TypeValue -> error("TypeValue is encoded as a regular storage value")
}

internal fun decodeStorageValue(
    reference: IsPropertyReferenceForCache<*, *>,
    valueBytes: ByteArray,
    offset: Int = 0,
    length: Int = valueBytes.size - offset,
): Any? {
    val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
        ?: reference.propertyDefinition
    // Short strings retain the pooled reader. For larger buffered strings,
    // avoid its byte-by-byte copy and incremental buffer growth.
    val end = offset + length
    if (length >= minimumDirectStringBytes && definition is StringDefinition &&
        valueBytes[offset] == TypeIndicator.NoTypeIndicator.byte
    ) {
        return valueBytes.decodeUtf8Strict(startIndex = offset + 1, endIndex = end)
    }
    var index = offset
    return readValue(definition, {
        if (index >= end) throw IndexOutOfBoundsException("Read beyond IndexedDB storage cell")
        valueBytes[index++]
    }) { end - index }
}

private const val minimumDirectStringBytes = 1_024

internal fun createTableRowKey(keyBytes: ByteArray, qualifier: ByteArray): ByteArray {
    val keyPrefix = createObjectRowKeyPrefix(keyBytes)
    val combined = ByteArray(keyPrefix.size + qualifier.size)
    keyPrefix.copyInto(combined, endIndex = keyPrefix.size)
    qualifier.copyInto(combined, destinationOffset = keyPrefix.size)
    return combined
}

internal fun createObjectRowKeyPrefix(keyBytes: ByteArray): ByteArray {
    val keyLength = keyBytes.size.toVarBytes()
    val prefix = ByteArray(keyLength.size + keyBytes.size)
    keyLength.copyInto(prefix, endIndex = keyLength.size)
    keyBytes.copyInto(prefix, destinationOffset = keyLength.size)
    return prefix
}

internal fun tableQualifierFromRowKey(rowKey: ByteArray, keyBytes: ByteArray): ByteArray =
    rowKey.copyOfRange(createObjectRowKeyPrefix(keyBytes).size, rowKey.size)

internal fun objectKeyBytesFromScopedRowKey(rowKey: ByteArray): ByteArray {
    var index = 0
    val keySize = initIntByVar { rowKey[index++] }
    return rowKey.copyOfRange(index, index + keySize)
}

/** Versioned object rows contain the canonical model-key length, the full key and eight version bytes. */
internal fun recordKeyFromVersionedRow(row: ByteArray, keySize: Int): ByteArray? {
    val lengthPrefix = keySize.toVarBytes()
    if (row.size != lengthPrefix.size + keySize + ULong.SIZE_BYTES ||
        !row.matchesRangePart(0, lengthPrefix)) return null
    return row.copyOfRange(lengthPrefix.size, lengthPrefix.size + keySize)
}

/** Decrypt only payloads the selection decoder may consume, including structural parents. */
internal suspend fun decryptSelectedStorageRows(
    dataModel: IsRootDataModel,
    rows: List<Pair<ByteArray, ByteArray>>,
    select: RootPropRefGraph<*>?,
    decryptValue: (suspend (ByteArray, ByteArray) -> ByteArray)?,
): List<Pair<ByteArray, ByteArray>> {
    // Only a full, plaintext read without retired properties can reuse every row.
    if (select == null && decryptValue == null && dataModel.Meta.reservedIndices.isNullOrEmpty()) return rows
    if (select != null && select.properties.isEmpty()) return rows
    return rows.mapNotNull { row ->
        val (qualifier, value) = row
        if (dataModel.isReservedStorageRoot(qualifier)) return@mapNotNull null
        val selected = select == null || run {
            var index = 0
            val reference = dataModel.getRetainedPropertyReference(qualifier.size) { qualifier[index++] }
                ?: return@mapNotNull null
            select.contains(reference)
        }
        if (!selected || decryptValue == null) row else {
            val decrypted = decryptValue(qualifier, value)
            if (decrypted === value) row else qualifier to decrypted
        }
    }
}

internal fun IsRootDataModel.isReservedStorageRoot(qualifier: ByteArray): Boolean {
    val reserved = Meta.reservedIndices.orEmpty()
    if (reserved.isEmpty()) return false
    var offset = 0
    return decodeStorageIndex({ qualifier[offset++] }) { index, _ -> this[index] == null && index in reserved }
}
