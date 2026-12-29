package maryk.core.properties.definitions.wrapper

import maryk.core.definitions.MarykPrimitive
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.references.AnyOutPropertyReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.SetReference
import kotlin.reflect.KProperty

/**
 * Contains a Set property [definition] containing type [T]
 * It contains an [index] and [name] to which it is referred inside DataModel, and a [getter]
 * function to retrieve value on dataObject of [DO] in context [CX]
 */
open class SetDefinitionWrapper<T : Any, CX : IsPropertyContext, DO : Any> internal constructor(
    final override val index: UInt,
    final override val name: String,
    final override val definition: IsSetDefinition<T, CX>,
    final override val alternativeNames: Set<String>? = null,
    final override val getter: (DO) -> Set<T>? = { null },
    final override val capturer: ((CX, Set<T>) -> Unit)? = null,
    final override val toSerializable: ((Set<T>?, CX?) -> Set<T>?)? = null,
    final override val fromSerializable: ((Set<T>?) -> Set<T>?)? = null,
    final override val shouldSerialize: ((Any) -> Boolean)? = null
) :
    AbstractDefinitionWrapper(index, name, definition),
    IsReferenceCreator<SetReference<T, CX>>,
    IsSetDefinition<T, CX> by definition,
    IsChangeableValueDefinition<Set<T>, CX>,
    IsDefinitionWrapper<Set<T>, Set<T>, CX, DO> {
    override val graphType = PropRef

    override fun ref(parentRef: AnyPropertyReference?) = cacheRef(parentRef) {
        SetReference(this, parentRef as CanHaveComplexChildReference<*, *, *, *>?)
    }

    /** Get a reference to a specific set item by [value] with optional [parentRef] */
    private fun itemRef(value: T, parentRef: AnyPropertyReference? = null) =
        this.ref(parentRef).let { ref ->
            this.definition.itemRef(value, ref)
        }

    /** Get a reference to any set item with optional [parentRef] */
    private fun anyItemReference(parentRef: AnyPropertyReference? = null): SetAnyValueReference<T, CX> = this.ref(parentRef).let { ref ->
        this.definition.anyItemRef(ref)
    }

    /** Select a set item reference for [item]. */
    infix fun item(item: T): IsReferenceCreator<SetItemReference<T, *>> =
        IsReferenceCreator { this.itemRef(item, it) }

    /** @deprecated Use [item]. */
    @Deprecated("Use item(item)", ReplaceWith("item(item)::ref"))
    infix fun refAt(item: T): (AnyOutPropertyReference?) -> SetItemReference<T, *> =
        { this.item(item).ref(it) }

    /** For quick notation to get any set item reference. */
    fun any(): (AnyOutPropertyReference?) -> SetAnyValueReference<T, CX> =
        this::anyItemReference

    /** @deprecated Use [any]. */
    @Deprecated("Use any()", ReplaceWith("any()"))
    fun refToAny(): (AnyOutPropertyReference?) -> SetAnyValueReference<T, CX> = any()

    // For delegation in definition
    @Suppress("unused")
    open operator fun getValue(thisRef: Any, property: KProperty<*>): SetDefinitionWrapper<T, CX, DO> = this

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?
    ): Boolean {
        return super<IsSetDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason) &&
            super<IsChangeableValueDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason) &&
            super<IsDefinitionWrapper>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)
    }

    override fun validateWithRef(
        previousValue: Set<T>?,
        newValue: Set<T>?,
        refGetter: () -> IsPropertyReference<Set<T>, IsPropertyDefinition<Set<T>>, *>?
    ) {
        super<IsSetDefinition>.validateWithRef(previousValue, newValue, refGetter)
        super<IsChangeableValueDefinition>.validateWithRef(previousValue, newValue, refGetter)
        super<IsDefinitionWrapper>.validateWithRef(previousValue, newValue, refGetter)
    }

    override fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>) {
        super<IsSetDefinition>.getAllDependencies(dependencySet)
    }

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
        definition: IsSetDefinition<T, CX> = this.definition,
        alternativeNames: Set<String>? = this.alternativeNames,
        getter: (DO) -> Set<T>? = this.getter,
        capturer: ((CX, Set<T>) -> Unit)? = this.capturer,
        toSerializable: ((Set<T>?, CX?) -> Set<T>?)? = this.toSerializable,
        fromSerializable: ((Set<T>?) -> Set<T>?)? = this.fromSerializable,
        shouldSerialize: ((Any) -> Boolean)? = this.shouldSerialize,
    ) = SetDefinitionWrapper(
        index, name, definition, alternativeNames, getter, capturer, toSerializable, fromSerializable, shouldSerialize
    )

    override fun equals(other: Any?) = this === other || other is SetDefinitionWrapper<*, *, *> &&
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

    override fun toString() = "SetDefinitionWrapper(index=$index, name=$name, definition=$definition, " +
        "alternativeNames=$alternativeNames, getter=$getter, capturer=$capturer, toSerializable=$toSerializable, " +
        "fromSerializable=$fromSerializable, shouldSerialize=$shouldSerialize)"
}
