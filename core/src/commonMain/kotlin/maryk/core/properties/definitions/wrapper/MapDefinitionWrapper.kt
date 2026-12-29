package maryk.core.properties.definitions.wrapper

import maryk.core.definitions.MarykPrimitive
import maryk.core.models.BaseDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.exceptions.PropertyConversionDirection
import maryk.core.properties.exceptions.PropertyConversionException
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapReference
import kotlin.reflect.KProperty

/**
 * Contains a Map property [definition] which contains keys [K] and values [V]
 * It contains an [index] and [name] to which it is referred inside DataModel, and a [getter]
 * function to retrieve value on dataObject of [DO] in context [CX]
 */
data class MapDefinitionWrapper<K : Any, V : Any, TO, CX : IsPropertyContext, DO : Any> internal constructor(
    override val index: UInt,
    override val name: String,
    override val definition: IsMapDefinition<K, V, CX>,
    override val alternativeNames: Set<String>? = null,
    override val getter: (DO) -> TO? = { null },
    override val capturer: ((CX, Map<K, V>) -> Unit)? = null,
    override val toSerializable: ((TO?, CX?) -> Map<K, V>?)? = null,
    override val fromSerializable: ((Map<K, V>?) -> TO?)? = null,
    override val shouldSerialize: ((Any) -> Boolean)? = null
) :
    AbstractDefinitionWrapper(index, name, definition),
    ConstructorField<DO, TO>,
    IsReferenceCreator<MapReference<K, V, CX>>,
    IsMapDefinition<K, V, CX> by definition,
    IsChangeableValueDefinition<Map<K, V>, CX>,
    IsMapDefinitionWrapper<K, V, TO & Any, CX, DO> {
    override val graphType = PropRef

    @Suppress("UNCHECKED_CAST")
    override fun ref(parentRef: AnyPropertyReference?): MapReference<K, V, CX> = cacheRef(parentRef) {
        MapReference(
            this as MapDefinitionWrapper<K, V, Any, CX, *>,
            parentRef as CanHaveComplexChildReference<*, *, *, *>?
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun getPropertyAndSerialize(dataObject: DO, context: CX?): Map<K, V>? {
        val value = getter(dataObject)
        val converter = toSerializable
        return try {
            if (converter != null) {
                converter.invoke(value, context)
            } else {
                value as? Map<K, V>
            }
        } catch (error: ClassCastException) {
            throw PropertyConversionException(
                propertyName = name,
                direction = PropertyConversionDirection.TO_SERIALIZABLE,
                inputType = value?.let { it::class.simpleName }.orEmpty().ifEmpty { "unknown" },
                cause = error,
            )
        }
    }

    // For delegation in definition
    @Suppress("unused")
    operator fun getValue(thisRef: BaseDataModel<DO>, property: KProperty<*>) = this

    override fun validateWithRef(
        previousValue: Map<K, V>?,
        newValue: Map<K, V>?,
        refGetter: () -> IsPropertyReference<Map<K, V>, IsPropertyDefinition<Map<K, V>>, *>?
    ) {
        super<IsMapDefinitionWrapper>.validateWithRef(previousValue, newValue, refGetter)
        super<IsMapDefinition>.validateWithRef(previousValue, newValue, refGetter)
    }

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?
    ): Boolean {
        return super<IsMapDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason) &&
                super<IsMapDefinitionWrapper>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)
    }

    override fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>) {
        super<IsMapDefinition>.getAllDependencies(dependencySet)
    }
}
