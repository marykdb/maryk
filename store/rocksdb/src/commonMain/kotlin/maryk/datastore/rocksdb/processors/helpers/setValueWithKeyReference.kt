package maryk.datastore.rocksdb.processors.helpers

import maryk.core.extensions.bytes.invert
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.shared.StoredPropertyDeleteMarker

/** Set [keyAndReference] = [value] (ByteArray) at [version] for object at [keyAndReference] */
internal fun setValue(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    keyAndReference: ByteArray,
    version: ByteArray,
    value: ByteArray,
    valueOffset: Int = 0,
    valueLength: Int = value.size - valueOffset
) {
    rememberIncrementingMapKeys(transaction, columnFamilies,
        keyAndReference.copyOfRange(0, columnFamilies.keyByteSize),
        keyAndReference.copyOfRange(columnFamilies.keyByteSize, keyAndReference.size),
        version, value, valueOffset, valueLength)
    val valueWithVersion = ByteArray(version.size + valueLength)
    version.copyInto(valueWithVersion)
    value.copyInto(valueWithVersion, VERSION_BYTE_SIZE, valueOffset, valueOffset + valueLength)

    transaction.put(
        columnFamilies.table,
        keyAndReference,
        valueWithVersion
    )

    if (columnFamilies is HistoricTableColumnFamilies) {
        val historicReference = keyAndReference + version
        // Invert so the time is sorted in reverse order with newest on top
        historicReference.invert(historicReference.size - version.size)

        val valueBytes = if (value.size != valueLength) {
            ByteArray(valueLength).apply {
                value.copyInto(this, 0, valueOffset, valueOffset + valueLength)
            }
        } else value

        transaction.put(
            columnFamilies.historic.table,
            historicReference,
            valueBytes
        )
    }
}

/** Mark [keyAndReference] as deleted without colliding with a historic encoded zero value. */
internal fun setDeletedValue(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    keyAndReference: ByteArray,
    version: ByteArray,
) {
    transaction.put(
        columnFamilies.table,
        keyAndReference,
        version + StoredPropertyDeleteMarker,
    )

    if (columnFamilies is HistoricTableColumnFamilies) {
        val historicReference = keyAndReference + version
        historicReference.invert(historicReference.size - version.size)
        transaction.put(
            columnFamilies.historic.table,
            historicReference,
            HISTORIC_DELETE_MARKER,
        )
    }
}
