package maryk.core.models

import maryk.core.definitions.MarykPrimitive
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.PropertyReferenceMarker
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsDefinitionWithDataModel
import maryk.core.properties.definitions.IsEmbeddedDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.references.AnyOutPropertyReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.ListAnyItemReference
import maryk.core.properties.references.ListItemReference
import maryk.core.properties.references.MapAnyValueReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.references.TypedValueReference
import maryk.core.values.IsValueItems
import maryk.core.values.MutableValueItems
import maryk.core.values.ValueItem

/**
 * Interface for any DataModel.
 * Contains methods to get its properties by name or index.
 */
@PropertyReferenceMarker
interface IsDataModel {
    val Serializer : IsDataModelSerializer<*, *, *>

    /** Get the definition with a property [name] */
    operator fun get(name: String): IsDefinitionWrapper<*, *, *, *>?

    /** Get the definition with a property [index] */
    operator fun get(index: UInt): IsDefinitionWrapper<*, *, *, *>?

    /** Get PropertyReference by [referenceName] */
    fun getPropertyReferenceByName(
        referenceName: String,
        context: IsPropertyContext? = null
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *>

    /** Get PropertyReference by bytes from [reader] with [length] */
    fun getPropertyReferenceByBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext? = null
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *>

    /** Get PropertyReference by storage bytes from [reader] with [length] */
    fun getPropertyReferenceByStorageBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext? = null
    ): IsPropertyReference<*, IsPropertyDefinition<*>, *>

    /**
     * Checks if the DataModel is compatible with [propertyReference]
     * This is useful to test if reference is compatible after migration with already stored model.
     * This result can be used to know if an index has to be indexed with existing values.
     */
    fun compatibleWithReference(propertyReference: AnyPropertyReference): Boolean {
        // Follow the stored definition at every step. A variant or collection item can
        // change the owner of the next field, even when both owners use the same index.
        var stored: IsPropertyDefinition<*>? = null
        for (reference in propertyReference.unwrap()) {
            stored = when (reference) {
                is IsPropertyReferenceForValues<*, *, *, *> -> {
                    val owner = if (stored == null) this else
                        (stored as? IsDefinitionWithDataModel<*>)?.dataModel ?: return false
                    val definition = owner[reference.index]?.definition ?: return false
                    if (reference.propertyDefinition is IsEmbeddedDefinition<*> && definition !is IsEmbeddedDefinition<*>) {
                        return false
                    }
                    definition
                }
                is TypedValueReference<*, *, *> ->
                    (stored as? IsMultiTypeDefinition<*, *, *>)?.definition(reference.type.index) ?: return false
                is SimpleTypedValueReference<*, *, *> ->
                    (stored as? IsMultiTypeDefinition<*, *, *>)?.definition(reference.type.index) ?: return false
                is MapValueReference<*, *, *>, is MapAnyValueReference<*, *, *> ->
                    (stored as? IsMapDefinition<*, *, *>)?.valueDefinition ?: return false
                is ListItemReference<*, *>, is ListAnyItemReference<*, *> ->
                    (stored as? IsCollectionDefinition<*, *, *, *>)?.valueDefinition ?: return false
                else -> stored
            }
        }
        return true
    }

    /** Collects DataModels and Enums of the current data model into a mutable list. */
    fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>)
}

/**
 * Get property reference fetcher of this DataModel with [referenceGetter]
 * Optionally pass an already resolved [parent]
 * For Strongly typed reference notation
 */
operator fun <T : Any, DM: IsDataModel, W : IsPropertyDefinition<T>, R : IsPropertyReference<T, W, *>> DM.invoke(
    parent: AnyOutPropertyReference? = null,
    referenceGetter: DM.() -> (AnyOutPropertyReference?) -> R
) = referenceGetter(this)(parent)
