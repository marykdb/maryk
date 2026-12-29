@file:OptIn(maryk.refs.GeneratedRefApi::class)

package maryk

import kotlin.properties.PropertyDelegateProvider
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import kotlinx.datetime.LocalDate
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import maryk.core.models.DtoField
import maryk.core.models.DtoModel
import maryk.core.models.DtoFields
import maryk.core.models.MappedModel
import maryk.core.models.ObjectDataModel
import maryk.core.models.string as nativeString
import maryk.core.models.number as nativeNumber
import maryk.core.models.boolean as nativeBoolean
import maryk.core.models.date as nativeDate
import maryk.core.models.IsRootDataModel
import maryk.core.models.MappedLayout
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.refs.Ref
import maryk.refs.Step
import maryk.refs.serializer

/** A per-declaration set of getter bindings. Named resolutions never modify the default model. */
class GetterLayout<T : Any> @PublishedApi internal constructor(
    internal val type: KSerializer<T>?, private val serialName: String,
    private val name: String?, private val presence: UInt,
    private val indices: List<UInt>, private val names: List<String>
) : MappedLayout<T> {
    @PublishedApi internal val fields = StorageFields<T>()
    private lateinit var metadata: DataModelDefinition

    override fun definition(className: String): DataModelDefinition {
        check(!::metadata.isInitialized) { "Declare a separate layout for each model" }
        val simple = serialName.substringAfterLast('.')
        val actual = name ?: if (className == simple + "Model") simple else className
        metadata = DataModelDefinition(actual, indices.ifEmpty { null }, names.ifEmpty { null })
        return metadata
    }

    internal val layout by lazy {
        val storageName = if (type == null) "" else metadata.name
        StorageLayout<T>(fields.spec(serialName, storageName, presence, indices, names), fields.children.toList())
    }

    internal val typed by lazy {
        TypedStorage(layout, checkNotNull(type) { "Supply the concrete serializer with bind()" })
    }

    private val delegates = DtoFields<T>()

    internal fun register(delegate: StorageDelegate<T, *>) = delegates.register(delegate)
    override fun <V> field(getter: KProperty1<T, V>) = delegates.field(getter)

    internal val defaultMapping by lazy { typed.mapping() }
    override fun resolveDefault() = defaultMapping.model

    override fun <V> read(values: Values<T>, getter: KProperty1<T, V>): V {
        val delegate = delegates.field(getter) as StorageDelegate<T, V>
        require(values.dataModel === defaultMapping.model)
        return RecordDecoder(values).readField(delegate.name, requireNotNull(delegate.ref.serializer)) {
            // A Kotlin constructor default is only available by constructing the DTO.
            getter(defaultMapping.decode(values))
        }
    }
}

inline fun <reified T : Any> mappedLayout(
    name: String? = null, presenceIndex: UInt = 0u,
    reservedIndices: List<UInt> = emptyList(), reservedNames: List<String> = emptyList()
): MappedLayout<T> {
    val type = serializer<T>()
    return GetterLayout(type, type.descriptor.serialName, name, presenceIndex, reservedIndices.toList(), reservedNames.toList())
}

fun <T : Any> parameterizedLayout(serialName: String): MappedLayout<T> =
    GetterLayout(null, serialName, null, 0u, emptyList(), emptyList())

@PublishedApi internal val <T : Any> ObjectDataModel<T, *>.declaration: GetterLayout<T>
    get() = objectLayout as? GetterLayout<T> ?: error("Use mappedLayout() for serializer-backed getters")

fun <T : Any> ObjectDataModel<T, *>.include(child: ObjectDataModel<*, *>) =
    declaration.fields.include(child.declaration.layout)

fun <T : Any> ObjectDataModel<T, *>.include(child: StorageLayout<*>) = declaration.fields.include(child)
fun <T : Any, V> ObjectDataModel<T, *>.parent(getter: KProperty1<T, V>) = declaration.fields.parent(getter)

/** Use the same key codec as the transport property, including its nullability. */
fun <T : Any, D : IsRootDataModel, V : Key<D>?> ObjectDataModel<T, *>.reference(
    index: UInt, type: KSerializer<V>, getter: KProperty1<T, V>
): StorageDelegate<T, V> {
    declaration.fields.embed(index, getter)
    return StorageDelegate(index, getter.name, getter) { type }
}

/** Resolve each getter through the model's own wrapper factory. Only layout fields need a descriptor. */
@PublishedApi
internal inline fun <T : Any, reified V> DtoModel<T, *>.scalar(
    index: UInt, getter: KProperty1<T, V>, wireName: String, useDefaultWhenMissing: Boolean, omitDefault: Boolean,
    layout: StorageFields<T>.() -> Unit,
    mapped: MappedModel<*, T>.() -> PropertyDelegateProvider<Any?, *>,
    obj: ObjectDataModel<T, *>.() -> PropertyDelegateProvider<Any?, *>
): StorageDelegate<T, V> {
    val result = StorageDelegate(index, wireName, getter) { serializer<V>() }
    if (this is ObjectDataModel<T, *> && objectLayout != null) {
        declaration.fields.layout()
    } else {
        require(!useDefaultWhenMissing && !omitDefault && wireName == getter.name) {
            "Wire names and omitted defaults need mappedLayout()"
        }
        result.install = when (this) {
            is MappedModel<*, T> -> mapped()
            is ObjectDataModel<T, *> -> obj()
            else -> error("Unsupported model for ${getter.name}")
        }
    }
    return result
}

inline fun <T : Any, reified V : String?> DtoModel<T, *>.string(
    index: UInt, getter: KProperty1<T, V>, minSize: Int? = null, maxSize: Int? = null, regEx: String? = null,
    useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false, wireName: String = getter.name
): StorageDelegate<T,V> {
    require((minSize == null || minSize >= 0) && (maxSize == null || maxSize >= 0))
    return scalar(index, getter, wireName, useDefaultWhenMissing, omitDefault,
        layout = { string(index, getter, minSize, maxSize, regEx, useDefaultWhenMissing, omitDefault, wireName) },
        mapped = { nativeString(index, getter, minSize?.toUInt(), maxSize?.toUInt(), regEx) },
        obj = { nativeString(index, getter, minSize?.toUInt(), maxSize?.toUInt(), regEx) }
    )
}

inline fun <T : Any, N : Comparable<N>, reified V : N?> DtoModel<T, *>.number(
    index: UInt, type: NumberDescriptor<N>, getter: KProperty1<T,V>, minValue: N? = null, maxValue: N? = null,
    useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
): StorageDelegate<T,V> {
    return scalar(index, getter, getter.name, useDefaultWhenMissing, omitDefault,
        layout = { number(index, type, getter, minValue, maxValue, useDefaultWhenMissing, omitDefault) },
        mapped = { nativeNumber(index, type, getter, minValue, maxValue) },
        obj = { nativeNumber(index, type, getter, minValue, maxValue) }
    )
}

inline fun <T : Any, reified V : Boolean?> DtoModel<T, *>.boolean(
    index: UInt, getter: KProperty1<T,V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
): StorageDelegate<T,V> {
    return scalar(index, getter, getter.name, useDefaultWhenMissing, omitDefault,
        layout = { boolean(index, getter, useDefaultWhenMissing, omitDefault) },
        mapped = { nativeBoolean(index, getter) },
        obj = { nativeBoolean(index, getter) }
    )
}

inline fun <T : Any, reified V : LocalDate?> DtoModel<T, *>.date(
    index: UInt, getter: KProperty1<T,V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
): StorageDelegate<T,V> {
    return scalar(index, getter, getter.name, useDefaultWhenMissing, omitDefault,
        layout = { date(index, getter, useDefaultWhenMissing, omitDefault) },
        mapped = { nativeDate(index, getter) },
        obj = { nativeDate(index, getter) }
    )
}

inline fun <T : Any, reified V : Collection<*>?> ObjectDataModel<T, *>.list(
    index: UInt, getter: KProperty1<T,V>, minSize: Int? = null, maxSize: Int? = null,
    useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
): StorageDelegate<T,V> {
    declaration.fields.list(index, getter, minSize, maxSize, useDefaultWhenMissing, omitDefault)
    return StorageDelegate(index, getter.name, getter) { serializer<V>() }
}

inline fun <T : Any, reified V : Map<*,*>?> ObjectDataModel<T, *>.map(
    index: UInt, getter: KProperty1<T,V>, minSize: Int? = null, maxSize: Int? = null,
    useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false
): StorageDelegate<T,V> {
    declaration.fields.map(index, getter, minSize, maxSize, useDefaultWhenMissing, omitDefault)
    return StorageDelegate(index, getter.name, getter) { serializer<V>() }
}

inline fun <T : Any, reified C : Any, reified V : C?> ObjectDataModel<T, *>.embed(
    index: UInt, dataModel: () -> ObjectDataModel<C, *>, getter: KProperty1<T,V>,
    useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false, wireName: String = getter.name
): StorageDelegate<T,V> {
    include(dataModel())
    return embed(index, getter, useDefaultWhenMissing, omitDefault, wireName)
}

inline fun <T : Any, reified V> ObjectDataModel<T, *>.embed(
    index: UInt, getter: KProperty1<T,V>, useDefaultWhenMissing: Boolean = false,
    omitDefault: Boolean = false, wireName: String = getter.name
): StorageDelegate<T,V> {
    declaration.fields.embed(index, getter, useDefaultWhenMissing, omitDefault, wireName)
    return StorageDelegate(index, wireName, getter) { serializer<V>() }
}

/** Descriptor-backed property for generic transport fields and generated layouts. */
inline fun <T : Any, reified V> ObjectDataModel<T, *>.property(
    index: UInt, getter: KProperty1<T, V>, useDefaultWhenMissing: Boolean = false, omitDefault: Boolean = false,
    minSize: Int? = null, maxSize: Int? = null, regEx: String? = null,
    minValue: Double? = null, maxValue: Double? = null, wireName: String = getter.name
): StorageDelegate<T, V> {
    declaration.fields.property(index, getter, useDefaultWhenMissing, omitDefault, minSize, maxSize, regEx, minValue, maxValue, wireName)
    return StorageDelegate(index, wireName, getter) { serializer<V>() }
}

/** Build only the references that are actually used by queries. */
class StorageDelegate<T:Any, V> @PublishedApi internal constructor(
    override val index: UInt, override val name: String, override val getter: KProperty1<T,V>, type: () -> KSerializer<V>
) : DtoField<T, V> {
    @PublishedApi internal val ref by lazy { Ref(listOf(Step(index, name)), type(), getter) }
    @PublishedApi internal var install: PropertyDelegateProvider<Any?, *>? = null

    operator fun provideDelegate(owner: DtoModel<T, *>, property: KProperty<*>): StorageDelegate<T,V> {
        require(property.name == getter.name) { "Field ${property.name} does not match getter ${getter.name}" }
        val register = install
        if (register != null) {
            check(register.provideDelegate(owner, property) != null)
            install = null
        } else {
            require(owner is ObjectDataModel<T, *>)
            owner.declaration.register(this)
        }
        return this
    }
    operator fun getValue(owner: DtoModel<T, *>, property: KProperty<*>): Ref<T,V> = ref

    operator fun provideDelegate(owner: ObjectDataModel<T, *>, property: KProperty<*>) =
        provideDelegate(owner as DtoModel<T, *>, property)

    operator fun getValue(owner: ObjectDataModel<T, *>, property: KProperty<*>): Ref<T,V> = ref
}

fun <T : Any> ObjectDataModel<T, *>.mappedModel(vararg bindings: StorageBinding<*>) =
    if (bindings.isEmpty()) declaration.resolveDefault() else declaration.typed.mappedModel(null, *bindings)

fun <T : Any> ObjectDataModel<T, *>.mappedModel(name: String, vararg bindings: StorageBinding<*>) =
    declaration.typed.mappedModel(name, *bindings)

/** The same field layout used by the object's default datastore representation. */
val <T : Any> ObjectDataModel<T, *>.mapping: Mapping<T> get() = declaration.defaultMapping

/** Use the model's serializer and its linked children without constructing a database schema. */
val <T : Any> ObjectDataModel<T, *>.transportSerializer: KSerializer<T>
    get() = requireNotNull(declaration.type) { "A generic layout needs a concrete serializer" }

fun <T : Any> ObjectDataModel<T, *>.mapping(vararg bindings: StorageBinding<*>) =
    if (bindings.isEmpty()) mapping else declaration.typed.mapping(*bindings)

fun <T : Any> ObjectDataModel<T, *>.mapping(name: String, vararg bindings: StorageBinding<*>) =
    declaration.typed.mapping(name, *bindings)

fun <T : Any, V> ObjectDataModel<T, *>.parameter(index: UInt, getter: KProperty1<T, V>) =
    declaration.fields.embed(index, getter)

inline fun <T : Any, R : T, reified V> ObjectDataModel<T, *>.parameterRef(getter: KProperty1<R, V>): Ref<R, V> =
    Ref(listOf(parameterStep(getter.name)), serializer<V>(), getter)

@PublishedApi internal fun <T : Any> ObjectDataModel<T, *>.parameterStep(name: String): Step {
    val field = declaration.layout.spec.properties.getValue(name)
    require(!field.parent)
    return Step(field.index, field.wireName)
}

fun <T : Any, V : T> ObjectDataModel<T, *>.bind(type: KSerializer<V>, name: String, vararg bindings: StorageBinding<*>) =
    declaration.layout.bind(type, name, *bindings)
