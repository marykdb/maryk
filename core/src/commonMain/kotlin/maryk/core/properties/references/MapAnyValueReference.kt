package maryk.core.properties.references

import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.processors.datastore.matchers.storedMemberMatcher
import maryk.core.processors.datastore.matchers.IsFuzzyMatcher
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsEmbeddedDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsValueDefinition
import maryk.core.properties.definitions.SubListDefinition
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.VAR_INT
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.query.pairs.ReferenceValuePair

/** Reference to map value [V] below any key of [K] contained in map referred by [parentReference] */
class MapAnyValueReference<K : Any, V : Any, CX : IsPropertyContext> internal constructor(
    val mapDefinition: IsMapDefinition<K, V, CX>,
    parentReference: CanContainMapItemReference<*, *, *>?
) : IsFuzzyReference, HasEmbeddedPropertyReference<V>,
    IsPropertyReferenceWithParent<List<V>, IsListDefinition<V, CX>, CanContainMapItemReference<*, *, *>, Map<K, V>>,
    CanHaveComplexChildReference<List<V>, IsListDefinition<V, CX>, CanContainMapItemReference<*, *, *>, Map<K, V>>(
        SubListDefinition(valueDefinition = mapDefinition.valueDefinition as? IsValueDefinition<V, CX>
            ?: throw RequestException("Wildcard map values require a value definition; use an explicit map key for collection-valued entries")),
        parentReference
    ) {
    override val completeName by lazy {
        this.parentReference?.let {
            "${it.completeName}.*"
        } ?: "*"
    }

    /** Convenience infix method to create Reference [value] pairs */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Any> with(value: T) =
        ReferenceValuePair(this as IsPropertyReference<T, IsChangeableValueDefinition<T, IsPropertyContext>, *>, value)

    override fun getEmbedded(name: String, context: IsPropertyContext?): AnyPropertyReference =
        when (val member = mapDefinition.valueDefinition) {
            is IsEmbeddedDefinition<*> -> member.resolveReferenceByName(name, this)
            is IsMultiTypeDefinition<*, *, *> -> member.resolveReferenceByName(name, this)
            else -> throw DefNotFoundException("Map values at $completeName do not contain $name")
        }

    override fun getEmbeddedRef(reader: () -> Byte, context: IsPropertyContext?): AnyPropertyReference =
        when (val member = mapDefinition.valueDefinition) {
            is IsEmbeddedDefinition<*> -> member.resolveReference(reader, this)
            is IsMultiTypeDefinition<*, *, *> -> member.resolveReference(reader, this)
            else -> throw DefNotFoundException("Map values at $completeName do not contain child references")
        }

    override fun getEmbeddedStorageRef(
        reader: () -> Byte, context: IsPropertyContext?, referenceType: ReferenceType, isDoneReading: () -> Boolean,
    ): AnyPropertyReference = throw RequestException("A stored map entry requires a concrete key")

    override fun fuzzyMatcher(): IsFuzzyMatcher = mapDefinition.keyDefinition.storedMemberMatcher()

    override fun calculateTransportByteLength(cacher: WriteCacheWriter): Int {
        val parentLength = this.parentReference?.calculateTransportByteLength(cacher) ?: 0
        return parentLength + 1
    }

    override fun writeTransportBytes(cacheGetter: WriteCacheReader, writer: (byte: Byte) -> Unit) {
        this.parentReference?.writeTransportBytes(cacheGetter, writer)
        ProtoBuf.writeKey(2u, VAR_INT, writer)
    }

    override fun calculateSelfStorageByteLength(): Int {
        throw NotImplementedError("Map Any Value is not supported to convert to storage bytes. It uses fuzzy matchers instead")
    }

    override fun writeSelfStorageBytes(writer: (byte: Byte) -> Unit) {
        throw NotImplementedError("Map Any Value is not supported to convert to storage bytes. It uses fuzzy matchers instead")
    }

    override fun resolve(values: Map<K, V>): List<V> = values.values.toMutableList()

    override fun resolveFromAny(value: Any): Any =
        if (value is Map<*, *>) {
            value.values.toMutableList()
        } else {
            throw RequestException("Expected a map into resolveFromAny instead of $value")
        }
}
