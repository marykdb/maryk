package maryk.core.values

import kotlin.reflect.KProperty1
import maryk.core.properties.definitions.wrapper.ConstructorField
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ListField

// Member overloads take priority for typed collection fields, including nullable lists.
internal inline fun <D : Any, E : Any, R : D> ObjectValues<D, *>.construct(
    field: ListDefinitionWrapper<*, E, *, D>, make: (List<E>) -> R
): R {
    require(field.required) { "Use the declared getter for an optional list" }
    return make(required(field))
}

// An incompatible non-null constructor must not fall through to the legacy overload
// after Kotlin rejects the nullable ConstructorField member.
@Deprecated("The constructor must accept a nullable list", level = DeprecationLevel.ERROR)
@Suppress("UNUSED_PARAMETER")
internal fun <D : Any, E : Any, R : D> ObjectValues<D, *>.construct(
    field: ListField<D, E, *, List<E>?>, make: (List<E>) -> R
): R = error("Nullable list passed to a non-null constructor")

// Generic native models can return a specialization of the row type, e.g. Sum<*>.
// Regular member overloads take precedence for exact getters, including mapped layouts.
internal inline fun <DO : Any, reified V, R : DO> ObjectValues<DO, *>.construct(
    getter: KProperty1<in R, V>, make: (V) -> R
): R = make(readNativeGetter(getter))

internal inline fun <DO : Any, reified A, reified B, R : DO> ObjectValues<DO, *>.construct(
    a: KProperty1<in R, A>, b: KProperty1<in R, B>, make: (A, B) -> R
): R = make(readNativeGetter(a), readNativeGetter(b))

internal inline fun <DO : Any, reified A, reified B, reified C, R : DO> ObjectValues<DO, *>.construct(
    a: KProperty1<in R, A>, b: KProperty1<in R, B>, c: KProperty1<in R, C>, make: (A, B, C) -> R
): R = make(readNativeGetter(a), readNativeGetter(b), readNativeGetter(c))

internal inline fun <DO : Any, reified A, reified B, reified C, reified D, R : DO> ObjectValues<DO, *>.construct(
    a: KProperty1<in R, A>, b: KProperty1<in R, B>, c: KProperty1<in R, C>,
    d: KProperty1<in R, D>,
    make: (A, B, C, D) -> R
): R = make(
    readNativeGetter(a), readNativeGetter(b), readNativeGetter(c), readNativeGetter(d)
)

internal inline fun <DO : Any, reified A, reified B, reified C, reified D, reified E, R : DO> ObjectValues<DO, *>.construct(
    a: KProperty1<in R, A>, b: KProperty1<in R, B>, c: KProperty1<in R, C>,
    d: KProperty1<in R, D>, e: KProperty1<in R, E>,
    make: (A, B, C, D, E) -> R
): R = make(
    readNativeGetter(a), readNativeGetter(b), readNativeGetter(c), readNativeGetter(d),
    readNativeGetter(e)
)

internal inline fun <
    DO : Any, reified A, reified B, reified C, reified D, reified E, reified F, reified G, R : DO
> ObjectValues<DO, *>.construct(
    a: KProperty1<in R, A>, b: KProperty1<in R, B>, c: KProperty1<in R, C>,
    d: KProperty1<in R, D>, e: KProperty1<in R, E>, f: KProperty1<in R, F>,
    g: KProperty1<in R, G>,
    make: (A, B, C, D, E, F, G) -> R
): R = make(
    readNativeGetter(a), readNativeGetter(b), readNativeGetter(c), readNativeGetter(d),
    readNativeGetter(e), readNativeGetter(f), readNativeGetter(g)
)

// Request model getters validate references before serialization. Keep those wrappers intact.
internal inline fun <DO : Any, reified A, reified B, R : DO> ObjectValues<DO, *>.construct(
    model: ConstructorField<DO, A>,
    b: KProperty1<in R, B>,
    make: (A, B) -> R
): R = make(read(model), readNativeGetter(b))

internal inline fun <DO : Any, reified A, reified B, reified C, R : DO> ObjectValues<DO, *>.construct(
    model: ConstructorField<DO, A>,
    b: KProperty1<in R, B>, c: KProperty1<in R, C>,
    make: (A, B, C) -> R
): R = make(read(model), readNativeGetter(b), readNativeGetter(c))

internal inline fun <DO : Any, reified A, reified B, reified C, reified D, R : DO> ObjectValues<DO, *>.construct(
    model: ConstructorField<DO, A>,
    b: KProperty1<in R, B>, c: KProperty1<in R, C>, d: KProperty1<in R, D>,
    make: (A, B, C, D) -> R
): R = make(read(model), readNativeGetter(b), readNativeGetter(c), readNativeGetter(d))
