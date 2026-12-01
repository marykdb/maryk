package maryk.core.properties.definitions

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.extensions.bytes.MAX_BYTE
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.serializableValidationReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.definitions.contextual.ContextualNumberDefinition
import maryk.core.properties.definitions.contextual.NumericJsonValue
import maryk.core.properties.definitions.contextual.readContextualNumber
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.asCanonicalString
import maryk.core.properties.types.numeric.asTransportString
import maryk.core.properties.types.numeric.asYamlFloatText
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.types.numeric.UInt8
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.SInt16
import maryk.core.properties.types.numeric.SInt8
import maryk.core.properties.types.numeric.NumberType
import maryk.core.properties.types.numeric.SInt64
import maryk.core.properties.types.numeric.UInt64
import maryk.core.protobuf.WriteCacheReader
import maryk.core.values.ObjectValues
import maryk.core.values.MutableValueItems
import maryk.json.IsJsonLikeReader
import maryk.json.JsonToken
import maryk.json.IsJsonLikeWriter
import maryk.yaml.YamlDecimalValue
import maryk.yaml.YamlWriter
import maryk.lib.exceptions.ParseException
import kotlin.experimental.xor

/** Definition for Number properties */
@Suppress("DEPRECATION")
data class NumberDefinition<T : Comparable<T>>(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val unique: Boolean = false,
    override val minValue: T? = null,
    override val maxValue: T? = null,
    override val default: T? = null,
    override val reversedStorage: Boolean? = null,
    val type: NumberDescriptor<T>
) :
    IsArithmeticDefinition<T>,
    IsRandomizableDefinition<T>,
    IsNumericDefinition<T>,
    IsReversibleStorageDefinition,
    IsSerializableFixedBytesEncodable<T, IsPropertyContext>,
    IsTransportablePropertyDefinitionType<T>,
    HasDefaultValueDefinition<T> {
    override val propertyDefinitionType = PropertyDefinitionType.Number
    override val wireType = type.wireType
    override val byteSize = type.size

    override fun createRandom() = type.createRandom()

    override fun add(value1: T, value2: T) = type.sum(value1, value2)

    @Suppress("UNCHECKED_CAST")
    override fun average(sum: T, count: Long): T {
        require(count > 0L) { "Average count must be positive" }
        // JS shares the runtime number type: a whole Float/Double must still use
        // floating-point division. All supported 32-bit integers fit exactly in Double.
        return when (type) {
            SInt8, SInt16, SInt32, UInt8, UInt16, UInt32 -> type.ofLong(type.toDouble(sum).toLong() / count)
            Float32 -> Float32.divideByCount(sum as Float, count) as T
            Float64 -> Float64.divideByCount(sum as Double, count) as T
            else -> type.divide(sum, type.ofLong(count))
        }
    }

    override fun readStorageBytes(length: Int, reader: () -> Byte) =
        when (this.reversedStorage) {
            true -> this.type.fromStorageByteReader(length) {
                MAX_BYTE xor reader()
            }
            else -> this.type.fromStorageByteReader(length, reader)
        }

    override fun calculateStorageByteLength(value: T) = type.size

    override fun writeStorageBytes(value: T, writer: (byte: Byte) -> Unit) =
        when (this.reversedStorage) {
            true -> this.type.writeStorageBytes(value) {
                writer(MAX_BYTE xor it)
            }
            else -> this.type.writeStorageBytes(value, writer)
        }

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?,
        earlierValue: T?
    ) =
        this.type.readTransportBytes(reader)

    override fun calculateTransportByteLength(value: T) = this.type.calculateTransportByteLength(value)

    override fun writeTransportBytes(
        value: T,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?
    ) =
        this.type.writeTransportBytes(value, writer)

    override fun asString(value: T) = type.asCanonicalString(value)

    override fun fromString(string: String) = try {
        type.ofString(string)
    } catch (e: IllegalArgumentException) {
        throw ParseException(string, e)
    }

    override fun fromNativeType(value: Any) = fromNativeType(this.type, value)

    override fun readJson(reader: IsJsonLikeReader, context: IsPropertyContext?): T =
        reader.currentToken.let { token ->
            readYamlFloat32(type, token) ?: super<IsArithmeticDefinition>.readJson(reader, context)
        }

    override fun validateWithRef(
        previousValue: T?,
        newValue: T?,
        refGetter: () -> IsPropertyReference<T, IsPropertyDefinition<T>, *>?,
    ) {
        if (newValue != null && !type.isOfType(newValue)) {
            throw InvalidValueException(serializableValidationReference(refGetter()), "Expected ${type.type.name}: $newValue")
        }
        super<IsArithmeticDefinition>.validateWithRef(previousValue, newValue, refGetter)
    }

    override fun writeJsonValue(value: T, writer: IsJsonLikeWriter, context: IsPropertyContext?) = when (type) {
        UInt64 -> {
            val stringValue = this.asString(value)
            if (writer is YamlWriter && (value as? ULong)?.let { it <= Long.MAX_VALUE.toULong() } == true) {
                writer.writeValue(stringValue)
            } else {
                writer.writeString(stringValue)
            }
        }
        Float64, Float32 -> {
            val stringValue = type.asTransportString(value)
            if (writer is YamlWriter) {
                writer.writeValue(stringValue.asYamlFloatText())
            } else {
                writer.writeString(stringValue)
            }
        }
        SInt64 -> super<IsArithmeticDefinition>.writeJsonValue(value, writer, context)
        else -> {
            writer.writeValue(
                this.asString(value)
            )
        }
    }

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?
    ): Boolean {
        var compatible = super<IsArithmeticDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)

        (definition as? NumberDefinition<*>)?.let {
            if (definition.type != this.type) {
                addIncompatibilityReason?.invoke("Number definition has to be of the same type. Now $type instead of ${definition.type}")
                compatible = false
            }

            if (definition.reversedStorage != this.reversedStorage) {
                addIncompatibilityReason?.invoke("Reversed storage for number has to be the same on both definitions")
                compatible = false
            }
        }

        return compatible
    }

    object Model : ContextualDataModel<NumberDefinition<*>, Model, IsPropertyContext, NumericContext>(
        contextTransformer = { NumericContext() },
    ) {
        override val Serializer = object : ObjectDataModelSerializer<NumberDefinition<*>, Model, IsPropertyContext, NumericContext>(this) {
            override fun readJsonToMap(reader: IsJsonLikeReader, context: NumericContext?): MutableValueItems {
                val actual = context ?: NumericContext()
                val previous = actual.deferTextNumbers
                actual.deferTextNumbers = true
                try {
                    val fields = super.readJsonToMap(reader, actual)
                    for (field in listOf(minValue, maxValue, default)) {
                        val deferred = fields[field.index] as? NumericJsonValue ?: continue
                        val descriptor = actual.numberType ?: throw ParseException("Number definition has no type")
                        fields[field.index] = readContextualNumber(deferred.token, descriptor)
                    }
                    return fields
                } finally {
                    actual.deferTextNumbers = previous
                }
            }
        }

        val required by boolean(1u, NumberDefinition<*>::required, default = true)
        val final by boolean(2u, NumberDefinition<*>::final, default = false)
        val unique by boolean(3u, NumberDefinition<*>::unique, default = false)

        @Suppress("UNCHECKED_CAST")
        val type by enum(
            4u,
            getter = NumberDefinition<*>::type as (NumberDefinition<*>) -> NumberDescriptor<Comparable<Any>>?,
            enum = NumberType,
            capturer = { context: NumericContext, value ->
                context.numberType = value.descriptor() as NumberDescriptor<Comparable<Any>>
            },
            fromSerializable = { value ->
                value?.let {
                    it.descriptor() as NumberDescriptor<Comparable<Any>>
                }
            },
            toSerializable = { value, _ ->
                value?.type
            }
        )
        val minValue by contextual(
            index = 5u,
            getter = {
                @Suppress("UNCHECKED_CAST")
                it.minValue as Comparable<Any>?
            },
            definition = ContextualNumberDefinition<NumericContext>(required = false) {
                it?.numberType ?: throw ContextNotFoundException()
            }
        )
        val maxValue by contextual(
            index = 6u,
            definition = ContextualNumberDefinition<NumericContext>(required = false) {
                it?.numberType ?: throw ContextNotFoundException()
            },
            getter = {
                @Suppress("UNCHECKED_CAST")
                it.maxValue as Comparable<Any>?
            }
        )
        val default by contextual(
            index = 7u,
            getter = {
                @Suppress("UNCHECKED_CAST")
                it.default as Comparable<Any>?
            },
            definition = ContextualNumberDefinition<NumericContext>(required = false) {
                it?.numberType ?: throw ContextNotFoundException()
            }
        )
        val reversedStorage by boolean(8u, NumberDefinition<*>::reversedStorage, required = false)

        override fun invoke(values: ObjectValues<NumberDefinition<*>, Model>) = NumberDefinition<Comparable<Any>>(
            required = values(required.index),
            final = values(final.index),
            unique = values(unique.index),
            type = values(type.index),
            minValue = values(minValue.index),
            maxValue = values(maxValue.index),
            default = values(default.index),
            reversedStorage = values(reversedStorage.index)
        )
    }
}

class NumericContext : IsPropertyContext {
    var numberType: NumberDescriptor<Comparable<Any>>? = null
    internal var deferTextNumbers = false
}

internal fun <T : Comparable<T>> readYamlFloat32(type: NumberDescriptor<T>, token: JsonToken): T? {
    if (type != Float32 || token !is YamlDecimalValue) return null
    val value = Float32.ofString(token.text)
    if (!value.isFinite()) throw ParseException("${token.text} is out of Float32 range")
    @Suppress("UNCHECKED_CAST")
    return value as T
}

fun <T : Comparable<T>> fromNativeType(type: NumberDescriptor<T>, value: Any) =
    when {
        // Float and Double share their runtime type on JS. Round through the
        // Float32 bit representation before accepting a native JS number.
        type == Float32 && value is Double -> {
            val converted = Float.fromBits(value.toFloat().toRawBits())
            if (!value.isNaN() && converted.toDouble() != value) {
                throw ParseException("$value not of expected type")
            }
            @Suppress("UNCHECKED_CAST")
            converted as T
        }
        type == Float64 && value is Double -> {
            @Suppress("UNCHECKED_CAST")
            value as T
        }
        value is Double -> {
            // The inclusive maxima round up to the next power of two as Double.
            // A round trip alone therefore cannot detect saturation at those bounds.
            if (type == SInt64 && (value < -9223372036854775808.0 || value >= 9223372036854775808.0) ||
                type == UInt64 && (value < 0.0 || value >= 18446744073709551616.0)) {
                throw ParseException("$value not of expected type")
            }
            type.ofDouble(value).also {
                if (type.toDouble(it) != value) {
                    throw ParseException("$value not of expected type")
                }
            }
        }
        type.isOfType(value) -> {
            @Suppress("UNCHECKED_CAST")
            value as T
        }
        value is Int -> type.ofInt(value).also {
            ensureIntegralConversionFits(type, value.toString(), it)
        }
        value is Long -> type.ofLong(value).also {
            ensureIntegralConversionFits(type, value.toString(), it)
        }
        else -> null
    }

private fun <T : Comparable<T>> ensureIntegralConversionFits(
    type: NumberDescriptor<T>,
    originalValue: String,
    convertedValue: T
) {
    if (type == Float32 || type == Float64) return
    if (convertedValue.toString() != originalValue) {
        throw ParseException("$originalValue not of expected type")
    }
}

fun <T : Comparable<T>> IsValuesDataModel.number(
    index: UInt,
    type: NumberDescriptor<T>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: T? = null,
    maxValue: T? = null,
    default: T? = null,
    reversedStorage: Boolean? = null,
    alternativeNames: Set<String>? = null,
) = DefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper<T, T, IsPropertyContext, NumberDefinition<T>, Any>(
        index,
        name ?: propName,
        NumberDefinition(required, final, unique, minValue, maxValue, default, reversedStorage, type),
        alternativeNames,
        sensitive,
    )
}

fun <T : Comparable<T>, TO: Any, DO: Any> IsObjectDataModel<DO>.number(
    index: UInt,
    getter: (DO) -> TO?,
    type: NumberDescriptor<T>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: T? = null,
    maxValue: T? = null,
    default: T? = null,
    reversedStorage: Boolean? = null,
    alternativeNames: Set<String>? = null,
): ObjectDefinitionWrapperDelegateLoader<FixedBytesDefinitionWrapper<T, TO, IsPropertyContext, NumberDefinition<T>, DO>, DO, IsPropertyContext> =
    number(index, getter, type, name, required, final, sensitive,  unique, minValue, maxValue, default, reversedStorage, alternativeNames, toSerializable = null)

fun <T : Comparable<T>, TO: Any, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.number(
    index: UInt,
    getter: (DO) -> TO?,
    type: NumberDescriptor<T>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: T? = null,
    maxValue: T? = null,
    default: T? = null,
    reversedStorage: Boolean? = null,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO?, CX?) -> T?)? = null,
    fromSerializable: ((T?) -> TO?)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, T) -> Unit)? = null,
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper(
        index,
        name ?: propName,
        NumberDefinition(required, final, unique, minValue, maxValue, default, reversedStorage, type),
        alternativeNames,
        sensitive,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable,
        fromSerializable = fromSerializable,
        shouldSerialize = shouldSerialize
    )
}
