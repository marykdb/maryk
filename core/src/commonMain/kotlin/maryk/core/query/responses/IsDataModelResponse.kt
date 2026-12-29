package maryk.core.query.responses

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.DefNotFoundException
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.contextual.ContextualModelReferenceDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.AuthFail
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsResponseStatus
import maryk.core.query.responses.statuses.RequestFail
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.StatusType
import maryk.core.query.responses.statuses.StatusType.ADD_SUCCESS
import maryk.core.query.responses.statuses.StatusType.ALREADY_EXISTS
import maryk.core.query.responses.statuses.StatusType.AUTH_FAIL
import maryk.core.query.responses.statuses.StatusType.CHANGE_SUCCESS
import maryk.core.query.responses.statuses.StatusType.DELETE_SUCCESS
import maryk.core.query.responses.statuses.StatusType.DOES_NOT_EXIST
import maryk.core.query.responses.statuses.StatusType.REQUEST_FAIL
import maryk.core.query.responses.statuses.StatusType.SERVER_FAIL
import maryk.core.query.responses.statuses.StatusType.VALIDATION_FAIL
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.SimpleObjectValues

/** A response for a data operation on a DataModel */
interface IsDataModelResponse<out DM : IsRootDataModel> : IsResponse {
    val dataModel: DM
}

internal fun <DM : IsDataModelResponse<*>> IsObjectDataModel<DM>.addDataModel(
    getter: (DM) -> IsRootDataModel?,
    index: UInt = 1u
) =
    this.contextual(
        index = index,
        definition = ContextualModelReferenceDefinition<IsRootDataModel, RequestContext>(
            contextualResolver = { context, name ->
                context?.let {
                    @Suppress("UNCHECKED_CAST")
                    it.dataModels[name] as? IsDataModelReference<IsRootDataModel>
                        ?: throw DefNotFoundException("ObjectDataModel of name $name not found on dataModels")
                } ?: throw ContextNotFoundException()
            }
        ),
        getter = getter,
        toSerializable = { value: IsRootDataModel?, _ ->
            value?.let {
                DataModelReference(it.Meta.name) { it }
            }
        },
        fromSerializable = { it?.get?.invoke() },
        capturer = { context, value ->
            context.dataModel = value.get()
        }
    )

internal val statusesMultiType = InternalMultiTypeDefinition(
    typeEnum = StatusType,
    definitionMap = mapOf(
        ADD_SUCCESS to EmbeddedObjectDefinition(dataModel = { AddSuccess }),
        CHANGE_SUCCESS to EmbeddedObjectDefinition(dataModel = { ChangeSuccess }),
        DELETE_SUCCESS to EmbeddedObjectDefinition(dataModel = { DeleteSuccess }),
        AUTH_FAIL to EmbeddedObjectDefinition(dataModel = { AuthFail }),
        REQUEST_FAIL to EmbeddedObjectDefinition(dataModel = { RequestFail }),
        SERVER_FAIL to EmbeddedObjectDefinition(dataModel = { ServerFail }),
        VALIDATION_FAIL to EmbeddedObjectDefinition(dataModel = { ValidationFail }),
        ALREADY_EXISTS to EmbeddedObjectDefinition(dataModel = { AlreadyExists }),
        DOES_NOT_EXIST to EmbeddedObjectDefinition(dataModel = { DoesNotExist })
    )
)

// Protobuf omits empty repeated fields. Check each decoded variant before exposing the list.
internal inline fun <
    D : IsDataModelResponse<*>, T : TypedValue<StatusType, IsResponseStatus>, reified S : IsResponseStatus, R : D
> SimpleObjectValues<D>.construct(
    model: IsDefinitionWrapper<*, IsRootDataModel, *, D>,
    statuses: ListDefinitionWrapper<TypedValue<StatusType, IsResponseStatus>, T, *, D>,
    make: (IsRootDataModel, List<S>) -> R
): R = make(
    required(model),
    optional(statuses)?.map {
        val status = it.value
        require(status is S) { "Unexpected response status ${status.statusType}" }
        status
    }.orEmpty()
)
