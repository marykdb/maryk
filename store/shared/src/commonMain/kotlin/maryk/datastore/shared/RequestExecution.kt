package maryk.datastore.shared

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.change
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.requests.GetUpdateHistoryRequest
import maryk.core.query.requests.ScanChangesRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanUpdateHistoryRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.requests.delete
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.values.copyWithOwnedValues

enum class RequestExecutionKind {
    Read,
    Mutation,
}

/**
 * Give a store-owned worker a cancellation signal scoped to one call. Watching the caller's
 * completion directly can deadlock when its finally block waits for the worker to release the
 * store. This child has no cleanup of its own, so it completes as soon as cancellation starts.
 */
internal suspend fun <T> withRequestLifetime(submit: suspend (Job) -> T): T {
    val lifetime = Job(currentCoroutineContext()[Job])
    try {
        lifetime.ensureActive()
        return submit(lifetime)
    } finally {
        lifetime.cancel()
    }
}

internal val Any.isOrdinaryRead: Boolean
    get() = when (this) {
        is GetRequest<*>,
        is GetChangesRequest<*>,
        is GetUpdatesRequest<*>,
        is GetUpdateHistoryRequest<*>,
        is ScanRequest<*>,
        is ScanChangesRequest<*>,
        is ScanUpdateHistoryRequest<*>,
        is ScanUpdatesRequest<*> -> true
        else -> false
    }

val Any.requestExecutionKind: RequestExecutionKind
    get() = when (this) {
        is StateBackupRequest,
        is HistoryBackupCoverageRequest,
        is VerifyRestoreTargetAbsenceRequest,
        is VerifyRestoreTargetEmptyRequest,
        is RetainedDeletedHistoryRequest,
        is HistoryAllocationsRequest,
        is VerifiedUpdateHistoryRequest<*> -> RequestExecutionKind.Read
        is AddRequest<*>,
        is ChangeRequest<*>,
        is DeleteRequest<*> -> RequestExecutionKind.Mutation
        else -> if (isOrdinaryRead) RequestExecutionKind.Read else RequestExecutionKind.Mutation
    }


/** Own built-in write operands before validation and before the request can wait in the store queue. */
@Suppress("UNCHECKED_CAST")
internal fun <RQ : IsStoreRequest<*, *>> RQ.snapshotMutationInput(): RQ = when (this) {
    is AddRequest<*> -> snapshotAddInput()
    is ChangeRequest<*> -> snapshotChangeInput()
    is DeleteRequest<*> -> snapshotDeleteInput()
    is UpdateResponse<*> -> snapshotUpdateInput()
    else -> this
} as RQ

/** Own built-in fetch inputs before the caller can resume while the request waits. */
@Suppress("UNCHECKED_CAST")
internal fun <RQ : IsStoreRequest<*, *>> RQ.snapshotQueryInput(): RQ =
    if (this is IsFetchRequest<*, *>) copyWithOwnedFetch() as RQ
    else this

private fun <DM : IsRootDataModel> AddRequest<DM>.snapshotAddInput(): AddRequest<DM> {
    val values = objects.map { it.copyWithOwnedValues() }
    val keys = keysForObjects
    if (keys == null) return dataModel.add(*values.toTypedArray())
    if (keys.size != values.size) throw RequestException("Add key count ${keys.size} should equal object count ${values.size}")
    return dataModel.add(*values.mapIndexed { index, value -> keys[index] to value }.toTypedArray())
}

private fun <DM : IsRootDataModel> ChangeRequest<DM>.snapshotChangeInput(): ChangeRequest<DM> =
    dataModel.change(*objects.map { record ->
        record.key.change(*record.changes.map { it.copyWithOwnedValues() }.toTypedArray(), lastVersion = record.lastVersion)
    }.toTypedArray())

private fun <DM : IsRootDataModel> DeleteRequest<DM>.snapshotDeleteInput(): DeleteRequest<DM> =
    dataModel.delete(*keys.toTypedArray(), hardDelete = hardDelete, lastVersion = lastVersion)

private fun <DM : IsRootDataModel> UpdateResponse<DM>.snapshotUpdateInput(): UpdateResponse<DM> =
    when (val event = update) {
        is AdditionUpdate -> copy(update = event.copy(values = event.values.copyWithOwnedValues()))
        is ChangeUpdate -> copy(update = event.copy(changes = event.changes.map { it.copyWithOwnedValues() }))
        is InitialChangesUpdate -> copy(update = event.copy(changes = event.changes.map { record ->
            record.copy(changes = record.changes.map { revision ->
                revision.copy(changes = revision.changes.map { it.copyWithOwnedValues() })
            })
        }))
        else -> this
    }
