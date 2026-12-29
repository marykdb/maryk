package maryk.core.query.dsl

import maryk.core.models.IsValuesDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.wrapper.*
import maryk.core.properties.graph.*
import maryk.core.query.RootQuery
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.Values

/** A read keeps both the fields required from storage and the result type. */
sealed class ReadPlan<M : RootDataModel<M>, T> protected constructor(val model: M) {
    internal abstract val nodes: List<IsPropRefGraphNode<M>>
    internal abstract fun resolve(row: Values<M>): T
}

sealed class Projection<M : RootDataModel<M>, T> protected constructor(
    model: M,
    internal val node: IsPropRefGraphNode<M>
) : ReadPlan<M, T>(model) {
    internal final override val nodes get() = listOf(node)
}

private class Constructed<M : RootDataModel<M>, T>(
    first: ReadPlan<M, *>,
    vararg others: ReadPlan<M, *>,
    private val construct: (Values<M>) -> T
) : ReadPlan<M, T>(first.model) {
    override val nodes = buildList {
        addAll(first.nodes)
        for (input in others) {
            require(input.model === model)
            addAll(input.nodes)
        }
    }.distinct()
    override fun resolve(row: Values<M>) = construct(row)
}

fun <M : RootDataModel<M>, A, T> project(a: ReadPlan<M, A>, make: (A) -> T): ReadPlan<M, T> =
    Constructed(a) { make(it[a]) }

fun <M : RootDataModel<M>, A, B, T> project(
    a: ReadPlan<M, A>, b: ReadPlan<M, B>, make: (A, B) -> T
): ReadPlan<M, T> = Constructed(a, b) { make(it[a], it[b]) }

fun <M : RootDataModel<M>, A, B, C, T> project(
    a: ReadPlan<M, A>, b: ReadPlan<M, B>, c: ReadPlan<M, C>, make: (A, B, C) -> T
): ReadPlan<M, T> = Constructed(a, b, c) { make(it[a], it[b], it[c]) }

fun <M : RootDataModel<M>, A, B, C, D, T> project(
    a: ReadPlan<M, A>, b: ReadPlan<M, B>, c: ReadPlan<M, C>, d: ReadPlan<M, D>, make: (A, B, C, D) -> T
): ReadPlan<M, T> = Constructed(a, b, c, d) { make(it[a], it[b], it[c], it[d]) }

private fun <M : RootDataModel<M>> IsFetchRequest<M, *>.checkSelection(plan: ReadPlan<M, *>) {
    require(dataModel === plan.model) { "Read plan belongs to another model" }
    select?.let { graph -> check(plan.nodes.all { graph.covers(it) }) { "Field not selected" } }
}

/** Bind once, before executing the request. The decoder stays local. */
@OptIn(maryk.refs.GeneratedRefApi::class)
fun <M : RootDataModel<M>, T> IsFetchRequest<M, ValuesResponse<M>>.project(
    plan: ReadPlan<M, T>
): RootQuery<M, T> {
    checkSelection(plan)
    return RootQuery(this) { row -> row[plan] }
}

/** Apply the original request's selection guard to every row, including empty responses. */
fun <M : RootDataModel<M>, T> IsFetchRequest<M, *>.project(
    response: ValuesResponse<M>, plan: ReadPlan<M, T>
): List<T> {
    require(dataModel === response.dataModel)
    checkSelection(plan)
    return response.values.map { it.values[plan] }
}

private class ComputedProjection<M : RootDataModel<M>, T>(model: M, val field: ComputedField<T>) :
    Projection<M, T>(model, field.node) {
    override fun resolve(row: Values<M>) = field.read(row)
}

// The wrapper implements ProjectionField<V?> for precisely its serialized value type V.
@Suppress("UNCHECKED_CAST")
private fun <T> IsValuesDataModel.bind(field: ProjectionField<T>): ComputedField<T> {
    val plan = when (field) {
        is ComputedField<T> -> field
        is RequiredProperty<*, *, *, *> -> ComputedField(field.property, field.property) { checkNotNull(it[field.property]) as T }
        is IsDefinitionWrapper<*, *, *, *> -> ComputedField(field, field) { it[field] as T }
    }
    require(this[plan.owner.index] === plan.owner) { "Foreign property ${plan.owner.name}" }
    return plan
}

fun <M : RootDataModel<M>, T> M.project(field: M.() -> ProjectionField<T>): Projection<M, T> =
    ComputedProjection(this, bind(field()))

/** Map every entry without dropping absent leaves or flattening nested keys. */
@Suppress("UNCHECKED_CAST")
fun <K : Any, D : IsValuesDataModel, T> IsMapDefinitionWrapper<K, Values<D>, *, *, *>.all(
    field: D.() -> ProjectionField<T>
): ProjectionField<Map<K, T>> {
    val child = (definition.valueDefinition as IsEmbeddedValuesDefinition<D, *>).dataModel
    val plan = child.bind(child.field())
    return ComputedField(this, eachValueGraph { listOf(plan.node) }) { row ->
        row[this].orEmpty().mapValues { (_, item) ->
            require(item.dataModel === child)
            plan.read(item)
        }
    }
}

fun <D : IsValuesDataModel, T> FieldBranch<D>.project(
    field: D.() -> ProjectionField<T>
): ProjectionField<T?> {
    val plan = model.bind(model.field())
    val ref = parent(null)
    return ComputedField(property, build { listOf(plan.node) }) { row ->
        val item = row[ref] ?: return@ComputedField null
        require(item is Values<*> && item.dataModel === model)
        plan.read(item)
    }
}

fun <D : IsValuesDataModel, T> EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>.project(
    field: D.() -> ProjectionField<T>
): ProjectionField<T?> {
    val child = definition.dataModel
    val plan = child.bind(child.field())
    return ComputedField(this, PropRefGraph<IsValuesDataModel, D>(this, listOf(plan.node))) { row ->
        row[this]?.let {
            require(it.dataModel === child)
            plan.read(it)
        }
    }
}

/** Short form inside a scalar path. Selection blocks keep their existing invoke operator. */
operator fun <D : IsValuesDataModel, T : Any> FieldBranch<D>.invoke(
    field: D.() -> ScalarField<T>
): ScalarField<T> = path(field)

sealed interface FieldValue<out T> {
    data class Present<T>(val value: T) : FieldValue<T>
    data object NotSelected : FieldValue<Nothing>
}

/** Keep the exact request graph with a returned row. An omitted graph selects the whole record. */
fun <M : RootDataModel<M>> IsFetchRequest<M, *>.project(row: Values<M>): ProjectedValues<M> {
    require(dataModel === row.dataModel)
    return ProjectedValues(row, select)
}

class ProjectedValues<M : RootDataModel<M>> internal constructor(
    private val row: Values<M>,
    private val selection: RootPropRefGraph<M>?
) {
    fun <T : Any> read(field: RequiredProperty<M, T, *, *>): FieldValue<T> {
        require(field.owner === row.dataModel)
        if (selection != null && !selection.covers(field.property)) return FieldValue.NotSelected
        return FieldValue.Present(row[field])
    }

    operator fun <T : Any> get(field: RequiredProperty<M, T, *, *>): T = read(field).selectedValue()

    fun <T> read(path: ReadPlan<M, T>): FieldValue<T> {
        require(path.model === row.dataModel)
        if (selection != null && !path.nodes.all { selection.covers(it) }) return FieldValue.NotSelected
        return FieldValue.Present(row[path])
    }

    operator fun <T> get(path: ReadPlan<M, T>): T = read(path).selectedValue()

    private fun <T> FieldValue<T>.selectedValue(): T = when (this) {
        is FieldValue.Present -> value
        FieldValue.NotSelected -> error("Field not selected")
    }
}

// One projected path has one child at each step. An explicit key never covers a wildcard.
private fun IsPropRefGraph<*>.covers(wanted: IsPropRefGraphNode<*>): Boolean =
    properties.any { selected ->
        if (selected.index != wanted.index) return@any false
        if (selected is IsDefinitionWrapper<*, *, *, *>) return@any true
        if (wanted !is IsPropRefGraph<*> || selected !is IsPropRefGraph<*>) return@any false
        val compatible = when (selected) {
            is GraphMapValues -> wanted is GraphMapValues || wanted is GraphMapItem<*, *>
            is GraphMapItem<*, *> -> wanted is GraphMapItem<*, *> && selected.matchesKey(wanted.key)
            is TypePropRefGraph<*, *, *> -> wanted is TypePropRefGraph<*, *, *> && selected.type.index == wanted.type.index
            is PropRefGraph<*, *> -> wanted is PropRefGraph<*, *>
            else -> false
        }
        compatible && (selected is GraphMapItem<*, *> && selected.properties.isEmpty() ||
            selected.covers(wanted.properties.single()))
    }
