@file:OptIn(maryk.refs.GeneratedRefApi::class)

package maryk.core.query

import maryk.core.aggregations.Aggregations
import maryk.core.models.RootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.refs.asSelection
import maryk.core.properties.types.Key
import maryk.core.query.requests.ScanCursor
import maryk.core.values.Values
import maryk.refs.NativeRef
import maryk.refs.Select

private fun <D : RootDataModel<D>> D.rowReader() = RootReader<D, Values<D>>(this) {
    require(it !is NativeRef<*, *> || it.owner === this) { "Foreign native reference" }
}

fun <D : RootDataModel<D>, R> D.get(
    vararg keys: Key<D>, select: Select<Values<D>, R>, where: Where<Values<D>>? = null,
    toVersion: ULong? = null, filterSoftDeleted: Boolean = true, aggregations: Aggregations? = null
): RootQuery<D, R> {
    val reader = rowReader()
    return reader.getSelected(keys, select, where?.bind(reader), toVersion, filterSoftDeleted, aggregations)
}

fun <D : RootDataModel<D>, R> D.scan(
    select: Select<Values<D>, R>, startKey: Key<D>? = null, order: OrderBy<Values<D>>? = null,
    limit: UInt = 100u, includeStart: Boolean = true, allowTableScan: Boolean = false,
    cursor: ScanCursor? = null, where: Where<Values<D>>? = null, toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true, aggregations: Aggregations? = null
): RootQuery<D, R> {
    val reader = rowReader()
    return reader.scanSelected(select, startKey, order?.bind(reader), limit, includeStart, allowTableScan, cursor,
        where?.bind(reader), toVersion, filterSoftDeleted, aggregations)
}

/** Typed reads use the original local paths or the explicit fields of a native graph. */
fun <D : RootDataModel<D>> D.get(
    vararg keys: Key<D>, select: RootPropRefGraph<D>, where: Where<Values<D>>? = null,
    toVersion: ULong? = null, filterSoftDeleted: Boolean = true, aggregations: Aggregations? = null
): RootQuery<D, maryk.refs.Values<Values<D>>> {
    return get(*keys, select = select.asSelection(this), where = where, toVersion = toVersion,
        filterSoftDeleted = filterSoftDeleted, aggregations = aggregations)
}

fun <D : RootDataModel<D>> D.scan(
    select: RootPropRefGraph<D>, startKey: Key<D>? = null, order: OrderBy<Values<D>>? = null,
    limit: UInt = 100u, includeStart: Boolean = true, allowTableScan: Boolean = false,
    cursor: ScanCursor? = null, where: Where<Values<D>>? = null, toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true, aggregations: Aggregations? = null
): RootQuery<D, maryk.refs.Values<Values<D>>> {
    return scan(select.asSelection(this), startKey, order, limit, includeStart, allowTableScan, cursor,
        where, toVersion, filterSoftDeleted, aggregations)
}
