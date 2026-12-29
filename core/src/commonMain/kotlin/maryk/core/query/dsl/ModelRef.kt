package maryk.core.query.dsl

import maryk.core.aggregations.Aggregations
import maryk.core.models.*
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.wrapper.*
import maryk.core.properties.graph.*
import maryk.core.properties.references.*
import maryk.core.properties.types.Key
import maryk.core.properties.types.GeoPoint
import maryk.core.query.ValueRange
import maryk.core.query.filters.*
import maryk.core.query.orders.*
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.get as nativeGet
import maryk.core.query.requests.scan as nativeScan
import maryk.core.values.Values

/** The value used in predicates is independent of whether a read can return null. */
sealed class ScalarProjection<M : RootDataModel<M>, T : Any, V> protected constructor(
    model: M,
    val reference: IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>,
    node: IsPropRefGraphNode<M>
) : Projection<M, V>(model, node) {
    fun exists() = ModelFilter(model, Exists(reference))
    fun ascending() = ModelOrder(model, listOf(reference.ascending()))
    fun descending() = ModelOrder(model, listOf(reference.descending()))
    infix fun eq(value: T) = ModelFilter(model, Equals(reference with value))
}

/** A normal path remains nullable for partial rows and conditional branches. */
class ModelRef<M : RootDataModel<M>, T : Any> internal constructor(
    model: M,
    reference: IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>,
    node: IsPropRefGraphNode<M>
) : ScalarProjection<M, T, T?>(model, reference, node) {
    internal override fun resolve(row: Values<M>): T? = row[reference]
}

/** A schema-checked scalar path. An incomplete row cannot silently supply a default. */
class RequiredRef<M : RootDataModel<M>, T : Any> internal constructor(
    path: ModelRef<M, T>
) : ScalarProjection<M, T, T>(path.model, path.reference, path.node) {
    init {
        var step: IsPropRefGraphNode<*> = node
        while (step is PropRefGraph<*, *>) {
            require(step.parent.required) { "Optional parent in ${reference.completeName}" }
            step = step.properties.single()
        }
        require(step is IsDefinitionWrapper<*, *, *, *> && step.required) {
            "Optional or conditional path: ${reference.completeName}"
        }
    }

    internal override fun resolve(row: Values<M>): T = checkNotNull(row[reference]) {
        "Missing required value: ${reference.completeName}"
    }
}

fun <M : RootDataModel<M>, T : Any> ModelRef<M, T>.required() = RequiredRef(this)

fun <M : RootDataModel<M>, T : Any> M.required(field: M.() -> ScalarField<T>) =
    path(field).required()

/** Check a required leaf inside a projection. A parent key or case can still be absent. */
fun <T : Any> IsDefinitionWrapper<T, *, *, *>.required(): ProjectionField<T> {
    require(required) { "Optional field: $name" }
    return ComputedField(this, this) { row ->
        checkNotNull(row[this]) { "Missing required value: $name" }
    }
}

private class Nested<T : Any>(
    val owner: IsDefinitionWrapper<*, *, *, *>,
    val node: IsPropRefGraphNode<IsValuesDataModel>,
    val creator: ScalarField<T>
) : ScalarField<T> by creator

private fun <T : Any> IsValuesDataModel.nodeOf(field: ScalarField<T>): IsPropRefGraphNode<IsValuesDataModel> {
    val property = when (field) {
        is Nested<*> -> field.owner
        is RequiredProperty<*, *, *, *> -> field.property
        is IsDefinitionWrapper<*, *, *, *> -> field
        else -> error("Use a scalar property or a nested path")
    }
    require(this[property.index] === property) { "Foreign property ${property.name}" }
    return if (field is Nested<*>) field.node else property
}

fun <M : RootDataModel<M>, T : Any> M.path(field: M.() -> ScalarField<T>): ModelRef<M, T> {
    val selected = field()
    val node = nodeOf(selected)
    return ModelRef(this, selected.ref(null), node)
}

fun <D : IsValuesDataModel, T : Any> FieldBranch<D>.path(field: D.() -> ScalarField<T>): ScalarField<T> {
    val selected = model.field()
    val node = model.nodeOf(selected)
    return Nested(property, build { listOf(node) }, this.field { selected })
}

fun <D : IsValuesDataModel, T : Any> EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>.path(
    field: D.() -> ScalarField<T>
): ScalarField<T> {
    val child = definition.dataModel
    val selected = child.field()
    val node = child.nodeOf(selected)
    return Nested(this, PropRefGraph<IsValuesDataModel, D>(this, listOf(node)), IsReferenceCreator { selected.ref(ref(it)) })
}

context(scope: Fields<M>)
operator fun <M : RootDataModel<M>> ReadPlan<M, *>.unaryPlus() {
    require(scope.model === model)
    nodes.forEach(scope::include)
}

operator fun <M : RootDataModel<M>, T> Values<M>.get(path: ReadPlan<M, T>): T {
    require(dataModel === path.model)
    return path.resolve(this)
}

class ModelFilter<M : RootDataModel<M>> internal constructor(val model: M, val filter: IsFilter) {
    infix fun and(other: ModelFilter<M>) = combine(other, ::And)
    infix fun or(other: ModelFilter<M>) = combine(other, ::Or)
    operator fun not() = ModelFilter(model, Not(filter))

    private fun combine(other: ModelFilter<M>, join: (List<IsFilter>) -> IsFilter): ModelFilter<M> {
        require(model === other.model)
        return ModelFilter(model, join(listOf(filter, other.filter)))
    }
}

infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.gt(value: T) =
    ModelFilter(model, GreaterThan(reference with value))
infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.lt(value: T) =
    ModelFilter(model, LessThan(reference with value))

infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.gte(value: T) =
    ModelFilter(model, GreaterThanEquals(reference with value))
infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.lte(value: T) =
    ModelFilter(model, LessThanEquals(reference with value))

class ModelOrder<M : RootDataModel<M>> internal constructor(val model: M, private val orders: List<Order>) {
    val order: IsOrder get() = orders.singleOrNull() ?: Orders(orders)
    infix fun then(other: ModelOrder<M>): ModelOrder<M> {
        require(model === other.model)
        return ModelOrder(model, orders + other.orders)
    }
}

/** Typed overload. Pass a classic graph or reuse one path in a projection, predicate and order. */
fun <M : RootDataModel<M>> M.scan(
    select: RootPropRefGraph<M>? = null,
    where: ModelFilter<M>? = null,
    order: ModelOrder<M>? = null,
    startKey: Key<M>? = null,
    limit: UInt = 100u,
    includeStart: Boolean = true,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null,
    allowTableScan: Boolean = false,
    cursor: ScanCursor? = null
) = nativeScan(startKey, select, where?.also { require(it.model === this) }?.filter,
    order?.also { require(it.model === this) }?.order, limit, includeStart, toVersion,
    filterSoftDeleted, aggregations, allowTableScan, cursor)

fun <M : RootDataModel<M>> M.scan(
    select: ReadPlan<M, *>,
    where: ModelFilter<M>? = null,
    order: ModelOrder<M>? = null,
    startKey: Key<M>? = null,
    limit: UInt = 100u,
    includeStart: Boolean = true,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null,
    allowTableScan: Boolean = false,
    cursor: ScanCursor? = null
) = scan(select { +select }, where, order, startKey, limit, includeStart, toVersion,
    filterSoftDeleted, aggregations, allowTableScan, cursor)

fun <M : RootDataModel<M>> M.get(
    vararg keys: Key<M>,
    select: RootPropRefGraph<M>? = null,
    where: ModelFilter<M>? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null
) = nativeGet(*keys, select = select, where = where?.also { require(it.model === this) }?.filter,
    toVersion = toVersion, filterSoftDeleted = filterSoftDeleted, aggregations = aggregations)

fun <M : RootDataModel<M>> M.get(
    vararg keys: Key<M>,
    select: ReadPlan<M, *>,
    where: ModelFilter<M>? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null
) = get(*keys, select = select { +select }, where = where, toVersion = toVersion,
    filterSoftDeleted = filterSoftDeleted, aggregations = aggregations)

/** Keep the declaring model in the type inferred for a required scalar. */
class RequiredDelegate<T : Any, R : IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>, W> internal constructor(
    private val loader: DefinitionWrapperDelegateLoader<W>
) where W : IsValueDefinitionWrapper<T, T, IsPropertyContext, Any>, W : IsReferenceCreator<R> {
    operator fun <M : IsValuesDataModel> provideDelegate(owner: M, key: kotlin.reflect.KProperty<*>): RequiredProperty<M, T, R, W> {
        val field = loader.bind(key.name)
        require(field.required) { "Optional field: ${field.name}" }
        return RequiredProperty(owner, field)
    }
}

fun <T : Any, R : IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>, W> DefinitionWrapperDelegateLoader<W>.required(): RequiredDelegate<T, R, W>
    where W : IsValueDefinitionWrapper<T, T, IsPropertyContext, Any>, W : IsReferenceCreator<R> =
    RequiredDelegate(this)

operator fun <M : IsValuesDataModel, T : Any> Values<M>.get(field: RequiredProperty<M, T, *, *>): T =
    checkNotNull(this[field.property]) { "Missing required value: ${field.name}" }

context(scope: Fields<M>)
operator fun <M : IsValuesDataModel> RequiredProperty<M, *, *, *>.unaryPlus() {
    scope.include(property)
}

fun <M : RootDataModel<M>, T : Any, R : IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>>
    RequiredProperty<M, T, R, *>.path() = owner.required { this@path }

fun RequiredProperty<*, *, *, *>.ascending() = property.ascending()
fun RequiredProperty<*, *, *, *>.descending() = property.descending()

/** One native path and its matching Kotlin getter. No serialization or record conversion on reads. */
class RecordField<M : RootDataModel<M>, R : Any, T : Any, V> internal constructor(
    private val source: ScalarProjection<M, T, V>,
    val read: (R) -> V
) : ScalarProjection<M, T, V>(source.model, source.reference, source.node) {
    internal override fun resolve(row: Values<M>) = source.resolve(row)
}

fun <M : RootDataModel<M>, R : Any, T : Any, V> ScalarProjection<M, T, V>.bindRecord(
    read: (R) -> V
) = RecordField(this, read)

infix fun <M : RootDataModel<M>> ScalarProjection<M, String, *>.startsWith(value: String) =
    ModelFilter(model, Prefix(reference with value))

infix fun <M : RootDataModel<M>> ScalarProjection<M, String, *>.matches(regex: Regex) =
    ModelFilter(model, RegEx(reference with regex))

infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.oneOf(values: Set<T>) =
    ModelFilter(model, ValueIn(reference with values.toSet()))

infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.inRange(range: ClosedRange<T>) =
    inRange(ValueRange(range.start, range.endInclusive))

infix fun <M : RootDataModel<M>, T : Comparable<T>> ScalarProjection<M, T, *>.inRange(range: ValueRange<T>) =
    ModelFilter(model, Range(reference with range))

fun <M : RootDataModel<M>> ScalarProjection<M, GeoPoint, *>.withinBox(southWest: GeoPoint, northEast: GeoPoint) =
    ModelFilter(model, GeoWithinBox(reference, southWest, northEast))

fun <M : RootDataModel<M>> ScalarProjection<M, GeoPoint, *>.withinRadius(center: GeoPoint, radiusMeters: Double) =
    ModelFilter(model, GeoWithinRadius(reference, center, radiusMeters))

fun <M : RootDataModel<M>> ScalarProjection<M, GeoPoint, *>.withinPolygon(vertices: List<GeoPoint>) =
    ModelFilter(model, GeoWithinPolygon(reference, vertices.toList()))

/** Root identity for minimal records. The field fixes the exact payload type too. */
interface BoundRecord<M : RootDataModel<M>, F : Any> {
    fun recordFields(): F
}

operator fun <M : RootDataModel<M>, R : BoundRecord<M, *>, V> R.get(field: RecordField<M, R, *, V>): V =
    field.read(this)

operator fun <M : RootDataModel<M>, F : Any, R : BoundRecord<M, F>, V> R.invoke(
    field: F.() -> RecordField<M, R, *, V>
): V = this[recordFields().field()]

/** Only declared required steps can be joined into a non-null read without an assertion. */
class RequiredEmbedded<M : IsValuesDataModel, D : IsValuesDataModel> internal constructor(
    val owner: M,
    val property: EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>
) {
    operator fun getValue(thisRef: M, key: kotlin.reflect.KProperty<*>) = this
    infix fun with(value: Values<D>) = property.with(value)
    infix fun with(block: D.() -> Unit) = property.with(block)
    fun ref() = property.ref()

    operator fun <T : Any> invoke(field: D.() -> DeclaredRead<D, T>): DeclaredRead<M, T> =
        DeclaredChild(owner, property.path { field().scalar })
}

class RequiredEmbeddedDelegate<D : IsValuesDataModel> internal constructor(
    private val loader: DefinitionWrapperDelegateLoader<EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>>
) {
    operator fun <M : IsValuesDataModel> provideDelegate(owner: M, key: kotlin.reflect.KProperty<*>): RequiredEmbedded<M, D> {
        val property = loader.bind(key.name)
        require(property.required) { "Optional field: ${property.name}" }
        return RequiredEmbedded(owner, property)
    }
}

@kotlin.jvm.JvmName("requiredEmbedded")
fun <D : IsValuesDataModel> DefinitionWrapperDelegateLoader<EmbeddedValuesDefinitionWrapper<D, IsPropertyContext>>.required() =
    RequiredEmbeddedDelegate(this)

fun <M : RootDataModel<M>, D : IsValuesDataModel, T : Any> RequiredEmbedded<M, D>.path(
    field: D.() -> DeclaredRead<D, T>
): RequiredRef<M, T> = owner.required { this@path(field).scalar }
