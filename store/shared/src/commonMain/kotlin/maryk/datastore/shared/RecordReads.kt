package maryk.datastore.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.scan

/** The record is missing or excluded by the request's visibility rules. */
class RecordNotFoundException(val model: IsRootDataModel, val key: Key<*>) :
    RequestException("No matching record in ${model.Meta.name}")

suspend fun <DM : IsRootDataModel> IsDataStore.getOrThrow(
    model: DM,
    key: Key<DM>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
): ValuesWithMetaData<DM> = getOrNull(model, key, select, where, toVersion, filterSoftDeleted)
    ?: throw RecordNotFoundException(model, key)

/** Whole-record metadata at the requested version, without projected property values. */
data class RecordMetadata<DM : IsRootDataModel>(
    val key: Key<DM>,
    val firstVersion: ULong,
    val lastVersion: ULong,
    val isDeleted: Boolean,
)

internal fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.metadata() =
    RecordMetadata(key, firstVersion, lastVersion, isDeleted)

suspend fun <DM : IsRootDataModel> IsDataStore.getMetadata(
    model: DM,
    key: Key<DM>,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
): RecordMetadata<DM>? = getOrNull(model, key, model.graph { emptyList() }, where, toVersion, filterSoftDeleted)
    ?.metadata()

/** True only for a matching, visible record. Store errors propagate. */
suspend fun <DM : IsRootDataModel> IsDataStore.exists(
    model: DM,
    key: Key<DM>,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
): Boolean = getOrNull(model, key, model.graph { emptyList() }, where, toVersion, filterSoftDeleted) != null

/** Issue one scan with a limit of one, preserving an opening key or continuation. */
suspend fun <DM : IsRootDataModel> IsDataStore.scanFirstOrNull(request: ScanRequest<DM>): ValuesWithMetaData<DM>? =
    execute(request.withPage(limit = 1u)).values.firstOrNull()

/** More than one row matched a scan that expected at most one result. */
class NonUniqueResultException(val model: IsRootDataModel) :
    RequestException("Multiple matching records in ${model.Meta.name}")

/**
 * Return the only matching row, or null for none. Look for up to two rows from the supplied
 * starting boundary even when the page size is one. Throw [NonUniqueResultException] on ambiguity.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.scanUniqueOrNull(request: ScanRequest<DM>): ValuesWithMetaData<DM>? {
    val rows = scanRows(request.withPage(limit = 2u)).take(2).toList()
    if (rows.size > 1) throw NonUniqueResultException(request.dataModel)
    return rows.firstOrNull()
}

/** Probe the first match using a metadata projection whenever the cursor permits it. */
suspend fun <DM : IsRootDataModel> IsDataStore.hasAny(request: ScanRequest<DM>): Boolean =
    scanFirstOrNull(request.forKeyRead()) != null

/** Stream keys in scan order without opening a subscription. */
fun <DM : IsRootDataModel> IsDataStore.scanKeys(request: ScanRequest<DM>): Flow<Key<DM>> =
    scanRows(request.forKeyRead()).map { it.key }

// A continuation is bound to the caller's original projection and aggregations.
private fun <DM : IsRootDataModel> ScanRequest<DM>.forKeyRead() =
    if (cursor != null) this else readQuery(select = dataModel.graph { emptyList() }, keepAggregations = false)

internal fun <DM : IsRootDataModel> ScanRequest<DM>.readQuery(
    select: RootPropRefGraph<DM>? = this.select,
    toVersion: ULong? = this.toVersion,
    keepAggregations: Boolean = true,
): ScanRequest<DM> = dataModel.scan(
    startKey = startKey, select = select, where = where, order = order, limit = limit,
    includeStart = includeStart, toVersion = toVersion, filterSoftDeleted = filterSoftDeleted,
    aggregations = if (keepAggregations) aggregations else null, allowTableScan = allowTableScan, cursor = cursor,
).let { if (byteLimitedPages) it.withByteLimitedPages() else it }
