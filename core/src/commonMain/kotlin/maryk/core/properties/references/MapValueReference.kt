package maryk.core.properties.references

import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.UnexpectedValueException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.extensions.bytes.writeVarIntWithExtraInfo
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.writeCollectionQualifierBytes
import maryk.core.properties.definitions.alternateCollectionLookupKey
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsEmbeddedDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.protobuf.calculateKeyAndContentLength
import maryk.core.protobuf.writeKeyWithLength
import maryk.core.query.pairs.ReferenceNullPair
import maryk.core.query.pairs.ReferenceValuePair
import kotlin.js.JsName
import kotlin.concurrent.Volatile

/** Reference to map value [V] below [key] of [K] contained in map referred by [parentReference] */
class MapValueReference<K : Any, V : Any, CX : IsPropertyContext> internal constructor(
    val key: K,
    val mapDefinition: IsMapDefinition<K, V, CX>,
    parentReference: CanContainMapItemReference<*, *, *>?
) : CanHaveComplexChildReference<V, IsSubDefinition<V, CX>, CanContainMapItemReference<*, *, *>, Map<K, V>>(
        mapDefinition.valueDefinition, parentReference
    ),
    CanContainMapItemReference<V, IsSubDefinition<V, CX>, Map<K, V>>,
    CanContainListItemReference<V, IsSubDefinition<V, CX>, Map<K, V>>,
    CanContainSetItemReference<V, IsSubDefinition<V, CX>, Map<K, V>>,
    IsPropertyReferenceWithParent<V, IsSubDefinition<V, CX>, CanContainMapItemReference<*, *, *>, Map<K, V>>,
    HasEmbeddedPropertyReference<V> {
    @Volatile
    private var cachedCompleteName: String? = null
    private val alternateKey by lazy { mapDefinition.keyDefinition.alternateCollectionLookupKey(key) }

    override val completeName: String
        get() = cachedCompleteName ?: (parentReference?.let {
            "${it.completeName}.@${mapDefinition.keyDefinition.asString(key).escapeReferenceSegment(allowEmpty = true)}"
        } ?: "@${mapDefinition.keyDefinition.asString(key).escapeReferenceSegment(allowEmpty = true)}")
            .also { cachedCompleteName = it }

    /** Convenience infix method to create Reference [value] pairs */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Any> with(value: T) =
        ReferenceValuePair(this as IsPropertyReference<T, IsChangeableValueDefinition<T, IsPropertyContext>, *>, value)

    @JsName("withValueOrNull")
    infix fun <T : Any> with(value: T?) =
        @Suppress("UNCHECKED_CAST")
        if (value == null) {
            ReferenceNullPair(this as IsPropertyReference<T, IsChangeableValueDefinition<T, IsPropertyContext>, *>)
        } else {
            ReferenceValuePair(this as IsPropertyReference<T, IsChangeableValueDefinition<T, IsPropertyContext>, *>, value)
        }

    override fun resolveFromAny(value: Any): Any {
        @Suppress("UNCHECKED_CAST")
        val map = (value as? Map<K, V>) ?: throw UnexpectedValueException("Expected Map to get value by reference")
        return resolve(map)
            ?: throw UnexpectedValueException("Expected Map to contain key to get value by reference")
    }

    override fun calculateTransportByteLength(cacher: WriteCacheWriter): Int {
        val parentLength = this.parentReference?.calculateTransportByteLength(cacher) ?: 0
        return parentLength + calculateKeyAndContentLength(mapDefinition.keyDefinition.wireType, 0u, cacher) {
            mapDefinition.keyDefinition.calculateTransportByteLength(key, cacher)
        }
    }

    override fun writeTransportBytes(cacheGetter: WriteCacheReader, writer: (byte: Byte) -> Unit) {
        this.parentReference?.writeTransportBytes(cacheGetter, writer)
        writeKeyWithLength(mapDefinition.keyDefinition.wireType, 0u, writer, cacheGetter)
        mapDefinition.keyDefinition.writeTransportBytes(key, cacheGetter, writer)
    }

    override fun calculateSelfStorageByteLength(): Int {
        val keyLength = this.mapDefinition.keyDefinition.calculateStorageByteLength(this.key)

        // Add key byte length
        return keyLength.calculateVarByteLength() +
            // add bytes for map key
            keyLength + if (propertyDefinition.anonymousCollectionReferenceType() != null) 1 else 0
    }

    override fun writeSelfStorageBytes(writer: (byte: Byte) -> Unit) {
        // Write key length
        this.mapDefinition.keyDefinition.calculateStorageByteLength(this.key).writeVarBytes(writer)
        // Write value bytes
        this.mapDefinition.keyDefinition.writeCollectionQualifierBytes(key, writer)
        propertyDefinition.anonymousCollectionReferenceType()?.let { 0u.writeVarIntWithExtraInfo(it.value, writer) }
    }

    override fun resolve(values: Map<K, V>): V? = values[key] ?: alternateKey?.let(values::get)

    override fun getEmbedded(name: String, context: IsPropertyContext?): AnyPropertyReference =
        when (this.propertyDefinition) {
            is IsEmbeddedDefinition<*> -> this.propertyDefinition.resolveReferenceByName(name, this)
            is IsMultiTypeDefinition<*, *, *> -> this.propertyDefinition.resolveReferenceByName(name, this)
            else -> readCollectionReference(name)
                ?: throw DefNotFoundException("Map value can not contain embedded name references ($name)")
        }

    override fun getEmbeddedRef(reader: () -> Byte, context: IsPropertyContext?): AnyPropertyReference =
        when (this.propertyDefinition) {
            is IsEmbeddedDefinition<*> -> this.propertyDefinition.resolveReference(reader, this)
            is IsMultiTypeDefinition<*, *, *> -> this.propertyDefinition.resolveReference(reader, this)
            else -> readCollectionReference(reader, context)
                ?: throw DefNotFoundException("Map value can not contain embedded index references ($key)")
        }

    override fun getEmbeddedStorageRef(
        reader: () -> Byte,
        context: IsPropertyContext?,
        referenceType: ReferenceType,
        isDoneReading: () -> Boolean
    ): AnyPropertyReference =
        when (this.propertyDefinition) {
            is IsEmbeddedDefinition<*> -> this.propertyDefinition.resolveReferenceFromStorage(reader, this, context, isDoneReading)
            is IsMultiTypeDefinition<*, *, *> -> this.propertyDefinition.resolveReferenceFromStorage(reader, this)
            else -> readCollectionStorageReference(reader, isDoneReading)
                ?: throw DefNotFoundException("Map value can not contain embedded index references ($key)")
        }
}
