package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.requests.createCursor
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.responses.ValuesResponse

/** Zero consumption is different from reaching the end of a scan. */
sealed interface ScanPosition {
    data object Unchanged : ScanPosition
    data object End : ScanPosition
    data class Continue(val cursor: ScanCursor) : ScanPosition
}

/**
 * Per-attempt counters for the main scan. Null means the engine cannot measure this counter.
 * The access path and index identity are already in ValuesResponse.dataFetchType.
 * These are logical operations, excluding auxiliary seeks, filtering reads and physical IO.
 */
data class ScanReadStats(
    val indexEntriesVisited: Long?,
    val recordsHydrated: Long?,
    val returnedRows: Int,
    val qualifiersVisited: Long?,
    val decodedValueBytes: Long?,
    /** Main table or index entries charged to [scanPageWithinBudget], including filtered entries. */
    val rangeEntriesVisited: Long? = null,
)

/** What selected this access path. Unreported means the engine did not supply the decision. */
enum class ScanPlanReason {
    PrimaryKey, UniqueKey, RequestedOrder, Equality, MoreSpecificEquality, TokenEquality,
    TextSearch, GeographicFilter, PrimaryRange, IncludeSoftDeleted, MissingUniqueFallback, Unreported,
}

/** Index positions are zero-based in the model's declared indexes. No key or predicate values. */
data class ScanDiagnostics(
    val reason: ScanPlanReason,
    val indexPosition: Int?,
    val indexParts: Int?,
    val replacedIndexPosition: Int?,
    val readStats: ScanReadStats,
)

/** A finite scan result. No datastore resources are retained. */
class ScanPage<DM : IsRootDataModel> internal constructor(
    private val request: ScanRequest<DM>,
    val response: ValuesResponse<DM>,
    private val capture: ScanPageCapture,
) {
    private val keys: List<Key<DM>>
    val values get() = response.values
    val nextCursor get() = response.nextCursor

    val readStats: ScanReadStats

    /** Explain this actual page without replanning, issuing another read or serializing query values. */
    fun explain(): ScanDiagnostics {
        val fetch = response.dataFetchType
        val indexBytes = (fetch as? FetchByIndexScan)?.index
        val indexes = request.dataModel.Meta.indexes.orEmpty()
        val position = indexBytes?.let { bytes ->
            indexes.indexOfFirst { it.referenceStorageByteArray.bytes.contentEquals(bytes) }.takeIf { it >= 0 }
        }
        val reason = when (fetch) {
            FetchByKey -> ScanPlanReason.PrimaryKey
            is FetchByUniqueKey -> ScanPlanReason.UniqueKey
            is FetchByTableScan, is FetchByIndexScan -> capture.reason ?: ScanPlanReason.Unreported
            else -> ScanPlanReason.Unreported
        }
        return ScanDiagnostics(reason, position, position?.let { indexes[it].indexPartCount },
            capture.replacedIndexPosition, readStats)
    }

    init {
        request.checkPage(response)
        capture.finish(response)
        keys = response.values.map { it.key }
        readStats = capture.stats(keys.size)
    }

    /**
     * Count every returned candidate examined, even if rejected by an application filter.
     * The full-page position is the ordinary continuation, which may lead to an empty page.
     * With zero consumed, retain the original request. Check [nextCursor] for an empty page.
     */
    fun cursorAfter(consumedCount: Int): ScanPosition {
        require(consumedCount in 0..keys.size) { "Consumed count must be between 0 and ${keys.size}" }
        if (consumedCount == 0) return ScanPosition.Unchanged
        if (consumedCount == keys.size) return nextCursor?.let(ScanPosition::Continue) ?: ScanPosition.End
        val index = consumedCount - 1
        return ScanPosition.Continue(request.createCursor(keys[index], capture.orderKeys.getOrNull(index)?.bytes, capture.window))
    }
}

internal fun <DM : IsRootDataModel> ScanRequest<DM>.checkPage(response: ValuesResponse<DM>) {
    if (!response.matchesScanRequest(this)) {
        throw RequestException("Scan response does not match the requested model, page size, version or deletion filter")
    }
}

/** Optional capability for engines that can report the actual ordering tuple at emission. */
interface ScanPageStore {
    suspend fun <DM : IsRootDataModel> executeScanPage(
        request: ScanRequest<DM>, capture: ScanPageCapture,
    ): ValuesResponse<DM>
}

/**
 * Opt into resumable prefixes. [maxBoundaryBytes] bounds additional ordering metadata.
 * Normal execute(scan) retains only its final boundary. No reread is performed.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.scanPage(
    request: ScanRequest<DM>, maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
): ScanPage<DM> = scanOwnedPage(request.copyWithOwnedFetch(), maxBoundaryBytes)

/** Callers own the query for the entire traversal, including construction of partial cursors. */
internal suspend fun <DM : IsRootDataModel> IsDataStore.scanOwnedPage(
    owned: ScanRequest<DM>, maxBoundaryBytes: Int,
): ScanPage<DM> {
    val engine = this as? ScanPageStore ?: throw RequestException("This store does not support scan prefixes")
    val capture = ScanPageCapture(maxBoundaryBytes)
    return ScanPage(owned, engine.executeScanPage(owned, capture), capture)
}

const val MAX_SCAN_BOUNDARY_BYTES = 1_048_576

/** No partial page is returned. Retry the original cursor with a larger budget or a narrower range. */
class ScanRangeLimitExceeded(val maxRangeEntries: Long) :
    RequestException("Scan exceeded the range entry limit of $maxRangeEntries"), DataStoreReadBudgetExceeded

/**
 * Bound main table and index range entries per local page attempt, including rejected candidates.
 * Point lookups, prefetch, auxiliary reads and physical bytes are outside this logical count.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.scanPageWithinBudget(
    request: ScanRequest<DM>,
    maxRangeEntries: Long,
    maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
): ScanPage<DM> {
    require(maxRangeEntries > 0) { "Range entry limit must be positive" }
    val engine = this as? AbstractDataStore ?: throw RequestException("Range entry limits require a local store")
    val owned = request.copyWithOwnedFetch()
    val capture = ScanPageCapture(maxBoundaryBytes).also { it.rangeLimit = maxRangeEntries }
    val page = ScanPage(owned, engine.executeScanPage(owned, capture), capture)
    if (page.readStats.rangeEntriesVisited == null) throw RequestException("Store did not measure range entries")
    return page
}

/** Backend-only collector for one attempt. Index buffers may be reused by native iterators. */
class ScanPageCapture(val maxBytes: Int) {
    init {
        require(maxBytes in 1..MAX_SCAN_BOUNDARY_BYTES) { "Invalid scan boundary byte limit" }
    }

    private val entries = mutableListOf<Bytes>()
    private var bytes = 0
    val orderKeys: List<Bytes> get() = entries
    var window: IndexScanWindow? = null
        private set

    internal var reason: ScanPlanReason? = null
    internal var replacedIndexPosition: Int? = null

    // Keep counters unboxed in the iterator loops. A negative count is unavailable.
    private var candidates = -1L
    private var records = -1L
    private var qualifiers = -1L
    private var decoded = -1L
    private var visited = -1L

    /** Enable only the counters implemented by this engine. */
    fun measure(indexEntries: Boolean, hydration: Boolean, decoding: Boolean = false, rangeEntries: Boolean = false) {
        reason = null
        replacedIndexPosition = null
        candidates = if (indexEntries) 0L else -1L
        records = if (hydration) 0L else -1L
        qualifiers = if (decoding) 0L else -1L
        decoded = if (decoding) 0L else -1L
        visited = if (rangeEntries) 0L else -1L
    }

    internal var rangeLimit = Long.MAX_VALUE

    fun visitRangeEntry() {
        if (visited < 0L) return
        if (visited >= rangeLimit) throw ScanRangeLimitExceeded(rangeLimit)
        visited++
    }

    fun visitIndexEntry() {
        visitRangeEntry()
        candidates++
    }
    fun hydrateRecord() { records++ }
    fun visitQualifier() { qualifiers++ }
    fun decodeValue(length: Int) { decoded += length }

    internal fun stats(rows: Int) = ScanReadStats(
        candidates.takeIf { it >= 0L }, records.takeIf { it >= 0L }, rows,
        qualifiers.takeIf { it >= 0L }, decoded.takeIf { it >= 0L },
        visited.takeIf { it >= 0L },
    )

    fun reset() {
        measure(indexEntries = false, hydration = false)
        entries.clear()
        bytes = 0
        window = null
    }

    fun emitted(orderKey: ByteArray?) {
        if (orderKey == null) return
        // Include one length prefix per entry, without copying keys on table scans.
        reserve(orderKey.size, Int.SIZE_BYTES)
        entries.add(Bytes(orderKey))
    }

    private fun reserve(length: Int, overhead: Int) {
        if (length > maxBytes - bytes - overhead) throw RequestException("Scan boundary metadata exceeds $maxBytes bytes")
        bytes += length + overhead
    }

    fun finish(response: ValuesResponse<*>) {
        val index = response.dataFetchType as? FetchByIndexScan
        val expected = if (index == null) 0 else response.values.size
        if (entries.size != expected) throw RequestException("Incomplete ordering metadata for scan page")
        val opening = index?.openingIndexWindow
        if (opening != null && window == null) {
            reserve(opening.orderKey.size, Int.SIZE_BYTES + 1)
            window = opening
        }
    }
}
