package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Transaction
import maryk.core.properties.types.Key
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.HISTORIC_DELETE_MARKER

/**
 * For all [currentValues] under [key], clear those not present in [qualifiersToKeep].
 * Also writes historic tombstones when using [HistoricTableDirectories].
 */
internal fun unsetNonChangedValues(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<*>,
    currentValues: List<Pair<ByteArray, ByteArray>>,
    qualifiersToKeep: List<ByteArray>,
    versionBytes: ByteArray,
): Boolean {
    val qualifierSet = qualifiersToKeep.mapTo(mutableSetOf()) { it.asByteArrayKey(copy = true) }
    var deleted = false
    for ((qualifier, _) in currentValues) {
        val keep = qualifierSet.contains(qualifier.asByteArrayKey())
        if (!keep) {
            tr.clearFieldChunks(tableDirs, key.bytes, qualifier, versionBytes)
            tr.clear(packKey(tableDirs.tablePrefix, key.bytes, qualifier))
            writeHistoricTable(tr, tableDirs, key.bytes, qualifier, versionBytes, HISTORIC_DELETE_MARKER)
            deleted = true
        }
    }
    return deleted
}
