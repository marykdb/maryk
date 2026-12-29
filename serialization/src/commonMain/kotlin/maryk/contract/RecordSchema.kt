@file:OptIn(ExperimentalSerializationApi::class)

package maryk.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.*
import maryk.DataModel
import maryk.EmbeddedListField
import maryk.SizedCollection
import maryk.BoundField
import maryk.Union
import maryk.OptionField
import maryk.NumericField
import maryk.InstantField
import maryk.PresenceField
import maryk.core.records.Field
import maryk.core.properties.definitions.*
import maryk.core.properties.types.numeric.*

private fun JsonObjectBuilder.putAll(shape: JsonObject) {
    for ((key, value) in shape) put(key, value)
}

private fun nullable(schema: JsonObject) = buildJsonObject {
    putJsonArray("anyOf") {
        add(schema)
        add(buildJsonObject { put("type", "null") })
    }
}

private fun nativeShape(definition: IsPropertyDefinition<*>): JsonObject = buildJsonObject {
    val type = (definition as? IsTransportablePropertyDefinitionType<*>)?.propertyDefinitionType ?: return@buildJsonObject
    put("x-maryk-type", type.name)
    when (type) {
        PropertyDefinitionType.Boolean -> put("type", "boolean")
        PropertyDefinitionType.Number -> {
            val descriptor = (definition as NumberDefinition<*>).type
            put("type", if (descriptor in listOf(UInt64, SInt64, Float32, Float64)) "string" else "integer")
        }
        PropertyDefinitionType.Set, PropertyDefinitionType.List -> {
            put("type", "array")
            if (definition is SetDefinition<*, *>) put("uniqueItems", true)
            val bounds = definition as HasSizeDefinition
            bounds.minSize?.let { put("minItems", it.toLong()) }
            bounds.maxSize?.let { put("maxItems", it.toLong()) }
            val item = when (definition) {
                is ListDefinition<*, *> -> definition.valueDefinition
                is SetDefinition<*, *> -> definition.valueDefinition
                else -> error("Expected collection")
            }
            put("items", nativeShape(item))
        }
        PropertyDefinitionType.IncMap, PropertyDefinitionType.Map -> {
            put("type", "object")
            val map = definition as IsMapDefinition<*, *, *>
            map.minSize?.let { put("minProperties", it.toLong()) }
            map.maxSize?.let { put("maxProperties", it.toLong()) }
            put("additionalProperties", nativeShape(map.valueDefinition))
        }
        PropertyDefinitionType.Embed, PropertyDefinitionType.Value -> put("type", "object")
        PropertyDefinitionType.MultiType -> put("type", "array")
        else -> put("type", "string")
    }
}

/** All domain constraints and stable field numbers come from the registered storage or view model. */
fun recordSchema(model: DataModel<*>, input: SerialDescriptor? = null, request: Boolean = input != null,
    wire: ((SerialDescriptor) -> JsonObject)? = null
): JsonObject = buildJsonObject {
    put("type", "object")
    put("x-maryk-model", model.Meta.name)
    put("additionalProperties", false)
    val parentFields = input?.let { d ->
        (0 until d.elementsCount).filter { i -> model.field(d.getElementName(i)) == null }
    }.orEmpty()
    putJsonObject("properties") {
        for (i in parentFields) {
            val descriptor = requireNotNull(input)
            put(descriptor.getElementName(i), requireNotNull(wire)(descriptor.getElementDescriptor(i)))
        }
        for (field in model.fields) {
            if (field is PresenceField<*>) continue
            if (input != null && wire != null && field is BoundField<*, *>) {
                putJsonObject(field.name) {
                    put("x-maryk-index", field.index.toInt())
                    putAll(wire(input.getElementDescriptor(input.getElementIndex(field.name))))
                }
                continue
            }
            val shape = buildJsonObject {
                val sized = field as? SizedCollection<*, *>
                if (sized != null) put(if (sized.shape is Field.Dictionary) "minProperties" else "minItems", sized.min)
                when (val field = sized?.shape ?: field) {
                    is InstantField<*> -> {
                        put("type", "string")
                        put("format", "date-time")
                    }
                    is NumericField<*, *> -> {
                        put("type", if (field.number == Float32) "number" else "integer")
                        put("x-maryk-number", field.number.type.name)
                        val bounds = when (field.number) {
                            UInt8 -> ((field.min as? UByte)?.toLong() ?: 0L)..((field.max as? UByte)?.toLong() ?: 255L)
                            UInt16 -> ((field.min as? UShort)?.toLong() ?: 0L)..((field.max as? UShort)?.toLong() ?: 65535L)
                            UInt32 -> ((field.min as? UInt)?.toLong() ?: 0L)..((field.max as? UInt)?.toLong() ?: 4294967295L)
                            SInt8 -> ((field.min as? Byte)?.toLong() ?: -128L)..((field.max as? Byte)?.toLong() ?: 127L)
                            SInt16 -> ((field.min as? Short)?.toLong() ?: -32768L)..((field.max as? Short)?.toLong() ?: 32767L)
                            else -> null
                        }
                        if (bounds != null) {
                            put("minimum", bounds.first)
                            put("maximum", bounds.last)
                        }
                    }
                    is OptionField<*> -> {
                        put("type", "string")
                        putJsonArray("enum") { field.options.enum.cases().forEach { add(it.name) } }
                    }
                    is Union<*> -> {
                        putJsonObject("discriminator") { put("propertyName", field.discriminator) }
                        putJsonArray("oneOf") {
                            for (case in field.cases) add(buildJsonObject {
                                put("x-maryk-variant", case.index.toInt())
                                put("type", "object")
                                put("additionalProperties", false)
                                val child = case.child?.let { recordSchema(it, case.descriptor.takeIf { input != null }, request, wire) }
                                putJsonObject("properties") {
                                    putJsonObject(field.discriminator) { put("const", case.tag) }
                                    if (child != null) putAll(child.getValue("properties").jsonObject)
                                    else putJsonObject(case.key) {
                                        when (val type = case.payload) {
                                            is NumberDefinition<*> -> {
                                                put("type", "integer")
                                                put("minimum", 0)
                                                put("maximum", 65535)
                                            }
                                            is EnumDefinition<*> -> {
                                                put("type", "string")
                                                putJsonArray("enum") { type.enum.cases().forEach { add(it.name) } }
                                            }
                                            else -> {
                                                put("type", "string")
                                                case.choices?.let { choices -> putJsonArray("enum") { choices.forEach { add(it) } } }
                                            }
                                        }
                                    }
                                }
                                putJsonArray("required") {
                                    add(field.discriminator)
                                    if (child != null) child.getValue("required").jsonArray.forEach { add(it) }
                                    else add(case.key)
                                }
                            })
                        }
                    }
                    is EmbeddedListField<*, *> -> {
                        val item = input?.getElementDescriptor(input.getElementIndex(field.name))?.getElementDescriptor(0)
                        put("type", "array")
                        field.minSize?.let { put("minItems", it) }
                        field.maxSize?.let { put("maxItems", it) }
                        put("items", recordSchema(field.child, item, request, wire))
                    }
                    is Field.Native<*, *> -> putAll(nativeShape(field.definition))
                    is Field.Text -> {
                        put("type", "string")
                        field.min?.let { put("minLength", it) }
                        if (field.max < Int.MAX_VALUE) put("maxLength", field.max)
                        // JSON Schema searches by default. Maryk matches the entire value.
                        field.pattern?.let { put("pattern", "^(?:$it)$") }
                        field.choices?.let { choices -> putJsonArray("enum") { choices.forEach { add(it) } } }
                    }
                    is Field.Items<*, *> -> {
                        put("type", "array")
                        putJsonObject("items") {
                            when (field) {
                                is Field.Labels<*> -> {
                                    put("type", "string")
                                    field.choices?.let { choices -> putJsonArray("enum") { choices.forEach { add(it) } } }
                                }
                                is Field.Counts<*> -> put("type", "integer")
                                is Field.Times<*> -> {
                                    put("type", "string")
                                    put("pattern", """^(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9](?:[.][0-9]{1,9})?)?$""")
                                }
                            }
                        }
                        if (field.max < Int.MAX_VALUE) put("maxItems", field.max)
                    }
                    is Field.Dictionary -> {
                        put("type", "object")
                        field.keys?.let { keys ->
                            putJsonObject("propertyNames") {
                                put("type", "string")
                                putJsonArray("enum") { keys.forEach { add(it) } }
                            }
                        }
                        putJsonObject("additionalProperties") { put("type", "string") }
                        if (field.max < Int.MAX_VALUE) put("maxProperties", field.max)
                    }
                    is Field.Date -> {
                        put("type", "string")
                        put("format", "date")
                    }
                    is Field.Flag -> put("type", "boolean")
                    is Field.Count -> {
                        put("type", "integer")
                        field.min?.let { put("minimum", it) }
                        field.max?.let { put("maximum", it) }
                    }
                    is Field.Number -> {
                        put("type", "number")
                        field.min?.let { put("minimum", it) }
                        field.max?.let { put("maximum", it) }
                    }
                    is Field.Embedded<*, *> -> {
                        val child = input?.getElementDescriptor(input.getElementIndex(field.name))
                        putAll(recordSchema(field.child, child, request, wire))
                    }
                }
            }
            putJsonObject(field.name) {
                put("x-maryk-index", field.index.toInt())
                val allowNull = input?.let { it.getElementDescriptor(it.getElementIndex(field.name)).isNullable } ?: !field.required
                putAll(if (allowNull) nullable(shape) else shape)
            }
        }
    }
    putJsonArray("required") {
        if (!request) for (i in parentFields) add(requireNotNull(input).getElementName(i))
        for (field in model.fields) {
            if (field is PresenceField<*>) continue
            if (!request || input == null || !input.isElementOptional(input.getElementIndex(field.name))) add(field.name)
        }
    }
}

fun schemaTypeScript(s: JsonObject): String {
    s["const"]?.let { return it.toString() }
    s["enum"]?.let { return it.jsonArray.joinToString(" | ") }
    (s["anyOf"] ?: s["oneOf"])?.let { return it.jsonArray.joinToString(" | ") { part -> schemaTypeScript(part.jsonObject) } }
    return when (val type = s["type"]?.jsonPrimitive?.content ?: return "unknown") {
        "array" -> "ReadonlyArray<" + (s["items"]?.jsonObject?.let(::schemaTypeScript) ?: "unknown") + ">"
        "integer" -> "number"
        "object" -> {
            if (s["additionalProperties"] is JsonObject) {
                val keys = s["propertyNames"]?.jsonObject?.let(::schemaTypeScript)
                val item = schemaTypeScript(s.getValue("additionalProperties").jsonObject)
                return if (keys == null) "Readonly<Record<string, $item>>" else "Readonly<Partial<Record<$keys, $item>>>"
            }
            if ("properties" !in s) return "Readonly<Record<string, unknown>>"
            val required = s.getValue("required").jsonArray
            s.getValue("properties").jsonObject.entries.joinToString("; ", "{ ", " }") { (k, v) ->
                val key = JsonPrimitive(k)
                key.toString() + (if (key in required) ": " else "?: ") + schemaTypeScript(v.jsonObject)
            }
        }
        else -> type
    }
}
