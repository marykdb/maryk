package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.currentTransaction
import maryk.foundationdb.FDBException
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val TRANSACTION_TOO_OLD = 1007

/**
 * Pin the first read's native FoundationDB version for short, finite reads, even without history.
 * Only reads through the receiver join the snapshot. No transaction or receipt is kept between
 * requests. On expiry discard partial results and retry the entire block in a fresh scope.
 */
suspend fun <T> FoundationDBDataStore.readAtNativeSnapshot(block: suspend FoundationDBSnapshotReads.() -> T): T {
    check(currentTransaction(this) == null) { "A native snapshot cannot join a transaction" }
    val reads = FoundationDBSnapshotReads(this)
    return try {
        coroutineScope { reads.block() }
    } finally {
        reads.close()
    }
}

/** Current Get and Scan requests at one native version. The receiver is only valid inside its block. */
class FoundationDBSnapshotReads internal constructor(private val store: FoundationDBDataStore) {
    private val closed = atomic(false)
    private val mutex = Mutex()
    private var version: Long? = null
    private var startedAt: TimeMark? = null

    internal fun close() { closed.value = true }

    suspend fun <DM : IsRootDataModel> execute(request: GetRequest<DM>) = read(request)
    suspend fun <DM : IsRootDataModel> execute(request: ScanRequest<DM>) = read(request)

    suspend fun <DM : IsRootDataModel> getOrNull(
        model: DM,
        key: Key<DM>,
        select: RootPropRefGraph<DM>? = null,
        where: IsFilter? = null,
        filterSoftDeleted: Boolean = true,
    ) = execute(model.get(key, select = select, where = where, filterSoftDeleted = filterSoftDeleted)).values.singleOrNull()

    private suspend fun <DM : IsRootDataModel> read(
        request: IsFetchRequest<DM, ValuesResponse<DM>>,
    ): ValuesResponse<DM> = mutex.withLock {
        check(!closed.value) { "Native snapshot is closed" }
        if (request.toVersion != null) throw RequestException("A native snapshot requires current reads")
        // A request owns its byte budget and referenced schemas. Only the cutoff and deadline are shared.
        val start = startedAt ?: TimeSource.Monotonic.markNow().also { startedAt = it }
        val context = FoundationDBReadContext(
            readVersion = version,
            startedAt = start,
            readBudget = FoundationDBReadBudget(store.executionConfiguration.maxRequestReadBytes),
        )
        try {
            val result = store.executeNativeRead(request, context)
            version = checkNotNull(context.pinnedReadVersion)
            result
        } catch (error: Throwable) {
            close()
            if (error is FDBException && error.getCode() == TRANSACTION_TOO_OLD) throw FoundationDBSnapshotExpiredException()
            throw error
        }
    }
}
