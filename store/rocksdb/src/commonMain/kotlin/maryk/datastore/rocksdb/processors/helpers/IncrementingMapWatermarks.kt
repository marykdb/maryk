package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.references.IncMapReference
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.shared.ALLOCATION_COVERAGE_VERSION
import maryk.datastore.shared.allocationVersionBytes
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.shared.decodeIncrementingMapMaximum
import maryk.datastore.shared.encodeIncrementingMapMaximum
import maryk.datastore.shared.incrementingMapKeysForQualifier
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.shared.isStoredPropertyDeleteMarker

internal fun rememberIncrementingMapKeys(
    transaction: Transaction,
    families: TableColumnFamilies,
    keyBytes: ByteArray,
    qualifier: ByteArray,
    version: ByteArray,
    value: ByteArray,
    valueOffset: Int = 0,
    valueLength: Int = value.size - valueOffset,
) {
    if (isStoredPropertyDeleteMarker(value, valueOffset, valueLength)) return
    val store = transaction.rocksDBDataStore
    for (maximum in incrementingMapKeysForQualifier(store.dataModelsById.getValue(families.modelId), qualifier)) {
        writeIncrementingMapMaximum(transaction, families, keyBytes, maximum.reference, version, encodeIncrementingMapMaximum(maximum))
    }
}

internal fun writeIncrementingMapMaximum(
    transaction: Transaction,
    families: TableColumnFamilies,
    keyBytes: ByteArray,
    reference: IncMapReference<out Comparable<Any>, out Any, *>,
    version: ByteArray,
    maximum: ByteArray,
    fromArchive: Boolean = false,
) {
    val store = transaction.rocksDBDataStore
    val qualifier = reference.toStorageByteArray()
    val metadataKey = incrementingMapWatermarkPrefix(families.modelId, keyBytes) + qualifier
    val old = transaction.getForUpdate(store.defaultReadOptions, families.model, metadataKey)
    val advances = old == null || decodeIncrementingMapMaximum(reference, maximum) > decodeIncrementingMapMaximum(reference, old)
    if (advances) transaction.put(families.model, metadataKey, maximum)
    if (families !is HistoricTableColumnFamilies || (!advances && !fromArchive)) return
    val history = incrementingMapHistoryPrefix(families.modelId, keyBytes)
    if (old == null) transaction.put(families.model, history + allocationVersionBytes(ALLOCATION_COVERAGE_VERSION) + qualifier, byteArrayOf(1))
    val event = history + version + qualifier
    val prior = transaction.get(families.model, store.defaultReadOptions, event)
    if (prior == null || decodeIncrementingMapMaximum(reference, maximum) > decodeIncrementingMapMaximum(reference, prior)) {
        transaction.put(families.model, event, maximum)
    }
}

internal fun readIncrementingMapMaximum(
    dbAccessor: DBAccessor,
    families: TableColumnFamilies,
    keyBytes: ByteArray,
    reference: IncMapReference<out Comparable<Any>, out Any, *>,
): Comparable<Any>? = dbAccessor.get(families.model, dbAccessor.dataStore.defaultReadOptions,
    incrementingMapWatermarkPrefix(families.modelId, keyBytes) + reference.toStorageByteArray())
    ?.let { decodeIncrementingMapMaximum(reference, it) }
