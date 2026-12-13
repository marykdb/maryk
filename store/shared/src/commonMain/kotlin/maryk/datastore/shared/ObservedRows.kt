package maryk.datastore.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.values.copyWithOwnedValues

/**
 * Collect an ordinary live Get or Scan as ordered rows. Each collector owns its own subscription
 * and receives the initial result (including an empty list) followed by each applied update.
 */
fun <DM : IsRootDataModel> IsDataStore.observeRows(
    request: IsFlowRequest<DM, ValuesResponse<DM>>,
): Flow<List<ValuesWithMetaData<DM>>> = flow {
    var rows = emptyList<ValuesWithMetaData<DM>>()
    executeFlow(request).collect { update ->
        rows = processUpdateResponse(update, rows)
        // The next delta needs an untouched baseline even if a consumer edits a nested collection.
        emit(rows.map { row -> row.copy(values = row.values.copyWithOwnedValues()) })
    }
}

/** Observe one key, emitting null while the record is absent or filtered out. */
fun <DM : IsRootDataModel> IsDataStore.observeOne(
    model: DM,
    key: Key<DM>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    filterSoftDeleted: Boolean = true,
): Flow<ValuesWithMetaData<DM>?> = observeRows(
    model.get(key, select = select, where = where, filterSoftDeleted = filterSoftDeleted)
).map { rows -> if (rows.isEmpty()) null else rows.single() }
