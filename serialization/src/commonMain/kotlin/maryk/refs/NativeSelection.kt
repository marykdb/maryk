@file:OptIn(ExperimentalSerializationApi::class, GeneratedRefApi::class)

package maryk.refs

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.nonNullOriginal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import maryk.BoundField
import maryk.CalendarDate
import maryk.DataModel
import maryk.InstantField
import maryk.Mapping
import maryk.NativeDescriptor
import maryk.NumericField
import maryk.Values as Record
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.validateValueWithRef
import maryk.core.properties.definitions.wrapper.EmbeddedValuesDefinitionWrapper
import maryk.core.properties.enum.IndexedEnum
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.graph as nativeGraph
import maryk.core.records.Field
import maryk.core.records.RecordOption
import maryk.core.records.RecordRoot
import maryk.core.values.Values as NativeValues

/**
 * Select native scalar leaves of a serializer-derived model, including ordinary embedded paths.
 * A record model is embedded, so these nodes go inside the owning root's graph or map selection.
 * Whole records, collections, unions and paths through layouts converted by an adapter are rejected.
 */
fun <M : Any> Mapping<M>.graph(selection: Selection<M>): List<IsPropRefGraphNode<DataModel<M>>> =
    selection.refs.map { resolve(it) }.nodes(0)

/** A query and its typed partial result share one pre-resolved set of paths. */
class NativeSelection<M : Any> internal constructor(
    private val mapping: Mapping<M>, private val selection: Selection<M>
) {
    private val paths = selection.refs.associateWith { mapping.resolve(it) }
    val graph: List<IsPropRefGraphNode<DataModel<M>>> = paths.values.toList().nodes(0)

    fun from(values: Record<M>): Values<M> = decode(values, selection)

    internal fun <R> decode(values: Record<M>, select: Select<M, R>): R {
        require(values.dataModel === mapping.model) { "Foreign record for ${mapping.model.Meta.name}" }
        return select.fromStorage { ref -> values.readPath(paths.getValue(ref), ref.serializer) }
    }
}

fun <M : Any> Mapping<M>.bind(selection: Selection<M>) = NativeSelection(this, selection)

/** Only add a projection when the caller wants a derived result instead of Values. */
class NativeProjection<M : Any, R> internal constructor(mapping: Mapping<M>, private val projection: Projection<M, R>) {
    private val bound = mapping.bind(projection.selection)
    val graph get() = bound.graph
    fun from(values: Record<M>): R = bound.decode(values, projection)
}

fun <M : Any, R> Mapping<M>.bind(projection: Projection<M, R>) = NativeProjection(this, projection)

/** A single scalar projection. List queries can read each row without building a Values map. */
class NativeField<M : Any, V> internal constructor(mapping: Mapping<M>, private val ref: Ref<M, V>) {
    private val path = mapping.resolve(ref)
    val graph: List<IsPropRefGraphNode<DataModel<M>>> = listOf(path).nodes(0)

    fun from(values: Record<M>): V {
        require(values.dataModel === path.first().owner) { "Foreign record for ${path.first().owner.Meta.name}" }
        // resolve validated the generated path. readPath checks the stored types and restores V.
        @Suppress("UNCHECKED_CAST")
        return values.readPath(path, ref.serializer) as V
    }
}

fun <M : Any, V> Mapping<M>.bind(ref: Ref<M, V>) = NativeField(this, ref)

/**
 * Read only the requested leaves, without constructing the owning Kotlin objects. Missing nullable
 * parents or fields mean null. Missing required data needs an explicit storage fallback: a Kotlin
 * constructor default cannot safely be inferred from a partial record.
 */
fun <M : Any> Mapping<M>.read(values: Record<M>, selection: Selection<M>): Values<M> =
    readUsing(values, selection) { resolve(it) }

private fun <M : Any> Mapping<M>.readUsing(
    values: Record<M>, selection: Selection<M>, parts: (Ref<M, *>) -> List<Part>
): Values<M> {
    require(values.dataModel === model) { "Foreign record for ${model.Meta.name}" }
    return selection.fromStorage { ref -> values.readPath(parts(ref), ref.serializer) }
}

private fun NativeValues<*>.readPath(path: List<Part>, serializer: KSerializer<*>?): Any? {
    var current = this
    for (part in path) {
        val field = part.field
        val stored = current.original(field.index)
            ?: (field as? BoundField<*, *>)?.missingValue?.stored
            ?: (field as? Field.Native<*, *>)?.requiredDefault
        if (stored == null) {
            require(part.type.isNullable) { "Missing selected field ${field.name}" }
            return null
        }
        if (field !is Field.Embedded<*, *>) return part.convert(stored, serializer)
        require(stored is NativeValues<*> && stored.dataModel === field.child) {
            "Wrong embedded model at ${field.name}"
        }
        current = stored
    }
    error("Expected a scalar selection")
}

private class Part(val owner: DataModel<*>, val field: Field<*, *>, val type: SerialDescriptor) {
    val wrapper = requireNotNull(owner[field.index])

    fun convert(value: Any, serializer: KSerializer<*>?): Any {
        val definition = wrapper.definition
        definition.validateValueWithRef(newValue = value)
        if (definition is EnumDefinition<*>) {
            require(value is IndexedEnum && definition.enum.resolve(value.index) === value) {
                "Foreign enum at ${field.name}"
            }
        }
        return when {
            field is BoundField<*, *> -> field.restore(value)
            field is InstantField<*> -> field.restore(value as LocalDateTime)
            field is Field.Date && type.nonNullOriginal == calendarDate -> CalendarDate(value.toString())
            type.kind == SerialKind.ENUM -> {
                val name = if (value is RecordOption) value.name else value as String
                requireNotNull(Json.decodeFromJsonElement(requireNotNull(serializer), JsonPrimitive(name)))
            }
            else -> value.also { require(it !is Double || it.isFinite()) { "Invalid number at ${field.name}" } }
        }
    }
}

private val calendarDate = serializer<CalendarDate>().descriptor
private val scalarTypes = setOf(
    serializer<String>().descriptor, serializer<Int>().descriptor, serializer<Double>().descriptor,
    serializer<Boolean>().descriptor, serializer<LocalDate>().descriptor, calendarDate,
    serializer<LocalTime>().descriptor, serializer<LocalDateTime>().descriptor
)

// Resolve the entire path before reading, even if a nullable ancestor happens to be absent.
private fun <M : Any> Mapping<M>.resolve(ref: Ref<M, *>): List<Part> {
    require(ref.path.isNotEmpty()) { "A native selection needs a field path" }
    var owner: DataModel<*> = model
    var descriptor = requireNotNull(storageDescriptor) { "An explicit mapping has no derived field layout" }
    var nullable = false
    return ref.path.mapIndexed { depth, step ->
        require(step.branch == null) { "A branched selection needs a native root adapter" }
        val field = requireNotNull(owner.field(step.index)) { "Unknown field ${step.index} on ${owner.Meta.name}" }
        val position = descriptor.getElementIndex(step.name)
        require(field.name == step.name && position >= 0 && owner.field(step.name) === field
        ) { "Unknown field ${step.name} at index ${step.index} on ${owner.Meta.name}" }
        val type = descriptor.getElementDescriptor(position)
        val part = Part(owner, field, type)
        nullable = nullable || type.isNullable
        val plain = type.nonNullOriginal
        if (depth < ref.path.lastIndex) {
            require(field is Field.Embedded<*, *>) { "Cannot descend into ${field.name}" }
            owner = field.child
            descriptor = plain
        } else {
            require(part.wrapper.definition is IsSimpleValueDefinition<*, *> &&
                (field is BoundField<*, *> || field is NumericField<*, *> || field is InstantField<*> ||
                    plain is NativeDescriptor<*> || plain in scalarTypes || plain.kind == SerialKind.ENUM)
            ) { "Unsupported scalar selection at ${field.name}" }
            val decoder = ref.serializer?.descriptor
            if (decoder != null) {
                require(decoder.nonNullOriginal == plain && decoder.isNullable == nullable) {
                    "Unexpected selection type at ${field.name}"
                }
            } else {
                require(plain.kind != SerialKind.ENUM || field is BoundField<*, *>) {
                    "Selecting ${field.name} needs its enum serializer"
                }
            }
        }
        part
    }
}

private fun List<List<Part>>.nodes(depth: Int): List<IsPropRefGraphNode<DataModel<*>>> =
    groupBy { it[depth].field.index }.entries.sortedBy { it.key }.map { (_, paths) ->
        val part = paths.first()[depth]
        val field = part.field
        val wrapper = part.wrapper
        if (field !is Field.Embedded<*, *>) wrapper else {
            require(wrapper is EmbeddedValuesDefinitionWrapper<*, *> && wrapper.definition.dataModel === field.child)
            // FieldLayout registers every Field.Embedded with the native embed delegate.
            @Suppress("UNCHECKED_CAST")
            val embed = wrapper as EmbeddedValuesDefinitionWrapper<DataModel<*>, IsPropertyContext>
            part.owner.nativeGraph(embed) { paths.nodes(depth + 1) }
        }
    }

/** Only compare raw storage values when the declared type needs no wire conversion. */
@GeneratedRefApi
fun <M : Any> Mapping<M>.checkQueryField(ref: Ref<M, *>) = checkComparablePath(resolve(ref))

private fun checkComparablePath(path: List<Part>) {
    val part = path.last()
    val field = part.field
    val declared = part.type.nonNullOriginal
    require(path.all { it.field.required || it.type.isNullable }) {
        "A missing ${field.name} can have a Kotlin-only default. Use a native predicate"
    }
    require(
        field is Field.Text && field.choices == null && declared == serializer<String>().descriptor ||
            field is Field.Count || field is Field.Number || field is Field.Flag || field is NumericField<*, *> ||
            field is Field.Date && declared == serializer<LocalDate>().descriptor ||
            field is Field.Native<*, *> && field !is BoundField<*, *> && (
                declared is NativeDescriptor<*> || declared == serializer<LocalDateTime>().descriptor ||
                    declared == serializer<LocalTime>().descriptor
                )
    ) { "Use a native predicate for the storage representation of ${field.name}" }
}

/** Resolve converters once. The request already owns its graph, and a partial row
 * can be read directly without allocating a second Values wrapper for each result. */
@GeneratedRefApi
fun <M : Any, R> Mapping<M>.rowDecoder(
    root: RecordRoot<M>, selection: Select<M, R>
): (NativeValues<RecordRoot<M>>) -> R {
    require(root.record === model) { "Foreign root for ${model.Meta.name}" }
    val refs = selection.storageFields()
    if (refs.size == 1) {
        val ref = refs.single()
        val path = resolve(ref)
        return { row ->
            require(row.dataModel === root) { "Foreign row for ${root.Meta.name}" }
            selection.fromStorage { row.readPath(path, ref.serializer) }
        }
    }
    val paths = refs.associateWith { resolve(it) }
    return { row ->
        require(row.dataModel === root) { "Foreign row for ${root.Meta.name}" }
        selection.fromStorage { ref -> row.readPath(paths.getValue(ref), ref.serializer) }
    }
}

/** Attach a DTO leaf to its concrete storage layout. Only identity conversions can be used
 * for both predicates and reads. Adapter-backed values still use [bind] for conversion. */
fun <M : Any, V> Mapping<M>.native(field: Ref<M, V>): NativeRef<DataModel<M>, V> {
    require(field.path.all { it.branch == null }) { "Bind the leaf before selecting a collection entry" }
    val parts = resolve(field)
    checkComparablePath(parts)
    return NativeRef(model, parts.last().wrapper.definition, field.path) { row ->
        require(row.dataModel === model) { "Foreign record for ${model.Meta.name}" }
        @Suppress("UNCHECKED_CAST")
        row.readPath(parts, field.serializer) as V
    }
}
