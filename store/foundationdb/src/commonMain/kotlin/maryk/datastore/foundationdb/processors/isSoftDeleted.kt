package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeSuffixUsing01
import maryk.datastore.foundationdb.processors.helpers.firstHistoricEntry
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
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
    preparedValue: FdbFuture<ByteArray?>? = null,
    creationVersion: ULong? = null,
): Boolean {
    val qualifier = softDeleteQualifier(key, keyOffset, keyLength)

    if (toVersion == null) {
        val current = (preparedValue ?: transaction.get(packKey(tableDirectories.tablePrefix, qualifier))).awaitResult()
        return current?.requireCurrentSoftDeleteFlag() == true
    }

    val history = tableDirectories as? HistoricTableDirectories
        ?: throw RequestException("Cannot use toVersion on a non historic table")
    return transaction.readHistoricalSoftDeleteForQualifier(history, qualifier, creationVersion ?: 0uL, toVersion).isDeleted
}

internal data class HistoricalSoftDeleteState(val version: ULong, val isDeleted: Boolean)
private val noHistoricalSoftDelete = HistoricalSoftDeleteState(0uL, false)

internal fun Transaction.readHistoricalSoftDeleteState(
    directories: HistoricTableDirectories, key: ByteArray, creationVersion: ULong, toVersion: ULong,
): HistoricalSoftDeleteState =
    readHistoricalSoftDeleteForQualifier(directories, softDeleteQualifier(key, 0, key.size), creationVersion, toVersion)

private fun Transaction.readHistoricalSoftDeleteForQualifier(
    directories: HistoricTableDirectories, qualifier: ByteArray, fromVersion: ULong, toVersion: ULong,
): HistoricalSoftDeleteState {
    val current = get(packKey(directories.tablePrefix, qualifier)).awaitResult()
    val currentRevision = current?.currentSoftDeleteVersion()?.takeIf { it in fromVersion..toVersion }
    val prefix = packKey(directories.historicTablePrefix, encodeZeroFreeSuffixUsing01(qualifier, qualifier.size - 1))
    val archived = firstHistoricEntry(prefix, toVersion)
    val archivedRevision = archived?.key?.let { it.readReversedVersionBytes(it.size - VERSION_BYTE_SIZE) }
        ?.takeIf { it >= fromVersion }
    if (currentRevision != null && (archivedRevision == null || archivedRevision < currentRevision)) {
        return HistoricalSoftDeleteState(currentRevision, checkNotNull(current).requireCurrentSoftDeleteFlag())
    }
    if (archivedRevision == null) return noHistoricalSoftDelete
    val archivedFlag = checkNotNull(archived).value.requireHistoricSoftDeleteFlag()
    if (currentRevision != null && archivedRevision == currentRevision &&
        archivedFlag != checkNotNull(current).requireCurrentSoftDeleteFlag()
    ) {
        throw StorageException("Conflicting soft-delete states at revision $currentRevision")
    }
    return HistoricalSoftDeleteState(archivedRevision, archivedFlag)
}

private fun softDeleteQualifier(key: ByteArray, keyOffset: Int, keyLength: Int): ByteArray {
    val qualifier = ByteArray(keyLength + 1)
    key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
    qualifier[keyLength] = SOFT_DELETE_INDICATOR
    return qualifier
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

internal fun ByteArray.currentSoftDeleteVersion(): ULong {
    if (size < VERSION_BYTE_SIZE) throw StorageException("Missing version in stored soft-delete marker")
    return readVersionBytes()
}

internal fun ByteArray.requireHistoricSoftDeleteFlag(): Boolean {
    if (size != 1) throw StorageException("Invalid historic soft-delete marker length: $size")
    return decodeStoredSoftDeleteFlag(this[0])
}
