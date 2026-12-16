package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.responses.ValuesResponse

/**
 * Validates successive responses to one fixed-size scan before the caller consumes their rows.
 * Adapters that supply their own fetch operation (for instance, a transaction-bound read)
 * should create one tracker per traversal. A null result ends the traversal.
 */
class ScanPageProgress<DM : IsRootDataModel>(private val request: ScanRequest<DM>) {
    private val cursors = CursorProgress(request.cursor)

    /** Reject a mismatched model, an oversized response or a stalled continuation. */
    fun advance(response: ValuesResponse<DM>): ScanCursor? {
        request.checkPage(response)
        return cursors.advance(response.nextCursor)
    }
}

/**
 * Cold, sequential finite reads. The request limit is the page size. Each collection starts
 * at the supplied boundary and may include a final empty response. No listener is installed.
 */
fun <DM : IsRootDataModel> IsDataStore.scanPages(request: ScanRequest<DM>): Flow<ValuesResponse<DM>> = flow {
    val query = request.copyWithOwnedFetch()
    val progress = ScanPageProgress(query)
    var page = query
    while (true) {
        currentCoroutineContext().ensureActive()
        val response = execute(page)
        val next = progress.advance(response)
        emit(response)
        page = query.withPage(next ?: break)
    }
}

/** Optional transport for a cold, validated traversal. A null result selects cursor paging. */
interface RowStreamStore {
    fun <DM : IsRootDataModel> streamRows(request: ScanRequest<DM>): Flow<ValuesWithMetaData<DM>>?
}

/** Stream rows in datastore order. Stopping collection prevents further page requests. */
fun <DM : IsRootDataModel> IsDataStore.scanRows(request: ScanRequest<DM>): Flow<ValuesWithMetaData<DM>> =
    flow {
        val query = request.copyWithOwnedFetch().withByteLimitedPages()
        if (query.aggregations == null && currentTransaction(this@scanRows) == null) {
            val stream = (this@scanRows as? RowStreamStore)?.streamRows(query)
            if (stream != null) {
                emitAll(stream)
                return@flow
            }
        }
        scanPages(query).collect { page -> for (row in page.values) emit(row) }
    }

/**
 * [nextCursor] resumes after all examined candidates, including rejected rows.
 * [budgetExhausted] means the examination budget stopped the search before the match limit
 * and Maryk supplied a continuation. A continuation does not guarantee another match.
 */
data class MatchingScanResult<DM : IsRootDataModel>(
    val values: List<ValuesWithMetaData<DM>>,
    val nextCursor: ScanCursor?,
    val examinedCount: UInt,
    val budgetExhausted: Boolean,
)

/**
 * Apply [matches] locally to at most [maxExamined] candidates across pages, stopping at
 * [limit] matches. Uses [scanPage] for exact prefix boundaries, including on Remote.
 * The request limit caps page size. A small search starts with at most one standard page
 * and grows subsequent requests up to this cap. No lookahead is performed.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.scanMatching(
    request: ScanRequest<DM>,
    limit: UInt,
    maxExamined: UInt,
    maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
    matches: suspend (ValuesWithMetaData<DM>) -> Boolean,
): MatchingScanResult<DM> {
    val page = scanMapNotNull(request, limit, maxExamined, maxBoundaryBytes) { row ->
        if (matches(row)) row else null
    }
    return MatchingScanResult(page.values, page.nextCursor, page.examinedCount, page.budgetExhausted)
}

/** A page of mapped values. The continuation and budget count input candidates, including skipped rows. */
data class MappedScanResult<out T : Any>(
    val values: List<T>,
    val nextCursor: ScanCursor?,
    val examinedCount: UInt,
    val budgetExhausted: Boolean,
)

/**
 * Transform each examined candidate once, skipping nulls. Stop after [limit] non-null values
 * or [maxExamined] candidates. As in [scanMatching], the continuation points past the last
 * candidate examined, even when stopping in the middle of a datastore page.
 */
suspend fun <DM : IsRootDataModel, T : Any> IsDataStore.scanMapNotNull(
    request: ScanRequest<DM>,
    limit: UInt,
    maxExamined: UInt,
    maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
    transform: suspend (ValuesWithMetaData<DM>) -> T?,
): MappedScanResult<T> {
    require(limit > 0u && maxExamined > 0u) { "Match limit and examination budget must be positive" }
    val query = request.copyWithOwnedFetch().withByteLimitedPages()
    val progress = CursorProgress(query.cursor)
    val result = mutableListOf<T>()
    var examined = 0u
    var cursor = query.cursor
    // Avoid materializing an entire large candidate window to return a handful of matches.
    // Grow geometrically for sparse predicates. The scan limit bounds the doubling below.
    var pageSize = minOf(query.limit, maxOf(100u, limit))
    val context = currentCoroutineContext()
    while (true) {
        context.ensureActive()
        val size = minOf(pageSize, maxExamined - examined)
        val page = scanOwnedPage(query.withPage(cursor, size), maxBoundaryBytes)
        for ((index, row) in page.values.withIndex()) {
            context.ensureActive()
            examined++
            transform(row)?.let { result.add(it) }
            if (result.size.toUInt() == limit) {
                val position = page.cursorAfter(index + 1)
                val next = progress.advance((position as? ScanPosition.Continue)?.cursor)
                return MappedScanResult(result, next, examined, budgetExhausted = false)
            }
        }
        cursor = progress.advance(page.nextCursor)
        if (cursor == null || examined == maxExamined) {
            return MappedScanResult(result, cursor, examined, budgetExhausted = cursor != null)
        }
        pageSize = minOf(query.limit, pageSize * 2u)
    }
}

// Detect stalled or cyclic continuations without retaining an unbounded set of opaque tokens.
// Brent's cycle detection compares against a checkpoint at exponentially increasing intervals.
internal class CursorProgress<C : Any>(private var previous: C?) {
    private var checkpoint = previous
    private var distance = 0L
    private var interval = 1L

    fun advance(next: C?): C? {
        if (next == null) return null
        if (next == previous || next == checkpoint) throw RequestException("Query cursor repeated")
        previous = next
        if (++distance == interval) {
            checkpoint = next
            interval *= 2
            distance = 0L
        }
        return next
    }
}
