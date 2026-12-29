package maryk.core.query.requests

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.contextual.ContextualReferenceDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.UInt64
import maryk.core.properties.types.validateKeys
import maryk.core.query.RequestContext
import maryk.core.query.requests.RequestType.Delete
import maryk.core.query.responses.DeleteResponse
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/**
 * Creates a Request to delete [objectsToDelete] from [DM]. If [hardDelete] is false the data will still exist but is
 * not possible to request from server.
 */
fun <DM : IsRootDataModel> DM.delete(
    vararg objectsToDelete: Key<DM>,
    hardDelete: Boolean = false,
) = DeleteRequest(this, objectsToDelete.toList(), hardDelete)

/**
 * Creates a version-guarded delete request for one object. The separate overload preserves the
 * binary signature of the original delete helper for existing clients.
 */
fun <DM : IsRootDataModel> DM.delete(
    vararg objectsToDelete: Key<DM>,
    hardDelete: Boolean = false,
    lastVersion: ULong?,
) = DeleteRequest(this, objectsToDelete.toList(), hardDelete, lastVersion)

/**
 * A Request to delete [keys] from [dataModel]. If [hardDelete] is false the data will still exist but is
 * not possible to request from server.
 */
data class DeleteRequest<DM : IsRootDataModel> internal constructor(
    override val dataModel: DM,
    val keys: List<Key<DM>>,
    val hardDelete: Boolean,
    /** Optional optimistic-concurrency guard, applied to every key in this request. */
    val lastVersion: ULong? = null,
) : IsStoreRequest<DM, DeleteResponse<DM>>, IsTransportableRequest<DeleteResponse<DM>> {
    override val requestType = Delete
    override val responseModel = DeleteResponse

    init {
        if (keys.size.toUInt() > MAX_REQUEST_BATCH_SIZE) {
            throw RequestException("Delete key count ${keys.size} exceeds maximum $MAX_REQUEST_BATCH_SIZE")
        }
        if (lastVersion != null && keys.size != 1) {
            throw RequestException("A guarded delete requires exactly one key")
        }
        dataModel.validateKeys(keys)
    }

    companion object : QueryModel<DeleteRequest<*>, Companion>() {
        val from by addDataModel { it.dataModel }
        val keys by list(
            index = 2u,
            getter = DeleteRequest<*>::keys,
            maxSize = MAX_REQUEST_BATCH_SIZE,
            valueDefinition = ContextualReferenceDefinition<RequestContext>(
                contextualResolver = {
                    it?.dataModel as? IsRootDataModel ?: throw ContextNotFoundException()
                }
            )
        )

        val hardDelete by boolean(
            index = 3u,
            getter = DeleteRequest<*>::hardDelete,
            default = false
        )

        val lastVersion by number(4u, DeleteRequest<*>::lastVersion, UInt64, required = false)

        override fun invoke(values: ObjectValues<DeleteRequest<*>, Companion>): DeleteRequest<IsRootDataModel> =
            values.construct(
                from,
                DeleteRequest<IsRootDataModel>::keys,
                DeleteRequest<IsRootDataModel>::hardDelete,
                DeleteRequest<IsRootDataModel>::lastVersion,
                ::DeleteRequest
            )
    }
}
