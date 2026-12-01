package maryk.core.properties.definitions.index

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.extensions.bytes.writeOrderedBytes
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.IsFixedStorageBytesEncodable
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsReversibleStorageDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.lib.bytes.calculateUTF8ByteLength
import maryk.lib.bytes.decodeUtf8Strict
import maryk.core.values.IsValuesGetter
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.lib.exceptions.ParseException

/** Fixed-width components retain their existing index representation. */
internal fun IsIndexable.componentDefinition(): IsPropertyDefinition<*>? = when (this) {
    is Reversed<*> -> reference.componentDefinition()
    is Normalize -> reference.componentDefinition()
    is LegacyNormalize -> reference.componentDefinition()
    is LegacyNormalizeV2 -> reference.componentDefinition()
    is Split -> reference.componentDefinition()
    is ReferenceToMax<*> -> reference.componentDefinition()
    is MapAnyKeyReference<*, *, *> -> mapDefinition.keyDefinition
    is SetAnyValueReference<*, *> -> setDefinition.valueDefinition
    is IsPropertyReference<*, *, *> -> propertyDefinition.let {
        if (it is IsDefinitionWrapper<*, *, *, *>) it.definition else it
    }
    else -> null
}

/** Whether this component's bytes sort in descending property-value order. */
fun IsIndexablePropertyReference<*>.isStorageOrderReversed(): Boolean =
    (this is Reversed<*>) != ((componentDefinition() as? IsReversibleStorageDefinition)?.reversedStorage == true)

/** Whether the component's ordered bytes change in storage format 2. */
fun IsIndexable.hasVariableIndexComponent(): Boolean = when (this) {
    is Multiple -> references.any { it.hasVariableIndexComponent() }
    is AnyOf -> true
    else -> componentDefinition()?.let { it !is IsFixedStorageBytesEncodable<*> } ?: false
}

/** Encode numeric index bytes from the value, without visiting the ordinary value codec. */
internal fun NumberDefinition<*>.toOrderedFloatingPointBytes(value: Any, reversed: Boolean = false): ByteArray? {
    if (type != Float32 && type != Float64) return null
    val output = ByteArray(type.size)
    var offset = 0
    val invert = (reversedStorage == true) != reversed
    val writer: (Byte) -> Unit = { byte -> output[offset++] = if (invert) byte.toInt().inv().toByte() else byte }
    // Float and Double have the same runtime type on JS; use the declared type.
    when (type) {
        Float32 -> (value as Float).writeOrderedBytes(writer)
        Float64 -> (value as Double).writeOrderedBytes(writer)
    }
    return output
}

/** Index-only NaN normalization; finite values already have ordered ordinary bytes. */
private fun NumberDefinition<*>.toOrderedNumberBytes(bytes: ByteArray): ByteArray {
    if (type != Float32 && type != Float64) return bytes
    var offset = 0
    val value = readStorageBytes(bytes.size) { bytes[offset++] }
    return requireNotNull(toOrderedFloatingPointBytes(value))
}

private fun IsIndexable.supportsDirectStringValue(): Boolean =
    this::class == ValueWithFlexBytesPropertyReference::class ||
        this is Reversed<*> && reference::class == ValueWithFlexBytesPropertyReference::class

internal fun <T : Any> IsIndexablePropertyReference<T>.encodeIndexValue(value: T): ByteArray {
    val definition = componentDefinition()
    if (definition is StringDefinition && value is String && supportsDirectStringValue()) {
        value.calculateUTF8ByteLength() // Keep malformed UTF-16 rejection from the ordinary codec.
        return encodeStringIndexComponent(value, reversed = this is Reversed<*>)
    }
    return (definition as? NumberDefinition<*>)?.toOrderedFloatingPointBytes(value, reversed = this is Reversed<*>)
        ?: encodeIndexComponent(toStorageBytes(value))
}

/** Format-2 UTF-16 code units with zero escaping, written into their final buffer. */
private fun encodeStringIndexComponent(text: String, partial: Boolean = false, reversed: Boolean = false): ByteArray {
    val terminatorSize = if (partial) 0 else 2
    require(text.length <= (Int.MAX_VALUE - terminatorSize) / 2) { "String index component exceeds maximum byte size" }
    val baseSize = text.length * 2 + terminatorSize
    var escapes = 0
    for (char in text) {
        if (char.code ushr 8 == 0) escapes++
        if (char.code and 255 == 0) escapes++
    }
    require(escapes <= Int.MAX_VALUE - baseSize) { "String index component exceeds maximum byte size" }
    val output = ByteArray(baseSize + escapes)
    val mask = if (reversed) 255 else 0
    var offset = 0
    for (char in text) {
        val high = char.code ushr 8
        val low = char.code and 255
        output[offset++] = (high xor mask).toByte()
        if (high == 0) output[offset++] = (255 xor mask).toByte()
        output[offset++] = (low xor mask).toByte()
        if (low == 0) output[offset++] = (255 xor mask).toByte()
    }
    if (!partial) {
        output[offset++] = mask.toByte()
        output[offset] = mask.toByte()
    }
    return output
}

/** Encode boundaries as part of the component, before any following component or length. */
internal fun IsIndexable.encodeIndexComponent(bytes: ByteArray, partial: Boolean = false): ByteArray {
    val definition = componentDefinition() ?: return bytes
    val reversed = this is Reversed<*>
    if (definition is IsFixedStorageBytesEncodable<*> && definition !is NumberDefinition<*>) return bytes
    val source = if (reversed) ByteArray(bytes.size) { bytes[it].toInt().inv().toByte() } else bytes
    if (definition is NumberDefinition<*>) {
        val ordered = definition.toOrderedNumberBytes(source)
        return if (reversed) ByteArray(ordered.size) { ordered[it].toInt().inv().toByte() } else ordered
    }
    if (definition is StringDefinition) {
        return encodeStringIndexComponent(source.decodeUtf8Strict(), partial, reversed)
    }
    val ordered = source
    val result = ByteArray(ordered.size + ordered.count { it == 0.toByte() } + if (partial) 0 else 2)
    var index = 0
    for (byte in ordered) {
        result[index++] = byte
        if (byte == 0.toByte()) result[index++] = 0xff.toByte()
    }
    if (reversed) result.indices.forEach { result[it] = result[it].toInt().inv().toByte() }
    return result
}

/** Decodes the string component selected by a regex matcher, excluding suffix lengths. */
internal fun decodeIndexString(bytes: ByteArray, offset: Int, size: Int): String {
    if (size < 2) throw ParseException("Missing string index terminator")
    val reversed = bytes[offset + size - 1] == 0xff.toByte() && bytes[offset + size - 2] == 0xff.toByte()
    fun read(index: Int) = bytes[offset + index].toInt().and(255).let { if (reversed) it xor 255 else it }
    if (read(size - 1) != 0 || read(size - 2) != 0) throw ParseException("Invalid string index terminator")
    val decoded = mutableListOf<Int>()
    var index = 0
    while (index < size - 2) {
        val byte = read(index++)
        if (byte == 0 && (index >= size - 2 || read(index++) != 255)) {
            throw ParseException("Invalid string index escape")
        }
        decoded += byte
    }
    if (decoded.size % 2 != 0) throw ParseException("Invalid string index code unit")
    return buildString(decoded.size / 2) {
        for (charIndex in decoded.indices step 2) append(((decoded[charIndex] shl 8) or decoded[charIndex + 1]).toChar())
    }
}

internal fun IsIndexable.forEachIndexComponent(values: IsValuesGetter, emit: (ByteArray) -> Unit) {
    when (this) {
        is AnyOf -> references.forEach { it.forEachIndexComponent(values, emit) }
        is MapAnyKeyReference<*, *, *> -> forEachEncodedIndexComponent(values, emit)
        is SetAnyValueReference<*, *> -> forEachEncodedIndexComponent(values, emit)
        else -> {
            val definition = componentDefinition()
            if (this is IsIndexablePropertyReference<*> &&
                (definition is NumberDefinition<*> && (definition.type == Float32 || definition.type == Float64) ||
                    definition is StringDefinition && supportsDirectStringValue())
            ) {
                indexComponentFromValue(values)?.let(emit)
            } else {
                forEachStorageByteArray(values) { emit(encodeIndexComponent(it)) }
            }
        }
    }
}

private fun <T : Any> IsIndexablePropertyReference<T>.indexComponentFromValue(values: IsValuesGetter) =
    getValueOrNull(values)?.let { encodeIndexValue(it) }

internal fun IsIndexable.indexComponents(values: IsValuesGetter): List<ByteArray> = when (this) {
    is Multiple -> references.flatMap { it.indexComponents(values) }
    else -> buildList { forEachIndexComponent(values, ::add) }
}

/** Builds one index entry from a collection key/item without changing its qualifier encoding. */
fun <T : Any> IsIndexablePropertyReference<T>.toStorageByteArrayForIndexValue(value: T, key: ByteArray): ByteArray {
    val component = encodeIndexValue(value)
    val output = ByteArray(component.size + component.size.calculateVarByteLength() + key.size)
    component.copyInto(output)
    var offset = component.size
    component.size.writeVarBytes { output[offset++] = it }
    key.copyInto(output, offset)
    return output
}
