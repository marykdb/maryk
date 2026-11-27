package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Transaction
import maryk.core.exceptions.RequestException
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories

/**
 * Resolve a unique [reference] to its key bytes and the version it was set at.
 * When [toVersion] is set, reads from the historic unique index and returns the latest version <= toVersion.
 */
internal fun Transaction.getKeyByUniqueValue(
    tableDirs: IsTableDirectories,
    reference: ByteArray,
    keySize: Int,
    toVersion: ULong?,
    handle: (keyBytes: ByteArray, keyOffset: Int, keyLength: Int, setAtVersion: ULong) -> Unit
): Boolean {
    if (toVersion == null) {
        val value = this.get(packKey(tableDirs.uniquePrefix, reference)).awaitResult()
        if (value != null && value.size == VERSION_BYTE_SIZE + keySize) {
            val setAtVersion = value.readVersionBytes()
            handle(value, VERSION_BYTE_SIZE, value.size - VERSION_BYTE_SIZE, setAtVersion)
            return true
        }
    } else {
        val historic = tableDirs as? HistoricTableDirectories
            ?: throw RequestException("Cannot use toVersion on a non historic table")

        val prefix = packKey(historic.historicUniquePrefix, encodeZeroFreeUsing01(reference))
        val entry = firstHistoricEntry(prefix, toVersion) { it.value.size == keySize || it.value.isEmpty() } ?: return false
        val owner = entry.value
        if (owner.size == keySize) {
            handle(owner, 0, keySize, entry.key.readReversedVersionBytes(prefix.size + 1))
            return true
        }
    }
    return false
}
