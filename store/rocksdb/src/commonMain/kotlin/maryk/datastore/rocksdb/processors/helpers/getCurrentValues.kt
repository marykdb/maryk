package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.lib.extensions.compare.compareDefinedRange

internal fun getCurrentValues(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<*>,
    referenceAsBytes: ByteArray
): List<Pair<ByteArray, ByteArray>> {
    val prefix = key.bytes + referenceAsBytes
    val currentValues = mutableListOf<Pair<ByteArray, ByteArray>>()

    transaction.getIterator(transaction.rocksDBDataStore.defaultReadOptions, columnFamilies.table).use { iterator ->
        iterator.seek(prefix)

        while (iterator.isValid()) {
            val storedKey = iterator.key()
            if (prefix.compareDefinedRange(storedKey) != 0) break
            currentValues.add(storedKey to iterator.value())
            iterator.next()
        }
    }

    return currentValues
}
