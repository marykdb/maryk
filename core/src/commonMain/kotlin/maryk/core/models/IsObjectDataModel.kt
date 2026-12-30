package maryk.core.models

import maryk.core.models.serializers.IsObjectDataModelSerializer
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.IsEmbeddedObjectDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.contextual.ContextualModelReferenceDefinition
import maryk.core.properties.definitions.wrapper.ObjectListDefinitionWrapper
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.exceptions.createValidationUmbrellaException
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.RequestContext
import maryk.core.values.EmptyValueItems
import maryk.core.values.MutableValueItems
import maryk.core.values.ObjectValues

@Suppress("UNCHECKED_CAST")
fun <DO: Any, DM: IsObjectDataModel<DO>> DM.invoke(
    values: ObjectValues<DO, DM>
) = (this as IsTypedObjectDataModel<DO, DM, *, *>).invoke(values)

/**
 * Interface for DataModels which work with objects of type [DO].
 */
interface IsObjectDataModel<DO: Any>: IsTypedDataModel<DO> {
    override val Serializer : IsObjectDataModelSerializer<DO, *, *, *>

    /**
     * Validate a [dataObject] and get reference from [refGetter] if exception needs to be thrown
     * @throws ValidationUmbrellaException if input was invalid
     */
    fun validate(
        dataObject: DO,
        refGetter: () -> IsPropertyReference<DO, IsPropertyDefinition<DO>, *>? = { null }
    ) {
        if (this is ObjectDataModel<DO, *> && objectLayout != null) {
            toValues(dataObject)
            return
        }
        createValidationUmbrellaException(refGetter) { addException ->
            for (it in this) {
                try {
                    it.validate(
                        newValue = Serializer.getValueWithDefinition(it, dataObject, null),
                        parentRefFactory = refGetter
                    )
                } catch (e: ValidationException) {
                    addException(e)
                }
            }
        }
    }
}

/** Create an empty Values object */
fun <DO: Any, DM : IsObjectDataModel<DO>> DM.emptyValues() =
    ObjectValues(this, EmptyValueItems)

/**
 * Converts a DataObject back to ObjectValues
 */
fun <DO : Any, DM : IsObjectDataModel<DO>> DM.asValues(
    dataObject: DO,
    context: RequestContext? = null
): ObjectValues<DO, DM> {
    layoutRow(dataObject)?.let { return ObjectValues(this, it.values, context) }
    val mutableMap = MutableValueItems()

    for (property in this) {
        // The graph decoder expects tagged wire nodes, while the getter returns native definitions.
        if (dataObject is RootPropRefGraph<*> && property === RootPropRefGraph.properties) {
            property.getPropertyAndSerialize(dataObject, null)?.let { mutableMap[property.index] = it }
            continue
        }
        // A request or response getter returns the model. Its decoder expects a model reference.
        if (property.definition is ContextualModelReferenceDefinition<*, *, *> && property.toSerializable != null) {
            property.getPropertyAndSerialize(dataObject, context)?.let { mutableMap[property.index] = it }
            continue
        }
        when (property) {
            is ObjectListDefinitionWrapper<out Any, *, *, *, DO> -> {
                @Suppress("UNCHECKED_CAST")
                val dataModel = (property.definition.valueDefinition as EmbeddedObjectDefinition<Any, IsTypedObjectDataModel<Any, *, *, *>, *, *>).dataModel as IsObjectDataModel<Any>
                property.getter(dataObject)?.let { list ->
                    mutableMap[property.index] = list.map {
                        dataModel.asValues(it, context)
                    }.toList()
                }
            }
            is IsEmbeddedObjectDefinition<*, *, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                val dataModel = property.dataModel as IsObjectDataModel<in Any>
                property.getter(dataObject)?.let {
                    mutableMap[property.index] = dataModel.asValues(it, context)
                }
            }
            else -> property.getter(dataObject)?.let {
                mutableMap[property.index] = it
            }
        }
    }

    return ObjectValues(this, mutableMap, context)
}

/** Preserve the DTO type across the runtime check on the model's implementation. */
internal fun <D : Any> IsObjectDataModel<D>.layoutRow(value: D) =
    if (this is ObjectDataModel<D, *> && objectLayout != null) toValues(value) else null
