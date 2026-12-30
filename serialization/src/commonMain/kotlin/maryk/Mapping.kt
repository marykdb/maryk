@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package maryk

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import maryk.core.properties.definitions.*
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.numeric.*
import kotlinx.datetime.LocalTime
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.*
import maryk.core.records.Field
import maryk.core.models.MappedCodec
import maryk.core.models.IsValuesDataModel
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.values.Values as NativeValues
import maryk.serialization.PayloadCodec
import kotlin.reflect.KProperty1
import kotlin.time.Instant

/** A storage-only marker for a selected variant whose fields can all be absent. */
internal class PresenceField<M : Any>(index: UInt) :
    Field.Native<M, Boolean>(index, "present", BooleanDefinition())

internal class EmbeddedListField<M : Any, C : Any>(
    index: UInt, name: String, required: Boolean, val minSize: Int?, val maxSize: Int?, val child: DataModel<C>
) : Field.Native<M, List<Values<C>>>(
    index, name, embeddedListDefinition({ child }, required = required, minSize = minSize?.toUInt(), maxSize = maxSize?.toUInt())
)

// Descriptor equality is checked on registration. The collection serializer supplies each child.
@Suppress("UNCHECKED_CAST")
private fun EmbeddedBinding<*>.recordModel() = child as DataModel<Any>

private class SerializerCodec<T : Any>(private val serializer: KSerializer<T>) : MappedCodec<DataModel<T>, T> {
    override fun encode(model: DataModel<T>, value: T) = model.encodeRecord(serializer, value)
    override fun decode(model: DataModel<T>, values: Values<T>) =
        serializer.deserialize(RecordDecoder(model.checked(values)))
}

/** Explicit mappings can reuse existing schemas and keep application-only fields out of storage. */
class Mapping<T : Any> private constructor(
    val model: DataModel<T>,
    private val toValues: (T) -> Values<T>,
    private val fromValues: (Values<T>) -> T,
    private val derived: KSerializer<T>?
) : PayloadCodec<T> {
    internal val storageDescriptor: SerialDescriptor? get() = derived?.descriptor

    override fun packValue(value: T) = encode(value).write()
    override fun unpack(payload: String) = decode(model.readPayload(payload, derived?.descriptor))

    constructor(model: DataModel<T>, toValues: (T) -> Values<T>, fromValues: (Values<T>) -> T) :
        this(model, toValues, fromValues, null)

    internal constructor(model: DataModel<T>, serializer: KSerializer<T>) : this(
        model,
        model::encode,
        { values -> serializer.deserialize(RecordDecoder(values)) },
        serializer
    )

    /** Reuse the child model, including its bindings, without repeating them on each parent. */
    fun embedded(): StorageBinding<T> = EmbeddedBinding(
        requireNotNull(derived) { "An explicit mapping needs a storageType adapter" }, model
    )

    fun encode(value: T): Values<T> = toValues(value).let { if (derived != null) it else model.checked(it) }
    fun decode(values: Values<T>): T = if (derived != null) model.decode(values) else fromValues(model.checked(values))

    /** Narrow an untyped selection by its exact native model. A selection may still be incomplete. */
    fun valuesOrNull(record: NativeValues<*>?): Values<T>? {
        if (record == null || record.dataModel !== model) return null
        @Suppress("UNCHECKED_CAST")
        return record as Values<T>
    }

    /** Incomplete selections cannot construct T. Never mask malformed fields or mapper failures. */
    fun decodeProjection(values: Values<T>): T? {
        val selected = values.projectBoundChildren()
        val checked = try {
            model.checked(selected)
        } catch (error: InvalidRecord) {
            if (error.issues.isEmpty() || error.issues.any { it.code != "required" }) throw error
            model.checked(selected.completeProjection() ?: return null)
        }
        return fromValues(checked)
    }
}

// Native definitions wrap missing child fields in one validation error. Check the selected child first.
private fun <T : Any> Values<T>.projectBoundChildren(): Values<T> {
    var result = this
    for (field in dataModel.fields) {
        if (field !is BoundField<*, *>) continue
        val definition = field.definition
        if (definition is EmbeddedValuesDefinition<*>) {
            val raw = original(field.index) as? NativeValues<*> ?: continue
            if (raw.dataModel !== definition.dataModel) throw InvalidRecord(listOf(Issue(field.name, "wrongModel")))
            val child = raw.completeProjection()
            if (child !== raw) {
                raw.ensureOnlyMissingFields()
                result = result.copyWithValue(field.index, child ?: Unit)
            }
            continue
        }
        if (definition !is IncrementingMapDefinition<*, *, *>) continue
        val entries = original(field.index) as? Map<*, *> ?: continue
        var changed = false
        val projected = buildMap {
            for ((key, entry) in entries) {
                val child = if (entry is NativeValues<*>) entry.completeProjection() else entry
                if (child !== entry) {
                    if (entry is NativeValues<*> && entry.dataModel is DataModel<*>) entry.ensureOnlyMissingFields()
                    changed = true
                }
                if (child != null) put(key, child)
            }
        }
        if (changed) result = result.copyWithValue(field.index, projected)
    }
    return result
}

// An incomplete entry must not hide a second, malformed field.
@Suppress("UNCHECKED_CAST")
private fun NativeValues<*>.ensureOnlyMissingFields() {
    val record = this as Values<Any>
    try {
        record.dataModel.checked(record)
    } catch (error: InvalidRecord) {
        if (error.issues.any { it.code != "required" }) throw error
    }
}

// Preserve the parent and its selected siblings when only an optional child is incomplete.
private fun <M : IsValuesDataModel> NativeValues<M>.completeProjection(): NativeValues<M>? {
    val schema = dataModel as? DataModel<*> ?: return this
    var result = this
    for (field in schema.fields) {
        val raw = original(field.index)
        if (raw == null && field.required && (field as? Field.Native<*, *>)?.requiredDefault == null) return null
        if (field is Field.Embedded<*, *> && raw is NativeValues<*>) {
            val child = raw.completeProjection()
            if (child == null && field.required) return null
            if (child !== raw) result = result.copyWithValue(field.index, child ?: Unit)
        }
    }
    return result
}

/** Use a Kotlin property to select a field on the corresponding application model. */
fun <T : Any> Mapping<T>.text(property: KProperty1<T, String?>): Field.Text<T> =
    model.field(property.name) as? Field.Text<T> ?: error("No text field ${property.name}")

fun <T : Any> Mapping<T>.number(property: KProperty1<T, Double?>): Field.Number<T> =
    model.field(property.name) as? Field.Number<T> ?: error("No number field ${property.name}")

internal fun <T : Any> LayoutIndex.mapping(serializer: KSerializer<T>, storageName: String?, vararg bindings: StorageBinding<*>): Mapping<T> =
    Mapping(mappedModel(serializer, storageName, *bindings), serializer)

internal fun <T : Any> LayoutIndex.mappedModel(serializer: KSerializer<T>, storageName: String?, vararg bindings: StorageBinding<*>): DataModel<T> {
    val scoped = bindings.filterIsInstance<PropertyBinding<*>>().associateBy { it.name }
    val registered = bindings.filterNot { it is PropertyBinding<*> }.associateBy { it.type.descriptor }
    require(scoped.size + registered.size == bindings.size) { "Duplicate storage binding for ${serializer.descriptor.serialName}" }
    for ((name, field) in scoped) {
        require(field.owner.descriptor == serializer.descriptor) { "Foreign property $name on ${serializer.descriptor.serialName}" }
    }
    val used = mutableSetOf<StorageBinding<*>>()
    val model = buildSchema(
        serializer.descriptor, emptySet(), this, mutableMapOf(), storageName, SerializerCodec(serializer),
        propertyBinding = { name -> scoped[name]?.also { used.add(it) } },
        binding = { descriptor -> registered[descriptor]?.also { used.add(it) } }
    )
    require(used.size == bindings.size) {
        "Unused storage bindings: " + bindings.filterNot { it in used }.joinToString {
            if (it is PropertyBinding<*>) it.name else it.type.descriptor.serialName
        }
    }
    return model
}

internal fun <M : Any> schema(
    desc: SerialDescriptor, parents: Set<String>, catalog: LayoutIndex,
    children: MutableMap<SerialDescriptor, DataModel<Any>> = mutableMapOf(),
    storageName: String? = null,
    propertyBinding: (String) -> StorageBinding<*>? = { null },
    binding: (SerialDescriptor) -> StorageBinding<*>? = { null }
): DataModel<M> = buildSchema(desc, parents, catalog, children, storageName, null, propertyBinding, binding)

private fun <M : Any> buildSchema(
    desc: SerialDescriptor, parents: Set<String>, catalog: LayoutIndex,
    children: MutableMap<SerialDescriptor, DataModel<Any>>, storageName: String?,
    codec: MappedCodec<DataModel<M>, M>?,
    propertyBinding: (String) -> StorageBinding<*>?,
    binding: (SerialDescriptor) -> StorageBinding<*>?
): DataModel<M> {
    val layout = catalog.layout(desc)
    val name = storageName ?: layout.storageName.ifEmpty { desc.nonNullOriginal.serialName.substringAfterLast('.') }
    require(desc.kind == StructureKind.CLASS && name !in parents) { "Unsupported recursive or non-class model $name" }
    val fields = (0 until desc.elementsCount).mapNotNull { i ->
        val key = desc.getElementName(i)
        val stored = desc.storageProperty(i, layout) ?: return@mapNotNull null
        val property = stored.property
        val index = property.index
        val child = desc.getElementDescriptor(i)
        val kind = child.nonNullOriginal
        val required = !child.isNullable && !property.useDefaultWhenMissing
        val pattern = stored.pattern
        val min = stored.min
        val limit = stored.limit
        val range = stored.range
        val max = limit ?: Int.MAX_VALUE
        val date = kind == serializer<LocalDate>().descriptor || kind == serializer<CalendarDate>().descriptor
        (propertyBinding(key) ?: binding(kind))?.let { mapped ->
            require(mapped.type.descriptor == kind) { "Incompatible binding at $name.$key" }
            if (mapped is PropertyBinding<*> && mapped.binding is TextStorage) {
                val text = mapped.binding
                require(storageName != null || (limit == null && min == null)) {
                    "Override text limits only for a named storage model at $name.$key"
                }
                return@mapNotNull Field.Text<M>(index, key, required, text.maxSize ?: max, pattern = pattern, min = text.minSize ?: min)
            }
            require((mapped is PropertyBinding<*> && (kind.kind is PrimitiveKind || kind.isInline)) ||
                (kind.kind == StructureKind.CLASS && !kind.isInline) || kind.kind == SerialKind.ENUM ||
                kind == serializer<LocalTime>().descriptor || kind.kind == PolymorphicKind.SEALED || kind.kind == StructureKind.MAP || kind.kind == StructureKind.LIST) {
                "Use a property-scoped binding for a scalar at $name.$key"
            }
            require(limit == null && range == null && min == null && pattern == null) {
                "Conflicting storage settings at $name.$key"
            }
            val field = mapped.field<M>(index, key, required)
            require(field !is BoundField<*, *> || !field.omitDefault || property.useDefaultWhenMissing) {
                "Omitting a bound default requires useDefaultWhenMissing at $name.$key"
            }
            return@mapNotNull field
        }
        if (kind is NativeDescriptor<*>) {
            require(limit == null && range == null) { "Set constraints on the Maryk definition for $name.$key" }
            return@mapNotNull kind.field(index, key, required)
        }
        if (kind == serializer<Instant>().descriptor) return@mapNotNull InstantField<M>(index, key, required)
        if (date) return@mapNotNull Field.Date<M>(index, key, required)
        if (kind == serializer<LocalTime>().descriptor) return@mapNotNull Field.Native<M, LocalTime>(
            index, key, TimeDefinition(required = required, precision = TimePrecision.NANOS)
        )
        if (kind == serializer<LocalDateTime>().descriptor) return@mapNotNull Field.Native<M, LocalDateTime>(
            index, key, DateTimeDefinition(required = required, precision = TimePrecision.NANOS)
        )
        if (kind == serializer<Set<String>>().descriptor) return@mapNotNull Field.Native<M, Set<String>>(
            index, key, SetDefinition(required = required, minSize = min?.toUInt(), maxSize = limit?.toUInt(), valueDefinition = StringDefinition())
        )
        when (kind) {
            serializer<Byte>().descriptor -> return@mapNotNull NumericField<M, Byte>(index, key, required, SInt8,
                range?.min?.toInt()?.toByte()?.takeIf { it > Byte.MIN_VALUE },
                range?.max?.toInt()?.toByte()?.takeIf { it < Byte.MAX_VALUE })
            serializer<Short>().descriptor -> return@mapNotNull NumericField<M, Short>(index, key, required, SInt16,
                range?.min?.toInt()?.toShort()?.takeIf { it > Short.MIN_VALUE },
                range?.max?.toInt()?.toShort()?.takeIf { it < Short.MAX_VALUE })
            serializer<UByte>().descriptor -> return@mapNotNull NumericField<M, UByte>(index, key, required, UInt8,
                range?.min?.toUInt()?.toUByte()?.takeIf { it > UByte.MIN_VALUE },
                range?.max?.toUInt()?.toUByte()?.takeIf { it < UByte.MAX_VALUE })
            serializer<UShort>().descriptor -> return@mapNotNull NumericField<M, UShort>(index, key, required, UInt16,
                range?.min?.toUInt()?.toUShort()?.takeIf { it > UShort.MIN_VALUE },
                range?.max?.toUInt()?.toUShort()?.takeIf { it < UShort.MAX_VALUE })
            serializer<UInt>().descriptor -> return@mapNotNull NumericField<M, UInt>(index, key, required, UInt32,
                range?.min?.toUInt()?.takeIf { it > UInt.MIN_VALUE },
                range?.max?.toUInt()?.takeIf { it < UInt.MAX_VALUE })
            serializer<Float>().descriptor -> return@mapNotNull NumericField<M, Float>(index, key, required, Float32)
            serializer<Long>().descriptor, serializer<ULong>().descriptor ->
                error("Use @Serializable(with = MarykLong::class) or MarykULong on $name.$key for lossless JSON")
        }
        when (child.kind) {
            PolymorphicKind.SEALED -> union<M>(index, key, child, required, parents + name, catalog, binding)
            PrimitiveKind.BOOLEAN -> Field.Flag<M>(index, key, required)
            PrimitiveKind.INT -> {
                Field.Count<M>(index, key, required, range?.min?.toInt()?.takeIf { it > Int.MIN_VALUE },
                    range?.max?.toInt()?.takeIf { it < Int.MAX_VALUE })
            }
            StructureKind.LIST -> {
                require(kind.serialName == serializer<List<String>>().descriptor.serialName) {
                    "Use a MarykType for this collection on $name.$key"
                }
                val element = child.getElementDescriptor(0)
                require(!element.isNullable) { "Nullable items in $name.$key" }
                when {
                    element == serializer<LocalTime>().descriptor || element == serializer<ClockMinute>().descriptor -> Field.Times<M>(index, key, required, max).withMinimum(min)
                    element.kind == PrimitiveKind.INT -> Field.Counts<M>(index, key, required, max).withMinimum(min)
                    element.kind == SerialKind.ENUM -> Field.Labels<M>(index, key, required, max, element.elementNames.toSet()).withMinimum(min)
                    element == serializer<String>().descriptor -> Field.Labels<M>(index, key, required, max).withMinimum(min)
                    element.kind == StructureKind.CLASS && catalog.contains(element) -> {
                        val layout = binding(element)
                        require(layout == null || layout is EmbeddedBinding<*>) {
                            "Use an embedded binding or bind the whole list at $name.$key"
                        }
                        if (layout is EmbeddedBinding<*>) {
                            EmbeddedListField<M, Any>(index, key, required, min, limit, layout.recordModel())
                        } else {
                            EmbeddedListField<M, Any>(index, key, required, min, limit, children.getOrPut(element) {
                                schema<Any>(element, parents + name, catalog, children, binding = binding)
                            })
                        }
                    }
                    else -> error("Unsupported list item ${element.serialName} in $name.$key")
                }
            }
            StructureKind.MAP -> {
                val keys = child.getElementDescriptor(0)
                val values = child.getElementDescriptor(1)
                require(!keys.isNullable && (keys.kind == SerialKind.ENUM || keys == serializer<String>().descriptor) &&
                    values == serializer<String>().descriptor) { "Expected Map<Enum or String, String> in $name.$key" }
                Field.Dictionary<M>(index, key, required, max, keys.takeIf { it.kind == SerialKind.ENUM }?.elementNames?.toSet()).withMinimum(min)
            }
            PrimitiveKind.STRING -> Field.Text<M>(index, key, required, limit ?: Int.MAX_VALUE, pattern = pattern, min = min)
            SerialKind.ENUM -> kind.numberedOptions()?.let { OptionField<M>(index, key, it.copy(required = required)) }
                ?: Field.Text<M>(index, key, required, choices = kind.elementNames.toSet())
            PrimitiveKind.DOUBLE -> Field.Number<M>(index, key, required, range?.min, range?.max)
            StructureKind.CLASS -> Field.Embedded<M, Any>(index, key, children.getOrPut(kind) {
                schema<Any>(kind, parents + name, catalog, children, binding = binding)
            }, required)
            else -> error("Unsupported $name.$key (${child.kind})")
        }
    }
    val stored = if (layout.presenceIndex == 0u) fields else fields + PresenceField<M>(layout.presenceIndex)
    val metadata = DataModelDefinition(
        name, layout.reservedIndices.toList().ifEmpty { null }, layout.reservedNames.toList().ifEmpty { null }
    )
    return DataModel(metadata, stored, layout.omittedDefaults(), codec)
}
