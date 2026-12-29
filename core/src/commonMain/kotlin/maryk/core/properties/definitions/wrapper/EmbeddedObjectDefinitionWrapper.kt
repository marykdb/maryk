@file:OptIn(ExperimentalTypeInference::class)

package maryk.core.properties.definitions.wrapper

import maryk.core.models.IsTypedObjectDataModel
import maryk.core.models.ValuesCollectorContext
import maryk.core.models.invoke
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedObjectDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.references.AnyOutPropertyReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.properties.references.EmbeddedObjectPropertyRef
import maryk.core.properties.references.IsPropertyReference
import maryk.core.values.AbstractValues
import maryk.core.values.ObjectValues
import maryk.core.values.ValueItem
import kotlin.experimental.ExperimentalTypeInference
import kotlin.jvm.JvmName
import kotlin.reflect.KProperty

/**
 * Contains a Embedded Object property [definition] containing DataObjects of [EODO] in a BaseDataModel of [DM]
 * It contains an [index] and [name] to which it is referred inside ObjectDataModel and a [getter]
 * function to retrieve value on dataObject of [DO]
 * It has an input context of [CXI] and the functions take context of [CX] so contexts can be transformed
 * to be relevant to the Embedded Object
 */
data class EmbeddedObjectDefinitionWrapper<
    EODO : Any,
    TO,
    DM : IsTypedObjectDataModel<EODO, *, CXI, CX>,
    CXI : IsPropertyContext, CX : IsPropertyContext, in DO : Any
> internal constructor(
    override val index: UInt,
    override val name: String,
    override val definition: IsEmbeddedObjectDefinition<EODO, DM, CXI, CX>,
    override val alternativeNames: Set<String>? = null,
    override val getter: (DO) -> TO? = { null },
    override val capturer: ((CXI, EODO) -> Unit)? = null,
    override val toSerializable: ((TO?, CXI?) -> EODO?)? = null,
    override val fromSerializable: ((EODO?) -> TO?)? = null,
    override val shouldSerialize: ((Any) -> Boolean)? = null
) :
    AbstractDefinitionWrapper(index, name, definition),
    ConstructorField<DO, TO>,
    IsReferenceCreator<EmbeddedObjectPropertyRef<EODO, TO, DM, CXI, CX>>,
    IsEmbeddedObjectDefinition<EODO, DM, CXI, CX> by definition,
    IsDefinitionWrapper<EODO, TO & Any, CXI, DO> {
    override val graphType = PropRef

    override fun ref(parentRef: AnyPropertyReference?) = cacheRef(parentRef) {
        EmbeddedObjectPropertyRef(
            this,
            parentRef?.let {
                it as CanHaveComplexChildReference<*, *, *, *>
            }
        )
    }

    /** Assign prebuilt child values in a builder or return the item for explicit construction. */
    infix fun with(value: ObjectValues<EODO, DM>?) = value?.let {
        require(it.dataModel === definition.dataModel) { "Embedded values for $name belong to a different model" }
        ValueItem(index, it).also { item -> ValuesCollectorContext.add(this, item) }
    }

    /** Shorthand for inline embedded values: property += { ... } */
    operator fun plusAssign(block: DM.() -> Unit) {
        val dm = this.definition.dataModel
        val items = ValuesCollectorContext.collect(dm, ValuesCollectorContext.currentSetDefaults()) {
            dm.block()
        }
        items.fillWithPairs(dm, emptyArray(), ValuesCollectorContext.currentSetDefaults())
        ValuesCollectorContext.add(this, ValueItem(this.index, ObjectValues(dm, items)))
    }

    /** Get a top level reference on a model with [propertyDefinitionGetter] */
    infix fun <T : Any, W : IsDefinitionWrapper<T, *, *, AbstractValues<*, *>>> ref(
        propertyDefinitionGetter: DM.() -> W
    ): (AnyOutPropertyReference?) -> IsPropertyReference<T, W, *> =
        {
            @Suppress("UNCHECKED_CAST")
            propertyDefinitionGetter(
                this.definition.dataModel
            ).ref(this.ref(it)) as IsPropertyReference<T, W, *>
        }

    /** Select a child property and preserve its concrete reference type and parent path. */
    @OverloadResolutionByLambdaReturnType
    @JvmName("invokePropertySelection")
    operator fun <R : IsPropertyReference<*, *, *>> invoke(
        selector: DM.() -> IsReferenceCreator<R>
    ): (AnyOutPropertyReference?) -> R = { parent ->
        selector(definition.dataModel).ref(ref(parent))
    }

    /** For quick notation to fetch property references with [referenceGetter] within embedded object */
    operator fun <T : Any, W : IsPropertyDefinition<T>, R : IsPropertyReference<T, W, *>> invoke(
        referenceGetter: DM.() -> (AnyOutPropertyReference?) -> R
    ): (AnyOutPropertyReference?) -> R =
        { this.definition.dataModel(this.ref(it), referenceGetter) }

    // For delegation in definition
    @Suppress("unused")
    operator fun getValue(thisRef: Any, property: KProperty<*>) = this

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?
    ): Boolean {
        return super<IsDefinitionWrapper>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason) && super<IsEmbeddedObjectDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)
    }
}
