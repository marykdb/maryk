@file:OptIn(SealedSerializationApi::class)

package maryk

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SealedSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.validateValueWithRef
import maryk.core.properties.definitions.PropertyDefinitionType
import maryk.core.records.Field
import maryk.json.JsonReader
import maryk.json.JsonWriter

/**
 * Attach any Maryk storage definition to a Kotlin property via @Serializable(with = ...).
 * The native codec keeps T intact. JSON clients use the definition's standard Maryk encoding.
 */
open class MarykType<T : Any>(private val definition: IsTransportablePropertyDefinitionType<T>) : KSerializer<T> {
    override val descriptor: SerialDescriptor = NativeDescriptor(definition)

    override fun serialize(encoder: Encoder, value: T) {
        definition.validateValueWithRef(newValue = value)
        (encoder as JsonEncoder).encodeJsonElement(definition.toJson(value))
    }

    override fun deserialize(decoder: Decoder): T {
        if (decoder is RecordDecoder) {
            @Suppress("UNCHECKED_CAST")
            return decoder.nativeValue() as T
        }
        val json = (decoder as JsonDecoder).decodeJsonElement()
        return try {
            definition.fromJson(json).also { definition.validateValueWithRef(newValue = it) }
        } catch (error: Exception) {
            throw SerializationException("Invalid ${definition.propertyDefinitionType.name}", error)
        }
    }
}

internal class NativeDescriptor<T : Any>(val definition: IsTransportablePropertyDefinitionType<T>) :
    SerialDescriptor by PrimitiveSerialDescriptor("maryk." + definition.propertyDefinitionType.name, PrimitiveKind.STRING)

@Suppress("UNCHECKED_CAST")
internal fun IsTransportablePropertyDefinitionType<*>.toJson(value: Any): JsonElement {
    val codec = this as IsSerializablePropertyDefinition<Any, *>
    val encoded = Json.parseToJsonElement(buildString { codec.writeJsonValue(value, JsonWriter { append(it) }) })
    // Receipts compare numbered payloads. Insertion order has no meaning for sets and maps.
    return when (propertyDefinitionType) {
        PropertyDefinitionType.Set -> JsonArray(
            encoded.jsonArray.let { elements ->
                if (elements.size < 4) elements.sortedBy { it.toString() }
                else elements.map { it.toString() to it }.sortedBy { it.first }.map { it.second }
            }
        )
        PropertyDefinitionType.Map, PropertyDefinitionType.IncMap -> JsonObject(
            encoded.jsonObject.entries.sortedBy { it.key }.associateBy({ it.key }, { it.value })
        )
        else -> encoded
    }
}

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> IsTransportablePropertyDefinitionType<T>.fromJson(value: JsonElement): T {
    val reader = JsonReader(value.toString())
    reader.nextToken()
    return (this as IsSerializablePropertyDefinition<T, *>).readJson(reader)
}

internal fun <M : Any, T : Any> NativeDescriptor<T>.field(index: UInt, name: String, required: Boolean): Field.Native<M, T> {
    require(required == definition.required) { "Nullability and Maryk required disagree for $name" }
    return Field.Native(index, name, definition)
}
