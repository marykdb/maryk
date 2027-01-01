package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse

/** Optional transport optimization for independent scans. Results must stay in request order.
 * Each scan retains its individual access checks and limits. A batch provides no snapshot guarantee.
 */
interface ScanBatchStore {
    suspend fun <DM : IsRootDataModel> executeScans(requests: List<ScanRequest<DM>>): List<ValuesResponse<DM>>
}
