package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Bytes
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01OrNull
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.firstHistoricEntry
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.shared.isStoredPropertyDeleteMarker
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.async.CloseableAsyncIterator

private const val MAX_LEGACY_TOKEN_CLAIMS = 1024

/** Validate the keys against stored claims before installing the first generation marker. */
internal fun FoundationDBDataStore.verifyLegacySensitiveTokenClaims(
    transaction: Transaction,
    directories: IsTableDirectories,
    reference: ByteArray,
    historicUniquePrefix: ByteArray?,
    historicTablePrefix: ByteArray?,
): Boolean {
    val id = directories.modelId
    val keySize = dataModelsById.getValue(id).Meta.keyByteSize
    fun incompatible(): Nothing = throw StorageException(
        "Cannot verify existing sensitive unique ownership for model $id. Supply the original lookup and payload keys or rebuild in a fresh directory."
    )
    fun tokens(owner: ByteArray, stored: ByteArray, offset: Int): List<ByteArray> {
        if (stored.size <= offset || isStoredPropertyDeleteMarker(stored, offset, stored.size - offset)) return emptyList()
        return withDecryptedValueIfNeeded(id, owner, reference, stored, offset, stored.size - offset) { bytes, start, size ->
            mapUniqueValueByteCandidates(id, reference, bytes, start, size)
        }
    }

    var claims = 0
    fun visit(prefix: ByteArray, read: (KeyValue) -> Unit) {
        val iterator = transaction.getRange(Range.startsWith(prefix), MAX_LEGACY_TOKEN_CLAIMS + 1).iterator()
        try {
            while (iterator.hasNext()) {
                if (++claims > MAX_LEGACY_TOKEN_CLAIMS) throw StorageException(
                    "Sensitive unique baseline for model $id exceeds the startup verification limit. Rebuild in a fresh directory."
                )
                read(iterator.nextBlocking())
            }
        } finally {
            if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
        }
    }

    val owners = mutableMapOf<Bytes, Bytes>()
    val currentPrefix = packKey(directories.uniquePrefix, reference)
    visit(currentPrefix) { claim ->
        if (claim.value.size != VERSION_BYTE_SIZE + keySize) incompatible()
        val owner = claim.value.copyOfRange(VERSION_BYTE_SIZE, claim.value.size)
        val token = claim.key.copyOfRange(currentPrefix.size, claim.key.size)
        val stored = transaction.get(packKey(directories.tablePrefix, owner, reference)).awaitResult() ?: incompatible()
        val candidates = tokens(owner, transaction.expandField(directories, owner, reference, stored), VERSION_BYTE_SIZE)
        if (candidates.none(token::contentEquals)) incompatible()
        val earlier = owners.put(Bytes(candidates.first()), Bytes(owner))
        if (earlier != null && earlier != Bytes(owner)) incompatible()
    }

    if (historicUniquePrefix != null) {
        val encodedReference = encodeZeroFreeUsing01(reference)
        val prefix = packKey(historicUniquePrefix, encodedReference)
        visit(prefix) { claim ->
            val versionOffset = claim.key.size - VERSION_BYTE_SIZE
            if (versionOffset <= prefix.size || claim.key[versionOffset - 1] != 0.toByte()) incompatible()
            val token = decodeZeroFreeUsing01OrNull(claim.key, prefix.size, versionOffset - 1 - prefix.size)
                ?: incompatible()
            // A release closes the interval without naming an owner. Retained claims still need verification.
            if (claim.value.isEmpty()) return@visit
            if (claim.value.size != keySize) incompatible()
            val revision = claim.key.readReversedVersionBytes(versionOffset)
            val property = packKey(historicTablePrefix ?: incompatible(), claim.value, encodedReference)
            fun matches(at: ULong): Boolean = transaction.firstHistoricEntry(property, at)?.let {
                tokens(claim.value, transaction.expandField(directories, claim.value, reference, it.value, 0), 0).any(token::contentEquals)
            } == true
            // A legacy release row with an owner can refer to the value immediately before this revision.
            if (!matches(revision) && (revision == 0uL || !matches(revision - 1uL))) incompatible()
        }
    }
    return claims != 0
}
