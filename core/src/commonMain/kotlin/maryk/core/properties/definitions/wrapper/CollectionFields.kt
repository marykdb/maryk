package maryk.core.properties.definitions.wrapper

import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.SetDefinition

/** Keep the getter type separate from the element type used by item references. */
class ListField<D : Any, E : Any, CX : IsPropertyContext, V : List<E>?> @PublishedApi internal constructor(
    index: UInt, name: String, definition: ListDefinition<E, CX>, getter: KProperty1<D, V>
) : ListDefinitionWrapper<E, E, CX, D>(index, name, definition, getter = getter), ConstructorField<D, V> {
    override operator fun getValue(thisRef: Any, property: KProperty<*>) = this
}

class SetField<D : Any, E : Any, CX : IsPropertyContext, V : Set<E>?> @PublishedApi internal constructor(
    index: UInt, name: String, definition: SetDefinition<E, CX>, getter: KProperty1<D, V>
) : SetDefinitionWrapper<E, CX, D>(index, name, definition, getter = getter), ConstructorField<D, V> {
    override operator fun getValue(thisRef: Any, property: KProperty<*>) = this
}
