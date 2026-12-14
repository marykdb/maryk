package maryk.datastore.foundationdb.metadata

import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.core.exceptions.StorageException
import maryk.datastore.shared.isPersistableModelName
import maryk.core.extensions.bytes.initUInt
import maryk.core.extensions.bytes.writeBytes
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.foundationdb.KeyValue
import maryk.foundationdb.async.CloseableAsyncIterator

internal val transactionRevisionMetadataSuffix = "transaction/revision".encodeToByteArray()

private const val ID_KEY_SIZE = UInt.SIZE_BYTES

internal fun UInt.toMetadataBytes(): ByteArray {
    val key = ByteArray(ID_KEY_SIZE)
    var index = 0
    this.writeBytes({ key[index++] = it }, length = ID_KEY_SIZE)
    return key
}

private fun decodeModelIdFromKey(key: ByteArray, prefixSize: Int): UInt {
    require(key.size - prefixSize == ID_KEY_SIZE) { "Unexpected key length for metadata entry" }
    var index = prefixSize
    return initUInt({
        key[index++]
    })
}

private fun requireModelIdentity(id: UInt, name: String) {
    if (id == 0u || !name.isPersistableModelName()) throw StorageException("Invalid FoundationDB model identity for ID $id")
}

internal fun ensureModelNameMapping(
    tr: Transaction,
    metadataPrefix: ByteArray,
    modelId: UInt,
    modelName: String,
) {
    requireModelIdentity(modelId, modelName)
    val metadataKey = packKey(metadataPrefix, modelId.toMetadataBytes())
    val existing = tr.get(metadataKey).awaitResult()
    if (existing != null) {
        val storedName = existing.decodeToString(throwOnInvalidSequence = true)
        if (storedName != modelName) {
            throw StorageException("Model id is already mapped to $storedName but tried to map it to $modelName")
        }
        return
    }
    ensureModelNameMappings(tr, metadataPrefix, mapOf(modelId to modelName))
}

/** Reserve both directions atomically, before opening hooks can write under a new ID. */
internal fun ensureModelNameMappings(tr: Transaction, metadataPrefix: ByteArray, names: Map<UInt, String>) {
    for ((id, name) in missingModelNameMappings(tr.readStoredModelNames(metadataPrefix), names)) {
        tr.set(packKey(metadataPrefix, id.toMetadataBytes()), name.encodeToByteArray(throwOnInvalidSequence = true))
    }
}

internal fun missingModelNameMappings(stored: Map<UInt, String>, names: Map<UInt, String>): Map<UInt, String> {
    val idsByName = mutableMapOf<String, UInt>()
    for ((id, name) in stored) {
        requireModelIdentity(id, name)
        idsByName[name] = id
    }
    if (idsByName.size != stored.size) throw StorageException("The stored model catalogue maps a name to multiple model IDs")
    val missing = mutableMapOf<UInt, String>()
    for ((id, name) in names) {
        requireModelIdentity(id, name)
        val existingName = stored[id]
        if (existingName == name) continue
        if (existingName != null) throw StorageException("Model id $id is stored as $existingName but configured as $name")
        val existingId = idsByName.put(name, id)
        if (existingId != null) throw StorageException("Model $name is stored with id $existingId but configured with id $id")
        missing[id] = name
    }
    return missing
}

internal fun readStoredModelNames(
    tc: TransactionContext,
    metadataPrefix: ByteArray,
): Map<UInt, String> = tc.run { it.readStoredModelNames(metadataPrefix) }

internal fun Transaction.readStoredModelNames(metadataPrefix: ByteArray): Map<UInt, String> {
    val stored = mutableMapOf<UInt, String>()
    val names = mutableSetOf<String>()
    val range = Range.startsWith(metadataPrefix)
    val iterator = getRange(range).iterator()
    try {
        while (iterator.hasNext()) {
            val kv = iterator.nextBlocking()
            // The existing transaction coordinator shares this subspace with the ID map.
            if (kv.key.contentEquals(metadataPrefix + transactionRevisionMetadataSuffix)) continue
            val id = decodeModelIdFromKey(kv.key, metadataPrefix.size)
            val name = kv.value.decodeToString(throwOnInvalidSequence = true)
            requireModelIdentity(id, name)
            if (!names.add(name)) throw StorageException("The stored model catalogue maps $name to multiple model IDs")
            stored[id] = name
        }
    } finally {
        if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
    }
    return stored
}
