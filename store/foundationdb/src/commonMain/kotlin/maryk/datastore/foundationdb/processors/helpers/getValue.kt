package maryk.datastore.foundationdb.processors.helpers

import maryk.foundationdb.Transaction
import maryk.foundationdb.FdbFuture
import maryk.core.exceptions.RequestException
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.shared.isStoredPropertyDeleteMarker

/**
 * Get a value for a [keyAndReference] from [tableDirs].
 * If [toVersion] is provided, read from the historic table; when a [keyLength] is supplied,
 * the qualifier portion (after [keyLength]) is zero-free encoded to match the historic encoding.
 */
internal fun <T : Any> Transaction.getValue(
    tableDirs: IsTableDirectories,
    toVersion: ULong?,
    keyAndReference: ByteArray,
    keyLength: Int? = null,
    decryptValue: DecryptValue? = null,
    preparedValue: FdbFuture<ByteArray?>? = null,
    handleResult: (ByteArray, Int, Int) -> T?
): T? {
    return if (toVersion == null) {
        val raw = (preparedValue ?: get(packKey(tableDirs.tablePrefix, keyAndReference))).awaitResult() ?: return null
        val value = if (raw.isFieldManifest(VERSION_BYTE_SIZE)) {
            val split = keyLength ?: tableDirs.dataStore.dataModelsById.getValue(tableDirs.modelId).Meta.keyByteSize
            expandField(tableDirs, keyAndReference.copyOfRange(0, split), keyAndReference.copyOfRange(split, keyAndReference.size), raw)
        } else raw
        value.withCurrentPayload(
            decryptValue,
            tableDirs.modelId,
            { keyAndReference.copyOfRange(0, keyLength ?: keyAndReference.size) },
            { keyAndReference.copyOfRange(keyLength ?: keyAndReference.size, keyAndReference.size) },
        ) { payload, offset, length ->
            if (isStoredPropertyDeleteMarker(payload, offset, length)) null else handleResult(payload, offset, length)
        }
    } else {
        val historicDirs = tableDirs as? HistoricTableDirectories
            ?: throw RequestException("Cannot use toVersion on a non historic table")

        val encodedRef = if (keyLength != null && keyAndReference.size > keyLength) {
            encodeZeroFreeSuffixUsing01(keyAndReference, keyLength)
        } else keyAndReference

        val prefixForKey = packKey(historicDirs.historicTablePrefix, encodedRef)

        val entry = firstHistoricEntry(prefixForKey, toVersion) ?: return null
        val result = if (entry.value.isFieldManifest(0)) {
            val split = keyLength ?: tableDirs.dataStore.dataModelsById.getValue(tableDirs.modelId).Meta.keyByteSize
            expandField(tableDirs, keyAndReference.copyOfRange(0, split), keyAndReference.copyOfRange(split, keyAndReference.size),
                entry.value, 0, historicVersion = entry.key.readReversedVersionBytes(entry.key.size - VERSION_BYTE_SIZE))
        } else entry.value
        if (result.isHistoricDeleteMarker()) return null
        if (decryptValue == null) {
            handleResult(result, 0, result.size)
        } else {
            val decrypted = decryptValue(
                tableDirs.modelId,
                result, 0, result.size,
                keyAndReference.copyOfRange(0, keyLength ?: keyAndReference.size),
                keyAndReference.copyOfRange(keyLength ?: keyAndReference.size, keyAndReference.size)
            )
            handleResult(decrypted, 0, decrypted.size)
        }
    }
}

internal fun <T : Any> Transaction.getValue(
    tableDirs: IsTableDirectories,
    toVersion: ULong?,
    keyBytes: ByteArray,
    referenceBytes: ByteArray,
    decryptValue: DecryptValue? = null,
    handleResult: (ByteArray, Int, Int) -> T?
): T? {
    return if (toVersion == null) {
        val value = this.get(packKey(tableDirs.tablePrefix, keyBytes, referenceBytes)).awaitResult() ?: return null
        expandField(tableDirs, keyBytes, referenceBytes, value).handleCurrentValue(decryptValue, tableDirs.modelId, keyBytes, referenceBytes, handleResult)
    } else {
        val historicDirs = tableDirs as? HistoricTableDirectories
            ?: throw RequestException("Cannot use toVersion on a non historic table")

        val prefixForKey = packKey(
            historicDirs.historicTablePrefix,
            encodeZeroFreeSuffixUsing01(keyBytes, referenceBytes)
        )

        val entry = firstHistoricEntry(prefixForKey, toVersion) ?: return null
        val result = expandField(tableDirs, keyBytes, referenceBytes, entry.value, 0,
            historicVersion = entry.key.readReversedVersionBytes(entry.key.size - VERSION_BYTE_SIZE))
        if (result.isHistoricDeleteMarker()) return null
        if (decryptValue == null) {
            handleResult(result, 0, result.size)
        } else {
            val decrypted = decryptValue(tableDirs.modelId, result, 0, result.size, keyBytes, referenceBytes)
            handleResult(decrypted, 0, decrypted.size)
        }
    }
}

internal inline fun <T : Any> ByteArray.handleCurrentValue(
    noinline decryptValue: DecryptValue?,
    modelId: UInt,
    keyBytes: ByteArray,
    referenceBytes: ByteArray,
    handleResult: (ByteArray, Int, Int) -> T?
): T? {
    requireVersionedValue(this)
    return if (decryptValue == null) {
        if (isStoredPropertyDeleteMarker(this, VERSION_BYTE_SIZE, size - VERSION_BYTE_SIZE)) null
        else handleResult(this, VERSION_BYTE_SIZE, this.size - VERSION_BYTE_SIZE)
    } else {
        val payload = decryptValue(modelId, this, VERSION_BYTE_SIZE, this.size - VERSION_BYTE_SIZE, keyBytes, referenceBytes)
        if (isStoredPropertyDeleteMarker(payload)) null else handleResult(payload, 0, payload.size)
    }
}
