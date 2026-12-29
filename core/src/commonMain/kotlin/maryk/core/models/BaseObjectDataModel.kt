package maryk.core.models

import kotlin.concurrent.Volatile
import kotlin.reflect.KProperty1
import maryk.core.properties.definitions.wrapper.AnyTypedDefinitionWrapper

/**
 * Base class for all Object based DataModels.
 * Implements IsObjectDataModel and provides methods to get properties by name or index.
 */
abstract class BaseObjectDataModel<DO : Any> : BaseDataModel<DO>(), IsObjectDataModel<DO> {
    // Only models read through a renamed getter need an extra lookup table.
    private val getterIndices by lazy {
        val indices = mutableMapOf<KProperty1<*, *>, UInt?>()
        for (field in this) {
            val getter = field.getter as? KProperty1<*, *> ?: continue
            indices[getter] = if (indices.containsKey(getter)) null else field.index
        }
        size to indices
    }

    internal fun findGetter(getter: KProperty1<*, *>): UInt? {
        val (count, indices) = getterIndices
        // A dynamic model may still have been extended after the first read.
        return if (size == count) indices[getter] else singleOrNull { it.getter == getter }?.index
    }

    // Bind each constructor call site's property reference once. Two equal property
    // references can be distinct instances. The fast path only accepts the same instance.
    private class Binding<D : Any>(
        val getter: KProperty1<*, *>, val field: AnyTypedDefinitionWrapper<D>,
        val count: Int, val next: Binding<D>?
    )

    @Volatile
    private var bindings: Binding<DO>? = null

    internal fun constructorField(getter: KProperty1<*, *>): AnyTypedDefinitionWrapper<DO> {
        val head = bindings
        if (head != null && head.count == size) {
            var entry = head
            while (entry != null) {
                if (entry.getter === getter) return entry.field
                entry = entry.next
            }
        }
        return bind(getter)
    }

    internal fun resolveGetter(getter: KProperty1<*, *>): AnyTypedDefinitionWrapper<DO> {
        val named = get(getter.name)
        if (named?.getter == getter) return named
        return requireNotNull(findGetter(getter)?.let { get(it) }) {
            "Missing or ambiguous object getter ${getter.name}"
        }
    }

    private fun bind(getter: KProperty1<*, *>): AnyTypedDefinitionWrapper<DO> {
        val field = resolveGetter(getter)
        // Immutable publication. Racing readers can only lose a cache hit.
        val head = bindings?.takeIf { it.count == size }
        var entry = head
        while (entry != null) {
            if (entry.field === field) return field
            entry = entry.next
        }
        bindings = Binding(getter, field, size, head)
        return field
    }

    /** Get a method to retrieve property from DataObject by [name] */
    fun getPropertyGetter(name: String): ((DO) -> Any?)? = get(name)?.run { { Serializer.getValueWithDefinition(this, it, null) } }

    /** Get a method to retrieve property from DataObject by [index] */
    fun getPropertyGetter(index: UInt): ((DO) -> Any?)? = get(index)?.run { { Serializer.getValueWithDefinition(this, it, null) } }
}
