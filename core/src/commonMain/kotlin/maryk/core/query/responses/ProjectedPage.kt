package maryk.core.query.responses

import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values

/** A typed result and the metadata of the exact source row. */
class SelectedRow<M : IsRootDataModel, T> internal constructor(
    row: ValuesWithMetaData<M>, val value: T
) {
    val key = row.key
    val firstVersion = row.firstVersion
    val lastVersion = row.lastVersion
    val isDeleted = row.isDeleted
}

/** Decode once in store order. Only allocate metadata wrappers when callers ask for rows. */
class ProjectedPage<M : IsRootDataModel, T> internal constructor(
    val response: ValuesResponse<M>, decode: (Values<M>) -> T
) {
    val values: List<T> = response.values.map { decode(it.values) }
    val rows: List<SelectedRow<M, T>> by lazy {
        response.values.mapIndexed { index, row -> SelectedRow(row, values[index]) }
    }
    val nextCursor get() = response.nextCursor
    val dataFetchType get() = response.dataFetchType
    val aggregations get() = response.aggregations
}
