package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.shared.isStoredPropertyDeleteMarker
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange

internal fun unsetNonChangedValues(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<*>,
    currentValues: List<Pair<ByteArray, ByteArray>>,
    qualifiersToKeep: List<ByteArray>,
    versionBytes: ByteArray
): Boolean {
    val sortedQualifiersToKeep = qualifiersToKeep.sortedWith { o1, o2 -> o1.compareTo(o2) }
    var next = 0
    var deleted = false

    // Both sequences are in byte order. Walk them once, comparing past the shared record key.
    current@ for ((qualifier, storedValue) in currentValues) {
        if (isStoredPropertyDeleteMarker(storedValue, VERSION_BYTE_SIZE, storedValue.size - VERSION_BYTE_SIZE)) continue
        while (next < sortedQualifiersToKeep.size) {
            val order = sortedQualifiersToKeep[next].compareToRange(qualifier, key.size)
            if (order > 0) break
            next++
            if (order == 0) continue@current
        }
        setDeletedValue(transaction, columnFamilies, qualifier, versionBytes)
        deleted = true
    }
    return deleted
}
