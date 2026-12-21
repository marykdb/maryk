package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Transaction
import maryk.datastore.foundationdb.IsTableDirectories

internal fun setValue(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    keyBytes: ByteArray,
    reference: ByteArray,
    version: ByteArray,
    value: ByteArray,
    initial: Boolean = false,
) {
    rememberIncrementingMapKeys(tr, tableDirs, keyBytes, reference, version, value)
    val stored = tr.storeField(tableDirs, keyBytes, reference, version, value, initial)
    // Latest table value: (key, reference) -> (version || value)
    tr.set(
        packKey(tableDirs.tablePrefix, keyBytes, reference),
        concatArrays(version, stored)
    )
    writeHistoricTable(tr, tableDirs, keyBytes, reference, version, stored)
}
