package maryk.datastore.indexeddb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.types.Bytes
import maryk.core.values.Values
import maryk.datastore.indexeddb.IndexedDbByteStore
import maryk.datastore.indexeddb.IndexedDbWriteOperation
import maryk.datastore.shared.IncrementingMapMaximum
import maryk.datastore.shared.ALLOCATION_COVERAGE_VERSION
import maryk.datastore.shared.allocationVersionBytes
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.shared.encodeIncrementingMapMaximum
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.shared.migration.hasLegacyIncrementingMapStorage

internal data class IncrementingMapWatermarkWrites(
    val operations: List<IndexedDbWriteOperation>,
    val advanced: Boolean,
)

internal fun <DM : IsRootDataModel> collectIncrementingMapMaxima(values: Values<DM>): List<IncrementingMapMaximum> {
    // Inspect definitions before expanding every stored value/qualifier. This also
    // covers incrementing maps inside embedded, collection and typed definitions.
    if (!values.dataModel.hasLegacyIncrementingMapStorage()) return emptyList()
    return buildList {
        values.writeToStorage { type, qualifier, definition, _ ->
            if (type != MapSize || definition !is IncrementingMapDefinition<*, *, *>) return@writeToStorage
            var readIndex = 0
            @Suppress("UNCHECKED_CAST")
            val reference = values.dataModel.getPropertyReferenceByStorageBytes(qualifier.size, { qualifier[readIndex++] })
                as? IncMapReference<out Comparable<Any>, out Any, *> ?: return@writeToStorage
            val maximum = values[reference].orEmptyComparableMap().keys.maxOrNull() ?: return@writeToStorage
            add(IncrementingMapMaximum(reference, maximum))
        }
    }
}

internal suspend fun readIncrementingMapMaximum(
    byteStore: IndexedDbByteStore,
    modelId: UInt,
    keyBytes: ByteArray,
    reference: IncMapReference<out Comparable<Any>, out Any, *>,
): Comparable<Any>? {
    val encoded = byteStore.get("meta", incrementingMapWatermarkPrefix(modelId, keyBytes) + reference.toStorageByteArray()) ?: return null
    return reference.propertyDefinition.definition.keyDefinition.fromStorageBytes(encoded)
}

internal suspend fun prepareIncrementingMapWatermarks(
    byteStore: IndexedDbByteStore,
    modelId: UInt,
    keyBytes: ByteArray,
    maxima: List<IncrementingMapMaximum>,
    version: ULong?,
    fromArchive: Boolean = false,
    originalMaxima: List<IncrementingMapMaximum> = emptyList(),
): IncrementingMapWatermarkWrites {
    val originalByReference = originalMaxima.associateBy { Bytes(it.reference.toStorageByteArray()) }
    val operations = mutableListOf<IndexedDbWriteOperation>()
    var advanced = false
    val maximumByReference = linkedMapOf<Bytes, IncrementingMapMaximum>()
    for (candidate in maxima) {
        val qualifier = Bytes(candidate.reference.toStorageByteArray())
        val current = maximumByReference[qualifier]
        if (current == null || candidate.key > current.key) maximumByReference[qualifier] = candidate
    }
    for ((qualifier, maximum) in maximumByReference) {
        val reference = maximum.reference
        val previous = readIncrementingMapMaximum(byteStore, modelId, keyBytes, reference)
        val original = originalByReference[qualifier]?.key
        val effectivePrevious = listOfNotNull(previous, original).maxOrNull()
        if (effectivePrevious == null || maximum.key > effectivePrevious) advanced = true
        val advances = previous == null || maximum.key > previous
        val encoded = encodeIncrementingMapMaximum(maximum)
        if (advances) {
            operations.put("meta", incrementingMapWatermarkPrefix(modelId, keyBytes) + qualifier.bytes, encoded)
        }
        if (version != null && (advances || fromArchive)) {
            val history = incrementingMapHistoryPrefix(modelId, keyBytes)
            if (previous == null) operations.put("meta", history + allocationVersionBytes(ALLOCATION_COVERAGE_VERSION) + qualifier.bytes, byteArrayOf(1))
            val event = history + allocationVersionBytes(version) + qualifier.bytes
            val sameVersion = byteStore.get("meta", event)?.let { reference.propertyDefinition.definition.keyDefinition.fromStorageBytes(it) }
            if (sameVersion == null || maximum.key > sameVersion) operations.put("meta", event, encoded)
        }
    }
    return IncrementingMapWatermarkWrites(operations, advanced)
}

internal suspend fun deleteIncrementingMapWatermarks(
    byteStore: IndexedDbByteStore,
    operations: MutableList<IndexedDbWriteOperation>,
    modelId: UInt,
    keyBytes: ByteArray,
) {
    operations.delete("meta", legacyIncrementingMapProofKey(modelId, keyBytes))
    for (prefix in listOf(incrementingMapWatermarkPrefix(modelId, keyBytes), incrementingMapHistoryPrefix(modelId, keyBytes))) {
        byteStore.scan("meta", startKey = prefix, endKey = keyPrefixUpperBound(prefix), includeEnd = false)
            .forEach { (key, _) -> operations.delete("meta", key) }
    }
}
