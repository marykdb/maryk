package maryk.core.query

import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.GeoPoint
import maryk.core.query.ValueRange
import maryk.core.query.filters.*
import maryk.core.query.orders.*
import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.query.pairs.with
import maryk.refs.Ref

// Neither expression implements IsFilter/IsOrder. A foreign model cannot fall back
// to the native overload and silently shed its type parameter.
class Where<M : Any> internal constructor(val bind: (RootReader<*, M>) -> IsFilter)

class OrderBy<M : Any> internal constructor(internal val terms: List<(RootReader<*, M>) -> Order>) {
    fun bind(reader: RootReader<*, M>): IsOrder =
        if (terms.size == 1) terms.single()(reader) else Orders(terms.map { it(reader) })
}

internal typealias ScalarRef<T> =
    IsPropertyReference<T, IsValueDefinitionWrapper<T, *, IsPropertyContext, *>, *>

private fun <M : Any, T : Any> Ref<M, out T?>.test(value: T, filter: (ReferenceValuePair<T>) -> IsFilter) =
    Where<M> { filter(it.scalar(this) with value) }

// V is invariant on the public receiver. An optional field accepts its non-null
// value type, while absence uses native Exists/Not rather than a null comparison.
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.eq(value: V & Any) = test(value) { Equals(it) }
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.gt(value: V & Any) = test(value) { GreaterThan(it) }
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.gte(value: V & Any) = test(value) { GreaterThanEquals(it) }
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.lt(value: V & Any) = test(value) { LessThan(it) }
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.lte(value: V & Any) = test(value) { LessThanEquals(it) }
infix fun <M : Any> Ref<M, out String?>.startsWith(value: String) = test(value) { Prefix(it) }

infix fun <M : Any> Ref<M, out String?>.matches(regex: Regex) =
    Where<M> { RegEx(it.scalar(this) with regex) }

/** The field fixes the value type. A nullable field still compares only non-null values. */
infix fun <M : Any, V : Comparable<*>?> Ref<M, V>.oneOf(values: Set<V & Any>): Where<M> {
    val snapshot = values.toSet()
    return Where { ValueIn(it.scalar(this) with snapshot) }
}

infix fun <M : Any, V : Comparable<V>> Ref<M, out V?>.inRange(range: ClosedRange<V>) =
    inRange(ValueRange(range.start, range.endInclusive))

infix fun <M : Any, V : Comparable<V>> Ref<M, out V?>.inRange(range: ValueRange<V>) =
    Where<M> { Range(it.scalar(this) with range) }

fun <M : Any> Ref<M, out GeoPoint?>.withinBox(southWest: GeoPoint, northEast: GeoPoint) =
    Where<M> { GeoWithinBox(it.scalar(this), southWest, northEast) }

fun <M : Any> Ref<M, out GeoPoint?>.withinRadius(center: GeoPoint, radiusMeters: Double) =
    Where<M> { GeoWithinRadius(it.scalar(this), center, radiusMeters) }

fun <M : Any> Ref<M, out GeoPoint?>.withinPolygon(vertices: List<GeoPoint>): Where<M> {
    val snapshot = vertices.toList()
    return Where { GeoWithinPolygon(it.scalar(this), snapshot) }
}

fun <M : Any, V : Comparable<*>?> Ref<M, V>.exists() = Where<M> { Exists(it.scalar(this)) }
infix fun <M : Any> Where<M>.and(other: Where<M>) = Where<M> { And(bind(it), other.bind(it)) }
infix fun <M : Any> Where<M>.or(other: Where<M>) = Where<M> { Or(bind(it), other.bind(it)) }
operator fun <M : Any> Where<M>.not() = Where<M> { Not(bind(it)) }

fun <M : Any, V : Comparable<*>?> Ref<M, V>.ascending() = OrderBy<M>(listOf { it.scalar(this).ascending() })
fun <M : Any, V : Comparable<*>?> Ref<M, V>.descending() = OrderBy<M>(listOf { it.scalar(this).descending() })
infix fun <M : Any> OrderBy<M>.then(other: OrderBy<M>) = OrderBy(terms + other.terms)
