@file:OptIn(maryk.refs.GeneratedRefApi::class)

package maryk.core.query

import maryk.core.aggregations.Aggregations
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.filters.IsFilter
import maryk.core.query.orders.IsOrder
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ProjectedPage
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.Values as NativeValues
import maryk.refs.*

/** Only the native request travels to the store. A projection lambda stays on the client. */
class RootQuery<DM : IsRootDataModel, R> @GeneratedRefApi constructor(
    val request: IsFetchRequest<DM, ValuesResponse<DM>>,
    private val decode: (NativeValues<DM>) -> R
) {
    fun project(response: ValuesResponse<DM>): ProjectedPage<DM, R> {
        require(response.dataModel === request.dataModel) { "Response belongs to another model" }
        return ProjectedPage(response, decode)
    }
}

private typealias Request<DM> = (RootPropRefGraph<DM>) -> IsFetchRequest<DM, ValuesResponse<DM>>

/** Only the graph and its immutable decoder are reusable. Every request owns its filters and cursor. */
class RootReader<DM : IsRootDataModel, M : Any> @GeneratedRefApi constructor(
    private val root: DM,
    private val checkField: ((Ref<M, *>) -> Unit)? = null,
) {
    @Suppress("UNCHECKED_CAST")
    internal fun <T : Any> scalar(ref: Ref<M, out T?>): ScalarRef<T> {
        checkField?.invoke(ref)
        return root.nativeRef(ref.path) as ScalarRef<T>
    }

    private fun <R> binding(select: Select<M, R>) = select.bindingFor(root) { model, refs ->
        checkField?.let { check -> refs.forEach(check) }
        model.graph { nodes(refs.map { it.path }) }
    }

    fun graph(select: Select<M, *>): RootPropRefGraph<DM> = binding(select).graph

    fun <R> query(select: Select<M, R>, request: Request<DM>): RootQuery<DM, R> =
        selected(select, request)

    private inline fun <R> selected(select: Select<M, R>, request: Request<DM>): RootQuery<DM, R> {
        val binding = binding(select)
        return RootQuery(request(binding.graph), binding.decoder(::prepareDecoder))
    }

    // The query overloads preserve the concrete owner of each predicate and ordering.
    // Once bound, all roots can share the same request construction and projection.
    @GeneratedRefApi
    fun <R> getSelected(
        keys: Array<out Key<DM>>, select: Select<M, R>, where: IsFilter?,
        toVersion: ULong?, filterSoftDeleted: Boolean, aggregations: Aggregations?
    ): RootQuery<DM, R> = selected(select) { graph ->
        root.get(*keys, select = graph, where = where, toVersion = toVersion,
            filterSoftDeleted = filterSoftDeleted, aggregations = aggregations)
    }

    @GeneratedRefApi
    fun <R> scanSelected(
        select: Select<M, R>, startKey: Key<DM>?, order: IsOrder?, limit: UInt, includeStart: Boolean,
        allowTableScan: Boolean, cursor: ScanCursor?, where: IsFilter?, toVersion: ULong?,
        filterSoftDeleted: Boolean, aggregations: Aggregations?
    ): RootQuery<DM, R> = selected(select) { graph ->
        root.scan(startKey = startKey, select = graph, where = where, order = order,
            limit = limit, includeStart = includeStart, allowTableScan = allowTableScan,
            cursor = cursor, toVersion = toVersion, filterSoftDeleted = filterSoftDeleted,
            aggregations = aggregations)
    }
}

private fun <DM : IsRootDataModel, M : Any, R> prepareDecoder(
    root: DM, select: Select<M, R>, refs: List<Ref<M, *>>
): (NativeValues<DM>) -> R {
    if (refs.size == 1) {
        val field = RowField(root, refs.single())
        if (select is Ref<M, R>) return { row -> select.fromStoredValue(field.read(row)) }
        return { row -> select.fromStorage { field.read(row) } }
    }
    val fields = refs.associateWith { RowField(root, it) }
    return { row -> select.fromStorage { fields.getValue(it).read(row) } }
}
