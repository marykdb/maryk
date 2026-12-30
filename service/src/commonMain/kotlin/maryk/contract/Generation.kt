@file:OptIn(ExperimentalSerializationApi::class)

package maryk.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.*

/** Wire envelopes use serializers. Requests may omit constructor defaults, responses include them. */
private class Schema(private val dataset: Dataset<*, *>, private val request: Boolean) {
    fun schema(d: SerialDescriptor): JsonObject {
        if (d.isNullable) return buildJsonObject {
            putJsonArray("anyOf") {
                add(schema(d.nonNullOriginal))
                add(buildJsonObject { put("type", "null") })
            }
        }
        if (d.isInline) return schema(d.getElementDescriptor(0))
        val model = when (d) {
            dataset.type.descriptor -> dataset.mapping.model
            dataset.summary.descriptor -> dataset.result.model
            else -> null
        }
        if (model != null) return recordSchema(model, d, request, ::schema)
        return buildJsonObject {
            when (d.kind) {
                PolymorphicKind.SEALED -> {
                    val variants = d.getElementDescriptor(1)
                    putJsonArray("oneOf") {
                        for (i in 0 until variants.elementsCount) add(objectSchema(variants.getElementDescriptor(i), true))
                    }
                }
                StructureKind.CLASS, StructureKind.OBJECT -> for ((key, value) in objectSchema(d, false)) put(key, value)
                StructureKind.LIST -> {
                    put("type", "array")
                    put("items", schema(d.getElementDescriptor(0)))
                }
                PrimitiveKind.STRING -> put("type", "string")
                PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> put("type", "integer")
                PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> put("type", "number")
                SerialKind.ENUM -> {
                    put("type", "string")
                    putJsonArray("enum") { for (name in d.elementNames) add(name) }
                }
                StructureKind.MAP -> {
                    put("type", "object")
                    put("additionalProperties", schema(d.getElementDescriptor(1)))
                    if (d.getElementDescriptor(0).kind == SerialKind.ENUM) put("propertyNames", schema(d.getElementDescriptor(0)))
                }
                PrimitiveKind.BOOLEAN -> put("type", "boolean")
                else -> error("Unsupported contract type ${d.serialName}")
            }
        }
    }

    private fun objectSchema(d: SerialDescriptor, tagged: Boolean) = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            if (tagged) putJsonObject("type") { put("const", d.serialName) }
            for (i in 0 until d.elementsCount) put(d.getElementName(i), schema(d.getElementDescriptor(i)))
        }
        putJsonArray("required") {
            if (tagged) add("type")
            for (i in 0 until d.elementsCount) if (!request || !d.isElementOptional(i)) add(d.getElementName(i))
        }
    }
}

private class Operation(val dataset: Dataset<*, *>, val call: Call<*, *>) {
    val input = Schema(dataset, true).schema(call.input.descriptor)
    val output = Schema(dataset, false).schema(call.output.descriptor)
}

private fun operations(catalog: List<Dataset<*, *>>) =
    catalog.flatMap { dataset -> dataset.routes.all.map { Operation(dataset, it) } }

fun generateClient(catalog: List<Dataset<*, *>>) = buildString {
    appendLine("export type Post = (path: string, input: unknown) => Promise<unknown>")
    appendLine("export function client(post: Post) { return {")
    for (operation in operations(catalog)) {
        val call = operation.call
        val input = schemaTypeScript(operation.input)
        val output = schemaTypeScript(operation.output)
        appendLine("  '${call.path}': (input: $input) => post('/api/${call.path}', input) as Promise<$output>,")
    }
    appendLine("} }")
}

private fun content(shape: JsonObject) = buildJsonObject {
    putJsonObject("application/json") { put("schema", shape) }
}

fun generateOpenApi(catalog: List<Dataset<*, *>>) = buildJsonObject {
    put("openapi", "3.1.0")
    putJsonObject("info") { put("title", "Maryk service"); put("version", "1.5") }
    putJsonObject("components") {
        putJsonObject("securitySchemes") {
            putJsonObject("session") { put("type", "http"); put("scheme", "bearer") }
        }
    }
    putJsonArray("security") { add(buildJsonObject { put("session", JsonArray(emptyList())) }) }
    putJsonObject("paths") {
        for (operation in operations(catalog)) putJsonObject("/api/" + operation.call.path) {
            val call = operation.call
            putJsonObject("post") {
                put("operationId", call.path.replace("/", "_"))
                put("x-access", call.access.name)
                put("x-maryk-dataset", operation.dataset.id.toInt())
                putJsonObject("requestBody") {
                    put("required", true)
                    put("content", content(operation.input))
                }
                putJsonObject("responses") {
                    putJsonObject("200") {
                        put("description", "Result")
                        put("content", content(operation.output))
                    }
                    for (code in listOf("400", "403", "413", "503")) putJsonObject(code) { put("description", "Request failed") }
                }
            }
        }
    }
}.toString()
