package maryk.datastore.foundationdb.processors.helpers

import maryk.core.properties.references.IncMapReference
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.shared.ALLOCATION_COVERAGE_VERSION
import maryk.datastore.shared.allocationVersionBytes
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.shared.decodeIncrementingMapMaximum
import maryk.datastore.shared.encodeIncrementingMapMaximum
import maryk.datastore.shared.incrementingMapKeysForQualifier
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.shared.isStoredPropertyDeleteMarker
import maryk.foundationdb.Transaction

internal fun rememberIncrementingMapKeys(
    tr: Transaction,
    directories: IsTableDirectories,
    keyBytes: ByteArray,
    qualifier: ByteArray,
    version: ByteArray,
    value: ByteArray,
) {
    if (isStoredPropertyDeleteMarker(value)) return
    for (maximum in incrementingMapKeysForQualifier(directories.dataStore.dataModelsById.getValue(directories.modelId), qualifier)) {
        writeIncrementingMapMaximum(tr, directories, keyBytes, maximum.reference, version, encodeIncrementingMapMaximum(maximum))
    }
}

internal fun writeIncrementingMapMaximum(
    transaction: Transaction,
    directories: IsTableDirectories,
    keyBytes: ByteArray,
    reference: IncMapReference<out Comparable<Any>, out Any, *>,
    version: ByteArray,
    maximum: ByteArray,
    fromArchive: Boolean = false,
) {
    val qualifier = reference.toStorageByteArray()
    val metadataKey = packKey(directories.modelPrefix, incrementingMapWatermarkPrefix(directories.modelId, keyBytes), qualifier)
    val old = transaction.get(metadataKey).awaitResult()
    val advances = old == null || decodeIncrementingMapMaximum(reference, maximum) > decodeIncrementingMapMaximum(reference, old)
    if (advances) transaction.set(metadataKey, maximum)
    if (directories !is HistoricTableDirectories || (!advances && !fromArchive)) return
    val history = packKey(directories.modelPrefix, incrementingMapHistoryPrefix(directories.modelId, keyBytes))
    if (old == null) transaction.set(packKey(history, allocationVersionBytes(ALLOCATION_COVERAGE_VERSION), qualifier), byteArrayOf(1))
    val event = packKey(history, version, qualifier)
    val prior = transaction.get(event).awaitResult()
    if (prior == null || decodeIncrementingMapMaximum(reference, maximum) > decodeIncrementingMapMaximum(reference, prior)) {
        transaction.set(event, maximum)
    }
}

internal fun readIncrementingMapMaximum(
    tr: Transaction,
    directories: IsTableDirectories,
    keyBytes: ByteArray,
    reference: IncMapReference<out Comparable<Any>, out Any, *>,
): Comparable<Any>? = tr.get(packKey(directories.modelPrefix,
    incrementingMapWatermarkPrefix(directories.modelId, keyBytes), reference.toStorageByteArray())).awaitResult()
    ?.let { decodeIncrementingMapMaximum(reference, it) }
