@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package maryk

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.serializer
import kotlin.time.Instant

internal class Range(val min: Double?, val max: Double?)

internal class StoredProperty(
    val property: StoredGetter, val min: Int?, val limit: Int?, val pattern: String?, val range: Range?
)

internal fun SerialDescriptor.storageProperty(position: Int, model: LayoutSpec): StoredProperty? {
    val name = getElementName(position)
    val property = requireNotNull(model.properties[name]) { "Missing field definition on $serialName.$name" }
    if (property.parent) {
        require(isElementOptional(position)) { "Parent field $serialName.$name needs a Kotlin default" }
        return null
    }
    require(name.isNotBlank()) { "Blank field name on $serialName" }
    val index = property.index
    require(index in 1u..32767u) { "Invalid field index $index on $serialName.$name" }
    require(index !in model.reservedIndices && name !in model.reservedNames &&
        index != model.presenceIndex && (model.presenceIndex == 0u || name != "present")) {
        "Reserved field $index on $serialName.$name"
    }
    require(!property.useDefaultWhenMissing || (!getElementDescriptor(position).isNullable && isElementOptional(position))) {
        "A missing stored field needs a non-null Kotlin default at $serialName.$name"
    }
    require(!property.omitDefault || property.useDefaultWhenMissing) {
        "Omitting a default requires useDefaultWhenMissing at $serialName.$name"
    }
    val type = getElementDescriptor(position).nonNullOriginal
    val min = property.minSize
    val limit = property.maxSize
    val pattern = property.regEx
    val range = property.range
    require(pattern == null || type == serializer<String>().descriptor) { "Invalid regular expression on $serialName.$name" }
    require(min == null || min in 0..(limit ?: Int.MAX_VALUE)) {
        "Invalid minimum size on $serialName.$name"
    }
    if (limit != null || min != null) {
        require((limit == null || limit >= 0) && type !is NativeDescriptor<*> &&
            type != serializer<LocalDate>().descriptor && type != serializer<CalendarDate>().descriptor &&
            type != serializer<Instant>().descriptor && type != serializer<LocalTime>().descriptor &&
            type != serializer<LocalDateTime>().descriptor &&
            (type.kind == PrimitiveKind.STRING || type.kind == StructureKind.LIST || type.kind == StructureKind.MAP)) {
            "Invalid size constraint on $serialName.$name"
        }
    }
    require(range == null || range.validFor(type)) { "Invalid range on $serialName.$name" }
    return StoredProperty(property, min, limit, pattern, range)
}

private fun Range.validFor(type: SerialDescriptor): Boolean {
    if (min != null && max != null && min > max) return false
    return listOfNotNull(min, max).all { bound ->
        if (!bound.isFinite()) return@all false
        if (type.kind == PrimitiveKind.DOUBLE) return@all true
        if (bound % 1.0 != 0.0) return@all false
        when (type) {
            serializer<Byte>().descriptor -> bound >= Byte.MIN_VALUE && bound <= Byte.MAX_VALUE
            serializer<Short>().descriptor -> bound >= Short.MIN_VALUE && bound <= Short.MAX_VALUE
            serializer<UByte>().descriptor -> bound in 0.0..UByte.MAX_VALUE.toDouble()
            serializer<UShort>().descriptor -> bound in 0.0..UShort.MAX_VALUE.toDouble()
            serializer<UInt>().descriptor -> bound in 0.0..UInt.MAX_VALUE.toDouble()
            else -> type.kind == PrimitiveKind.INT && bound >= Int.MIN_VALUE && bound <= Int.MAX_VALUE
        }
    }
}
