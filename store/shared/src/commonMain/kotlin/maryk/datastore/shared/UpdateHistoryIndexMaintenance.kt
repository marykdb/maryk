package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.responses.UpdatesResponse

/**
 * Checks for missing update-history index entries using the primary data and history the store retains.
 * A check is independent of the index's startup coverage marker.
 */
interface UpdateHistoryIndexMaintenance {
    suspend fun verifyUpdateHistoryIndex(dataModelId: UInt): Boolean

    /** Restores missing entries from retained history without clearing existing entries. */
    suspend fun repairUpdateHistoryIndex(dataModelId: UInt)
}

/** Opens or continues an audited history scan through the store's maintenance API. */
suspend fun <DM : IsRootDataModel> IsDataStore.readVerifiedUpdateHistory(
    request: IsUpdateHistoryRequest<DM>,
): UpdatesResponse<DM> {
    if (this !is UpdateHistoryIndexMaintenance) throw RequestException("Update-history verification is unsupported")
    check(currentTransaction(this) == null) { "Update-history verification cannot run inside a transaction" }
    return execute(VerifiedUpdateHistoryRequest(request.copyWithOwnedFetch()))
}

/** Internal dispatch for the maintenance API. Ordinary history requests never enter this mode. */
class VerifiedUpdateHistoryRequest<DM : IsRootDataModel> internal constructor(
    val query: IsUpdateHistoryRequest<DM>,
) : IsUpdateHistoryRequest<DM> by query
