package maryk.core.properties

import maryk.core.models.BaseDataModel
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.definitions.wrapper.AnyTypedDefinitionWrapper

/**
 * Append-only property registry used while decoding a model. Context capturers may already hold
 * references to registered properties, so removal is unsupported. [addAll] registers a batch
 * together or restores the previous registry when a definition fails validation.
 */
class MutablePropertiesCollection<DO: Any> : BaseDataModel<DO>(), MutableCollection<AnyTypedDefinitionWrapper<DO>> {
    override val Serializer: IsDataModelSerializer<*, *, *>
        get() = throw UnsupportedOperationException("A property registry has no model serializer")

    override fun add(element: AnyTypedDefinitionWrapper<DO>): Boolean {
        this.addSingle(propertyDefinitionWrapper = element)
        return true
    }

    override fun addAll(elements: Collection<AnyTypedDefinitionWrapper<DO>>) = appendPropertyBatch(elements)

    override fun clear() {
        if (isNotEmpty()) rejectRemoval()
    }

    override fun remove(element: AnyTypedDefinitionWrapper<DO>) = if (element in this) rejectRemoval() else false
    override fun removeAll(elements: Collection<AnyTypedDefinitionWrapper<DO>>) =
        if (any { it in elements }) rejectRemoval() else false
    override fun retainAll(elements: Collection<AnyTypedDefinitionWrapper<DO>>) =
        if (any { it !in elements }) rejectRemoval() else false

    private fun rejectRemoval(): Nothing = throw UnsupportedOperationException("Registered model properties cannot be removed")
}
