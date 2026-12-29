package maryk.core.properties.definitions.wrapper

import maryk.core.models.BaseDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsFixedStorageBytesEncodable
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSerializableFixedBytesEncodable
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.ValueWithFixedBytesPropertyReference
import kotlin.reflect.KProperty

/**
 * Contains a Fixed Bytes property [definition] of [D] which can be used for keys.
 * It contains an [index] and [name] to which it is referred inside DataModel, and a [getter]
 * function to retrieve value on dataObject of [DO] in context [CX]
 */
data class FixedBytesDefinitionWrapper<T : Any, TO, CX : IsPropertyContext, out D : IsSerializableFixedBytesEncodable<T, CX>, DO : Any> internal constructor(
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
    IsReferenceCreator<ValueWithFixedBytesPropertyReference<T, TO, FixedBytesDefinitionWrapper<T, TO, CX, D, DO>, AnyPropertyReference>>,
    IsSerializableFixedBytesEncodable<T, CX> by definition,
    IsSensitiveValueDefinitionWrapper<T, TO & Any, CX, DO>,
    IsFixedStorageBytesEncodable<T> {
    override val graphType = PropRef

    override fun ref(parentRef: AnyPropertyReference?) = cacheRef(parentRef) {
        ValueWithFixedBytesPropertyReference(this, parentRef)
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
    operator fun getValue(thisRef: BaseDataModel<DO>, property: KProperty<*>) = this
}
