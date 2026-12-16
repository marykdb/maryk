package maryk.datastore.shared

import kotlinx.coroutines.channels.SendChannel
import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse

/** One processor attempt. Only row streams can hand off a prefix before the final response. */
class ScanResultBuffer<DM : IsRootDataModel> internal constructor(
    private val request: ScanRequest<DM>,
    private val output: SendChannel<List<ValuesWithMetaData<DM>>>?,
    val budget: ReadPageBudget?,
) {
    var count = 0u
        private set

    fun added(rows: MutableList<ValuesWithMetaData<DM>>) {
        count++
        if (budget == null || budget.record(rows.last()) || output == null || count == request.limit) return
        // Ownership transfers only on a successful handoff. A busy collector gets
        // this batch in the normal response, with a cursor after its final row.
        request.checkPage(ValuesResponse(request.dataModel, rows))
        if (output.trySend(rows.toList()).isSuccess) {
            rows.clear()
            budget.reset()
        }
    }
}

fun <DM : IsRootDataModel> StoreAction<DM, ScanRequest<DM>, ValuesResponse<DM>>.scanResultBuffer(): ScanResultBuffer<DM> {
    val budget = when {
        shareResidentStrings -> ReadPageBudget(RESULT_PAGE_BYTES, sharedStrings = true)
        // The reader can fill its next batch while the collector owns the previous one.
        rowOutput != null -> ReadPageBudget()
        else -> request.readPageBudget()
    }
    return ScanResultBuffer(request, rowOutput, budget)
}
