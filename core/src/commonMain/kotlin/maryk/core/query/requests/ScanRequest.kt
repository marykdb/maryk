package maryk.core.query.requests

import maryk.core.aggregations.Aggregations
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.number
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.properties.types.validateKey
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.filters.IsFilter
import maryk.core.query.orders.IsOrder
import maryk.core.query.requests.RequestType.Scan
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.ObjectValues

/**
 * Creates a Request to scan DataObjects by key from [startKey] until [limit] and only return [select]
 * values of properties.
 * Can also contain a [where] filter, [filterSoftDeleted], [toVersion] to further limit results.
 * Results can be ordered with an [order]
 * Use [cursor] from [ValuesResponse.nextCursor] to continue a page; it cannot be combined with [startKey].
 */
fun <DM : IsRootDataModel> DM.scan(
    startKey: Key<DM>? = null,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    order: IsOrder? = null,
    limit: UInt = 100u,
    includeStart: Boolean = true,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null,
    allowTableScan: Boolean = false,
    cursor: ScanCursor? = null,
) =
    ScanRequest(
        dataModel = this,
        startKey = startKey,
        select = select,
        where = where,
        order = order,
        limit = limit,
        includeStart = includeStart,
        toVersion = toVersion,
        filterSoftDeleted = filterSoftDeleted,
        aggregations = aggregations,
        allowTableScan = allowTableScan,
        cursor = cursor,
    )

/** The resolved index window can be absent even when the request has an explicit start key. */
class FrozenIndexStart internal constructor(val window: IndexScanWindow?)

/**
 * A Request to scan DataObjects by key from [startKey] until [limit]
 * for specific [dataModel] and only return [select]
 * values of properties.
 * Can also contain a [where] filter, [filterSoftDeleted], [toVersion] to further limit results.
 * Results can be ordered with an [order]
 * Use [cursor] from [ValuesResponse.nextCursor] to continue a page; it cannot be combined with [startKey].
 */
data class ScanRequest<DM : IsRootDataModel> internal constructor(
    override val dataModel: DM,
    override val startKey: Key<DM>? = null,
    override val select: RootPropRefGraph<DM>? = null,
    override val where: IsFilter? = null,
    override val order: IsOrder? = null,
    override val limit: UInt = 100u,
    override val includeStart: Boolean = true,
    override val toVersion: ULong? = null,
    override val filterSoftDeleted: Boolean = true,
    override val aggregations: Aggregations? = null,
    override val allowTableScan: Boolean = false,
    override val cursor: ScanCursor? = null,
) : IsScanRequest<DM, ValuesResponse<DM>>, IsTransportableRequest<ValuesResponse<DM>> {
    /** A traversal can accept short pages and follows nextCursor until exhaustion. */
    var byteLimitedPages: Boolean = false
        internal set

    /** Local execution hint. Ordinary scans and aggregation boundaries retain their row limits. */
    fun withByteLimitedPages(): ScanRequest<DM> = copy().also {
        it.byteLimitedPages = true
        it.frozenIndexStart = frozenIndexStart
    }

    /** Process-local start resolved when a live secondary window opens. */
    var frozenIndexStart: FrozenIndexStart? = null
        private set

    /** Preserve the opening index tuple, including when the requested start had no index entry. */
    fun withFrozenIndexStart(window: IndexScanWindow?): ScanRequest<DM> =
        copy().also { it.frozenIndexStart = FrozenIndexStart(window) }

    /** Keep the query and cutoff, using the original start only when no cursor is supplied. */
    fun withPage(cursor: ScanCursor? = this.cursor, limit: UInt = this.limit): ScanRequest<DM> =
        copy(startKey = if (cursor == null) startKey else null, cursor = cursor, limit = limit)
            .also { it.byteLimitedPages = byteLimitedPages }

    override val requestType = Scan
    override val responseModel = ValuesResponse

    init {
        if (limit == 0u) {
            throw RequestException("Scan limit should be at least 1")
        }
        if (limit > MAX_SCAN_LIMIT) {
            throw RequestException("Scan limit $limit exceeds maximum $MAX_SCAN_LIMIT")
        }
        startKey?.let(dataModel::validateKey)
        if (startKey != null && cursor != null) {
            throw RequestException("Scan startKey and cursor cannot be used together")
        }
    }

    companion object : QueryModel<ScanRequest<*>, Companion>() {
        val from by addDataModel { it.dataModel }
        val startKey by addStartKey(ScanRequest<*>::startKey)
        val select by embedObject(3u, ScanRequest<*>::select, dataModel = { RootPropRefGraph })
        val where by addFilter(ScanRequest<*>::where)
        val toVersion by number(5u, ScanRequest<*>::toVersion, UInt64, required = false)
        val filterSoftDeleted  by boolean(6u, ScanRequest<*>::filterSoftDeleted, default = true)
        val aggregations by embedObject(7u, ScanRequest<*>::aggregations, dataModel = { Aggregations }, alternativeNames = setOf("aggs"))
        val order by addOrder(ScanRequest<*>::order)
        val limit by number(9u, ScanRequest<*>::limit, type = UInt32, minValue = 1u, maxValue = MAX_SCAN_LIMIT, default = 100u)
        val includeStart by boolean(10u, ScanRequest<*>::includeStart, default = true)
        val allowTableScan by boolean(11u, ScanRequest<*>::allowTableScan, default = false)
        val cursor by embedObject(
            12u,
            ScanRequest<*>::cursor,
            dataModel = { ScanCursor.Model },
        )

        override fun invoke(values: ObjectValues<ScanRequest<*>, Companion>) = ScanRequest(
            dataModel = values(1u),
            startKey = values(2u),
            select = values(3u),
            where = values(4u),
            toVersion = values(5u),
            filterSoftDeleted = values(6u),
            aggregations = values(7u),
            order = values(8u),
            limit = values(9u),
            includeStart = values(10u),
            allowTableScan = values(11u),
            cursor = values(12u),
        )
    }
}
