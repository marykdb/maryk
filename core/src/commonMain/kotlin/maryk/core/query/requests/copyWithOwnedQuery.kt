package maryk.core.query.requests

import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.bucket.DateHistogram
import maryk.core.aggregations.bucket.EnumValues
import maryk.core.aggregations.bucket.Types
import maryk.core.aggregations.visitBranch
import maryk.core.models.IsDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.graph.FlatProjectionNodes
import maryk.core.properties.graph.GraphMapItem
import maryk.core.properties.graph.GraphMapValues
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.PropRefGraph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.graph.TypePropRefGraph
import maryk.core.properties.enum.TypeEnum
import maryk.core.query.filters.copyWithOwnedValues
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.Orders
import maryk.core.values.Values

/** Snapshot subscription keys, order, built-in filters and projection at submission. */
fun <RQ : IsFlowRequest<*, *>> RQ.copyWithOwnedQuery(): RQ = copyWithOwnedFetch()

/** Snapshot built-in fetch inputs before the request is queued. */
@Suppress("UNCHECKED_CAST")
fun <RQ : IsFetchRequest<*, *>> RQ.copyWithOwnedFetch(): RQ = when (this) {
    is GetRequest<*> -> copyGet()
    is GetChangesRequest<*> -> copyGetChanges()
    is GetUpdatesRequest<*> -> copyGetUpdates()
    is ScanRequest<*> -> copyScan()
    is ScanChangesRequest<*> -> copyScanChanges()
    is ScanUpdatesRequest<*> -> copyScanUpdates()
    is GetUpdateHistoryRequest<*> -> copyHistoryGet()
    is ScanUpdateHistoryRequest<*> -> copyHistoryScan()
    else -> this
}.also { it.validateRequestReferences() } as RQ

private fun <DM : IsRootDataModel> GetRequest<DM>.copyGet(): GetRequest<DM> {
    val ownedSelection = select?.copyProjection()
    if (keys is SingleGetKey<*> && where == null && aggregations == null && ownedSelection === select) return this
    return copy(
        keys = if (keys is SingleGetKey<*>) keys else keys.toList(),
        where = where?.copyWithOwnedValues(),
        select = ownedSelection,
        aggregations = aggregations?.copyAggregationTree(),
    )
}

private fun <DM : IsRootDataModel> GetChangesRequest<DM>.copyGetChanges() =
    copy(keys = keys.toList(), where = where?.copyWithOwnedValues(), select = select?.copyProjection())

private fun <DM : IsRootDataModel> GetUpdatesRequest<DM>.copyGetUpdates() =
    copy(keys = keys.toList(), where = where?.copyWithOwnedValues(), select = select?.copyProjection())

private fun <DM : IsRootDataModel> ScanRequest<DM>.copyScan() =
    copy(where = where?.copyWithOwnedValues(), order = order?.copyOrder(), select = select?.copyProjection(),
        aggregations = aggregations?.copyAggregationTree()).also { it.byteLimitedPages = byteLimitedPages }

private fun <DM : IsRootDataModel> ScanChangesRequest<DM>.copyScanChanges() =
    copy(where = where?.copyWithOwnedValues(), order = order?.copyOrder(), select = select?.copyProjection())

private fun <DM : IsRootDataModel> ScanUpdatesRequest<DM>.copyScanUpdates() =
    copy(where = where?.copyWithOwnedValues(), order = order?.copyOrder(), orderedKeys = orderedKeys?.toList(),
        select = select?.copyProjection())

private fun <DM : IsRootDataModel> GetUpdateHistoryRequest<DM>.copyHistoryGet() =
    copy(where = where?.copyWithOwnedValues(), select = select?.copyProjection())

private fun <DM : IsRootDataModel> ScanUpdateHistoryRequest<DM>.copyHistoryScan() =
    copy(where = where?.copyWithOwnedValues(), select = select?.copyProjection())

private fun IsOrder.copyOrder(): IsOrder = if (this is Orders) copy(orders = orders.toList()) else this

private fun Aggregations.copyAggregationTree(ancestors: MutableList<Aggregations> = mutableListOf()): Aggregations =
    visitBranch(ancestors) {
        copy(namedAggregations = namedAggregations.mapValues { (_, aggregation) ->
            when (aggregation) {
                is DateHistogram<*> -> aggregation.copy(aggregations = aggregation.aggregations?.copyAggregationTree(ancestors))
                is EnumValues<*> -> aggregation.copy(aggregations = aggregation.aggregations?.copyAggregationTree(ancestors))
                is Types<*> -> aggregation.copy(aggregations = aggregation.aggregations?.copyAggregationTree(ancestors))
                else -> aggregation
            }
        })
    }

private fun <DM : IsRootDataModel> RootPropRefGraph<DM>.copyProjection() =
    if (properties is FlatProjectionNodes<*>) this else copy(properties = properties.copyNodes())

@Suppress("UNCHECKED_CAST")
private fun <DM : IsDataModel> List<IsPropRefGraphNode<DM>>.copyNodes(): List<IsPropRefGraphNode<DM>> =
    map { node ->
        // Each copy keeps the original parent model and replaces only the child list.
        when (node) {
            is PropRefGraph<*, *> -> node.copyChildren() as IsPropRefGraphNode<DM>
            is TypePropRefGraph<*, *, *> -> node.copyChildren() as IsPropRefGraphNode<DM>
            is GraphMapValues -> node.copy(properties = node.properties.copyNodes())
            is GraphMapItem<*, *> -> node.copyChildren() as IsPropRefGraphNode<DM>
            else -> node
        }
    }

private fun <DM : IsValuesDataModel, DMS : IsValuesDataModel> PropRefGraph<DM, DMS>.copyChildren() =
    copy(properties = properties.copyNodes())

private fun <DM : IsValuesDataModel, DMS : IsValuesDataModel, E : TypeEnum<Values<DMS>>>
    TypePropRefGraph<DM, DMS, E>.copyChildren() = copy(properties = properties.copyNodes())

private fun <K : Any, DM : IsDataModel> GraphMapItem<K, DM>.copyChildren() =
    copy(properties = properties.copyNodes())
