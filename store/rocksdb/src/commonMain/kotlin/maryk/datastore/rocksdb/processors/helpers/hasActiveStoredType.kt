package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.references.AnyPropertyReference
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.shared.hasActiveStoredType
import maryk.datastore.shared.storedTypeIndex
import maryk.rocksdb.ReadOptions

internal fun DBAccessor.hasActiveStoredType(
    families: TableColumnFamilies,
    readOptions: ReadOptions,
    key: ByteArray,
    reference: AnyPropertyReference,
    toVersion: ULong?,
    historicalReader: HistoricalTableReader? = null,
): Boolean = hasActiveStoredType(families, readOptions, key, 0, key.size, reference, toVersion, historicalReader)

internal fun DBAccessor.hasActiveStoredType(
    families: TableColumnFamilies,
    readOptions: ReadOptions,
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    reference: AnyPropertyReference,
    toVersion: ULong?,
    historicalReader: HistoricalTableReader? = null,
): Boolean = hasActiveStoredType(reference) { parent ->
    val parentBytes = parent.toStorageByteArray()
    val qualifier = ByteArray(keyLength + parentBytes.size)
    key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
    parentBytes.copyInto(qualifier, keyLength)
    getValue(families, readOptions, toVersion, qualifier, historicalReader) { bytes, offset, length ->
        storedTypeIndex(bytes, offset, length)
    }
}
