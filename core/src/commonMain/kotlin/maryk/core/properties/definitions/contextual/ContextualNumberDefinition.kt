package maryk.core.properties.definitions.contextual

import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsContextualEncodable
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.definitions.NumericContext
import maryk.core.properties.definitions.fromNativeType
import maryk.core.properties.definitions.readYamlFloat32
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.asTransportString
import maryk.core.properties.types.numeric.asYamlFloatText
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.core.properties.types.numeric.SInt64
import maryk.core.properties.types.numeric.UInt64
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.protobuf.addProtoByteLength
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.yaml.YamlWriter
import maryk.json.JsonToken.Value
import maryk.lib.exceptions.ParseException

/**
 * Definition for Number properties which are based on a context from [contextualResolver] which can be set by a property
 * which defines the number type
 */
class ContextualNumberDefinition<in CX : IsPropertyContext>(
    override val required: Boolean = true,
    val contextualResolver: (context: CX?) -> NumberDescriptor<Comparable<Any>>
) : IsSubDefinition<Comparable<Any>, CX>, IsContextualEncodable<Comparable<Any>, CX> {
    override val final = true

    override fun getEmbeddedByName(name: String): IsDefinitionWrapper<*, *, *, *>? = null
    override fun getEmbeddedByIndex(index: UInt): IsDefinitionWrapper<*, *, *, *>? = null

    override fun calculateTransportByteLengthWithKey(
        index: Int,
        value: Comparable<Any>,
        cacher: WriteCacheWriter,
        context: CX?
    ) = ProtoBuf.calculateKeyLength(index.toUInt()).addProtoByteLength(
        contextualResolver(context).calculateTransportByteLength(value)
    )

    override fun writeTransportBytesWithKey(
        index: Int,
        value: Comparable<Any>,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: CX?
    ) {
        val numType = contextualResolver(context)
        ProtoBuf.writeKey(index.toUInt(), numType.wireType, writer)
        numType.writeTransportBytes(value, writer)
    }

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: CX?,
        earlierValue: Comparable<Any>?
    ) =
        contextualResolver(context).readTransportBytes(reader)

    override fun readJson(reader: IsJsonLikeReader, context: CX?): Comparable<Any> = reader.currentToken.let {
        when (it) {
            is Value<*> -> if (context is NumericContext && context.deferTextNumbers) NumericJsonValue(it)
                else readContextualNumber(it, contextualResolver(context))
            else -> throw ParseException("Contextual number has to be a value")
        }
    }

    override fun writeJsonValue(value: Comparable<Any>, writer: IsJsonLikeWriter, context: CX?) = when (
        contextualResolver(context)
    ) {
        UInt64 -> {
            val stringValue = value.toString()
            val canWriteAsValue = writer is YamlWriter &&
                (value as? ULong)?.let { it <= Long.MAX_VALUE.toULong() } == true
            if (canWriteAsValue) {
                writer.writeValue(stringValue)
            } else {
                writer.writeString(stringValue)
            }
        }
        Float64, Float32 -> {
            val stringValue = contextualResolver(context).asTransportString(value)
            if (writer is YamlWriter) {
                writer.writeValue(stringValue.asYamlFloatText())
            } else {
                writer.writeString(stringValue)
            }
        }
        SInt64 -> {
            writer.writeString(
                value.toString()
            )
        }
        else -> {
            writer.writeValue(
                value.toString()
            )
        }
    }
}

internal class NumericJsonValue(val token: Value<*>) : Comparable<Any> {
    override fun compareTo(other: Any): Int = error("Numeric schema value has not resolved its declared type")
}

internal fun readContextualNumber(token: Value<*>, type: NumberDescriptor<Comparable<Any>>): Comparable<Any> =
    when (val value = token.value) {
        null -> throw ParseException("Contextual number cannot be null in JSON")
        is String -> type.ofString(value)
        else -> readYamlFloat32(type, token) ?: fromNativeType(type, value)
            ?: throw ParseException("Contextual number was not defined as a number or string")
    }
