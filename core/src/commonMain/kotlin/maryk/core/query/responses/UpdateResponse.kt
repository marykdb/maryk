package maryk.core.query.responses

import maryk.core.exceptions.RequestException
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.wrapper.MultiTypeDefinitionWrapper
import maryk.core.properties.types.TypedValue
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.validateChangeReferences
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.query.responses.updates.UpdateResponseType
import maryk.core.query.responses.updates.mapOfUpdateResponses
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/**
 * Received an update response
 * Contains an id to listener which sent this response.
 */
data class UpdateResponse<DM: IsRootDataModel>(
    override val dataModel: DM,
    val update: IsUpdateResponse<DM>
): IsDataResponse<DM>, IsDataModelResponse<DM>, IsStoreRequest<DM, ProcessResponse<DM>> {
    /** Validate typed operands before a store or encoder interprets their numeric field indices. */
    fun validateFieldReferences() {
        when (val event = update) {
            is AdditionUpdate -> if (event.values.dataModel !== dataModel) {
                throw RequestException("Replicated values belong to a different model from ${dataModel.Meta.name}")
            }
            is ChangeUpdate -> dataModel.validateChangeReferences(event.changes)
            is InitialChangesUpdate -> for (record in event.changes) {
                for (revision in record.changes) dataModel.validateChangeReferences(revision.changes)
            }
        }
    }

    companion object : SimpleQueryModel<UpdateResponse<*>>() {
        val dataModel by addDataModel({
            it.validateFieldReferences()
            it.dataModel
        }, 1u)
        val update =
            MultiTypeDefinitionWrapper(
                2u,
                "update",
                InternalMultiTypeDefinition(
                    typeEnum = UpdateResponseType,
                    definitionMap = mapOfUpdateResponses
                ),
                getter = UpdateResponse<*>::update,
                toSerializable = { value, _ ->
                    value?.let { TypedValue(value.type, value) }
                },
                fromSerializable = { it?.value }
            ).also(::addSingle)

        override fun invoke(values: ObjectValues<UpdateResponse<*>, IsObjectDataModel<UpdateResponse<*>>>): UpdateResponse<IsRootDataModel> =
            values.construct(
                dataModel,
                UpdateResponse<IsRootDataModel>::update,
                ::UpdateResponse
            )
    }
}
