@file:OptIn(GeneratedRefApi::class, ExperimentalTypeInference::class)

package maryk.refs

import kotlin.experimental.ExperimentalTypeInference
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.wrapper.*
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.*
import maryk.core.query.dsl.Fields
import maryk.core.values.Values as Row

context(scope: Fields<D>)
operator fun <D : IsValuesDataModel> NativeRef<D, *>.unaryPlus() {
    if (this is DeclaredRef<*, *, *, *, *>) scope.include(this, property)
    else scope.include(this, owner.selectionNodes(listOf(path)))
}

context(scope: Fields<D>)
operator fun <D : IsValuesDataModel> Ref<Row<D>, *>.unaryPlus() {
    require(this is NativeRef<D, *>) { "Expected a native field" }
    this.unaryPlus()
}

/** Merge paths with the same parent before submitting the graph to the store. */
context(scope: Fields<D>)
operator fun <D : IsValuesDataModel> Selection<Row<D>>.unaryPlus() {
    require(refs.isNotEmpty()) { "Empty selection" }
    refs.forEach { +it }
}

private typealias MapField = IsMapDefinitionWrapper<Any, Row<IsValuesDataModel>, *, *, *>
private typealias MultiField = MultiTypeDefinitionWrapper<TypeEnum<Any>, Any, *, *, *>
private typealias EmbedField = EmbeddedValuesDefinitionWrapper<IsValuesDataModel, IsPropertyContext>

@GeneratedRefApi
fun IsValuesDataModel.selectionFieldAt(step: Step): IsDefinitionWrapper<*, *, *, *> {
    val field = requireNotNull(get(step.index)) { "Unknown field ${step.index}" }
    require(field.name == step.name) { "Expected ${step.name} at ${step.index}, found ${field.name}" }
    return field
}

/** Group only identical branches. A whole field subsumes narrower paths, never the reverse. */
@Suppress("UNCHECKED_CAST")
@GeneratedRefApi
fun <D : IsValuesDataModel> D.selectionNodes(paths: List<List<Step>>): List<IsPropRefGraphNode<D>> {
    require(paths.isNotEmpty() && paths.none { it.isEmpty() }) { "Select at least one field" }
    // A flat projection is already deduplicated. For a few distinct fields we can also
    // skip both grouping maps. Overlapping paths must still go through the full merge.
    if (paths.size <= 4 && paths.indices.all { i ->
        val step = paths[i].first()
        step.branch == null && (0 until i).none { paths[it].first().index == step.index }
    }) return paths.map { path ->
        val field = selectionFieldAt(path.first())
        if (path.size == 1) field else graph(field as EmbedField) { selectionNodes(listOf(path.subList(1, path.size))) }
    }
    return paths.groupBy { it.first().index }.flatMap { (_, siblings) ->
        val field = selectionFieldAt(siblings.first().first())
        require(siblings.all { it.first().name == field.name })
        if (siblings.any { it.size == 1 && it.first().branch == null }) return@flatMap listOf(field)
        // Maryk has no list or set item graph. Narrow the collection in RowField.
        if (field is IsListDefinitionWrapper<*, *, *, *, *> || field is SetDefinitionWrapper<*, *, *>) {
            return@flatMap listOf(field)
        }
        // Type graphs can narrow embedded cases only. A scalar case needs the union field.
        if (siblings.any { path ->
            val branch = path.first().branch
            branch is Branch.Case && (field as MultiField).definition(branch.type) !is IsEmbeddedValuesDefinition<*, *>
        }) return@flatMap listOf(field)
        siblings.groupBy { it.first().branch }.map { (branch, paths) ->
            val sub = paths.map { it.subList(1, it.size) }
            // A native keyed graph narrows numbered child fields only. Fetch that entry when
            // the next selector is an anonymous key, case or list position, then narrow in RowField.
            val whole = sub.any { it.isEmpty() || it.first().index == 0u }
            when (branch) {
                null -> graph(field as EmbedField) { selectionNodes(sub) }
                is Branch.Key -> if (whole) (field as MapField)[branch.key]
                    else (field as MapField).graph(branch.key) { selectionNodes(sub) }
                Branch.Each -> (field as MapField).eachValueGraph { selectionNodes(sub) }
                is Branch.Case -> {
                    val multi = field as MultiField
                    val case = branch.type as TypeEnum<Row<IsValuesDataModel>>
                    multi.withTypeGraph(case) { if (whole) toList() else selectionNodes(sub) }
                }
                is Branch.Item -> error("Expected a list")
            }
        }
    }
}

/** Unit? prevents Kotlin from coercing a returned single field to Unit. */
context(scope: Fields<M>)
@OverloadResolutionByLambdaReturnType
operator fun <M : IsValuesDataModel, D : IsValuesDataModel> NativeRef<M, out Row<D>?>.invoke(
    block: context(Fields<D>) D.() -> Unit?
) {
    scope.requireOwner(owner)
    val model = definition.childModel<D>()
    for (field in model.readers(Fields.nested(model, block))) +child { field }
}

context(scope: Fields<M>)
@OverloadResolutionByLambdaReturnType
fun <M : IsValuesDataModel, K : Any, D : IsValuesDataModel> NativeRef<M, out Map<K, Row<D>>?>.each(
    block: context(Fields<D>) D.() -> Unit?
) {
    scope.requireOwner(owner)
    val model = (definition as IsMapDefinition<*, *, *>).valueDefinition.childModel<D>()
    for (field in model.readers(Fields.nested(model, block))) +each { field }
}
