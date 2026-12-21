package maryk.datastore.foundationdb

import maryk.core.exceptions.StorageException
import maryk.core.models.migration.MigrationException
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.foundationdb.Transaction

/** The physical FoundationDB layout is separate from Maryk's schema and portable backup codecs. */
enum class FoundationDBStorageLayout(val version: Int) {
    Inline(2),
    ChunkedFields(3),
}

private val INLINE_STORAGE_FORMAT = "2".encodeToByteArray()
private val FIELD_STORAGE_FORMAT = "3".encodeToByteArray()

/** Layout 3 extends only the cell format. Retain all shared checkpoint compatibility checks. */
internal fun decodeFoundationDBStorageFormat(marker: ByteArray?, checkpoint: ByteArray?): Int =
    decodeStorageFormat(if (marker.contentEquals(FIELD_STORAGE_FORMAT)) INLINE_STORAGE_FORMAT else marker, checkpoint)

private fun Transaction.readFieldLayout(prefix: ByteArray): FoundationDBStorageLayout {
    val markerRead = get(prefix + StorageFormatMetadataKey)
    val checkpointRead = get(prefix + StorageFormatUpgradeStateKey)
    try {
        val marker = markerRead.awaitResult()
        decodeFoundationDBStorageFormat(marker, checkpointRead.awaitResult())
        return when {
            marker.contentEquals(FIELD_STORAGE_FORMAT) -> FoundationDBStorageLayout.ChunkedFields
            marker.contentEquals(INLINE_STORAGE_FORMAT) -> FoundationDBStorageLayout.Inline
            else -> throw StorageException("Expected a published FoundationDB field layout")
        }
    } catch (error: MigrationException) {
        // MigrationException is fatal during open. An active writer must instead fail the request.
        throw StorageException("Incompatible FoundationDB layout or unfinished upgrade", error)
    } finally {
        markerRead.cancel()
        checkpointRead.cancel()
    }
}

/** Read the persisted marker without writing data or enabling a new format. */
suspend fun FoundationDBDataStore.storageLayout(): FoundationDBStorageLayout =
    tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Read)) {
        it.readFieldLayout(storageFormatPrefix)
    }

/** The checkpoint and format reads conflict with any concurrent change until this same commit. */
internal fun Transaction.ensureChunkLayout(prefix: ByteArray) {
    if (readFieldLayout(prefix) == FoundationDBStorageLayout.Inline) {
        set(prefix + StorageFormatMetadataKey, FIELD_STORAGE_FORMAT)
    }
}
