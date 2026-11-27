package maryk.datastore.rocksdb.processors.helpers

import maryk.core.exceptions.RequestException
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ReadOptions

/**
 * Get a unique record key by value
 */
internal fun getKeyByUniqueValue(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    reference: ByteArray,
    keySize: Int,
    toVersion: ULong?,
    referenceSize: Int,
    processKey: (() -> Byte, ULong) -> Unit
): Boolean {
    if (toVersion == null) {
        val valueLength = dbAccessor.get(columnFamilies.unique, readOptions, reference, recyclableByteArray)
        if (valueLength == VERSION_BYTE_SIZE + keySize) {
            val value = if (valueLength > recyclableByteArray.size) {
                dbAccessor.get(columnFamilies.unique, readOptions, reference) ?: return false
            } else {
                recyclableByteArray
            }
            val setAtVersion = value.readVersionBytes()
            var readIndex = VERSION_BYTE_SIZE
            processKey({ value[readIndex++] }, setAtVersion)
            return true
        }
    } else {
        if (columnFamilies !is HistoricTableColumnFamilies) {
            throw RequestException("Cannot use toVersion on a non historic table")
        }

        val prefix = historicUniquePrefix(reference.copyOfRange(0, referenceSize), reference.copyOfRange(referenceSize, reference.size))
        dbAccessor.getIterator(readOptions, columnFamilies.historic.unique).use { iterator ->
            iterator.seek(prefix + toVersion.toReversedVersionBytes())
            while (iterator.isValid()) {
                val key = iterator.key()
                if (!key.matchesRangePart(0, prefix)) break
                if (key.size == prefix.size + VERSION_BYTE_SIZE) {
                    val owner = iterator.value()
                    if (owner.contentEquals(HistoricUniqueRelease)) return false
                    if (owner.size == keySize + 1 && owner[0] == HISTORIC_UNIQUE_CLAIM) {
                        var offset = 1
                        processKey({ owner[offset++] }, key.readReversedVersionBytes(prefix.size))
                        return true
                    }
                }
                iterator.next()
            }
        }
    }
    return false
}
