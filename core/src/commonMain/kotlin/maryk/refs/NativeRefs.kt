@file:OptIn(GeneratedRefApi::class, ExperimentalTypeInference::class)

package maryk.refs

import kotlin.experimental.ExperimentalTypeInference
import kotlin.jvm.JvmName
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.wrapper.RequiredProperty
import maryk.core.properties.definitions.*
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.types.TypedValue
import maryk.core.query.dsl.Fields
import maryk.core.values.ReadableValues
import maryk.core.values.RowRead
import maryk.core.values.Values as Row

/** A storage reference keeps the exact native definition, even under anonymous collection edges. */
open class NativeRef<D : IsValuesDataModel, V> @GeneratedRefApi constructor(
    override val owner: D,
    val definition: IsPropertyDefinition<*>,
    path: List<Step>,
    read: (Row<D>) -> V
) : Ref<Row<D>, V>(path, read = read), RowRead<D, V>

/** A wrapper carries its storage type. The model fixes the owner and guards reused field numbers. */
fun <D : IsValuesDataModel, T : Any> D.ref(field: IsDefinitionWrapper<T, *, *, *>): NativeRef<D, T?> {
    require(get(field.index) === field) { "Foreign field ${field.name}" }
    return NativeRef(this, field.definition, listOf(Step(field.index, field.name))) { row ->
        require(row.dataModel === this) { "Foreign row for ${field.name}" }
        row[field.ref()]
    }
}

/** A required declaration supplies a non-null result without a second assertion at the use site. */
fun <D : IsValuesDataModel, T : Any> D.ref(field: RequiredProperty<D, T, *, *>): NativeRef<D, T> {
    require(field.owner === this) { "Foreign field ${field.name}" }
    val raw = ref(field.property)
    return NativeRef(this, raw.definition, raw.path) { checkNotNull(raw.read(it)) { "Missing ${field.name}" } }
}

@OptIn(ExperimentalTypeInference::class)
@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, T : Any> D.field(
    select: D.() -> IsDefinitionWrapper<T, *, *, *>
): NativeRef<D, T?> = ref(select())

@OptIn(ExperimentalTypeInference::class)
@OverloadResolutionByLambdaReturnType
@JvmName("declaredField")
fun <D : IsValuesDataModel, T : Any> D.field(
    select: D.() -> RequiredProperty<D, T, *, *>
): NativeRef<D, T> = ref(select())

/** Additional qualifiers on anonymous collection values have no field number. */
@GeneratedRefApi
fun List<Step>.qualified(branch: Branch): List<Step> =
    if (last().branch != null) this + Step(0u, "", branch)
    else List(size) { i -> if (i == lastIndex) this[i].copy(branch = branch) else this[i] }

fun <D : IsValuesDataModel, K : Any, V : Any> NativeRef<D, out Map<K, V>?>.atKey(key: K): NativeRef<D, V?> {
    val map = definition as IsMapDefinition<*, *, *>
    map.keyDefinition.validateValueWithRef(newValue = key)
    return NativeRef(owner, map.valueDefinition, path.qualified(Branch.Key(key))) { read(it)?.get(key) }
}

fun <D : IsValuesDataModel, V : Any> NativeRef<D, out List<V>?>.atIndex(index: UInt): NativeRef<D, V?> {
    require(index <= Int.MAX_VALUE.toUInt()) { "Invalid list position" }
    return NativeRef(owner, (definition as IsListDefinition<*, *>).valueDefinition,
        path.qualified(Branch.Item(index))) { read(it)?.getOrNull(index.toInt()) }
}

fun <D : IsValuesDataModel, V : Any> NativeRef<D, Set<V>?>.member(value: V): NativeRef<D, V?> =
    memberRef(value)

@JvmName("requiredMember")
fun <D : IsValuesDataModel, V : Any> NativeRef<D, Set<V>>.member(value: V): NativeRef<D, V?> =
    memberRef(value)

private fun <D : IsValuesDataModel, V : Any> NativeRef<D, out Set<V>?>.memberRef(value: V): NativeRef<D, V?> {
    val element = (definition as IsSetDefinition<*, *>).valueDefinition
    element.validateValueWithRef(newValue = value)
    return NativeRef(owner, element, path.qualified(Branch.Key(value))) { row ->
        value.takeIf { read(row)?.contains(it) == true }
    }
}

fun <D : IsValuesDataModel, E : TypeEnum<T>, T : Any, V : T>
    NativeRef<D, out TypedValue<E, T>?>.case(type: TypeEnum<V>): NativeRef<D, V?> {
    val multi = definition as IsMultiTypeDefinition<*, *, *>
    require(multi.typeEnum.resolve(type.index) === type) { "Foreign case ${type.name}" }
    return NativeRef(owner, requireNotNull(multi.definition(type.index)), path.qualified(Branch.Case(type))) { row ->
        // The exact discriminator, not just its number, fixes the payload type.
        @Suppress("UNCHECKED_CAST")
        read(row)?.takeIf { it.type === type }?.value as V?
    }
}

internal fun <C : IsValuesDataModel> IsPropertyDefinition<*>.childModel(): C {
    @Suppress("UNCHECKED_CAST")
    return (this as IsEmbeddedValuesDefinition<*, *>).dataModel as C
}

@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, C : IsValuesDataModel, V> NativeRef<D, out Row<C>?>.child(
    field: C.() -> NativeRef<C, V>
): NativeRef<D, V?> {
    val model = definition.childModel<C>()
    val child = model.field()
    require(child.owner === model) { "Foreign embedded field" }
    return NativeRef(owner, child.definition, path + child.path) { read(it)?.let(child.read) }
}

@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, K : Any, C : IsValuesDataModel, V> NativeRef<D, out Map<K, Row<C>>?>.each(
    field: context(Fields<C>) C.() -> NativeRef<C, V>
): NativeRef<D, Map<K, V>> {
    val model = (definition as IsMapDefinition<*, *, *>).valueDefinition.childModel<C>()
    val child = Fields.reference(model, field)
    require(child.owner === model) { "Foreign map field" }
    return NativeRef(owner, child.definition, path.qualified(Branch.Each) + child.path) { row ->
        read(row).orEmpty().mapValues { child.read(it.value) }
    }
}

/** DTOs use the same path identity, without needing a serializer for a selected map entry. */
fun <M : Any, K : Any, V : Any> Ref<M, out Map<K, V>?>.atKey(key: K): Ref<M, V?> =
    Ref(path.qualified(Branch.Key(key)), read = { read(it)?.get(key) })

fun <M : Any, V : Any> Ref<M, out List<V>?>.atIndex(index: UInt): Ref<M, V?> {
    require(index <= Int.MAX_VALUE.toUInt()) { "Invalid list position" }
    return Ref(path.qualified(Branch.Item(index)), read = { read(it)?.getOrNull(index.toInt()) })
}

fun <M : Any, K : Any, C : Any, V> Ref<M, out Map<K, C>?>.each(child: Ref<C, V>): Ref<M, Map<K, V>> {
    require(child.path.isNotEmpty())
    return Ref(path.qualified(Branch.Each) + child.path, read = { row ->
        read(row).orEmpty().mapValues { child.read(it.value) }
    })
}

@OverloadResolutionByLambdaReturnType
@JvmName("eachWrapper")
fun <D : IsValuesDataModel, K : Any, C : IsValuesDataModel, T : Any> NativeRef<D, out Map<K, Row<C>>?>.each(
    field: context(Fields<C>) C.() -> IsDefinitionWrapper<T, *, *, *>
): NativeRef<D, Map<K, T?>> = each { ref(field()) }

@OverloadResolutionByLambdaReturnType
@JvmName("eachRequired")
fun <D : IsValuesDataModel, K : Any, C : IsValuesDataModel, T : Any> NativeRef<D, out Map<K, Row<C>>?>.each(
    field: context(Fields<C>) C.() -> RequiredProperty<C, T, *, *>
): NativeRef<D, Map<K, T>> = each { ref(field()) }

@OverloadResolutionByLambdaReturnType
@JvmName("childWrapper")
fun <D : IsValuesDataModel, C : IsValuesDataModel, T : Any> NativeRef<D, out Row<C>?>.child(
    field: C.() -> IsDefinitionWrapper<T, *, *, *>
): NativeRef<D, T?> = child { ref(field()) }

@OverloadResolutionByLambdaReturnType
@JvmName("childRequired")
fun <D : IsValuesDataModel, C : IsValuesDataModel, T : Any> NativeRef<D, out Row<C>?>.child(
    field: C.() -> RequiredProperty<C, T, *, *>
): NativeRef<D, T?> = child { ref(field()) }

/** Existing explicit selectors keep working when a property opts into a direct reference. */
fun <D : IsValuesDataModel, V> D.ref(field: NativeRef<D, V>): NativeRef<D, V> {
    require(field.owner === this) { "Foreign native reference" }
    return field
}

@OverloadResolutionByLambdaReturnType
@JvmName("nativeField")
fun <D : IsValuesDataModel, V> D.field(select: D.() -> NativeRef<D, V>): NativeRef<D, V> = ref(select())

/** Parent absence and missing keys propagate through the same paths as child, atKey and atIndex. */
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, C : IsValuesDataModel, V> NativeRef<D, out Row<C>?>.invoke(
    field: context(Fields<C>) C.() -> NativeRef<C, V>
): NativeRef<D, V?> = child { Fields.reference(this, field) }

@JvmName("invokeWrapper")
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, C : IsValuesDataModel, T : Any> NativeRef<D, out Row<C>?>.invoke(
    field: context(Fields<C>) C.() -> IsDefinitionWrapper<T, *, *, *>
): NativeRef<D, T?> = child { Fields.reference(this, field) }

@JvmName("invokeRequired")
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, C : IsValuesDataModel, T : Any> NativeRef<D, out Row<C>?>.invoke(
    field: context(Fields<C>) C.() -> RequiredProperty<C, T, *, *>
): NativeRef<D, T?> = child { Fields.reference(this, field) }

operator fun <D : IsValuesDataModel, K : Any, V : Any> NativeRef<D, out Map<K, V>?>.get(key: K) = atKey(key)
operator fun <D : IsValuesDataModel, V : Any> NativeRef<D, out List<V>?>.get(index: UInt) = atIndex(index)
operator fun <M : Any, K : Any, V : Any> Ref<M, out Map<K, V>?>.get(key: K) = atKey(key)
operator fun <M : Any, V : Any> Ref<M, out List<V>?>.get(index: UInt) = atIndex(index)

/** Select a typed variant with the same discriminator checks as case(). */
operator fun <D : IsValuesDataModel, E : TypeEnum<T>, T : Any, V : T>
    NativeRef<D, out TypedValue<E, T>?>.get(type: TypeEnum<V>): NativeRef<D, V?> = case(type)

/** The shared read API accepts either a native row or a typed projection. */
typealias RowValues<D> = ReadableValues<Row<D>>

// A NativeRef<D, V> can only participate in a Selection<Row<D>>. The selection
// checks instance identity as well, including for fields hidden by duplicate paths.
@Suppress("UNCHECKED_CAST")
private fun <D : IsValuesDataModel> RowValues<D>.model(): D =
    checkNotNull(rowModel) { "A model receiver requires a native selection" } as D

/** Use the native model as receiver without reconstructing a row or fetching an omitted field. */
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, V> RowValues<D>.invoke(field: D.() -> Ref<Row<D>, V>): V =
    this[model().field()]

@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, V> Values<Row<D>>.read(field: D.() -> Ref<Row<D>, V>): FieldValue<V> =
    read(model().field())

// Keep legacy delegates nullable unless their declaration explicitly guarantees a value.
@JvmName("invokeRowWrapper")
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, T : Any> RowValues<D>.invoke(
    field: D.() -> IsDefinitionWrapper<T, *, *, *>
): T? = this[model().field(field)]

@JvmName("invokeRowRequired")
@OverloadResolutionByLambdaReturnType
operator fun <D : IsValuesDataModel, T : Any> RowValues<D>.invoke(
    field: D.() -> RequiredProperty<D, T, *, *>
): T = this[model().field(field)]

@JvmName("readRowWrapper")
@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, T : Any> Values<Row<D>>.read(
    field: D.() -> IsDefinitionWrapper<T, *, *, *>
): FieldValue<T?> = read(model().field(field))

@JvmName("readRowRequired")
@OverloadResolutionByLambdaReturnType
fun <D : IsValuesDataModel, T : Any> Values<Row<D>>.read(
    field: D.() -> RequiredProperty<D, T, *, *>
): FieldValue<T> = read(model().field(field))
