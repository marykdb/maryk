package maryk

import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.numeric.*
import maryk.core.records.Field

/** JSON strings retain every bit when a 64-bit integer crosses a JavaScript client. */
object MarykLong : MarykType<Long>(NumberDefinition(type = SInt64))
object MarykULong : MarykType<ULong>(NumberDefinition(type = UInt64))

/** Kotlin inline classes give the encoder signed bits for unsigned properties. */
internal class NumericField<M : Any, T : Comparable<T>>(
    index: UInt, name: String, required: Boolean, val number: NumberDescriptor<T>,
    val min: T? = null, val max: T? = null
) : Field.Native<M, T>(index, name, NumberDefinition(required = required, type = number, minValue = min, maxValue = max)) {
    fun stored(value: Any): Any = when (number) {
        UInt8 -> (value as Byte).toUByte()
        UInt16 -> (value as Short).toUShort()
        UInt32 -> (value as Int).toUInt()
        else -> value
    }

    fun bits(value: Any) = when (value) {
        is UByte -> value.toByte()
        is UShort -> value.toShort()
        is UInt -> value.toInt()
        else -> value
    }
}
