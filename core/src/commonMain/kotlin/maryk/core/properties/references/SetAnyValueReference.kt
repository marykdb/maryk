package maryk.core.properties.references

import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.matchers.storedMemberMatcher
import maryk.core.processors.datastore.matchers.IsFuzzyMatcher
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.SubListDefinition
import maryk.core.properties.definitions.index.encodeIndexValue
import maryk.core.properties.definitions.index.IndexKeyPartType
import maryk.core.properties.definitions.index.toReferenceStorageByteArray
import maryk.core.properties.exceptions.RequiredException
import maryk.core.properties.types.Bytes
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.values.IsValuesGetter
import maryk.core.values.IsStreamingValuesGetter

/** Reference to any value contained in set referred by [parentReference] */
class SetAnyValueReference<T : Any, CX : IsPropertyContext> internal constructor(
    val setDefinition: IsSetDefinition<T, CX>,
    parentReference: CanContainSetItemReference<*, *, *>?
) : IsFuzzyReference,
    IsIndexablePropertyReference<T>,
    IsPropertyReferenceWithParent<List<T>, IsListDefinition<T, CX>, CanContainSetItemReference<*, *, *>, Set<T>>,
    CanHaveComplexChildReference<List<T>, IsListDefinition<T, CX>, CanContainSetItemReference<*, *, *>, Set<T>>(
        SubListDefinition(valueDefinition = setDefinition.valueDefinition),
        parentReference
    ) {
    override val indexKeyPartType = IndexKeyPartType.Reference
    override val referenceStorageByteArray by lazy { Bytes(this.toReferenceStorageByteArray()) }

    override val completeName by lazy {
        this.parentReference?.let {
            "${it.completeName}.*"
        } ?: "*"
    }

    /** Convenience infix method to create Reference [value] pairs */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Any> with(value: T) =
        ReferenceValuePair(this as IsPropertyReference<T, IsChangeableValueDefinition<T, IsPropertyContext>, *>, value)

    override fun fuzzyMatcher(): IsFuzzyMatcher = setDefinition.valueDefinition.storedMemberMatcher()

    override fun calculateTransportByteLength(cacher: WriteCacheWriter): Int {
        val parentLength = parentReference?.calculateTransportByteLength(cacher) ?: 0
        return parentLength + 1
    }

    override fun writeTransportBytes(cacheGetter: WriteCacheReader, writer: (byte: Byte) -> Unit) {
        this.parentReference?.writeTransportBytes(cacheGetter, writer)
        ProtoBuf.writeKey(1u, VAR_INT, writer)
    }

    override fun calculateSelfStorageByteLength(): Int {
        throw NotImplementedError("Set Any Value is not supported to convert to storage bytes. It uses fuzzy matchers instead")
    }

    override fun writeSelfStorageBytes(writer: (byte: Byte) -> Unit) {
        throw NotImplementedError("Set Any Value is not supported to convert to storage bytes. It uses fuzzy matchers instead")
    }

    @Suppress("UNCHECKED_CAST")
    private val bytesDefinition: IsStorageBytesEncodable<T>
        get() = setDefinition.valueDefinition as? IsStorageBytesEncodable<T>
            ?: throw RequestException("Set Any Value only supports indexing on storage-encodable value definitions")

    override fun getValue(values: IsValuesGetter): T =
        getValues(values).firstOrNull() ?: throw RequiredException(this)

    override fun getValueOrNull(values: IsValuesGetter) =
        getValuesOrNull(values)?.firstOrNull()

    override fun toStorageByteArrays(values: IsValuesGetter): List<ByteArray> {
        val valueBytes = LinkedHashSet<Bytes>()
        for (value in getValuesOrNull(values) ?: return emptyList()) {
            val length = bytesDefinition.calculateStorageByteLength(value)
            val output = ByteArray(length)
            var index = 0
            bytesDefinition.writeStorageBytes(value) { output[index++] = it }
            valueBytes += Bytes(output)
        }
        return valueBytes.map { it.bytes }
    }

    override fun toStorageByteArraysForIndex(values: IsValuesGetter, key: ByteArray?): List<ByteArray> =
        getValuesOrNull(values).orEmpty().map { encodeIndexValue(it) }.distinctBy { Bytes(it) }.map { valueBytes ->
            val length = valueBytes.size
            ByteArray(length + length.calculateVarByteLength() + (key?.size ?: 0)).also { output ->
                var index = 0
                valueBytes.copyInto(output, index)
                index += length
                length.writeVarBytes { output[index++] = it }
                key?.copyInto(output, index)
            }
        }

    override fun forEachStorageByteArray(values: IsValuesGetter, emit: (ByteArray) -> Unit) =
        forEachValueBytes(values, forIndex = false, emit)

    internal fun forEachEncodedIndexComponent(values: IsValuesGetter, emit: (ByteArray) -> Unit) =
        forEachValueBytes(values, forIndex = true, emit)

    private fun forEachValueBytes(values: IsValuesGetter, forIndex: Boolean, emit: (ByteArray) -> Unit) {
        @Suppress("UNCHECKED_CAST")
        val parent = parentReference as? AnyPropertyReference
        val streamingGetter = values as? IsStreamingValuesGetter
        if (parent != null && streamingGetter?.streamSetValues(parent) { value ->
                @Suppress("UNCHECKED_CAST")
                emitValueBytes(value as T, forIndex, emit)
            } == true
        ) {
            return
        }

        val valueBytes = LinkedHashSet<Bytes>()
        for (value in getValuesOrNull(values) ?: return) {
            valueBytes += Bytes(if (forIndex) encodeIndexValue(value) else toStorageBytes(value))
        }
        valueBytes.forEach { emit(it.bytes) }
    }

    private fun emitValueBytes(value: T, forIndex: Boolean, emit: (ByteArray) -> Unit) {
        emit(if (forIndex) encodeIndexValue(value) else toStorageBytes(value))
    }

    override fun forEachStorageByteArrayForIndex(
        values: IsValuesGetter,
        key: ByteArray?,
        emit: (ByteArray) -> Unit
    ) {
        forEachEncodedIndexComponent(values) { valueBytes ->
            val length = valueBytes.size
            emit(ByteArray(length + length.calculateVarByteLength() + (key?.size ?: 0)).also { output ->
                var index = 0
                valueBytes.copyInto(output, index)
                index += length
                length.writeVarBytes { output[index++] = it }
                key?.copyInto(output, index)
            })
        }
    }

    override fun calculateStorageByteLength(value: T): Int =
        bytesDefinition.calculateStorageByteLength(value)

    override fun writeStorageBytes(value: T, writer: (byte: Byte) -> Unit) =
        bytesDefinition.writeStorageBytes(value, writer)

    override fun readStorageBytes(length: Int, reader: () -> Byte): T =
        bytesDefinition.readStorageBytes(length, reader)

    override fun isForPropertyReference(propertyReference: AnyPropertyReference): Boolean =
        propertyReference == this

    override fun toQualifierStorageByteArray() = parentReference?.toStorageByteArray()

    override fun calculateReferenceStorageByteLength(): Int {
        val parentLength = parentReference?.calculateStorageByteLength() ?: 0
        val markerLength = marker.size.calculateVarByteLength()
        return parentLength + markerLength + marker.size
    }

    override fun writeReferenceStorageBytes(writer: (Byte) -> Unit) {
        parentReference?.writeStorageBytes(writer)
        marker.size.writeVarBytes(writer)
        marker.forEach(writer)
    }

    override fun isCompatibleWithModel(dataModel: IsRootDataModel): Boolean =
        dataModel.compatibleWithReference(this)

    private fun getValues(values: IsValuesGetter): List<T> {
        return getValuesOrNull(values) ?: throw RequiredException(parentReference)
    }

    private fun getValuesOrNull(values: IsValuesGetter): List<T>? {
        @Suppress("UNCHECKED_CAST")
        val set = values[parentReference as AnyPropertyReference] as? Set<T>
            ?: return null
        return set.toList()
    }

    override fun resolve(values: Set<T>): List<T> = values.toMutableList()

    override fun resolveFromAny(value: Any): Any =
        if (value is Set<*>) {
            value.toList()
        } else {
            throw RequestException("Expected a set into resolveFromAny instead of $value")
        }

    override fun equals(other: Any?) =
        this === other || (other is SetAnyValueReference<*, *> && parentReference == other.parentReference)

    override fun hashCode() = 31 * (parentReference?.hashCode() ?: 0) + marker[0]

    private companion object {
        val marker = byteArrayOf(42)
    }
}
