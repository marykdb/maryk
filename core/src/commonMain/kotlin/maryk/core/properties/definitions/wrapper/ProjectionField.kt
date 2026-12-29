package maryk.core.properties.definitions.wrapper

import kotlin.reflect.KProperty
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.dsl.ScalarField
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.values.Values

/** A field or a composed read of a field. T includes nullability at the point of lookup. */
sealed interface ProjectionField<T>

internal class ComputedField<T>(
    val owner: IsDefinitionWrapper<*, *, *, *>,
    val node: IsPropRefGraphNode<IsValuesDataModel>,
    val read: (Values<*>) -> T
) : ProjectionField<T>

/** A required scalar keeps its concrete reference type and its registered Maryk property. */
class RequiredProperty<M : IsValuesDataModel, T : Any, R : IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>, W> internal constructor(
    override val owner: M,
    val property: W
) : ProjectionField<T>, DeclaredRead<M, T>, IsReferenceCreator<R> by property
    where W : IsValueDefinitionWrapper<T, T, IsPropertyContext, Any>, W : IsReferenceCreator<R> {
    override val scalar: ScalarField<T> get() = this
    val index get() = property.index
    val name get() = property.name
    fun ref(): R = property.ref(null)
    infix fun with(value: T) = property.with(value)
    operator fun getValue(thisRef: M, key: KProperty<*>) = this
}

sealed interface DeclaredRead<M : IsValuesDataModel, T : Any> {
    val owner: M
    val scalar: ScalarField<T>
}

internal class DeclaredChild<M : IsValuesDataModel, T : Any>(
    override val owner: M,
    override val scalar: ScalarField<T>
) : DeclaredRead<M, T>
