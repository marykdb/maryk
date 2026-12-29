@file:OptIn(maryk.refs.GeneratedRefApi::class)

package maryk

import maryk.core.query.OrderBy
import maryk.core.query.RootQuery
import maryk.core.query.RootReader
import maryk.core.query.Where
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ValuesResponse
import maryk.core.records.RecordRoot
import maryk.core.values.Values
import maryk.refs.Select
import maryk.refs.selectionNodes
import maryk.refs.checkQueryField
import maryk.refs.rowDecoder

/** Bind a hand-written Kotlin model to its own native root. Full records and projections
 * share storage fields. Selected values are converted by the mapping, without constructing T. */
class MappedRoot<T : Any>(
    val mapping: Mapping<T>,
    val model: RecordRoot<T> = RecordRoot(mapping.model),
) {
    init {
        require(model.record === mapping.model) { "The root and mapping must share a record definition" }
    }

    fun encode(record: T) = model.rootValues(mapping.encode(record))
    fun decode(row: Values<RecordRoot<T>>): T = mapping.decode(model.recordValues(row))

    private val reader = RootReader<RecordRoot<T>, T>(model, mapping::checkQueryField)

    private fun <R> query(
        select: Select<T, R>,
        request: (RootPropRefGraph<RecordRoot<T>>) -> IsFetchRequest<RecordRoot<T>, ValuesResponse<RecordRoot<T>>>,
    ): RootQuery<RecordRoot<T>, R> {
        val binding = select.bindingFor(model) { root, refs -> root.graph { selectionNodes(refs.map { it.path }) } }
        val decode = binding.decoder { root, selection, _ -> mapping.rowDecoder(root, selection) }
        return RootQuery(request(binding.graph), decode)
    }

    fun <R> get(
        vararg keys: Key<RecordRoot<T>>, select: Select<T, R>, where: Where<T>? = null,
        toVersion: ULong? = null, filterSoftDeleted: Boolean = true,
    ) = query(select) { graph ->
        model.get(*keys, select = graph, where = where?.bind(reader), toVersion = toVersion,
            filterSoftDeleted = filterSoftDeleted)
    }

    fun <R> scan(
        select: Select<T, R>, where: Where<T>? = null, order: OrderBy<T>? = null,
        startKey: Key<RecordRoot<T>>? = null, limit: UInt = 100u, includeStart: Boolean = true,
        allowTableScan: Boolean = false, cursor: ScanCursor? = null,
        toVersion: ULong? = null, filterSoftDeleted: Boolean = true,
    ) = query(select) { graph ->
        model.scan(startKey = startKey, select = graph, where = where?.bind(reader), order = order?.bind(reader),
            limit = limit, includeStart = includeStart, allowTableScan = allowTableScan,
            cursor = cursor, toVersion = toVersion, filterSoftDeleted = filterSoftDeleted)
    }
}
