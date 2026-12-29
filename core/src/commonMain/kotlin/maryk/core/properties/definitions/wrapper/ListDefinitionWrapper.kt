package maryk.core.properties.definitions.wrapper

import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.graph.PropRefGraphType.PropRef
import kotlin.reflect.KProperty

/**
 * Contains a List property [definition] which contains items of type [T]
 * It contains an [index] and [name] to which it is referred inside DataModel, and a [getter]
 * function to retrieve value on dataObject of [DO] in context [CX]
 */
open class ListDefinitionWrapper<T : Any, TO : Any, CX : IsPropertyContext, DO : Any> internal constructor(
    final override val index: UInt,
    final override val name: String,
    final override val definition: IsListDefinition<T, CX>,
    final override val alternativeNames: Set<String>? = null,
    final override val getter: (DO) -> List<TO>? = { null },
    final override val capturer: ((CX, List<T>) -> Unit)? = null,
    final override val toSerializable: ((List<TO>?, CX?) -> List<T>?)? = null,
    final override val fromSerializable: ((List<T>?) -> List<TO>?)? = null,
    final override val shouldSerialize: ((Any) -> Boolean)? = null
) :
    AbstractDefinitionWrapper(index, name, definition),
    IsListDefinition<T, CX> by definition,
    IsListDefinitionWrapper<T, TO, IsListDefinition<T, CX>, CX, DO> {
    override val graphType = PropRef

    // For delegation in definition
    @Suppress("unused")
    open operator fun getValue(thisRef: Any, property: KProperty<*>): ListDefinitionWrapper<T, TO, CX, DO> = this

    // Retain the original value API when specializing the getter's collection type.
    operator fun component1() = index
    operator fun component2() = name
    operator fun component3() = definition
    operator fun component4() = alternativeNames
    operator fun component5() = getter
    operator fun component6() = capturer
    operator fun component7() = toSerializable
    operator fun component8() = fromSerializable
    operator fun component9() = shouldSerialize

    internal fun copy(
        index: UInt = this.index,
        name: String = this.name,
        definition: IsListDefinition<T, CX> = this.definition,
        alternativeNames: Set<String>? = this.alternativeNames,
        getter: (DO) -> List<TO>? = this.getter,
        capturer: ((CX, List<T>) -> Unit)? = this.capturer,
        toSerializable: ((List<TO>?, CX?) -> List<T>?)? = this.toSerializable,
        fromSerializable: ((List<T>?) -> List<TO>?)? = this.fromSerializable,
        shouldSerialize: ((Any) -> Boolean)? = this.shouldSerialize,
    ) = ListDefinitionWrapper(
        index, name, definition, alternativeNames, getter, capturer, toSerializable, fromSerializable, shouldSerialize
    )

    override fun equals(other: Any?) = this === other || other is ListDefinitionWrapper<*, *, *, *> &&
        index == other.index && name == other.name && definition == other.definition &&
        alternativeNames == other.alternativeNames && getter == other.getter && capturer == other.capturer &&
        toSerializable == other.toSerializable && fromSerializable == other.fromSerializable &&
        shouldSerialize == other.shouldSerialize

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + definition.hashCode()
        result = 31 * result + alternativeNames.hashCode()
        result = 31 * result + getter.hashCode()
        result = 31 * result + capturer.hashCode()
        result = 31 * result + toSerializable.hashCode()
        result = 31 * result + fromSerializable.hashCode()
        result = 31 * result + shouldSerialize.hashCode()
        return result
    }

    override fun toString() = "ListDefinitionWrapper(index=$index, name=$name, definition=$definition, " +
        "alternativeNames=$alternativeNames, getter=$getter, capturer=$capturer, toSerializable=$toSerializable, " +
        "fromSerializable=$fromSerializable, shouldSerialize=$shouldSerialize)"
}
