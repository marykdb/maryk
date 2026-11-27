package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction

/** Set the [uniqueReferenceWithValue] to [key] for [version] */
internal fun setUniqueIndexValue(
    columnFamilies: TableColumnFamilies,
    transaction: Transaction,
    uniqueReferenceWithValue: ByteArray,
    referenceSize: Int,
    version: ByteArray,
    key: Key<*>,
    retainOwnershipHistory: Boolean = true,
) {
    transaction.put(columnFamilies.unique, uniqueReferenceWithValue, version + key.bytes)

    if (retainOwnershipHistory && columnFamilies is HistoricTableColumnFamilies) {
        val prefix = historicUniquePrefix(
            uniqueReferenceWithValue.copyOfRange(0, referenceSize),
            uniqueReferenceWithValue.copyOfRange(referenceSize, uniqueReferenceWithValue.size),
        )

        transaction.put(
            columnFamilies.historic.unique,
            historicUniqueKey(prefix, version),
            historicUniqueOwner(key.bytes)
        )
    }
}
