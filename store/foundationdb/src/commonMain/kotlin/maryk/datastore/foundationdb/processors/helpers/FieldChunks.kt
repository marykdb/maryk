package maryk.datastore.foundationdb.processors.helpers

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.StorageException
import maryk.datastore.foundationdb.FoundationDBReadBudget
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.model.modelFieldChunksPrefix
import maryk.datastore.foundationdb.ensureChunkLayout
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.StreamingMode
import maryk.foundationdb.Transaction
import maryk.foundationdb.async.CloseableAsyncIterator

// Full encoded payload per piece. Readers always use the width persisted in the manifest.
internal const val FIELD_CHUNK_BYTES = 96 * 1024
internal const val MAX_FIELD_ROW_BYTES = 100_000
private const val MAX_FIELD_BYTES = 10_000_000 // absolute native transaction ceiling
private const val MIN_CHUNK_BYTES = 4096
private const val DIGEST_BYTES = 32
// An invalid storage tag followed by an unterminated UInt varint. Counts, typed
// values, encrypted envelopes and user bytes (which follow a tag) cannot start this way.
private val magic = byteArrayOf(-1, -1, -1, -1, -1, -1, 77, 75)
private const val MANIFEST_VERSION: Byte = 1
private val currentOnly = ByteArray(VERSION_BYTE_SIZE)

private fun Int.bytes() = ByteArray(4) { (this ushr (24 - 8 * it)).toByte() }
private fun ByteArray.intAt(start: Int): Int {
    var result = 0
    repeat(4) { result = (result shl 8) or (this[start + it].toInt() and 255) }
    return result
}

private fun digest(bytes: ByteArray) = CryptographyProvider.Default.get(SHA256).hasher().hashBlocking(bytes)

internal fun IsTableDirectories.fieldChunks(key: ByteArray): ByteArray =
    packKey(modelPrefix, modelFieldChunksPrefix, key)

// Fixed-width record keys and length-framed qualifiers keep parent and child ranges disjoint.
private fun IsTableDirectories.fieldChunkPrefix(key: ByteArray, qualifier: ByteArray, revision: ByteArray) =
    fieldChunks(key) + qualifier.size.bytes() + qualifier + revision

private fun IsTableDirectories.chunkRevision(version: ByteArray) =
    if (this is HistoricTableDirectories) version else currentOnly

internal fun Transaction.clearFieldChunks(
    dirs: IsTableDirectories, key: ByteArray, qualifier: ByteArray, version: ByteArray,
) {
    // Retained revisions have distinct keys. Only another mutation in this same attempt
    // can overwrite a chunk at the new revision. Current-only tables reuse their prefix.
    if (dirs is HistoricTableDirectories && !dirs.dataStore.tc.mayHaveWrittenChunks(this)) return
    val prefix = dirs.fieldChunkPrefix(key, qualifier, dirs.chunkRevision(version))
    if (prefix.size + 4 <= 10_000) clear(Range.startsWith(prefix))
}

/** Current and historic cells for the same retained version share one immutable set of chunks. */
internal fun Transaction.storeField(
    dirs: IsTableDirectories, key: ByteArray, qualifier: ByteArray, version: ByteArray, payload: ByteArray,
    initial: Boolean,
): ByteArray {
    if (!initial) clearFieldChunks(dirs, key, qualifier, version)
    if (payload.size <= MAX_FIELD_ROW_BYTES - VERSION_BYTE_SIZE) return payload
    if (payload.size > MAX_FIELD_BYTES) throw StorageException("Field exceeds FoundationDB transaction capacity")
    val revision = dirs.chunkRevision(version)
    val prefix = dirs.fieldChunkPrefix(key, qualifier, revision)
    if (prefix.size + 4 > 10_000) throw StorageException("FoundationDB field chunk key exceeds 10000 bytes")
    if (dirs.dataStore.tc.markChunkWrite(this)) ensureChunkLayout(dirs.dataStore.storageFormatPrefix)
    val width = dirs.dataStore.executionConfiguration.fieldChunkBytes
    var offset = 0
    var index = 0
    while (offset < payload.size) {
        val end = minOf(payload.size, offset + width)
        set(prefix + index.bytes(), payload.copyOfRange(offset, end))
        offset = end
        index++
    }
    dirs.dataStore.workMetrics.chunksWritten(index, payload.size, prefix.size + Int.SIZE_BYTES)
    return magic + MANIFEST_VERSION + payload.size.bytes() + width.bytes() + revision + digest(payload)
}

internal fun ByteArray.isFieldManifest(offset: Int): Boolean =
    size >= offset + magic.size && this[offset] == magic[0] && magic.indices.all { this[offset + it] == magic[it] }

/** Call at the point of decoding, not while walking projection or revision metadata. */
internal fun Transaction.expandField(
    dirs: IsTableDirectories,
    key: ByteArray,
    qualifier: ByteArray,
    stored: ByteArray,
    offset: Int = VERSION_BYTE_SIZE,
    budget: FoundationDBReadBudget? = null,
    historicVersion: ULong? = null,
): ByteArray {
    if (!stored.isFieldManifest(offset)) return stored
    val position = offset + magic.size
    if (stored.size != position + 1 + 8 + VERSION_BYTE_SIZE + DIGEST_BYTES || stored[position] != MANIFEST_VERSION) {
        throw StorageException("Invalid FoundationDB field manifest")
    }
    val length = stored.intAt(position + 1)
    val width = stored.intAt(position + 5)
    val revision = stored.copyOfRange(position + 9, position + 9 + VERSION_BYTE_SIZE)
    val expected = if (offset == 0) historicVersion else stored.readVersionBytes()
    if (length !in (MAX_FIELD_ROW_BYTES - VERSION_BYTE_SIZE + 1)..MAX_FIELD_BYTES ||
        width !in MIN_CHUNK_BYTES..MAX_FIELD_ROW_BYTES ||
        (expected != null && (offset == 0 || !revision.contentEquals(currentOnly)) && revision.readVersionBytes() != expected)
    ) throw StorageException("Invalid FoundationDB field chunk metadata")

    val prefix = dirs.fieldChunkPrefix(key, qualifier, revision)
    if (prefix.size + 4 > 10_000) throw StorageException("Invalid FoundationDB field chunk key")
    val count = (length - 1) / width + 1
    val bytes = count.toLong() * (prefix.size + 4) + length
    (budget ?: FoundationDBReadBudget(dirs.dataStore.executionConfiguration.maxRecordReadBytes)).consumeMemoizedBytes(bytes)
    val payload = ByteArray(length)
    // Stream one ordered range. Never buffer a manifest's worth of malformed, oversized rows.
    val iterator = getRange(Range.startsWith(prefix), count + 1, false, StreamingMode.LARGE).iterator()
    try {
        runBlocking {
            var index = 0
            while (iterator.hasNext()) {
                val row = iterator.next()
                val start = index * width
                if (index >= count || !row.key.contentEquals(prefix + index.bytes()) ||
                    row.value.size != minOf(width, length - start)
                ) throw StorageException("Invalid FoundationDB field chunk at index $index")
                row.value.copyInto(payload, start)
                index++
            }
            if (index != count) throw StorageException("Missing FoundationDB field chunks")
        }
    } finally {
        if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
    }
    if (!digest(payload).contentEquals(stored.copyOfRange(stored.size - DIGEST_BYTES, stored.size))) {
        throw StorageException("FoundationDB field checksum mismatch")
    }
    dirs.dataStore.workMetrics.chunksRead(count, length, prefix.size + Int.SIZE_BYTES)
    return if (offset == 0) payload else concatArrays(stored.copyOfRange(0, offset), payload)
}
