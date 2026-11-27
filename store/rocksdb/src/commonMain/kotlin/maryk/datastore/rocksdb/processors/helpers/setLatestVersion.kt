package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.model.modelHistoryGapKey
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.core.extensions.bytes.invert

/** Set the latest [version] for [key] */
internal fun setLatestVersion(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<*>,
    version: ByteArray,
    retainWatermark: Boolean = false,
) {
    val lastVersionRef = key.bytes + LAST_VERSION_INDICATOR
    transaction.put(columnFamilies.table, lastVersionRef, version)
    if (retainWatermark && columnFamilies is HistoricTableColumnFamilies) {
        val historyKey = lastVersionRef + version
        historyKey.invert(lastVersionRef.size)
        transaction.put(columnFamilies.historic.table, historyKey, byteArrayOf())
    }
    recordUnretainedWrite(transaction, columnFamilies)
}

internal fun recordUnretainedWrite(transaction: Transaction, families: TableColumnFamilies) {
    if (families !is HistoricTableColumnFamilies) transaction.put(families.model, modelHistoryGapKey, byteArrayOf(1))
}
