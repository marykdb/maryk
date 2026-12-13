package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.MAX_REQUEST_BATCH_SIZE
import maryk.core.query.requests.copyWithOwnedFetch
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.copyWithOwnedValues

private fun <DM : IsRootDataModel> ValuesResponse<DM>.pointRows(model: DM): List<ValuesWithMetaData<DM>> {
    val name = model.Meta.name
    if (nextCursor != null || dataModel.Meta.name != name || values.any { it.values.dataModel.Meta.name != name }) {
        throw RequestException("Get returned an unexpected model or continuation for $name")
    }
    return values
}

/** Read one record with its metadata. Missing or filtered records yield null. Request failures propagate. */
suspend fun <DM : IsRootDataModel> IsDataStore.getOrNull(
    model: DM,
    key: Key<DM>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
): ValuesWithMetaData<DM>? {
    val rows = execute(model.get(key, select = select, where = where, toVersion = toVersion,
        filterSoftDeleted = filterSoftDeleted)).pointRows(model)
    if (rows.isEmpty()) return null
    return rows.singleOrNull()?.takeIf { it.key == key }
        ?: throw RequestException("Get returned unexpected rows for a single key")
}

/**
 * Return one position per input key, with null for missing or filtered records. Each distinct key
 * is read once. Repeated positions have independent built-in value containers.
 * Batches share the requested cutoff, but ordinary calls do not pin a snapshot.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.getAligned(
    model: DM,
    keys: List<Key<DM>>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
): List<ValuesWithMetaData<DM>?> {
    require(batchSize in 1u..MAX_REQUEST_BATCH_SIZE) { "Invalid Get batch size" }
    if (keys.isEmpty()) return emptyList()
    val positions = keys.toList()
    val distinct = positions.toMutableSet()
    val rows = getDistinctRows(model, distinct, select, where, toVersion, filterSoftDeleted, batchSize) { it }
    // Reuse the distinct-key set to give the first occurrence the original row.
    return positions.map { key ->
        val row = rows[key] ?: return@map null
        if (distinct.remove(key)) row else row.copy(values = row.values.copyWithOwnedValues())
    }
}

/**
 * Fetch each distinct key once, in batches. The map iterates in first-requested order and omits
 * missing or filtered keys. Use [getAligned] when every input needs a separate result position.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.getByKeys(
    model: DM,
    keys: Iterable<Key<DM>>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
): Map<Key<DM>, ValuesWithMetaData<DM>> {
    require(batchSize in 1u..MAX_REQUEST_BATCH_SIZE) { "Invalid Get batch size" }
    return getDistinctRows(model, keys.toSet(), select, where, toVersion, filterSoftDeleted, batchSize) { it }
}

/** Like [getByKeys], but request no property values and retain only whole-record metadata. */
suspend fun <DM : IsRootDataModel> IsDataStore.getMetadataByKeys(
    model: DM,
    keys: Iterable<Key<DM>>,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    batchSize: UInt = MAX_REQUEST_BATCH_SIZE,
): Map<Key<DM>, RecordMetadata<DM>> {
    require(batchSize in 1u..MAX_REQUEST_BATCH_SIZE) { "Invalid Get batch size" }
    return getDistinctRows(model, keys.toSet(), model.graph { emptyList() }, where, toVersion, filterSoftDeleted, batchSize) {
        it.metadata()
    }
}

private suspend fun <DM : IsRootDataModel, T : Any> IsDataStore.getDistinctRows(
    model: DM, distinct: Set<Key<DM>>, select: RootPropRefGraph<DM>?, where: IsFilter?,
    toVersion: ULong?, filterSoftDeleted: Boolean, batchSize: UInt,
    transform: (ValuesWithMetaData<DM>) -> T,
): Map<Key<DM>, T> {
    if (distinct.isEmpty()) return emptyMap()
    val query = model.get(select = select, where = where, toVersion = toVersion,
        filterSoftDeleted = filterSoftDeleted).copyWithOwnedFetch()
    val rows = mutableMapOf<Key<DM>, T>()
    for (batch in distinct.asSequence().chunked(batchSize.toInt())) {
        currentCoroutineContext().ensureActive()
        val response = execute(model.get(*batch.toTypedArray(), select = query.select, where = query.where,
            toVersion = toVersion, filterSoftDeleted = filterSoftDeleted))
        val returned = response.pointRows(model)
        // Built-in stores preserve input order, skipping missing keys. Avoid a second map for this path.
        var index = 0
        for (key in batch) {
            if (index == returned.size) break
            if (returned[index].key == key) index++
        }
        if (index == returned.size) {
            for (row in returned) rows[row.key] = transform(row)
            continue
        }
        // An adapter can return rows out of order. Restore the entire batch in input order.
        val byKey = returned.associateByTo(mutableMapOf()) { it.key }
        if (byKey.size != returned.size) throw RequestException("Get returned a duplicate key")
        for (key in batch) byKey.remove(key)?.let { rows[key] = transform(it) }
        if (byKey.isNotEmpty()) throw RequestException("Get returned an unexpected key")
    }
    return rows
}
