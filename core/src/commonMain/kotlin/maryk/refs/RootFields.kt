package maryk.refs

import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.values.Values as Row

/** A partial row can omit a required field. Full reads use row[field] instead. */
fun <D : RootDataModel<D>, T : Any> Row<D>?.readOrNull(
    select: D.() -> DeclaredRef<D, T, *, *, *>
): T? {
    val row = this ?: return null
    val field = row.dataModel.select()
    require(field.owner === row.dataModel) { "Foreign field ${field.name}" }
    return row.get { field.property }
}

/** Build the original datastore graph without losing the root type at the call site. */
fun <D : RootDataModel<D>> D.fieldGraph(select: D.() -> List<DeclaredRef<D, *, *, *, *>>) =
    graph {
        select().map { field ->
            require(field.owner === this) { "Foreign field ${field.name}" }
            field.property
        }
    }
