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
import maryk.core.query.filters.singleReferenceInFilter
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.Order
import maryk.core.query.orders.Orders
import maryk.core.query.requests.RequestType.ScanChanges
import maryk.core.query.responses.ChangesResponse
import maryk.core.values.ObjectValues

/**
 * Read changes for up to [limit] records starting at [startKey]. [fromVersion] is inclusive.
 * [maxVersions] defaults to one revision per record.
 *
 * Use [Order.ascending] or [Order.descending] for the entire primary key, including a
 * composite key. An explicit property order accepts a single required, final path.
 * References in [where] must also be required and final throughout the path.
 */
fun <DM : IsRootDataModel> DM.scanChanges(
    startKey: Key<DM>? = null,
    where: IsFilter? = null,
    order: IsOrder? = null,
    limit: UInt = 100u,
    includeStart: Boolean = true,
    fromVersion: ULong = 0uL,
    toVersion: ULong? = null,
    maxVersions: UInt = 1u,
    select: RootPropRefGraph<DM>? = null,
    filterSoftDeleted: Boolean = true
) =
    ScanChangesRequest(
        this,
        startKey,
        where,
        order,
        limit,
        includeStart,
        fromVersion,
        toVersion,
        maxVersions,
        select,
        filterSoftDeleted
    )

/**
 * A Request to scan DataObjects by key from [startKey] until [limit] for specific [dataModel]
 * It will only fetch the changes [fromVersion] (Inclusive) until [maxVersions] (Default=1) is reached.
 * Can also contain a [where] filter, [filterSoftDeleted], [toVersion] to further limit results.
 * Results can be ordered with an [order] and only selected properties can be returned with a [select] graph
 */
data class ScanChangesRequest<DM : IsRootDataModel> internal constructor(
    override val dataModel: DM,
    override val startKey: Key<DM>? = null,
    override val where: IsFilter? = null,
    override val order: IsOrder? = null,
    override val limit: UInt = 100u,
    override val includeStart: Boolean = true,
    override val fromVersion: ULong = 0uL,
    override val toVersion: ULong? = null,
    override val maxVersions: UInt = 1u,
    override val select: RootPropRefGraph<DM>? = null,
    override val filterSoftDeleted: Boolean = true
) : IsScanRequest<DM, ChangesResponse<DM>>, IsChangesRequest<DM, ChangesResponse<DM>>, IsTransportableRequest<ChangesResponse<DM>> {
    override val requestType = ScanChanges
    override val responseModel = ChangesResponse

    init {
        // A mutable filter or ordering path can move a record out of the scan
        // before the reader has seen its changes.
        if (where != null) {
            dataModel.singleReferenceInFilter(where) { ref ->
                !ref.propertyDefinition.required || !ref.propertyDefinition.final
            }?.let { ref ->
                throw RequestException("ScanChanges filter property `$ref` must be required and final throughout its path")
            }
        }

        if (order is Orders) {
            throw RequestException(
                "ScanChanges accepts one order. Use Order.ascending or Order.descending for the entire primary key, including a composite key."
            )
        }
        if (order is Order && order.propertyReference?.unwrap()?.any {
                !it.propertyDefinition.required || !it.propertyDefinition.final
            } == true
        ) {
            throw RequestException("ScanChanges order property `${order.propertyReference}` must be required and final throughout its path")
        }
    }

    // Aggregations are not allowed on a scan changes request
    override val aggregations: Aggregations? = null

    init {
        if (limit == 0u) {
            throw RequestException("Scan changes limit should be at least 1")
        }
        if (limit > MAX_SCAN_LIMIT) {
            throw RequestException("Scan changes limit $limit exceeds maximum $MAX_SCAN_LIMIT")
        }
        startKey?.let(dataModel::validateKey)
        validateMaxVersions(maxVersions, "Scan changes")
    }

    companion object : QueryModel<ScanChangesRequest<*>, Companion>() {
        val from by addDataModel { it.dataModel }
        val startKey by addStartKey(ScanChangesRequest<*>::startKey)
        val select by embedObject(3u, ScanChangesRequest<*>::select, dataModel = { RootPropRefGraph })
        val where by addFilter(ScanChangesRequest<*>::where)
        val toVersion by number(5u, ScanChangesRequest<*>::toVersion, UInt64, required = false)
        val filterSoftDeleted  by boolean(6u, ScanChangesRequest<*>::filterSoftDeleted, default = true)
        val order by addOrder(ScanChangesRequest<*>::order)
        val limit by number(9u, ScanChangesRequest<*>::limit, type = UInt32, minValue = 1u, maxValue = MAX_SCAN_LIMIT, default = 100u)
        val includeStart by boolean(10u, ScanChangesRequest<*>::includeStart, default = true)
        val fromVersion by number(11u, ScanChangesRequest<*>::fromVersion, UInt64)
        val maxVersions by number(12u, ScanChangesRequest<*>::maxVersions, UInt32, maxValue = 1000u)

        override fun invoke(values: ObjectValues<ScanChangesRequest<*>, Companion>) =
            ScanChangesRequest(
                dataModel = values(1u),
                startKey = values(2u),
                select = values(3u),
                where = values(4u),
                toVersion = values(5u),
                filterSoftDeleted = values(6u),
                order = values(8u),
                limit = values(9u),
                includeStart = values(10u),
                fromVersion = values(11u),
                maxVersions = values(12u)
            )
    }
}
