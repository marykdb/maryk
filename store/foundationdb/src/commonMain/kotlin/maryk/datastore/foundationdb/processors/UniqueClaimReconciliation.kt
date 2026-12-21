package maryk.datastore.foundationdb.processors

import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.types.Key
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.hasActiveStoredType
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import maryk.datastore.foundationdb.processors.helpers.requireVersionedValue
import maryk.datastore.foundationdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.foundationdb.processors.helpers.writeHistoricUniqueRelease
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.isAffectedUniqueClaim
import maryk.datastore.shared.uniqueClaimScopes
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.CurrentUniqueClaim
import maryk.datastore.shared.obsoleteUniqueClaims
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction

internal fun FoundationDBDataStore.captureCurrentUniqueClaims(
    model: IsRootDataModel,
    transaction: Transaction,
    directories: IsTableDirectories,
    key: ByteArray,
    affectedReferences: List<ByteArray>?,
    preferHistoricSource: Boolean = false,
): List<CurrentUniqueClaim> {
    val scopes = model.uniqueClaimScopes(affectedReferences)
    if (scopes.isEmpty()) return emptyList()
    return buildList {
        val prefix = packKey(directories.tablePrefix, key)
        for (scope in scopes) {
            val iterator = transaction.getRange(Range.startsWith(prefix + scope)).iterator()
            while (iterator.hasNext()) {
                val stored = iterator.nextBlocking()
                val reference = stored.key.copyOfRange(prefix.size, stored.key.size)
                if (reference.isEmpty() || reference[0] == SOFT_DELETE_INDICATOR || !reference.isAffectedUniqueClaim(affectedReferences)) continue
                var offset = 0
                val property = model.getPropertyReferenceByStorageBytes(reference.size, { reference[offset++] })
                if ((property.comparablePropertyDefinition as? IsComparableDefinition<*, *>)?.unique != true) continue
                if (!transaction.hasActiveStoredType(directories, key, property, null) { modelId, value, start, length, recordKey, qualifier ->
                        decryptValueIfNeeded(modelId, recordKey, qualifier, value, start, length)
                    }) continue
                requireVersionedValue(stored.value)
                if (!hasStoredValuePayload(property.comparablePropertyDefinition, stored.value, VERSION_BYTE_SIZE, stored.value.size - VERSION_BYTE_SIZE)) continue
                // The exact source version preserves existing recovery of a damaged current
                // cell without restoring an older value changed while the record was deleted.
                val historicSource = if (preferHistoricSource && directories is HistoricTableDirectories) {
                    transaction.get(packVersionedKey(directories.historicTablePrefix, key,
                        encodeZeroFreeUsing01(reference), version = stored.value.copyOfRange(0, VERSION_BYTE_SIZE))).awaitResult()
                } else null
                val sourceOffset = if (historicSource == null) VERSION_BYTE_SIZE else 0
                val source = transaction.expandField(directories, key, reference, historicSource ?: stored.value, sourceOffset)
                val candidates = withDecryptedValueIfNeeded(directories.modelId, key, reference, source,
                    sourceOffset, source.size - sourceOffset) { bytes, start, length ->
                    mapUniqueValueByteCandidates(directories.modelId, reference, bytes, start, length)
                }
                add(CurrentUniqueClaim(reference, candidates))
            }
        }
    }
}

internal fun FoundationDBDataStore.reconcileCurrentUniqueClaims(
    model: IsRootDataModel,
    transaction: Transaction,
    directories: IsTableDirectories,
    key: ByteArray,
    version: ByteArray,
    before: List<CurrentUniqueClaim>,
    isDeleted: Boolean,
    affectedReferences: List<ByteArray>?,
) {
    val after = if (isDeleted) emptyList() else captureCurrentUniqueClaims(model, transaction, directories, key,
        affectedReferences, preferHistoricSource = affectedReferences == null)
    fun owner(reference: ByteArray) = transaction.get(packKey(directories.uniquePrefix, reference)).awaitResult()
        ?.takeIf { it.size == VERSION_BYTE_SIZE + key.size }?.copyOfRange(VERSION_BYTE_SIZE, VERSION_BYTE_SIZE + key.size)
    for (claim in obsoleteUniqueClaims(before, after)) {
        if (owner(claim.storageKey)?.contentEquals(key) == true) {
            transaction.clear(packKey(directories.uniquePrefix, claim.storageKey))
            writeHistoricUniqueRelease(transaction, directories, claim.storageKey, version)
        }
    }
    for (claim in after) {
        for (value in claim.candidates) {
            val existing = owner(claim.reference + value)
            if (existing != null && !existing.contentEquals(key)) throw UniqueException(claim.reference, Key<IsRootDataModel>(existing))
        }
        createUniqueIndexIfNotExists(directories.modelId, directories.uniquePrefix, claim.reference, transaction)
        val active = claim.reference + claim.candidates.first()
        if (owner(active) == null) setUniqueIndexValue(transaction, directories, active, version, key)
    }
}
