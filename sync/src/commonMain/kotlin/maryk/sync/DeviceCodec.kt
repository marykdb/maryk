@file:OptIn(ExperimentalSerializationApi::class)

package maryk.sync

import maryk.serialization.PayloadCodec

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.nonNullOriginal
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.*
import maryk.*
import maryk.contract.wire
import maryk.core.models.ObjectDataModel

/** Same numbered document as a native Mapping. Missing nullable fields remain null even with defaults. */
class DeviceCodec<T : Any>(model: ObjectDataModel<T, *>) : PayloadCodec<T> {
    private val type = model.transportSerializer
    private val layout = Layout(type.descriptor, model)

    override fun packValue(value: T): String {
        val record = wire.encodeToJsonElement(type, value).jsonObject
        return layout.convert(record, writing = true).toString()
    }

    override fun unpack(payload: String): T {
        val indexed = wire.parseToJsonElement(payload).jsonObject
        return wire.decodeFromJsonElement(type, layout.convert(indexed, writing = false))
    }
}

private class Layout(descriptor: SerialDescriptor, source: ObjectDataModel<*, *>, parents: Set<String> = emptySet()) {
    private class Slot(val name: String, val key: String, val required: Boolean, val useDefault: Boolean,
        val size: Int?, val range: ClosedFloatingPointRange<Double>?, val child: Layout?, val union: Cases?,
        val minimum: Int?, val pattern: Regex?, val set: Boolean, val items: Layout?)

    private class Cases(val tag: String, val children: Map<String, Layout>)

    private val model = source.wireLayout(descriptor)
    private val marker = model.presenceIndex.takeIf { it != 0u }?.toString()
    private val slots: List<Slot>
    private val keys: Set<String>

    init {
        require(descriptor.serialName !in parents) { "Recursive record ${descriptor.serialName}" }
        slots = (0 until descriptor.elementsCount).mapNotNull { i ->
            val field = descriptor.getElementDescriptor(i)
            val name = descriptor.getElementName(i)
            val stored = model.fields[i] ?: return@mapNotNull null
            val index = stored.index
            val ancestors = parents + descriptor.serialName
            val cases = if (field.kind == PolymorphicKind.SEALED) {
                val tag = field.nonNullOriginal.annotations.filterIsInstance<JsonClassDiscriminator>().singleOrNull()?.discriminator ?: "type"
                val variants = field.getElementDescriptor(1)
                val nested = buildMap {
                    for (n in 0 until variants.elementsCount) {
                        val variant = variants.getElementDescriptor(n)
                        if (source.hasLayout(variant)) put(variant.serialName, Layout(variant, source, ancestors))
                    }
                }
                Cases(tag, nested)
            } else null
            Slot(name, index.toString(), !field.isNullable, stored.useDefaultWhenMissing, stored.limit, stored.range,
                if (field.kind == StructureKind.CLASS && !field.isInline) Layout(field, source, ancestors) else null, cases,
                stored.min, stored.pattern?.toRegex(),
                field.kind == StructureKind.LIST && field.nonNullOriginal.serialName == serializer<Set<String>>().descriptor.serialName,
                if (field.kind == StructureKind.LIST) {
                    val item = field.getElementDescriptor(0)
                    if (source.hasLayout(item)) {
                        require(!item.isNullable) { "Nullable items in ${descriptor.serialName}.$name" }
                        Layout(item, source, ancestors)
                    } else null
                } else null)
        }.sortedBy { it.key.toUInt() }
        keys = slots.map { it.key }.toSet()
        require(keys.size == slots.size) { "Duplicate field in ${descriptor.serialName}" }
    }

    fun convert(input: JsonObject, writing: Boolean): JsonObject {
        val issues = mutableListOf<Issue>()
        val result = transform(input, writing, "", issues)
        if (issues.isNotEmpty()) throw InvalidRecord(issues)
        return result
    }

    private fun transform(
        input: JsonObject, writing: Boolean, prefix: String, issues: MutableList<Issue>, named: Boolean = false
    ): JsonObject = buildJsonObject {
        if (!writing) {
            for (key in input.keys) {
                val known = if (named) slots.any { it.name == key } else key in keys || key == marker
                if (!known) issues += Issue(prefix + key, "unknown")
            }
            if (!named && marker != null && input[marker] != JsonPrimitive(true)) issues += Issue(prefix + "present", "required")
        }
        var pendingMarker = marker.takeIf { writing && !named }
        for (slot in slots) {
            if (pendingMarker != null && pendingMarker.toUInt() < slot.key.toUInt()) {
                put(pendingMarker, true)
                pendingMarker = null
            }
            val value = input[if (writing || named) slot.name else slot.key]
            val path = prefix + slot.name
            if (value == null || value == JsonNull) {
                if (!writing && value == null && slot.useDefault) continue
                if (slot.required) issues += Issue(path, "required")
                if (!writing || named) put(slot.name, JsonNull)
                continue
            }
            if (slot.size != null || slot.minimum != null) {
                val count = when (value) {
                    // On input a set can contain repeated JSON values that collapse on decode.
                    is JsonArray -> if (!writing && slot.set && ((slot.minimum ?: 0) > 1 ||
                        value.size > (slot.size ?: Int.MAX_VALUE))) value.toSet().size else value.size
                    is JsonObject -> value.size
                    is JsonPrimitive -> value.content.length
                }
                if (slot.minimum != null && count < slot.minimum) issues += Issue(path, "minSize")
                if (slot.size != null && count > slot.size) issues += Issue(path, "maxSize")
            }
            if (slot.pattern != null && !slot.pattern.matches(value.jsonPrimitive.content)) issues += Issue(path, "pattern")
            slot.range?.let {
                val number = value.jsonPrimitive.double
                if (number < it.start) issues += Issue(path, "min")
                if (number > it.endInclusive) issues += Issue(path, "max")
            }
            val converted = when {
                // Variant bodies keep their field names. Apply the same parent-field filter to every nested level.
                slot.union != null -> {
                    val tag = slot.union.tag
                    val body = value.jsonObject
                    val label = body.getValue(tag)
                    val child = slot.union.children[label.jsonPrimitive.content]
                    if (child == null) value else buildJsonObject {
                        put(tag, label)
                        child.transform(JsonObject(body - tag), writing, "$path.", issues, named = true)
                            .forEach { (key, entry) -> put(key, entry) }
                    }
                }
                slot.items != null && value is JsonArray -> JsonArray(value.mapIndexedNotNull { index, item ->
                    if (item !is JsonObject) {
                        issues += Issue("$path[$index]", "type")
                        null
                    } else slot.items.transform(item, writing, "$path[$index].", issues, named)
                })
                slot.items != null -> {
                    issues += Issue(path, "type")
                    continue
                }
                slot.child != null -> slot.child.transform(value.jsonObject, writing, "$path.", issues, named)
                else -> value
            }
            put(if (writing && !named) slot.key else slot.name, converted)
        }
        pendingMarker?.let { put(it, true) }
    }
}
