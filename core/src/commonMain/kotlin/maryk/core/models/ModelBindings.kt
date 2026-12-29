package maryk.core.models

import kotlin.properties.PropertyDelegateProvider
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.types.Version
import maryk.core.records.FieldLayout
import maryk.core.values.Values

/** Optional DTO constructor. Core does not depend on a serialization library. */
interface MappedConstructor<D : Any> {
    fun check(fields: Set<String>)
    fun construct(read: (String) -> Any?): D
}

class BoundDelegate<W : IsDefinitionWrapper<*, *, *, Any>> internal constructor(
    private val load: (String) -> W
) : PropertyDelegateProvider<Any?, W> {
    @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
    override operator fun provideDelegate(owner: Any?, property: KProperty<*>): W = load(property.name)
}

/** Optional whole-object adapter for a dynamically registered layout. */
interface MappedCodec<M : TypedValuesDataModel<M>, D : Any> {
    fun encode(model: M, value: D): Values<M>
    fun decode(model: M, values: Values<M>): D
}

/** Typed getter conversions are captured once, while the actual Maryk property stays unchanged. */
class ModelBindings<M : TypedValuesDataModel<M>, D : Any> internal constructor(
    @PublishedApi internal val owner: TypedValuesDataModel<M>, private val constructor: MappedConstructor<D>?,
    private val codec: MappedCodec<M, D>?,
    val layout: MappedLayout<D>? = null
) {
    internal constructor(owner: TypedValuesDataModel<M>, constructor: MappedConstructor<D>) :
        this(owner, constructor, null)

    // The F-bounded owner supplies the exact Values type, just as in TypedValuesDataModel.create.
    @Suppress("UNCHECKED_CAST")
    private val model: M get() = owner as M

    // The declaration is complete only after Kotlin has installed every delegate.
    private val resolved = layout?.let { declaration ->
        lazy {
            val result = declaration.resolveDefault()
            require(owner.Meta.name == result.Meta.name) { "Layout name mismatch for ${owner.Meta.name}" }
            owner.appendPropertyBatch(result)
            result
        }
    }

    internal fun prepare() = resolved?.value

    private val writers = mutableListOf<(D) -> Unit>()
    private val properties = DtoBindings<D, Values<M>>(
        owner, constructor,
        writeRow = { value -> owner.create(setDefaults = false) { for (write in writers) write(value) } },
        validateRow = { owner.validate(it) }
    )

    internal fun <V> field(getter: KProperty1<D, V>): DtoField<D, V> =
        layout?.field(getter) ?: properties.field(getter)

    internal fun <V : Any, R> register(
        field: IsDefinitionWrapper<V, V, *, Any>, getter: KProperty1<D, R>,
        store: (R) -> V?, read: (V?) -> R
    ) {
        require(layout == null) { "Use mappedConstructor or serializedConstructor for native getter bindings" }
        // Owner and wrapper identity are checked once during registration.
        if (field is FixedBytesDefinitionWrapper<*, *, *, *, *> || field is FlexBytesDefinitionWrapper<*, *, *, *, *>) {
            // Native scalar references read the original slot, including absence. Keep the bound conversion.
            val index = field.index
            @Suppress("UNCHECKED_CAST")
            properties.register(field, getter) { read(it.original(index) as V?) }
        } else {
            properties.register(field, getter) { read(it[field.ref()]) }
        }
        writers.add { dto -> store(getter.get(dto))?.let { field with it } }
    }

    internal fun <V> readNative(row: Values<M>, getter: KProperty1<D, V>): V = properties.read(row, getter)

    internal fun encode(value: D): Values<M> {
        resolved?.value?.let { schema ->
            val stored = schema.encode(value)
            return Values(model, stored.values, stored.context)
        }
        codec?.let { return it.encode(model, value).also { result -> require(result.dataModel === owner) } }
        return properties.encode(value)
    }

    internal fun decode(values: Values<M>): D {
        require(values.dataModel === owner)
        resolved?.value?.let { schema ->
            return schema.decode(Values(schema, values.values, values.context))
        }
        codec?.let { return it.decode(model, values) }
        return properties.decode(values)
    }
}

/**
 * Attach the same DTO bindings to a classic model that already has a base class.
 * Declare the bindings before the getter delegates. No properties are copied.
 */
fun <M : TypedValuesDataModel<M>, D : Any> TypedValuesDataModel<M>.bindDto(
    constructor: MappedConstructor<D>
): ModelBindings<M, D> = ModelBindings(this, constructor)

fun <M : TypedValuesDataModel<M>, D : Any> TypedValuesDataModel<M>.bindDto(
    make: (MappedValues<D>) -> D
): ModelBindings<M, D> = bindDto(mappedConstructor(make))

interface MappedModel<M : TypedValuesDataModel<M>, D : Any> : DtoModel<D, Values<M>> {
    override fun <V> field(getter: KProperty1<D, V>) = bindings.field(getter)
    val bindings: ModelBindings<M, D>
    override fun encode(value: D) = bindings.encode(value)
    override fun decode(values: Values<M>): D = bindings.decode(values)

    fun <V : Any, R, W : IsDefinitionWrapper<V, V, *, Any>> DefinitionWrapperDelegateLoader<W>.bind(
        getter: KProperty1<D, R>, store: (R) -> V?, read: (V?) -> R
    ) = BoundDelegate<W> { name ->
        require(name == getter.name) { "Field $name does not match getter ${getter.name}" }
        bind(name).also { bindings.register(it, getter, store, read) }
    }

    fun <V : Any, W : IsDefinitionWrapper<V, V, *, Any>>
        DefinitionWrapperDelegateLoader<W>.bind(getter: KProperty1<D, V>) =
        bind(getter, { it }, { requireNotNull(it) { "Missing ${getter.name}" } })

    fun <V : Any, W : IsDefinitionWrapper<V, V, *, Any>>
        DefinitionWrapperDelegateLoader<W>.bind(getter: KProperty1<D, V?>, optional: Unit = Unit) =
        bind(getter, { it }, { it })

    fun <N : TypedValuesDataModel<N>, C : Any, W : IsDefinitionWrapper<Values<N>, Values<N>, *, Any>>
        DefinitionWrapperDelegateLoader<W>.bind(getter: KProperty1<D, C>, child: MappedModel<N, C>) =
        bind(getter, child::encode, { child.decode(requireNotNull(it)) })

    fun <N : TypedValuesDataModel<N>, C : Any, W : IsDefinitionWrapper<Values<N>, Values<N>, *, Any>>
        DefinitionWrapperDelegateLoader<W>.bind(getter: KProperty1<D, C?>, child: MappedModel<N, C>, optional: Unit = Unit) =
        bind(getter, { it?.let(child::encode) }, { it?.let(child::decode) })
}

/** Supplies numbered getters for a serializer-backed model without adding a serializer dependency to Core. */
interface MappedLayout<D : Any> {
    fun definition(className: String): DataModelDefinition
    fun resolveDefault(): FieldLayout<D>
    fun <V> read(values: Values<FieldLayout<D>>, getter: KProperty1<D, V>): V =
        getter(values.dataModel.decode(values))
    fun <V> field(getter: KProperty1<D, V>): DtoField<D, V> =
        error("No registered getter ${getter.name} for this layout")
}

/** Native root with object construction, key and index definitions. */
abstract class RootObjectDataModel<D : Any, M : RootObjectDataModel<D, M>>(
    constructor: MappedConstructor<D>,
    keyDefinition: () -> IsIndexable = { UUIDv4Key }, version: Version = Version(1),
    indexes: (() -> List<IsIndexable>)? = null,
    reservedIndices: List<UInt>? = null, reservedNames: List<String>? = null,
    name: String? = null, minimumKeyScanByteRange: UInt? = null
) : RootDataModel<M>(keyDefinition, version, indexes, reservedIndices, reservedNames, name, minimumKeyScanByteRange),
    MappedModel<M, D> {
    final override val bindings = bindDto(constructor)
}

/** A constructor without serialization. Only registered getter names can be read. */
class MappedValues<D : Any> internal constructor(private val read: (String) -> Any?) {
    @Suppress("UNCHECKED_CAST")
    operator fun <V> get(property: KProperty1<D, V>): V = read(property.name) as V
}

fun <D : Any> mappedConstructor(make: (MappedValues<D>) -> D): MappedConstructor<D> =
    object : MappedConstructor<D> {
        override fun check(fields: Set<String>) = Unit
        override fun construct(read: (String) -> Any?): D = make(MappedValues(read))
    }
