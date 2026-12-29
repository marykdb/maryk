package maryk

import kotlin.reflect.KProperty1
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.records.Field
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.properties.types.numeric.NumberDescriptor
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.SInt32

/** A native type adapter or a reusable, serializer-derived embedded schema. */
sealed class StorageBinding<T : Any> {
    internal abstract val type: KSerializer<T>
    internal abstract fun <M : Any> field(index: UInt, name: String, required: Boolean): Field<M, *>
}

/** Scope a type binding to one property on the outer model, using its serialized field name. */
inline fun <reified M : Any, T : Any> StorageBinding<T>.on(property: KProperty1<M, T?>): StorageBinding<T> =
    PropertyBinding(serializer<M>(), property.name, this)

@PublishedApi
internal class PropertyBinding<T : Any>(
    val owner: KSerializer<*>, val name: String, val binding: StorageBinding<T>
) : StorageBinding<T>() {
    init { require(binding !is PropertyBinding<*>) { "Storage binding already scoped" } }
    override val type get() = binding.type
    override fun <M : Any> field(index: UInt, name: String, required: Boolean) =
        binding.field<M>(index, name, required)
}

/** Preserve the original storage limits of one string in an alternate model layout. */
inline fun <reified M : Any> textStorage(
    property: KProperty1<M, String?>, maxSize: Int? = null, minSize: Int? = null
): StorageBinding<String> = PropertyBinding(serializer<M>(), property.name, TextStorage(maxSize, minSize))

@PublishedApi
internal class TextStorage(val maxSize: Int?, val minSize: Int?) : StorageBinding<String>() {
    init { require(maxSize != null || minSize != null) { "Specify a storage size" } }
    override val type = serializer<String>()
    override fun <M : Any> field(index: UInt, name: String, required: Boolean) =
        Field.Text<M>(index, name, required, maxSize ?: Int.MAX_VALUE, min = minSize)
}

internal class EmbeddedBinding<T : Any>(
    override val type: KSerializer<T>,
    val child: DataModel<T>
) : StorageBinding<T>() {
    override fun <M : Any> field(index: UInt, name: String, required: Boolean) =
        Field.Embedded<M, T>(index, name, child, required)
}

/**
 * Keep a registered storage type while deriving the surrounding model from the application class.
 * Scoped to a single mapping. The application's serializer and public JSON stay unchanged.
 */
class StorageType<T : Any, S : Any> private constructor(
    internal override val type: KSerializer<T>,
    internal val definition: IsTransportablePropertyDefinitionType<S>,
    private val store: (T) -> S,
    private val restore: (S) -> T,
    internal val omitDefault: Boolean,
    private val missingValue: StorageFallback<S>?
) : StorageBinding<T>() {
    constructor(
        type: KSerializer<T>, definition: IsTransportablePropertyDefinitionType<S>,
        store: (T) -> S, restore: (S) -> T, omitDefault: Boolean = false
    ) : this(type, definition, store, restore, omitDefault, null)

    /**
     * Read an absent historical field without making it optional in the request.
     * With omitIfEqual, skip writing values equal to the fallback in the native representation.
     */
    fun whenMissing(value: T, omitIfEqual: Boolean = false): StorageType<T, S> {
        require(!definition.required && !omitDefault && missingValue == null) {
            "A storage fallback needs an optional definition with no other omission rule"
        }
        val stored = store(value)
        definition.validateWithRef(newValue = stored)
        return StorageType(type, definition, store, restore, false, StorageFallback(stored, omitIfEqual))
    }

    /** Omit the Kotlin default for this layout only. Missing values must already use that default. */
    fun omittingDefault(): StorageType<T, S> {
        require(missingValue == null) { "A storage fallback cannot omit Kotlin defaults" }
        return StorageType(type, definition, store, restore, true)
    }

    internal override fun <M : Any> field(index: UInt, name: String, required: Boolean): BoundField<M, S> {
        require(required == (definition.required || missingValue != null)) { "Conflicting requiredness for $name" }
        return BoundField<M, S>(index, name, definition, ::encode, ::decode, omitDefault, missingValue)
    }

    @Suppress("UNCHECKED_CAST")
    private fun encode(value: Any) = store(value as T)

    @Suppress("UNCHECKED_CAST")
    private fun decode(value: Any) = restore(value as S)
}

inline fun <reified T : Any> storageType(definition: IsTransportablePropertyDefinitionType<T>) =
    StorageType(serializer<T>(), definition, { it }, { it })

inline fun <reified T : Any, S : Any> storageType(
    definition: IsTransportablePropertyDefinitionType<S>,
    noinline store: (T) -> S, noinline restore: (S) -> T
) = StorageType(serializer<T>(), definition, store, restore)

/** Bind both conversions to the same native tag family, retaining its exact payload type. */
inline fun <reified T : Any, E : MultiTypeEnum<out V>, V : Any> multiTypeStorage(
    typeEnum: MultiTypeEnumDefinition<E>,
    required: Boolean = true,
    typeIsFinal: Boolean = true,
    noinline store: (T) -> TypedValue<E, V>,
    noinline restore: (TypedValue<E, V>) -> T
): StorageType<T, TypedValue<E, V>> = storageType(
    MultiTypeDefinition(typeEnum = typeEnum, required = required, typeIsFinal = typeIsFinal),
    store, restore
)

/** Reuse one existing embedded layout when the public and stored Kotlin types differ. */
inline fun <reified T : Any, S : Any> Mapping<S>.embeddedAs(
    required: Boolean,
    crossinline store: (T) -> S,
    crossinline restore: (S) -> T
): StorageBinding<T> = MappedEmbedding(
    model,
    storageType<T, Values<S>>(
        EmbeddedValuesDefinition(dataModel = { model }, required = required),
        { encode(store(it)) },
        { restore(decode(it)) }
    )
)

/** Keep numbered record payloads distinct from an explicitly bound native JSON codec. */
@PublishedApi
internal class MappedEmbedding<T : Any, S : Any>(
    private val child: DataModel<S>, private val binding: StorageType<T, Values<S>>
) : StorageBinding<T>() {
    override val type get() = binding.type
    override fun <M : Any> field(index: UInt, name: String, required: Boolean) =
        BoundEmbeddedField(child, binding.field<M>(index, name, required))
}

internal class BoundEmbeddedField<M : Any, S : Any>(
    val child: DataModel<S>, field: BoundField<M, Values<S>>
) : BoundField<M, Values<S>>(
    field.index, field.name, field.definition, field.store, field.restore, field.omitDefault, field.missingValue
)

/** Keep the case-sensitive Kotlin constant name in an existing string field. */
inline fun <reified E : Enum<E>> enumNameStorage(definition: StringDefinition) =
    storageType<E, String>(definition, { it.name }, { enumValueOf<E>(it) })

/** A map whose keys identify children. The native key definition owns validation and ordering. */
inline fun <reified K : Any, reified T : Any> Mapping<T>.embeddedMap(
    keyDefinition: IsSimpleValueDefinition<K, IsPropertyContext>,
    required: Boolean = true,
    minSize: UInt? = null,
    maxSize: UInt? = null
) = storageType<Map<K, T>, Map<K, Values<T>>>(
    MapDefinition(
        required = required,
        minSize = minSize,
        maxSize = maxSize,
        keyDefinition = keyDefinition,
        valueDefinition = EmbeddedValuesDefinition(dataModel = { model })
    ),
    { values -> values.mapValues { encode(it.value) } },
    { stored -> stored.mapValues { decode(it.value) } }
)

/** Lists stored as positional Int maps. Only use when map keys represent ordering, not identity. */
inline fun <reified T : Any> Mapping<T>.indexedList(required: Boolean = true, maxSize: UInt? = null, minIndex: Int? = null) =
    storageType<List<T>, Map<Int, Values<T>>>(
        MapDefinition(
            required = required,
            maxSize = maxSize,
            keyDefinition = NumberDefinition(type = SInt32, minValue = minIndex),
            valueDefinition = EmbeddedValuesDefinition(dataModel = { model })
        ),
        { list -> list.mapIndexed { position, item -> position to encode(item) }.toMap() },
        { stored -> stored.entries.sortedBy { it.key }.map { decode(it.value) } }
    )

/** Preserve stable UInt16 keys, including gaps left by deletions. */
inline fun <reified T : Any> Mapping<T>.incrementingMap(required: Boolean = true) =
    incrementingMap(UInt16, required)

/** Use the same key type as the originating incrementing map. Keys identify items across edits. */
inline fun <reified K : Comparable<K>, reified T : Any> Mapping<T>.incrementingMap(
    keyNumberDescriptor: NumberDescriptor<K>,
    required: Boolean = true
) = storageType<Map<K, T>, Map<K, Values<T>>>(
        IncrementingMapDefinition(
            required = required,
            keyNumberDescriptor = keyNumberDescriptor,
            valueDefinition = EmbeddedValuesDefinition(dataModel = { model })
        ),
        { values -> values.mapValues { encode(it.value) } },
        { stored -> stored.mapValues { decode(it.value) } }
    )

internal class StorageFallback<S : Any>(val stored: S, val omitIfEqual: Boolean)

internal open class BoundField<M : Any, S : Any>(
    index: UInt, name: String, definition: IsTransportablePropertyDefinitionType<S>,
    val store: (Any) -> S, val restore: (Any) -> Any, val omitDefault: Boolean,
    val missingValue: StorageFallback<S>?
) : Field.Native<M, S>(index, name, definition)
