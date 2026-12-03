package maryk.datastore.remote

import maryk.core.models.IsRootDataModel
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.query.changes.IndexChange
import maryk.core.query.requests.RequestType
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail

/** Limit derived mutation results to the model reads granted to this caller. */
internal suspend fun redactMutationResponse(
    response: IsResponse,
    authorizer: RemoteStoreAuthorizer?,
    principal: RemoteStorePrincipal,
): IsResponse {
    if (authorizer == null) return response

    suspend fun permitted(model: IsRootDataModel, type: RequestType) = authorizer.authorize(
        RemoteStoreAuthorizationRequest(principal, RemoteStoreOperation.Execute, type, model.Meta.name)
    )

    fun flatten(exception: ValidationException): List<ValidationException> = when (exception) {
        is ValidationUmbrellaException -> exception.exceptions.flatMap(::flatten)
        else -> listOf(exception)
    }

    fun redactFailures(exceptions: List<ValidationException>, canRead: Boolean): List<ValidationException> =
        if (canRead) exceptions else exceptions.flatMap(::flatten).map { exception ->
            if (exception is AlreadyExistsException) InvalidValueException(exception.reference, "duplicate unique value")
            else exception
        }

    @Suppress("UNCHECKED_CAST")
    suspend fun redactMember(member: IsDataModelResponse<*>): IsDataModelResponse<*> {
        return when (member) {
            is AddResponse<*> -> {
                val canRead = permitted(member.dataModel, RequestType.Get)
                (member as AddResponse<IsRootDataModel>).copy(statuses = member.statuses.map { status ->
                    if (status is ValidationFail<*>) ValidationFail<IsRootDataModel>(redactFailures(status.exceptions, canRead))
                    else status
                })
            }
            is ChangeResponse<*> -> {
                val canRead = permitted(member.dataModel, RequestType.Get)
                val canReadChanges = permitted(member.dataModel, RequestType.GetChanges)
                (member as ChangeResponse<IsRootDataModel>).copy(statuses = member.statuses.map { status ->
                    when (status) {
                        is ValidationFail<*> -> ValidationFail<IsRootDataModel>(redactFailures(status.exceptions, canRead))
                        is ChangeSuccess<*> -> ChangeSuccess<IsRootDataModel>(status.version,
                            if (canReadChanges) status.changes else status.changes?.filterNot { it is IndexChange })
                        else -> status
                    }
                })
            }
            is DeleteResponse<*> -> {
                val canRead = permitted(member.dataModel, RequestType.Get)
                (member as DeleteResponse<IsRootDataModel>).copy(statuses = member.statuses.map { status ->
                    if (status is ValidationFail<*>) ValidationFail<IsRootDataModel>(redactFailures(status.exceptions, canRead))
                    else status
                })
            }
            else -> member
        }
    }

    return when (response) {
        is TransactionResponse -> response.copy(responses = response.responses.map { redactMember(it) })
        is AtomicResponse -> response.copy(responses = response.responses.map { redactMember(it) })
        is IsDataModelResponse<*> -> redactMember(response)
        else -> response
    }
}
