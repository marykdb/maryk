@file:OptIn(GeneratedRefApi::class)

package maryk.refs

import kotlin.reflect.KProperty1
import kotlinx.serialization.serializer
import maryk.StorageDelegate
import maryk.core.models.DtoModel

/** A required parent preserves the child's nullability. */
infix fun <M : Any, C : Any, V> Ref<M, C>.path(child: Ref<C, V>): Ref<M, V> =
    Ref(path + child.path, child.serializer) { child.read(read(it)) }

/** An absent parent makes the result nullable even for a required child. */
inline infix fun <M : Any, C : Any, reified V> Ref<M, C?>.optionalPath(child: Ref<C, V>): Ref<M, V?> =
    Ref(path + child.path, serializer<V?>()) { read(it)?.let(child.read) }

operator fun <M : Any, V> M.get(field: Ref<M, V>): V = field.read(this)

@PublishedApi
internal fun maryk.TypedStorage<*>.storageStep(name: String): Step {
    val spec = layout.spec
    val field = requireNotNull(spec.properties.values.singleOrNull { it.name == name }) {
        "Unknown field ${spec.serialName}.$name"
    }
    require(!field.parent) { "Field ${spec.serialName}.$name belongs to the enclosing model" }
    return Step(field.index, field.wireName)
}

inline fun <M : Any, reified V> maryk.TypedStorage<M>.ref(property: KProperty1<M, V>): Ref<M, V> =
    Ref(listOf(storageStep(property.name)), serializer<V>(), property)

/** One DTO reference for object, native mapped and layout-backed models. */
inline fun <M : Any, reified V> DtoModel<M, *>.ref(property: KProperty1<M, V>): Ref<M, V> {
    val field = field(property)
    if (field is StorageDelegate<M, V>) return field.ref
    return Ref(listOf(Step(field.index, field.name)), serializer<V>(), field.getter)
}
