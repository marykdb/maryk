package maryk.datastore.shared

import maryk.core.properties.types.Key
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse

/** Both projected and complete records must fall within the requested read boundary. */
internal fun ValuesResponse<*>.matchesReadBoundary(request: IsFetchRequest<*, *>): Boolean {
    val model = request.dataModel
    val cutoff = request.toVersion
    if (dataModel.Meta.name != model.Meta.name) return false
    return values.all { row ->
        val actual = row.values.dataModel
        (actual === model || actual.Meta.name == model.Meta.name) &&
            row.firstVersion <= row.lastVersion && (cutoff == null || row.lastVersion <= cutoff) &&
            (!request.filterSoftDeleted || !row.isDeleted)
    }
}

internal fun ValuesResponse<*>.matchesScanRequest(request: ScanRequest<*>) =
    values.size.toUInt() <= request.limit && matchesReadBoundary(request)

/**
 * Check the model, read boundary and key multiplicities of a Get. Absent records are
 * allowed, and a store may return matches in a different order.
 */
fun ValuesResponse<*>.matchesGetRequest(request: GetRequest<*>): Boolean {
    val keys = request.keys
    if (nextCursor != null || values.size > keys.size || !matchesReadBoundary(request)) return false
    // Ordered replies (including filtered subsequences) need no auxiliary map.
    if (values.size == 1) return values.single().key in keys
    val requested = keys.iterator()
    for (row in values) {
        do {
            if (!requested.hasNext()) return matchesUnorderedKeys(keys)
        } while (requested.next() != row.key)
    }
    return true
}

private fun ValuesResponse<*>.matchesUnorderedKeys(keys: List<Key<*>>): Boolean {
    // Get permits repeated keys. Every returned occurrence must have been requested.
    val remaining = keys.groupingBy { it }.eachCountTo(mutableMapOf())
    for (row in values) {
        val count = remaining[row.key] ?: return false
        if (count == 1) remaining.remove(row.key) else remaining[row.key] = count - 1
    }
    return true
}
