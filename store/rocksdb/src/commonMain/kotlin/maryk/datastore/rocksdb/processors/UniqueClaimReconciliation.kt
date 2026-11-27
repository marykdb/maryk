package maryk.datastore.rocksdb.processors

import maryk.core.extensions.bytes.invert
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.hasActiveStoredType
import maryk.datastore.rocksdb.processors.helpers.deleteUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.requireVersionedValue
import maryk.datastore.rocksdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.isAffectedUniqueClaim
import maryk.datastore.shared.uniqueClaimScopes
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.CurrentUniqueClaim
import maryk.datastore.shared.obsoleteUniqueClaims
import maryk.lib.extensions.compare.matchesRangePart

internal fun RocksDBDataStore.captureCurrentUniqueClaims(
    model: IsRootDataModel,
    transaction: Transaction,
    families: TableColumnFamilies,
    key: ByteArray,
    affectedReferences: List<ByteArray>?,
    preferHistoricSource: Boolean = false,
): List<CurrentUniqueClaim> {
    val scopes = model.uniqueClaimScopes(affectedReferences)
    if (scopes.isEmpty()) return emptyList()
    return buildList {
        transaction.getIterator(defaultReadOptions, families.table).use { iterator ->
            for (scope in scopes) {
                val prefix = key + scope
                iterator.seek(prefix)
                while (iterator.isValid()) {
                    val storedKey = iterator.key()
                    if (!storedKey.matchesRangePart(0, prefix)) break
                    val reference = storedKey.copyOfRange(key.size, storedKey.size)
                    if (reference.isNotEmpty() && reference[0] != SOFT_DELETE_INDICATOR &&
                        !(reference.size == 1 && reference[0] == LAST_VERSION_INDICATOR) && reference.isAffectedUniqueClaim(affectedReferences)) {
                        var offset = 0
                        val property = model.getPropertyReferenceByStorageBytes(reference.size, { reference[offset++] })
                        if ((property.comparablePropertyDefinition as? IsComparableDefinition<*, *>)?.unique == true &&
                            transaction.hasActiveStoredType(families, defaultReadOptions, key, property, null)) {
                            val stored = iterator.value()
                            requireVersionedValue(stored)
                            if (hasStoredValuePayload(property.comparablePropertyDefinition, stored, VERSION_BYTE_SIZE, stored.size - VERSION_BYTE_SIZE)) {
                                // Use only the current cell's exact version, never a stale
                                // historical unique owner after edits while deleted.
                                val historicSource = if (preferHistoricSource && families is HistoricTableColumnFamilies) {
                                    transaction.get(families.historic.table, defaultReadOptions,
                                        key + reference + stored.copyOfRange(0, VERSION_BYTE_SIZE).invert())
                                } else null
                                val source = historicSource ?: stored
                                val sourceOffset = if (historicSource == null) VERSION_BYTE_SIZE else 0
                                val candidates = withDecryptedValueIfNeeded(families.modelId, key, reference, source,
                                    sourceOffset, source.size - sourceOffset) { bytes, start, length ->
                                    mapUniqueValueByteCandidates(families.modelId, reference, bytes, start, length)
                                }
                                add(CurrentUniqueClaim(reference, candidates))
                            }
                        }
                    }
                    iterator.next()
                }
            }
        }
    }
}

internal fun RocksDBDataStore.reconcileCurrentUniqueClaims(
    model: IsRootDataModel,
    transaction: Transaction,
    families: TableColumnFamilies,
    key: ByteArray,
    version: ByteArray,
    before: List<CurrentUniqueClaim>,
    isDeleted: Boolean,
    affectedReferences: List<ByteArray>?,
) {
    val after = if (isDeleted) emptyList() else captureCurrentUniqueClaims(model, transaction, families, key,
        affectedReferences, preferHistoricSource = affectedReferences == null)
    fun owner(reference: ByteArray) = transaction.getForUpdate(defaultReadOptions, families.unique, reference)
        ?.takeIf { it.size == VERSION_BYTE_SIZE + key.size }?.copyOfRange(VERSION_BYTE_SIZE, VERSION_BYTE_SIZE + key.size)
    for (claim in obsoleteUniqueClaims(before, after)) {
        if (owner(claim.storageKey)?.contentEquals(key) == true) {
            deleteUniqueIndexValue(transaction, families, claim.reference, claim.value, 0, claim.value.size, version)
        }
    }
    for (claim in after) {
        for (value in claim.candidates) {
            val existing = owner(claim.reference + value)
            if (existing != null && !existing.contentEquals(key)) throw UniqueException(claim.reference, Key<IsRootDataModel>(existing))
        }
        createUniqueIndexIfNotExists(families.modelId, families.unique, claim.reference, transaction)
        val active = claim.reference + claim.candidates.first()
        if (owner(active) == null) setUniqueIndexValue(families, transaction, active, claim.reference.size, version, Key<IsRootDataModel>(key))
    }
}
