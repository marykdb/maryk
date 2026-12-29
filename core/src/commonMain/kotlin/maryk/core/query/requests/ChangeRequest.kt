package maryk.core.query.requests

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.list
import maryk.core.query.changes.DataObjectChange
import maryk.core.query.requests.RequestType.Change
import maryk.core.query.responses.ChangeResponse
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/**
 * Creates a request to change DataObjects with [objectChanges] in a Store.
 */
fun <DM : IsRootDataModel> DM.change(vararg objectChanges: DataObjectChange<DM>) =
    ChangeRequest(this, objectChanges.toList())

/** A Request to change DataObjects for [dataModel] with [objects] */
data class ChangeRequest<DM : IsRootDataModel> internal constructor(
    override val dataModel: DM,
    val objects: List<DataObjectChange<DM>>
) : IsStoreRequest<DM, ChangeResponse<DM>>, IsTransportableRequest<ChangeResponse<DM>> {
    override val requestType = Change
    override val responseModel = ChangeResponse

    init {
        if (objects.size.toUInt() > MAX_REQUEST_BATCH_SIZE) {
            throw RequestException("Change object count ${objects.size} exceeds maximum $MAX_REQUEST_BATCH_SIZE")
        }
        validateRequestReferences()
    }

    companion object : QueryModel<ChangeRequest<*>, Companion>() {
        val to by addDataModel { it.dataModel }
        val objects by list(
            index = 2u,
            getter = ChangeRequest<*>::objects,
            maxSize = MAX_REQUEST_BATCH_SIZE,
            valueDefinition = EmbeddedObjectDefinition(
                dataModel = { DataObjectChange }
            )
        )

        override fun invoke(values: ObjectValues<ChangeRequest<*>, Companion>): ChangeRequest<IsRootDataModel> =
            values.construct(
                to,
                ChangeRequest<IsRootDataModel>::objects,
                ::ChangeRequest
            )
    }
}
