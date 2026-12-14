package maryk.datastore.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse

/** Checks the primary record directory against independent retained data before history export. */
interface HistoryBackupCoverage : IsDataStore {
    val supportsHistoryBackupCoverage: Boolean get() = true

    suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
        if (!keepAllVersions) throw RequestException("History backup coverage requires keepAllVersions")
        withRequestLifetime { lifetime ->
            execute(HistoryBackupCoverageRequest(model, toVersion, lifetime))
        }
    }
}

class HistoryBackupCoverageRequest private constructor(
    override val dataModel: IsRootDataModel,
    val toVersion: ULong,
    private val caller: Job?,
    val historyCutoff: ULong?,
) : IsStoreRequest<IsRootDataModel, HistoryBackupCoverageResponse> {
    constructor(dataModel: IsRootDataModel, toVersion: ULong, caller: Job?) : this(dataModel, toVersion, caller, toVersion)

    internal companion object {
        fun currentDirectory(model: IsRootDataModel, caller: Job?) =
            HistoryBackupCoverageRequest(model, ULong.MAX_VALUE, caller, historyCutoff = null)
    }

    suspend fun checkCoverage(check: suspend () -> Unit) = coroutineScope {
        val job = requireNotNull(currentCoroutineContext()[Job])
        val cancellation = caller?.invokeOnCompletion { cause ->
            if (cause != null) job.cancel(CancellationException("Primary record verification caller cancelled", cause))
        }
        try {
            currentCoroutineContext().ensureActive()
            check()
        } finally {
            cancellation?.dispose()
        }
    }
}

object HistoryBackupCoverageResponse : IsResponse

internal suspend fun IsDataStore.requireEmptyRestoreTarget(model: IsRootDataModel) {
    val page = execute(model.scan(limit = 1u, filterSoftDeleted = false, allowTableScan = true, select = model.graph { emptyList() }))
    if (page.dataModel != model || page.values.isNotEmpty() || page.nextCursor != null) {
        throw RequestException("Restore target model `${model.Meta.name}` is not empty or could not be verified")
    }
    // Local persistent stores can check primary evidence beyond the key directory used by scans.
    if (this is AbstractDataStore && this is HistoryBackupCoverage && supportsHistoryBackupCoverage) {
        withRequestLifetime { lifetime ->
            execute(HistoryBackupCoverageRequest.currentDirectory(model, lifetime))
        }
        if (keepAllVersions) verifyHistoryBackupCoverage(model, ULong.MAX_VALUE)
    }
}
