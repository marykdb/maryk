package maryk.datastore.rocksdb.processors.helpers

import maryk.core.extensions.bytes.invert
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction

/** Set [reference] = [value] (ByteArray) at [version] for object at [key] */
internal fun setValue(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<*>,
    reference: ByteArray,
    version: ByteArray,
    value: ByteArray
) = setValue(transaction, columnFamilies, key.bytes, reference, version, value)

internal fun setValue(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    keyBytes: ByteArray,
    reference: ByteArray,
    version: ByteArray,
    value: ByteArray
) {
    rememberIncrementingMapKeys(transaction, columnFamilies, keyBytes, reference, version, value)
    val keyAndReference = keyBytes + reference
    transaction.put(
        columnFamilies.table,
        keyAndReference,
        version + value
    )

    if (columnFamilies is HistoricTableColumnFamilies) {
        val historicReference = (keyAndReference + version).invert(keyAndReference.size)

        transaction.put(
            columnFamilies.historic.table,
            historicReference,
            value
        )
    }
}
