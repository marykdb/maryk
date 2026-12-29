package maryk

import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.*
import maryk.core.properties.definitions.*
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.numeric.SInt32
import maryk.core.records.Field

/** The same JSON and Kotlin conversions apply with or without a lower bound. */
internal class CollectionCodec<T : Any>(
    val read: (JsonElement) -> T?,
    val assemble: (List<Any>) -> T
)

private inline fun <T : Any> JsonElement.items(parse: (JsonPrimitive) -> T?): List<T>? =
    (this as? JsonArray)?.map { parse(it as? JsonPrimitive ?: return null) ?: return null }

internal val labels = CollectionCodec(
    { json -> json.items { it.takeIf { item -> item.isString }?.content } },
    { parts -> parts.map { it as String } }
)
internal val counts = CollectionCodec(
    { json -> json.items { it.takeUnless { item -> item.isString }?.intOrNull } },
    { parts -> parts.map { it as Int } }
)
internal val times = CollectionCodec(
    { json -> json.items { item -> if (item.isString) runCatching { LocalTime.parse(item.content) }.getOrNull() else null } },
    { parts -> parts.map { LocalTime.parse(it as String) } }
)
internal val dictionary = CollectionCodec(
    { json -> (json as? JsonObject)?.takeIf { map ->
        map.values.all { it is JsonPrimitive && it.isString }
    }?.mapValues { it.value.jsonPrimitive.content } },
    { parts -> buildMap {
        for (i in parts.indices step 2) put(parts[i] as String, parts[i + 1] as String)
    } }
)

/** FieldLayout's shortcut fields only have maxSize. Keep their wire format and use the
 * corresponding native definition when a schema also sets minSize. */
internal class SizedCollection<M : Any, T : Any>(
    val shape: Field<M, T>, definition: IsTransportablePropertyDefinitionType<T>,
    val min: Int, val codec: CollectionCodec<T>
) : Field.Native<M, T>(shape.index, shape.name, definition)

// Native fields don't run the shortcut field's enum check. Match the exact set of wire names,
// including literal metacharacters, with escapes understood by every supported regex engine.
private fun strings(choices: Set<String>?) = StringDefinition(regEx = choices?.joinToString("|") { name ->
    buildString { for (char in name) append("\\u").append(char.code.toString(16).padStart(4, '0')) }
})

internal fun <M : Any> Field.Labels<M>.withMinimum(min: Int?) = if (min == null) this else SizedCollection(
    this, ListDefinition(required = required, minSize = min.toUInt(), maxSize = max.toUInt(),
        valueDefinition = strings(choices)), min, labels
)

internal fun <M : Any> Field.Counts<M>.withMinimum(min: Int?) = if (min == null) this else SizedCollection(
    this, ListDefinition(required = required, minSize = min.toUInt(), maxSize = max.toUInt(),
        valueDefinition = NumberDefinition(type = SInt32)), min, counts
)

internal fun <M : Any> Field.Times<M>.withMinimum(min: Int?) = if (min == null) this else SizedCollection(
    this, ListDefinition(required = required, minSize = min.toUInt(), maxSize = max.toUInt(),
        valueDefinition = TimeDefinition(precision = TimePrecision.NANOS)), min, times
)

internal fun <M : Any> Field.Dictionary<M>.withMinimum(min: Int?) = if (min == null) this else SizedCollection(
    this, MapDefinition(required = required, minSize = min.toUInt(), maxSize = max.toUInt(),
        keyDefinition = strings(keys), valueDefinition = StringDefinition()), min, dictionary
)
