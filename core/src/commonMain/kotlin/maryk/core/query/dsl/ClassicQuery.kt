package maryk.core.query.dsl

import maryk.core.models.*
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.wrapper.*
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.*
import maryk.core.properties.references.*
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.LessThan
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.values.Values
import maryk.core.values.RowRead

/** Local field intent before the store merges siblings or widens a collection. */
sealed interface SelectedField {
    class Path internal constructor(val field: RowRead<*, *>) : SelectedField
    class Node(
        val node: IsPropRefGraphNode<*>, val children: List<SelectedField>? = null
    ) : SelectedField
}

@DslMarker
internal annotation class SelectionScope

/** A single selection invocation. Nested blocks get their own model and collector. */
@SelectionScope
class Fields<M : IsValuesDataModel> internal constructor(internal val model: M) {
    companion object {
        /** A selector returns one reference. Mixing it with collected fields would discard paths. */
        fun <C : IsValuesDataModel, V> reference(model: C, block: context(Fields<C>) C.() -> V): V {
            val scope = Fields(model)
            val result = block(scope, model)
            require(scope.firstNode == null && scope.storage == null && scope.paths == null) { "Use + for every field in a selection block" }
            return result
        }

        fun <C : IsValuesDataModel> nested(model: C, block: context(Fields<C>) C.() -> Unit?): List<SelectedField> {
            val scope = Fields(model)
            val _ = block(scope, model)
            require(scope.requested.isNotEmpty()) { "Empty selection" }
            return scope.requested
        }
    }

    // Reading a single path needs the model context but no collection buffers.
    private var storage: MutableList<IsPropRefGraphNode<M>>? = null
    private var paths: MutableList<SelectedField>? = null
    // Keep a single selection inline until a second field needs collection buffers.
    private var firstNode: IsPropRefGraphNode<M>? = null
    private var firstPath: SelectedField? = null
    internal val nodes get() = storage ?: mutableListOf<IsPropRefGraphNode<M>>().also {
        firstNode?.let(it::add)
        storage = it
    }
    internal val requested get() = paths ?: mutableListOf<SelectedField>().also {
        firstPath?.let(it::add)
        paths = it
    }

    private fun append(node: IsPropRefGraphNode<M>, path: SelectedField) {
        if (firstNode == null && storage == null && paths == null) {
            firstNode = node
            firstPath = path
        } else {
            nodes.add(node)
            requested.add(path)
        }
    }

    internal fun collectedNodes(): List<IsPropRefGraphNode<M>> = storage ?: listOfNotNull(firstNode)
    internal fun snapshotPaths(): List<SelectedField> = paths?.toList() ?: listOfNotNull(firstPath)

    fun include(field: RowRead<M, *>, storage: IsPropRefGraphNode<M>) {
        requireOwner(field.owner)
        validate(storage)
        append(storage, SelectedField.Path(field))
    }

    fun include(field: RowRead<M, *>, storage: List<IsPropRefGraphNode<M>>) {
        require(storage.isNotEmpty()) { "A path requires storage fields" }
        requireOwner(field.owner)
        storage.forEach(::validate)
        nodes.addAll(storage)
        requested.add(SelectedField.Path(field))
    }

    internal fun branch(build: ((Fields<*>) -> Unit) -> IsPropRefGraphNode<M>) {
        var children: List<SelectedField>? = null
        val node = build { children = it.requested.toList() }
        append(node, SelectedField.Node(node, children))
    }

    /** Include native branches, including prebuilt subgraphs from mapped models. */
    fun include(node: IsPropRefGraphNode<M>) {
        validate(node)
        append(node, SelectedField.Node(node))
    }

    private fun validate(node: IsPropRefGraphNode<M>) {
        val field = when (node) {
            is IsDefinitionWrapper<*, *, *, *> -> node
            is PropRefGraph<*, *> -> node.parent
            is TypePropRefGraph<*, *, *> -> node.parent
            is GraphMapItem<*, *> -> node.mapReference.propertyDefinition
            is GraphMapValues -> node.mapReference.propertyDefinition
            else -> error("Unsupported selection node ${node.graphType}")
        }
        checkOwner(field)
    }

    /** Keep instance identity even when two roots have the same generic type. */
    fun requireOwner(owner: M) {
        require(owner === model) { "Foreign selection" }
    }

    internal fun checkOwner(field: IsDefinitionWrapper<*, *, *, *>) {
        require(model[field.index] === field) { "Foreign property ${field.name}" }
    }
}

private fun <M : IsValuesDataModel> M.collect(block: context(Fields<M>) M.() -> Unit, capture: (Fields<M>) -> Unit) =
    Fields(this).also { block(it, this) }.also(capture).nodes.coalesce().also { require(it.isNotEmpty()) { "Empty selection" } }

/** A store looks up one branch per key/variant. Join sibling paths before that lookup. */
private fun <D : IsDataModel> List<IsPropRefGraphNode<D>>.coalesce(): List<IsPropRefGraphNode<D>> {
    if (size < 2) return this
    if (all { it is IsDefinitionWrapper<*, *, *, *> }) {
        // Most small projections already have unique fields. Avoid a hash set and a second list.
        if (size <= 8) {
            for (i in 1 until size) {
                val index = this[i].index
                for (j in 0 until i) if (this[j].index == index) return distinctBy { it.index }
            }
            return this
        }
        return distinctBy { it.index }
    }
    return groupBy { it.index }.values.flatMap { fields ->
        val whole = fields.firstOrNull { it is IsDefinitionWrapper<*, *, *, *> }
        if (whole != null) return@flatMap listOf(whole)
        fields.groupBy {
            when (it) {
                is GraphMapItem<*, *> -> it.key
                is TypePropRefGraph<*, *, *> -> it.type
                else -> null
            }
        }.values.map { branches ->
            if (branches.size == 1) branches.first() else branches.joinBranch()
        }
    }
}

// One model, property index and discriminator identify a single child model.
// Rebuild the same node type and keep the ordering expected by binary search.
@Suppress("UNCHECKED_CAST")
private fun <D : IsDataModel> List<IsPropRefGraphNode<D>>.joinBranch(): IsPropRefGraphNode<D> {
    val children = map { (it as IsPropRefGraph<*>).properties }
    if (children.any { it.isEmpty() }) return first { (it as IsPropRefGraph<*>).properties.isEmpty() }
    val merged = (children.flatten() as List<IsPropRefGraphNode<IsDataModel>>).coalesce().sortedBy { it.index }
    return when (val branch = first()) {
        is GraphMapItem<*, *> -> branch.copy(properties = merged)
        is GraphMapValues -> branch.copy(properties = merged)
        is PropRefGraph<*, *> -> branch.copy(properties = merged)
        is TypePropRefGraph<*, *, *> -> branch.copy(properties = merged)
        else -> error("Unsupported selection branch")
    } as IsPropRefGraphNode<D>
}

/** For decoded graphs only explicit storage nodes are known. Check their owner before reading. */
fun <M : IsRootDataModel> RootPropRefGraph<M>.requestedFields(owner: M): List<SelectedField> {
    require(model == null || model === owner) { "Foreign selection" }
    return requested ?: Fields(owner).also { fields -> properties.forEach(fields::include) }.requested
}

/** Build the same native graph consumed by get and scan, without a generated model. */
fun <M : IsRootDataModel> M.select(block: context(Fields<M>) M.() -> Unit): RootPropRefGraph<M> {
    val fields = Fields(this)
    block(fields, this)
    val collected = fields.collectedNodes()
    require(collected.isNotEmpty()) { "Empty selection" }
    val nodes = if (collected.size > 8 && collected.all { it is IsDefinitionWrapper<*, *, *, *> }) {
        collected.distinctSortedLeaves()
    } else collected.coalesce().sortedProjectionNodes()
    return RootPropRefGraph(nodes, this, fields.snapshotPaths())
}

context(scope: Fields<M>)
operator fun <M : IsRootDataModel> RootPropRefGraph<M>.unaryPlus() {
    model?.let(scope::requireOwner)
    val paths = requested
    if (paths == null) {
        properties.forEach(scope::include)
    } else {
        scope.nodes.addAll(properties)
        scope.requested.addAll(paths)
    }
}

context(scope: Fields<M>)
operator fun <M : IsValuesDataModel> IsDefinitionWrapper<*, *, *, *>.unaryPlus() {
    scope.include(this)
}

context(scope: Fields<M>)
fun <M : IsValuesDataModel, D : IsValuesDataModel> EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>.select(
    block: context(Fields<D>) D.() -> Unit
) {
    scope.checkOwner(this)
    scope.branch { capture -> scope.model.graph(this) { collect(block, capture) } }
}

/** Explicit key-only read. An accidentally empty select block still fails. */
fun <M : IsRootDataModel> M.selectKeys() = graph { emptyList() }

context(scope: Fields<M>)
operator fun <M : IsValuesDataModel> IsPropRefGraphNode<M>.unaryPlus() = scope.include(this)

context(scope: Fields<M>)
operator fun <M : IsValuesDataModel> List<IsPropRefGraphNode<M>>.unaryPlus() {
    forEach(scope::include)
}

/** A keyed map entry or typed variant, usable for both projections and references. */
class FieldBranch<D : IsValuesDataModel> internal constructor(
    internal val property: IsDefinitionWrapper<*, *, *, *>,
    internal val model: D,
    internal val parent: (AnyPropertyReference?) -> AnyPropertyReference,
    internal val build: (D.() -> List<IsPropRefGraphNode<D>>) -> IsPropRefGraphNode<IsValuesDataModel>
) {
    context(scope: Fields<M>)
    operator fun <M : IsValuesDataModel> invoke(block: context(Fields<D>) D.() -> Unit) {
        scope.checkOwner(property)
        scope.branch { capture -> build { collect(block, capture) } }
    }

    /** A bare +map[key] selects the complete entry, even when the same map also uses blocks. */
    context(scope: Fields<M>)
    operator fun <M : IsValuesDataModel> unaryPlus() {
        scope.checkOwner(property)
        scope.include(build { if (property is MultiTypeDefinitionWrapper<*, *, *, *, *>) toList() else emptyList() })
    }

    fun <R : AnyPropertyReference> field(selector: D.() -> IsReferenceCreator<R>): IsReferenceCreator<R> =
        IsReferenceCreator { outer ->
            val base = parent(outer)
            val result = model.selector().ref(base)
            var child: AnyPropertyReference = result
            while (child is IsPropertyReferenceWithParent<*, *, *, *> && child.parentReference !== base) {
                child = requireNotNull(child.parentReference) { "Detached reference" }
            }
            val field = child.propertyDefinition as IsDefinitionWrapper<*, *, *, *>
            require(model[field.index] === field) { "Foreign property ${field.name}" }
            result
        }
}

@Suppress("UNCHECKED_CAST")
operator fun <K : Any, D : IsValuesDataModel> IsMapDefinitionWrapper<K, Values<D>, *, *, *>.get(key: K): FieldBranch<D> {
    val child = (definition.valueDefinition as IsEmbeddedValuesDefinition<D, *>).dataModel
    return FieldBranch(this, child, at(key)::ref) { graph(key, it) }
}

context(scope: Fields<M>)
fun <M : IsValuesDataModel, K : Any, D : IsValuesDataModel> IsMapDefinitionWrapper<K, Values<D>, *, *, *>.each(
    block: context(Fields<D>) D.() -> Unit
) {
    scope.checkOwner(this)
    scope.branch { capture -> eachValueGraph { collect(block, capture) } }
}

@Suppress("UNCHECKED_CAST")
operator fun <D : IsValuesDataModel, E : TypeEnum<Values<D>>> MultiTypeDefinitionWrapper<in E, *, *, *, *>.get(case: E): FieldBranch<D> {
    val child = (definition.definition(case) as IsEmbeddedValuesDefinition<D, *>).dataModel
    return FieldBranch(this, child, atType(case)::ref) { withTypeGraph(case, it) }
}

operator fun <T : Any> Values<*>.get(field: IsDefinitionWrapper<T, *, *, *>): T? {
    require(dataModel[field.index] === field) { "Foreign property ${field.name}" }
    return this[field.ref()]
}

fun IsValueDefinitionWrapper<*, *, *, *>.ascending() = ref().ascending()
fun IsValueDefinitionWrapper<*, *, *, *>.descending() = ref().descending()

typealias ScalarField<T> = IsReferenceCreator<IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>>
infix fun <T : Comparable<T>> ScalarField<T>.gt(value: T) = GreaterThan(ref(null) with value)
infix fun <T : Comparable<T>> ScalarField<T>.lt(value: T) = LessThan(ref(null) with value)
infix fun <T : Any> ScalarField<T>.eq(value: T) = Equals(ref(null) with value)
