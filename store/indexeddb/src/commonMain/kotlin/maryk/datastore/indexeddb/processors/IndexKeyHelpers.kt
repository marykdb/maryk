package maryk.datastore.indexeddb.processors

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.references.ValueWithFixedBytesPropertyReference
import maryk.core.values.IsValuesGetter
import maryk.datastore.shared.rootScalarReadProperty
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.nextByteInSameLength



internal fun createUniqueRowKey(reference: ByteArray, valueBytes: ByteArray): ByteArray {
    val combined = ByteArray(reference.size + valueBytes.size)
    reference.copyInto(combined, endIndex = reference.size)
    valueBytes.copyInto(combined, destinationOffset = reference.size)
    return combined
}

internal fun createIndexKeyPrefix(indexReference: ByteArray): ByteArray {
    val length = indexReference.size
    val prefix = ByteArray(length.calculateVarByteLength() + length)
    var writeIndex = 0
    length.writeVarBytes { prefix[writeIndex++] = it }
    indexReference.copyInto(prefix, writeIndex)
    return prefix
}

internal fun createIndexRowKey(indexReference: ByteArray, valueAndKey: ByteArray) =
    combineToByteArray(createIndexKeyPrefix(indexReference), valueAndKey)

internal fun createIndexKeyWithPrefix(indexKeyPrefix: ByteArray, valueAndKey: ByteArray) =
    combineToByteArray(indexKeyPrefix, valueAndKey)

internal fun createIndexRangeEnd(indexReference: ByteArray) =
    createIndexKeyPrefix(indexReference).nextByteInSameLength()

/** Each fixed component has its own length suffix, including repeated properties. */
internal fun IsRootDataModel.fixedHistoricIndexBaseSize(index: IsIndexable, prefixSize: Int): Int? {
    val components = if (index is Multiple) index.references else listOf(index)
    var size = prefixSize.toLong() + Meta.keyByteSize
    for (component in components) {
        val reference = component as? ValueWithFixedBytesPropertyReference<*, *, *, *> ?: return null
        if (rootScalarReadProperty(reference) == null) return null
        val width = reference.byteSize
        if (width <= 0) return null
        size += width.toLong() + width.calculateVarByteLength()
    }
    return size.takeIf { it <= Int.MAX_VALUE - ULong.SIZE_BYTES }?.toInt()
}

internal fun IsIndexable.matchesIndexEntry(values: IsValuesGetter, key: ByteArray, valueAndKey: ByteArray): Boolean =
    toStorageByteArraysForIndex(values, key).any { it.contentEquals(valueAndKey) }
