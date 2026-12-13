package maryk.core.query.responses

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.core.query.responses.statuses.IsChangeResponseStatus
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.IsResponseStatus

/** A rejected operation and its zero-based position in the original write request. */
data class WriteFailure<out S : IsResponseStatus>(val index: Int, val status: S)

/** Ordinary batch writes can have succeeded at the other positions. No rollback or retry is implied. */
class WriteFailedException internal constructor(val failures: List<WriteFailure<IsResponseStatus>>) :
    RequestException("Write failed at ${failures.size} position(s), first at index ${failures.first().index} (${failures.first().status.statusType})")

private inline fun <S : IsResponseStatus> List<S>.rejections(success: (S) -> Boolean) =
    mapIndexedNotNull { index, status -> if (success(status)) null else WriteFailure(index, status) }

private inline fun <reified T : IsResponseStatus> List<IsResponseStatus>.requireOne(): T {
    check(size == 1) { "Expected one write status, received $size" }
    val status = single()
    return status as? T ?: throw WriteFailedException(listOf(WriteFailure(0, status)))
}

private inline fun <reified T : IsResponseStatus> List<IsResponseStatus>.requireAll(): List<T> {
    val successes = filterIsInstance<T>()
    if (successes.size != size) throw WriteFailedException(rejections { it is T })
    return successes
}

val <DM : IsRootDataModel> AddResponse<DM>.successes: List<AddSuccess<DM>>
    get() = statuses.filterIsInstance<AddSuccess<DM>>()

val <DM : IsRootDataModel> AddResponse<DM>.failures: List<WriteFailure<IsAddResponseStatus<DM>>>
    get() = statuses.rejections { it is AddSuccess }

fun <DM : IsRootDataModel> AddResponse<DM>.requireSingleSuccess(): AddSuccess<DM> = statuses.requireOne()
fun <DM : IsRootDataModel> AddResponse<DM>.requireAllSuccessful(): List<AddSuccess<DM>> = statuses.requireAll()

val <DM : IsRootDataModel> ChangeResponse<DM>.successes: List<ChangeSuccess<DM>>
    get() = statuses.filterIsInstance<ChangeSuccess<DM>>()

val <DM : IsRootDataModel> ChangeResponse<DM>.failures: List<WriteFailure<IsChangeResponseStatus<DM>>>
    get() = statuses.rejections { it is ChangeSuccess }

fun <DM : IsRootDataModel> ChangeResponse<DM>.requireSingleSuccess(): ChangeSuccess<DM> = statuses.requireOne()
fun <DM : IsRootDataModel> ChangeResponse<DM>.requireAllSuccessful(): List<ChangeSuccess<DM>> = statuses.requireAll()

val <DM : IsRootDataModel> DeleteResponse<DM>.successes: List<DeleteSuccess<DM>>
    get() = statuses.filterIsInstance<DeleteSuccess<DM>>()

val <DM : IsRootDataModel> DeleteResponse<DM>.failures: List<WriteFailure<IsDeleteResponseStatus<DM>>>
    get() = statuses.rejections { it is DeleteSuccess }

fun <DM : IsRootDataModel> DeleteResponse<DM>.requireSingleSuccess(): DeleteSuccess<DM> = statuses.requireOne()
fun <DM : IsRootDataModel> DeleteResponse<DM>.requireAllSuccessful(): List<DeleteSuccess<DM>> = statuses.requireAll()
