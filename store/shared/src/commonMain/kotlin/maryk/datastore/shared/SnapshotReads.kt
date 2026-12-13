package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.requests.MAX_REQUEST_BATCH_SIZE
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.get

/**
 * Use one inclusive historical cutoff for finite reads. Without an explicit [toVersion],
 * read strictly before the store's captured boundary, as in [backup]. No native snapshot
 * or transaction is kept open. A hard delete can still remove retained history.
 */
suspend fun <T> IsDataStore.readAtSnapshot(
    toVersion: ULong? = null,
    block: suspend SnapshotReads.() -> T,
): T {
    if (!keepAllVersions) throw RequestException("Historical reads require keepAllVersions")
    val version = toVersion ?: run {
        val boundary = captureSnapshotVersion()
        if (boundary == 0uL) throw RequestException("The store snapshot has no inclusive read version")
        boundary - 1uL
    }
    return SnapshotReads(this, version).block()
}

/** Read-only query helpers bound to [version]. A returned flow retains the same cutoff on collection. */
class SnapshotReads internal constructor(private val store: IsDataStore, val version: ULong) {
    private fun cutoff(request: IsFetchRequest<*, *>): ULong {
        if (request.toVersion != null && request.toVersion != version) {
            throw RequestException("The query cutoff differs from the snapshot version")
        }
        return version
    }

    private fun <DM : IsRootDataModel> atVersion(request: ScanRequest<DM>) =
        request.readQuery(toVersion = cutoff(request))

    suspend fun <DM : IsRootDataModel> execute(request: GetRequest<DM>) = store.execute(request.dataModel.get(
        *request.keys.toTypedArray(), select = request.select, where = request.where,
        toVersion = cutoff(request), filterSoftDeleted = request.filterSoftDeleted, aggregations = request.aggregations,
    ))

    suspend fun <DM : IsRootDataModel> execute(request: ScanRequest<DM>) = store.execute(atVersion(request))

    suspend fun <DM : IsRootDataModel> getOrNull(
        model: DM, key: Key<DM>, select: RootPropRefGraph<DM>? = null, where: IsFilter? = null,
        filterSoftDeleted: Boolean = true,
    ) = store.getOrNull(model, key, select, where, version, filterSoftDeleted)

    suspend fun <DM : IsRootDataModel> getOrThrow(
        model: DM, key: Key<DM>, select: RootPropRefGraph<DM>? = null, where: IsFilter? = null,
        filterSoftDeleted: Boolean = true,
    ) = store.getOrThrow(model, key, select, where, version, filterSoftDeleted)

    suspend fun <DM : IsRootDataModel> getMetadata(
        model: DM, key: Key<DM>, where: IsFilter? = null, filterSoftDeleted: Boolean = true,
    ) = store.getMetadata(model, key, where, version, filterSoftDeleted)

    suspend fun <DM : IsRootDataModel> getMetadataByKeys(
        model: DM, keys: Iterable<Key<DM>>, where: IsFilter? = null, filterSoftDeleted: Boolean = true,
        batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
    ) = store.getMetadataByKeys(model, keys, where, version, filterSoftDeleted, batchSize)

    suspend fun <DM : IsRootDataModel> exists(
        model: DM, key: Key<DM>, where: IsFilter? = null, filterSoftDeleted: Boolean = true,
    ) = store.exists(model, key, where, version, filterSoftDeleted)

    suspend fun <DM : IsRootDataModel> getAligned(
        model: DM, keys: List<Key<DM>>, select: RootPropRefGraph<DM>? = null, where: IsFilter? = null,
        filterSoftDeleted: Boolean = true, batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
    ) = store.getAligned(model, keys, select, where, version, filterSoftDeleted, batchSize)

    suspend fun <DM : IsRootDataModel> getByKeys(
        model: DM, keys: Iterable<Key<DM>>, select: RootPropRefGraph<DM>? = null, where: IsFilter? = null,
        filterSoftDeleted: Boolean = true, batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
    ) = store.getByKeys(model, keys, select, where, version, filterSoftDeleted, batchSize)

    fun <DM : IsRootDataModel> scanPages(request: ScanRequest<DM>) = store.scanPages(atVersion(request))
    fun <DM : IsRootDataModel> scanRows(request: ScanRequest<DM>) = store.scanRows(atVersion(request))
    fun <DM : IsRootDataModel> scanKeys(request: ScanRequest<DM>) = store.scanKeys(atVersion(request))
    suspend fun <DM : IsRootDataModel> hasAny(request: ScanRequest<DM>) = store.hasAny(atVersion(request))

    suspend fun <DM : IsRootDataModel> scanFirstOrNull(request: ScanRequest<DM>) =
        store.scanFirstOrNull(atVersion(request))

    suspend fun <DM : IsRootDataModel> scanUniqueOrNull(request: ScanRequest<DM>) =
        store.scanUniqueOrNull(atVersion(request))

    suspend fun <DM : IsRootDataModel> scanPage(
        request: ScanRequest<DM>, maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
    ) = store.scanPage(atVersion(request), maxBoundaryBytes)

    suspend fun <DM : IsRootDataModel> scanPageWithinBudget(
        request: ScanRequest<DM>, maxRangeEntries: Long, maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
    ) = store.scanPageWithinBudget(atVersion(request), maxRangeEntries, maxBoundaryBytes)

    suspend fun <DM : IsRootDataModel> scanMatching(
        request: ScanRequest<DM>, limit: UInt, maxExamined: UInt, maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
        matches: suspend (ValuesWithMetaData<DM>) -> Boolean,
    ) = store.scanMatching(atVersion(request), limit, maxExamined, maxBoundaryBytes, matches)

    suspend fun <DM : IsRootDataModel, T : Any> scanMapNotNull(
        request: ScanRequest<DM>, limit: UInt, maxExamined: UInt, maxBoundaryBytes: Int = MAX_SCAN_BOUNDARY_BYTES,
        transform: suspend (ValuesWithMetaData<DM>) -> T?,
    ) = store.scanMapNotNull(atVersion(request), limit, maxExamined, maxBoundaryBytes, transform)

    fun <DM : IsRootDataModel> historyPages(request: IsUpdateHistoryRequest<DM>, verified: Boolean = false) =
        store.historyPages(request.historyQuery(toVersion = cutoff(request)), verified)

    fun <DM : IsRootDataModel> historyEntries(request: IsUpdateHistoryRequest<DM>, verified: Boolean = false) =
        store.historyEntries(request.historyQuery(toVersion = cutoff(request)), verified)

    fun <DM : IsRootDataModel> historyStates(
        request: IsUpdateHistoryRequest<DM>, batchSize: UInt = 100u, verified: Boolean = false,
    ) = store.historyStates(request.historyQuery(toVersion = cutoff(request)), batchSize, verified)

    fun <DM : IsRootDataModel> revisionVersions(
        model: DM, key: Key<DM>, fromVersion: ULong = 0uL, filterSoftDeleted: Boolean = true, pageSize: UInt = 100u,
    ) = store.revisionVersions(model, key, fromVersion, version, filterSoftDeleted, pageSize)
}
