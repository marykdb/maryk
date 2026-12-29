package maryk.core.properties.definitions.wrapper

import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSerializableFlexBytesEncodable
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import kotlin.reflect.KProperty

/**
 * Contains a Flex bytes property [definition] of type [T] which cannot be used in keys or ValueObjects
 * It contains an [index] and [name] to which it is referred inside DataModel, and a [getter]
 * function to retrieve value on dataObject of [DO] in context [CX]
 */
data class FlexBytesDefinitionWrapper<T : Any, TO, CX : IsPropertyContext, D : IsSerializableFlexBytesEncodable<T, CX>, DO : Any> internal constructor(
    override val index: UInt,
    override val name: String,
    override val definition: D,
    override val alternativeNames: Set<String>? = null,
    override val sensitive: Boolean = false,
    override val getter: (DO) -> TO? = { null },
    override val capturer: ((CX, T) -> Unit)? = null,
    override val toSerializable: ((TO?, CX?) -> T?)? = null,
    override val fromSerializable: ((T?) -> TO?)? = null,
    override val shouldSerialize: ((Any) -> Boolean)? = null
) :
    AbstractDefinitionWrapper(index, name, definition),
    ConstructorField<DO, TO>,
    IsReferenceCreator<ValueWithFlexBytesPropertyReference<T, TO, FlexBytesDefinitionWrapper<T, TO, CX, D, DO>, AnyPropertyReference>>,
    IsSerializableFlexBytesEncodable<T, CX> by definition,
    IsSensitiveValueDefinitionWrapper<T, TO & Any, CX, DO> {
    override val graphType = PropRef

    override fun ref(parentRef: AnyPropertyReference?) = cacheRef(parentRef) {
        ValueWithFlexBytesPropertyReference(this, parentRef)
    }

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?
    ) = super<IsSensitiveValueDefinitionWrapper>.compatibleWith(
        definition,
        checkedDataModelNames,
        addIncompatibilityReason,
    )

    // For delegation in definition
    @Suppress("unused")
    operator fun getValue(thisRef: Any?, property: KProperty<*>) = this
}
