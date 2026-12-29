package maryk

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.time.Instant
import kotlinx.datetime.LocalTime
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.*
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.records.Field
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.Float32
import maryk.core.records.RecordBuilder
import maryk.core.records.RecordIssue
import maryk.core.records.FieldLayout
import maryk.core.records.RecordOption
import maryk.core.records.RecordValues
import maryk.core.records.InvalidRecord as CoreInvalidRecord
import maryk.core.values.Values as NativeValues

typealias DataModel<M> = FieldLayout<M>
typealias Values<M> = RecordValues<M>
typealias Issue = RecordIssue
typealias InvalidRecord = CoreInvalidRecord

fun <M : Any> DataModel<M>.readNamed(text: String) = parse(Json.parseToJsonElement(text).jsonObject, indexed = false)
fun <M : Any> DataModel<M>.read(text: String) = parse(Json.parseToJsonElement(text).jsonObject, indexed = true)

internal fun <M : Any> DataModel<M>.readPayload(text: String, descriptor: SerialDescriptor?) =
    parse(Json.parseToJsonElement(text).jsonObject, indexed = true, descriptor = descriptor)

private fun SerialDescriptor.member(name: String): SerialDescriptor? =
    getElementIndex(name).takeIf { it >= 0 }?.let(::getElementDescriptor)

internal fun <M : Any> DataModel<M>.parse(
    input: JsonObject, indexed: Boolean, descriptor: SerialDescriptor? = null
): Values<M> = record {
    val marker = this@parse.field("present")
    if (!indexed && marker is PresenceField<M>) this[marker] = true
    for ((key, element) in input) {
        val field = if (indexed) key.toUIntOrNull()?.takeIf { it.toString() == key }?.let(::field) else field(key)
        if (field == null || (!indexed && field is PresenceField<*>)) {
            issue(key, "unknown")
            continue
        }
        if (element == JsonNull) {
            // A Kotlin default permits omission, not an explicit null.
            if (!field.required && descriptor?.member(field.name)?.isNullable == false) issue(field.name, "required")
            continue
        }
        val primitive = element as? JsonPrimitive
        val literal = primitive?.takeUnless { it.isString }
        when (field) {
            is PresenceField<M> -> if (literal?.booleanOrNull == true) this[field] = true else issue(field.name, "required")
            is NumericField<M, *> -> if (literal == null) issue(field.name, "type") else parseNative(field, literal)
            is OptionField<M> -> put(field, primitive?.takeIf { it.isString }?.let { field.option(it.content) })
            is InstantField<M> -> put(field, primitive?.takeIf { it.isString }?.let {
                runCatching { field.store(Instant.parse(it.content)) }.getOrNull()
            })
            is Union<M> -> try {
                this[field] = field.parse(element.jsonObject)
            } catch (_: Exception) {
                issue(field.name, "variant")
            }
            is EmbeddedListField<M, *> -> parseRecords(field, element, indexed, descriptor?.member(field.name)?.getElementDescriptor(0))
            is BoundEmbeddedField<M, *> -> parseMappedChild(field, element, indexed)
            is SizedCollection<M, *> -> parseSized(field, element)
            is Field.Native<M, *> -> parseNative(field, element)
            is Field.Flag -> put(field, literal?.booleanOrNull)
            is Field.Count -> put(field, literal?.intOrNull)
            is Field.Number -> put(field, literal?.doubleOrNull)
            is Field.Text -> put(field, primitive?.takeIf { it.isString }?.content)
            is Field.Date -> put(field, primitive?.takeIf { it.isString }?.let { runCatching { LocalDate.parse(it.content) }.getOrNull() })
            is Field.Counts -> put(field, counts.read(element))
            is Field.Times -> put(field, times.read(element))
            is Field.Dictionary -> put(field, dictionary.read(element))
            is Field.Labels -> put(field, labels.read(element))
            is Field.Embedded<M, *> -> parseChild(field, element, indexed, descriptor?.member(field.name))
        }
    }
}

private fun <M : Any, C : Any> RecordBuilder<M>.parseRecords(
    field: EmbeddedListField<M, C>, element: JsonElement, indexed: Boolean, child: SerialDescriptor?
) {
    if (element !is JsonArray) return issue(field.name, "type")
    this[field] = element.mapIndexedNotNull { index, value ->
        if (value !is JsonObject) {
            issue("${field.name}[$index]", "type")
            null
        } else try {
            field.child.parse(value, indexed, child)
        } catch (error: InvalidRecord) {
            for (problem in error.issues) issue("${field.name}[$index].${problem.path}", problem.code)
            null
        }
    }
}

private fun <M : Any, T : Any> RecordBuilder<M>.parseNative(field: Field.Native<M, T>, element: JsonElement) {
    val value = try { field.definition.fromJson(element) } catch (_: Exception) {
        return issue(field.name, "type")
    }
    this[field] = value
}

private fun <M : Any, T : Any> RecordBuilder<M>.parseSized(field: SizedCollection<M, T>, element: JsonElement) =
    put(field, field.codec.read(element))

private fun <M : Any, T : Any> RecordBuilder<M>.put(field: Field<M, T>, value: T?) {
    if (value == null) issue(field.name, "type") else this[field] = value
}

private fun <M : Any, C : Any> RecordBuilder<M>.parseMappedChild(
    field: BoundEmbeddedField<M, C>, element: JsonElement, indexed: Boolean
) = parseChild(field, field.child, element, indexed, null)

private fun <M : Any, C : Any> RecordBuilder<M>.parseChild(
    field: Field.Embedded<M, C>, element: JsonElement, indexed: Boolean, child: SerialDescriptor?
) = parseChild(field, field.child, element, indexed, child)

private fun <M : Any, C : Any> RecordBuilder<M>.parseChild(
    field: Field<M, Values<C>>, model: DataModel<C>, element: JsonElement, indexed: Boolean, child: SerialDescriptor?
) {
    if (element !is JsonObject) return issue(field.name, "type")
    try {
        this[field] = model.parse(element, indexed, child)
    } catch (error: InvalidRecord) {
        for (problem in error.issues) issue(field.name + "." + problem.path, problem.code)
    }
}

fun <M : Any> Values<M>.diff(other: Values<M>): Set<String> {
    require(dataModel === other.dataModel)
    return differences(other)
}

private fun NativeValues<*>.differences(other: NativeValues<*>): Set<String> = buildSet {
    for (field in dataModel) {
        val left = original(field.index)
        val right = other.original(field.index)
        if (left is NativeValues<*> && right is NativeValues<*>) {
            left.differences(right).forEach { add(field.name + "." + it) }
        } else if (left != right) add(field.name)
    }
}

fun <M : Any> Values<M>.named(): String = json(indexed = false).toString()

fun <M : Any> Values<M>.write(): String = json(indexed = true).toString()

internal fun NativeValues<*>.json(indexed: Boolean, descriptor: SerialDescriptor? = null): JsonObject = buildJsonObject {
    for (field in dataModel) {
        val item = original(field.index)
        val key = if (indexed) field.index.toString() else field.name
        val declared = (dataModel as? DataModel<*>)?.field(field.index)
        if (!indexed && declared is PresenceField<*>) continue
        if (declared is NumericField<*, *> && declared.number == Float32 && item is Float) {
            put(key, JsonPrimitive(item))
            continue
        }
        if (declared is OptionField<*> && item is RecordOption) {
            put(key, item.name)
            continue
        }
        if (declared is InstantField<*> && item is LocalDateTime) {
            put(key, JsonPrimitive(declared.restore(item).toString()))
            continue
        }
        if (declared is Union<*> && item is TypedValue<*, *>) {
            put(key, declared.json(item))
            continue
        }
        if (declared is EmbeddedListField<*, *> && item is List<*>) {
            val child = descriptor?.member(key)?.getElementDescriptor(0)
            put(key, JsonArray(item.map { (it as NativeValues<*>).json(indexed, child) }))
            continue
        }
        if (declared is BoundEmbeddedField<*, *> && item is NativeValues<*>) {
            put(key, item.json(indexed))
            continue
        }
        if (declared is Field.Native<*, *> && declared !is SizedCollection<*, *> && item != null) {
            put(key, declared.definition.toJson(item))
            continue
        }
        put(key, when (item) {
            null -> if (indexed || descriptor?.member(key)?.isNullable == false) continue else JsonNull
            is String -> JsonPrimitive(item)
            is Double -> JsonPrimitive(item)
            is Boolean -> JsonPrimitive(item)
            is Int -> JsonPrimitive(item)
            is LocalDate -> JsonPrimitive(item.toString())
            is List<*> -> JsonArray(item.map {
                when (it) {
                    is Int -> JsonPrimitive(it)
                    is LocalTime -> JsonPrimitive(it.toString())
                    else -> JsonPrimitive(it as String)
                }
            })
            is Map<*, *> -> buildJsonObject {
                for ((key, value) in item.entries.sortedBy { it.key as String }) put(key as String, value as String)
            }
            is NativeValues<*> -> item.json(indexed, descriptor?.member(key))
            else -> error("Unsupported field ${field.name}")
        })
    }
}

/** Declare the owner once. The receiver fixes the type for all its fields. */
abstract class Schema<M : Any> {
    protected fun <T : Any> field(index: UInt, name: String, definition: IsTransportablePropertyDefinitionType<T>) =
        Field.Native<M, T>(index, name, definition)

    protected fun text(index: UInt, name: String, required: Boolean = true, max: Int = Int.MAX_VALUE, choices: Set<String>? = null) =
        Field.Text<M>(index, name, required, max, choices)
    protected fun number(index: UInt, name: String, required: Boolean = true) =
        Field.Number<M>(index, name, required)
    protected fun <C : Any> embed(index: UInt, name: String, child: DataModel<C>) =
        Field.Embedded<M, C>(index, name, child)
}
