package maryk.core.properties.definitions.wrapper

import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.query.requests.IsFetchRequest
import maryk.core.values.ObjectValues

/** The declared Kotlin getter type, including nullability, independent of wire requiredness. */
internal sealed interface ConstructorField<in D : Any, out V> {
    val index: UInt
}

/** A legacy getter may report a non-null type even when its value is optional. */
internal fun <D : Any, V : Any> ConstructorField<D, V>.nullable(): ConstructorField<D, V?> = this

/** Created once on the model. The decoder always reads the current row and context. */
internal class ConstructorArgument<in D : Any, out V>(
    val source: IsDefinitionWrapper<*, *, *, D>,
    val decode: ObjectValues<out D, *>.() -> V
) : ConstructorField<D, V> {
    override val index get() = source.index
}

/** These bindings use the registered conversion directly, without a second field lookup. */
internal sealed interface BoundArgument<in D : Any, out V> : ConstructorField<D, V> {
    val source: IsDefinitionWrapper<*, *, *, D>
    override val index get() = source.index
}

/** The graph is resolved against the request's root in the current transport context. */
internal class SelectionArgument<D : IsFetchRequest<*, *>>(
    override val source: IsDefinitionWrapper<*, RootPropRefGraph<*>, *, D>
) : BoundArgument<D, RootPropRefGraph<IsRootDataModel>?>

/** Legacy list wrappers retain their element type. Reuse the normal field reader. */
internal class ListArgument<D : Any, E : Any>(
    override val source: ListDefinitionWrapper<*, E, *, D>
) : BoundArgument<D, List<E>>

internal fun <D : Any, E : Any> ListDefinitionWrapper<*, E, *, D>.listArgument() =
    ListArgument(this)

internal fun <D : Any, E : Any> ListDefinitionWrapper<*, E, *, D>.optionalListArgument() =
    ListArgument(this).nullable()

internal inline fun <D : Any, reified V : Any> IsDefinitionWrapper<*, V, *, D>.orDefault(fallback: V) =
    ConstructorArgument(this) { optional(this@orDefault) ?: fallback }
