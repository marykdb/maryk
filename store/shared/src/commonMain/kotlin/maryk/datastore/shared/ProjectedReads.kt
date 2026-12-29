package maryk.datastore.shared

import maryk.core.aggregations.Aggregations
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.dsl.ModelFilter
import maryk.core.query.dsl.ModelOrder
import maryk.core.query.dsl.ReadPlan
import maryk.core.query.dsl.get
import maryk.core.query.dsl.project
import maryk.core.query.dsl.scan
import maryk.core.query.RootQuery
import maryk.core.query.requests.ScanCursor

/** Keep the datastore import available for callers that explicitly name the page. */
typealias ProjectedPage<M, T> = maryk.core.query.responses.ProjectedPage<M, T>

/** Send only the native request to the store, then decode its selected fields locally. */
suspend fun <M : IsRootDataModel, T> IsDataStore.execute(
    query: RootQuery<M, T>
): ProjectedPage<M, T> = query.project(execute(query.request))

suspend fun <M : RootDataModel<M>, T> IsDataStore.get(
    vararg keys: Key<M>, select: ReadPlan<M, T>,
    where: ModelFilter<M>? = null, toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true, aggregations: Aggregations? = null
) = execute(select.model.get(*keys, select = select, where = where, toVersion = toVersion,
    filterSoftDeleted = filterSoftDeleted, aggregations = aggregations).project(select))

suspend fun <M : RootDataModel<M>, T> IsDataStore.scan(
    select: ReadPlan<M, T>, where: ModelFilter<M>? = null,
    order: ModelOrder<M>? = null, startKey: Key<M>? = null,
    limit: UInt = 100u, includeStart: Boolean = true,
    toVersion: ULong? = null, filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null, allowTableScan: Boolean = false,
    cursor: ScanCursor? = null
) = execute(select.model.scan(select, where, order, startKey, limit, includeStart, toVersion,
    filterSoftDeleted, aggregations, allowTableScan, cursor).project(select))
