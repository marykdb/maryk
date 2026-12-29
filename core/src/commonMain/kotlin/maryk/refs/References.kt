package maryk.refs

import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.values.ReadableValues
import maryk.core.values.ValueField
import maryk.core.values.Values as NativeValues
import maryk.service.View
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@RequiresOptIn(
    message = "Only generators and storage adapters should construct refs. A field path must have one Kotlin type.",
    level = RequiresOptIn.Level.ERROR
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
annotation class GeneratedRefApi

/** Branches are part of path identity. A literal "*" is a key, never a wildcard. */
sealed interface Branch {
    data class Key(val key: Any) : Branch
    data object Each : Branch
    data class Case(val type: maryk.core.properties.enum.TypeEnum<*>) : Branch
    data class Item(val position: UInt) : Branch
}

/** One numbered field, optionally qualified by a collection or multi-type branch. */
data class Step(val index: UInt, val name: String, val branch: Branch? = null)

/** The model and the result are invariant, including the nullability of a single field. */
@OptIn(ExperimentalAtomicApi::class)
sealed class Select<M : Any, R> {
    internal abstract fun selectedRefs(): List<Ref<M, *>>
    internal abstract fun load(read: (Ref<M, *>) -> Any?): R

    @GeneratedRefApi
    fun storageFields(): List<Ref<M, *>> = selectedRefs()

    /** Storage adapters must return the exact Kotlin type of each field. */
    @GeneratedRefApi
    fun fromStorage(read: (Ref<M, *>) -> Any?): R = load(read)

    /** A layout belongs to one selector and one native root. Never capture a request or a row here. */
    class Binding<D : IsRootDataModel, M : Any, R> internal constructor(
        internal val root: D, val graph: RootPropRefGraph<D>, private val selection: Select<M, R>
    ) {
        private val decoder = AtomicReference<((NativeValues<D>) -> R)?>(null)

        @GeneratedRefApi
        fun decoder(build: (D, Select<M, R>, List<Ref<M, *>>) -> (NativeValues<D>) -> R): (NativeValues<D>) -> R {
            decoder.load()?.let { return it }
            val prepared = build(root, selection, selection.selectedRefs())
            if (decoder.compareAndSet(null, prepared)) return prepared
            return checkNotNull(decoder.load())
        }
    }

    private val binding = AtomicReference<Binding<*, M, R>?>(null)

    @GeneratedRefApi
    fun <D : IsRootDataModel> graphFor(
        root: D, build: (List<Ref<M, *>>) -> RootPropRefGraph<D>
    ): RootPropRefGraph<D> = bindingFor(root) { _, refs -> build(refs) }.graph

    @GeneratedRefApi
    fun <D : IsRootDataModel> bindingFor(
        root: D, build: (D, List<Ref<M, *>>) -> RootPropRefGraph<D>
    ): Binding<D, M, R> {
        fun create() = Binding(root, build(root, selectedRefs()), this)
        val existing = binding.load()
        if (existing == null) {
            val fresh = create()
            if (binding.compareAndSet(null, fresh)) return fresh
        }
        // The same Kotlin type can have different native layouts. Never share between roots.
        val cached = existing ?: checkNotNull(binding.load())
        if (cached.root !== root) return create()
        @Suppress("UNCHECKED_CAST")
        return cached as Binding<D, M, R>
    }
}

/**
 * The empty path denotes the model itself. Both type parameters are invariant so a caller cannot
 * widen the root or the field type. Generated refs for the same path must agree on its type.
 */
open class Ref<M : Any, V> @GeneratedRefApi constructor(
    path: List<Step>,
    override val read: (M) -> V
) : Select<M, V>(), ValueField<M, V> {
    val path: List<Step> = buildList(path.size) { addAll(path) }
    final override fun selectedRefs(): List<Ref<M, *>> = listOf(this)

    @OptIn(GeneratedRefApi::class)
    final override fun load(read: (Ref<M, *>) -> Any?): V = fromStoredValue(read(this))

    protected open val acceptsNull: Boolean get() = true

    @GeneratedRefApi
    @Suppress("UNCHECKED_CAST")
    fun fromStoredValue(value: Any?): V {
        check(value != null || acceptsNull) {
            "Missing required value for ${label()}"
        }
        return value as V
    }
}

sealed interface FieldValue<out V> {
    data class Present<V>(val value: V) : FieldValue<V>
    data object NotSelected : FieldValue<Nothing>
}

class Selection<M : Any> internal constructor(input: Array<out Ref<M, *>>) : Select<M, Values<M>>() {
    /** Each path is loaded once, in order of first appearance. */
    val refs: List<Ref<M, *>>
    // Resolve ownership before deduplication: equal paths can belong to distinct model instances.
    internal val rowModel: IsValuesDataModel? = run {
        var owner: IsValuesDataModel? = null
        for (ref in input) if (ref is NativeRef<*, *>) {
            require(owner == null || owner === ref.owner) { "Foreign selection field" }
            owner = ref.owner
        }
        owner
    }
    internal val slotOf: (List<Step>) -> Int?

    init {
        // For small projections favour the same generated reference, then compare by path.
        // Capture paths only. A row must not retain model readers or a bound native graph.
        if (input.size <= 4) {
            val paths = arrayOfNulls<List<Step>>(input.size)
            refs = buildList(input.size) {
                for (ref in input) if (ref.path !in paths) {
                    paths[size] = ref.path
                    add(ref)
                }
            }
            slotOf = lookup@{ path ->
                for (i in paths.indices) if (paths[i] === path) return@lookup i
                paths.indexOf(path).takeIf { it >= 0 }
            }
        } else {
            val positions = HashMap<List<Step>, Int>(input.size)
            refs = buildList(input.size) {
                for (ref in input) if (ref.path !in positions) {
                    positions[ref.path] = size
                    add(ref)
                }
            }
            slotOf = positions::get
        }
    }

    fun from(model: M): Values<M> {
        // Empty vararg selections have no reference from which to infer the owner.
        val owner = rowModel ?: (model as? NativeValues<*>)?.dataModel
        return Values(this, owner) { it.read(model) }
    }

    override fun selectedRefs(): List<Ref<M, *>> = refs
    override fun load(read: (Ref<M, *>) -> Any?): Values<M> = Values(this, read)
}

fun <M : Any> select(vararg refs: Ref<M, *>): Selection<M> = Selection(refs)

/** A per-call collector for conditional and reusable typed selections. */
open class SelectionBuilder<M : Any> protected constructor() {
    private val fields = mutableListOf<Ref<M, *>>()
    protected val selected: List<Ref<M, *>> get() = fields

    operator fun Ref<M, *>.unaryPlus() {
        require(path.isNotEmpty()) { "Select a field, not the root" }
        fields += this
    }

    operator fun Selection<M>.unaryPlus() {
        fields += refs
    }

    protected fun buildSelection(): Selection<M> {
        require(fields.isNotEmpty()) { "Select at least one field" }
        return Selection(fields.toTypedArray())
    }
}

/** A snapshot of exactly one selection. Looking up a field never calls a model getter or loader. */
class Values<M : Any> internal constructor(
    selection: Selection<M>,
    override val rowModel: IsValuesDataModel?,
    load: (Ref<M, *>) -> Any?
) : ReadableValues<M> {
    internal constructor(selection: Selection<M>, load: (Ref<M, *>) -> Any?) :
        this(selection, selection.rowModel, load)

    // Retain the shared layout and model identity, never the source row or bound graph.
    private val slotOf = selection.slotOf
    private val fields = Array(selection.refs.size) { selection.refs[it].load(load) }

    override operator fun <V> get(field: ValueField<M, V>): V {
        require(field is Ref<M, V>) { "A projection requires a field with a path" }
        return get(field)
    }

    private fun slot(ref: Ref<M, *>): Int? {
        if (rowModel != null && ref is NativeRef<*, *>) require(ref.owner === rowModel) { "Foreign selection field" }
        return slotOf(ref.path)
    }

    @Suppress("UNCHECKED_CAST")
    fun <V> read(ref: Ref<M, V>): FieldValue<V> {
        val slot = slot(ref) ?: return FieldValue.NotSelected
        return FieldValue.Present(fields[slot] as V)
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <V> get(ref: Ref<M, V>): V {
        val slot = slot(ref) ?: error("Field not selected: ${ref.label()}")
        return fields[slot] as V
    }
}

private fun Ref<*, *>.label() = path.joinToString(".") { it.name }.ifEmpty { "<root>" }

class Projection<M : Any, R> internal constructor(
    val selection: Selection<M>,
    arity: Int,
    private val fromModel: (M) -> R,
    private val transform: ((Ref<M, *>) -> Any?) -> R
) : Select<M, R>(), View<M, R> {
    private val distinct = selection.refs.size == arity
    override fun project(value: M): R = from(value)
    fun from(model: M): R = if (distinct) fromModel(model) else from(selection.from(model))
    fun from(values: Values<M>): R = transform { values[it] }

    override fun selectedRefs(): List<Ref<M, *>> = selection.refs

    // A repeated argument must receive the very same decoded value. Only that case needs a snapshot.
    override fun load(read: (Ref<M, *>) -> Any?): R =
        if (distinct) transform(read) else from(selection.load(read))
}

fun <M : Any, A, R> project(
    first: Ref<M, A>,
    transform: (A) -> R
): Projection<M, R> = Projection(
    select(first), 1,
    { transform(first.read(it)) },
    { read -> transform(first.load(read)) }
)

fun <M : Any, A, B, R> project(
    first: Ref<M, A>,
    second: Ref<M, B>,
    transform: (A, B) -> R
): Projection<M, R> = Projection(
    select(first, second), 2,
    { transform(first.read(it), second.read(it)) },
    { read -> transform(first.load(read), second.load(read)) }
)

fun <M : Any, A, B, C, R> project(
    first: Ref<M, A>,
    second: Ref<M, B>,
    third: Ref<M, C>,
    transform: (A, B, C) -> R
): Projection<M, R> = Projection(
    select(first, second, third), 3,
    { transform(first.read(it), second.read(it), third.read(it)) },
    { read -> transform(first.load(read), second.load(read), third.load(read)) }
)

fun <M : Any, A, B, C, D, R> project(
    first: Ref<M, A>,
    second: Ref<M, B>,
    third: Ref<M, C>,
    fourth: Ref<M, D>,
    transform: (A, B, C, D) -> R
): Projection<M, R> = Projection(
    select(first, second, third, fourth), 4,
    { transform(first.read(it), second.read(it), third.read(it), fourth.read(it)) },
    { read -> transform(first.load(read), second.load(read), third.load(read), fourth.load(read)) }
)
