@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package maryk

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.serializer
import maryk.core.models.MappedConstructor
import maryk.core.models.TypedConstructor

/** Decode already converted values. The serializer never determines Maryk field numbers. */
inline fun <reified D : Any> serializedConstructor(): TypedConstructor<D> =
    TypedConstructor(D::class, DeferredConstructor { serializedConstructor(serializer<D>()) })

// A generated serializer may live on the very companion that is declaring this model.
// Resolve it only after the companion and its property delegates have been initialized.
@PublishedApi
internal class DeferredConstructor<D : Any>(resolve: () -> MappedConstructor<D>) : MappedConstructor<D> {
    private val delegate by lazy(resolve)
    override fun check(fields: Set<String>) = delegate.check(fields)
    override fun construct(read: (String) -> Any?) = delegate.construct(read)
}

fun <D : Any> serializedConstructor(type: KSerializer<D>): MappedConstructor<D> = object : MappedConstructor<D> {
    private val descriptor = type.descriptor
    private val names = List(descriptor.elementsCount, descriptor::getElementName)
    override fun check(fields: Set<String>) {
        require(names.toSet() == fields) {
            "Incomplete mapping for ${descriptor.serialName}. Missing ${names - fields}, unexpected ${fields - names.toSet()}"
        }
    }

    override fun construct(read: (String) -> Any?) = type.deserialize(object : AbstractDecoder() {
        override val serializersModule = EmptySerializersModule()
        private var position = -1
        private var value: Any? = null
        override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
            while (++position < names.size) {
                value = read(names[position])
                if (value != null || descriptor.getElementDescriptor(position).isNullable) return position
                require(descriptor.isElementOptional(position)) { "Missing ${names[position]}" }
            }
            return CompositeDecoder.DECODE_DONE
        }
        override fun decodeNotNullMark() = value != null
        override fun decodeValue(): Any = requireNotNull(value)
        @Suppress("UNCHECKED_CAST")
        override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T = value as T
    })
}
