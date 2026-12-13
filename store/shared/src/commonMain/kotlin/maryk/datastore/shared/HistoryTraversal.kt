package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.GetUpdateHistoryRequest
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.requests.MAX_REQUEST_BATCH_SIZE
import maryk.core.query.requests.ScanUpdateHistoryRequest
import maryk.core.query.requests.UpdateHistoryCursor
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate

/**
 * Read GetUpdateHistory or ScanUpdateHistory pages newest first. Each collection starts at
 * the supplied cursor. [verified] uses the maintenance API throughout the traversal.
 */
fun <DM : IsRootDataModel> IsDataStore.historyPages(
    request: IsUpdateHistoryRequest<DM>,
    verified: Boolean = false,
): Flow<UpdatesResponse<DM>> = flow {
    forEachHistoryPage(request, verified) { _, response -> emit(response) }
}

private suspend fun <DM : IsRootDataModel> IsDataStore.forEachHistoryPage(
    request: IsUpdateHistoryRequest<DM>,
    verified: Boolean,
    consume: suspend (IsUpdateHistoryRequest<DM>, UpdatesResponse<DM>) -> Unit,
) {
    val query = request.historyQuery().copyWithOwnedFetch()
    val progress = CursorProgress(query.cursor)
    var page = query
    while (true) {
        currentCoroutineContext().ensureActive()
        val response = if (verified) readVerifiedUpdateHistory(page) else execute(page)
        val next = progress.advance(response.nextCursor)
        consume(query, response)
        if (next == null) break
        page = query.historyQuery(cursor = next)
    }
}

internal fun <DM : IsRootDataModel> IsUpdateHistoryRequest<DM>.historyQuery(
    cursor: UpdateHistoryCursor? = this.cursor,
    toVersion: ULong? = this.toVersion,
): IsUpdateHistoryRequest<DM> = when (this) {
    is GetUpdateHistoryRequest -> copy(cursor = cursor, toVersion = toVersion)
    is ScanUpdateHistoryRequest -> copy(cursor = cursor, toVersion = toVersion)
    else -> throw RequestException("Expected GetUpdateHistory or ScanUpdateHistory")
}

/** Flatten history pages without buffering or dropping records that share a revision. */
fun <DM : IsRootDataModel> IsDataStore.historyEntries(
    request: IsUpdateHistoryRequest<DM>,
    verified: Boolean = false,
): Flow<IsUpdateResponse<DM>> = historyPages(request, verified).transform { page ->
    for (update in page.updates) emit(update)
}

/** An event and its selected state immediately afterwards. Only a hard deletion has no state. */
data class HistoryState<DM : IsRootDataModel>(
    val event: IsUpdateResponse<DM>,
    val state: ValuesWithMetaData<DM>?,
) {
    val key get() = historyUpdateKey(event)
    val version get() = event.version
}

/**
 * Follow [historyPages] in order. Creation events already carry the projected row. Adjacent
 * changes at one version share a historical Get, up to [batchSize] keys within the current page.
 * The history request selects events. Follow-up Gets include soft-deleted rows and apply the
 * same projection. An unavailable change state or one with a different revision fails
 * the read instead of implying deletion or pairing the event with the wrong state.
 */
fun <DM : IsRootDataModel> IsDataStore.historyStates(
    request: IsUpdateHistoryRequest<DM>,
    batchSize: UInt = 100u,
    verified: Boolean = false,
): Flow<HistoryState<DM>> = flow {
    require(batchSize in 1u..MAX_REQUEST_BATCH_SIZE) { "Invalid Get batch size" }
    forEachHistoryPage(request, verified) { query, page ->
        val events = page.updates
        var index = 0
        while (index < events.size) {
            currentCoroutineContext().ensureActive()
            when (val event = events[index]) {
                is AdditionUpdate -> {
                    val row = ValuesWithMetaData(event.key, event.values, event.firstVersion,
                        event.recordVersion ?: event.version, event.isDeleted)
                    emit(HistoryState(event, row))
                    index++
                }
                is RemovalUpdate -> {
                    if (event.reason != RemovalReason.HardDelete) throw RequestException("Unexpected history removal")
                    emit(HistoryState(event, null))
                    index++
                }
                is ChangeUpdate -> {
                    val start = index++
                    while (index < events.size && index - start < batchSize.toInt()) {
                        val change = events[index] as? ChangeUpdate<DM> ?: break
                        if (change.version != event.version) break
                        index++
                    }
                    // A single-key history normally has one change per revision. Avoid constructing
                    // a distinct-key set and a result map for every point read.
                    if (index == start + 1) {
                        val state = getOrNull(query.dataModel, event.key, select = query.select,
                            toVersion = event.version, filterSoftDeleted = false)
                        emit(event.withState(state))
                        continue
                    }
                    val keys = (start until index).map { (events[it] as ChangeUpdate<DM>).key }
                    val rows = getByKeys(query.dataModel, keys, select = query.select, toVersion = event.version,
                        filterSoftDeleted = false, batchSize = batchSize)
                    for (i in start until index) {
                        val change = events[i] as ChangeUpdate<DM>
                        emit(change.withState(rows[change.key]))
                    }
                }
                else -> throw RequestException("Unexpected update in history page")
            }
        }
    }
}

private fun <DM : IsRootDataModel> ChangeUpdate<DM>.withState(state: ValuesWithMetaData<DM>?): HistoryState<DM> {
    if (state == null) throw RequestException("Changed record is unavailable at the requested history version")
    if (state.lastVersion != version) throw RequestException("Changed record has a different revision than its history event")
    return HistoryState(this, state)
}

/** Revisions of one key, newest first. Requires the same retained history index as GetUpdateHistory. */
fun <DM : IsRootDataModel> IsDataStore.revisionVersions(
    model: DM,
    key: Key<DM>,
    fromVersion: ULong = 0uL,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    pageSize: UInt = 100u,
): Flow<ULong> = historyEntries(model.getUpdateHistory(
    key, fromVersion = fromVersion, toVersion = toVersion, filterSoftDeleted = filterSoftDeleted, limit = pageSize,
)).map { it.version }
