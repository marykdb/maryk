package maryk.datastore.foundationdb.processors.helpers

import maryk.core.extensions.bytes.invert
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.EMPTY_BYTEARRAY
import maryk.datastore.foundationdb.processors.REPLAY_WATERMARK_INDICATOR
import maryk.foundationdb.Transaction

internal fun setLatestVersion(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    keyBytes: ByteArray,
    version: ByteArray,
    retainWatermark: Boolean = false,
) {
    tr.set(packKey(tableDirs.tablePrefix, keyBytes), version)
    if (retainWatermark) {
        writeHistoricTable(tr, tableDirs, keyBytes, byteArrayOf(REPLAY_WATERMARK_INDICATOR), version, EMPTY_BYTEARRAY)
        tableDirs.updateHistoryPrefix?.let { prefix ->
            val reversedVersion = version.copyOf().apply { invert(0) }
            tr.set(packKey(prefix, reversedVersion, keyBytes), EMPTY_BYTEARRAY)
        }
    }
}
