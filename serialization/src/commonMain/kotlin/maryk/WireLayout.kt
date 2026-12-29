package maryk

import kotlinx.serialization.descriptors.SerialDescriptor
import maryk.core.models.ObjectDataModel
import kotlin.reflect.KProperty1

/** Only children explicitly linked to this model participate in its wire representation. */
fun ObjectDataModel<*, *>.hasLayout(type: SerialDescriptor) = declaration.layout.index.contains(type)

fun <T : Any> ObjectDataModel<T, *>.maxLength(property: KProperty1<T, String?>): Int {
    val field = field(property)
    return requireNotNull(declaration.layout.spec.properties[field.name]?.maxSize)
}

/** A validated snapshot of the wire fields, in serializer order. Parent fields have no slot. */
class WireLayout internal constructor(val presenceIndex: UInt, val fields: List<WireField?>)

class WireField internal constructor(
    val index: UInt, val useDefaultWhenMissing: Boolean,
    val min: Int?, val limit: Int?, val pattern: String?, val range: ClosedFloatingPointRange<Double>?
)

fun ObjectDataModel<*, *>.wireLayout(type: SerialDescriptor): WireLayout {
    val spec = declaration.layout.index.layout(type)
    return WireLayout(spec.presenceIndex, List(type.elementsCount) { position ->
        type.storageProperty(position, spec)?.let {
            WireField(it.property.index, it.property.useDefaultWhenMissing, it.min, it.limit, it.pattern,
                it.range?.let { bounds -> (bounds.min ?: Double.NEGATIVE_INFINITY)..(bounds.max ?: Double.POSITIVE_INFINITY) })
        }
    })
}
