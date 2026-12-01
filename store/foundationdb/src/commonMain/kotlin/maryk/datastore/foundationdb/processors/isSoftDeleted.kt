package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.StorageException
import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.getValue
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readVersionBytes
import maryk.foundationdb.Transaction
import maryk.foundationdb.FdbFuture

/** Check if Object is soft deleted */
internal fun isSoftDeleted(
    transaction: Transaction,
    tableDirectories: IsTableDirectories,
    toVersion: ULong?,
    key: ByteArray,
    keyOffset: Int = 0,
    keyLength: Int = key.size,
    decryptValue: DecryptValue? = null,
    preparedValue: FdbFuture<ByteArray?>? = null,
): Boolean {
    val softDeleteQualifier = ByteArray(keyLength + 1)
    key.copyInto(softDeleteQualifier, 0, keyOffset, keyOffset + keyLength)
    softDeleteQualifier[keyLength] = SOFT_DELETE_INDICATOR

    if (toVersion == null) {
        val current = (preparedValue ?: transaction.get(packKey(tableDirectories.tablePrefix, softDeleteQualifier))).awaitResult()
        return current?.requireCurrentSoftDeleteFlag() == true
    }

    // A legacy current marker can be newer than the retained historic marker.
    // Never use it for a snapshot before the marker's own timestamp.
    if (tableDirectories is HistoricTableDirectories) {
        val current = transaction.get(packKey(tableDirectories.tablePrefix, softDeleteQualifier)).awaitResult()
        if (current != null && current.size == ULong.SIZE_BYTES + 1 && current.readVersionBytes() <= toVersion) {
            return decodeStoredSoftDeleteFlag(current.last())
        }
    }

    return transaction.getValue(
        tableDirectories,
        toVersion,
        softDeleteQualifier,
        keyLength,
        decryptValue = decryptValue,
    ) { b, o, l ->
        if (l != 1) return@getValue false
        decodeStoredSoftDeleteFlag(b[o + l - 1])
    } == true
}

/** Decode an already-awaited current marker with the same payload rules as a point read. */
internal fun isCurrentSoftDeleted(value: ByteArray?): Boolean = value?.requireCurrentSoftDeleteFlag() == true

// Record metadata uses its own plaintext qualifier outside the field encryption definitions.
internal fun ByteArray.requireCurrentSoftDeleteFlag(): Boolean {
    if (size != VERSION_BYTE_SIZE + 1) {
        throw StorageException("Invalid stored soft-delete marker length: $size")
    }
    return decodeStoredSoftDeleteFlag(this[VERSION_BYTE_SIZE])
}
