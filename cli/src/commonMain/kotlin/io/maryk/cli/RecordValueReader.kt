package io.maryk.cli

import maryk.core.query.createRequestContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.core.yaml.MarykYamlReader
import maryk.file.File
import maryk.json.IsJsonLikeReader
import maryk.json.JsonToken
import maryk.json.JsonReader
import maryk.datastore.shared.rethrowIfFatal

internal data class LoadedRecordValues(
    val values: Values<IsRootDataModel>,
    val meta: ValuesWithMetaData<IsRootDataModel>? = null,
)

internal sealed class ParsedRecordValues {
    data class Single(val values: Values<IsRootDataModel>) : ParsedRecordValues()
    data class Multi(val values: List<Values<IsRootDataModel>>) : ParsedRecordValues()
}

internal fun readRecordValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
    useMeta: Boolean,
): LoadedRecordValues {
    return if (useMeta) {
        readRecordMetaValues(dataModel, path, format)
    } else {
        LoadedRecordValues(readRecordDataValues(dataModel, path, format))
    }
}

internal fun readRecordValuesInput(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
): ParsedRecordValues {
    @Suppress("UNCHECKED_CAST")
    val serializer = dataModel.Serializer as IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext
    >
    val context = dataModel.createRecordInputContext()

    return when (format) {
        SaveFormat.YAML -> {
            val content = readTextInput(path)
            val reader = singleYamlDocumentReader(content, "record")
            val token = if (reader.currentToken == JsonToken.StartDocument) reader.nextToken() else reader.currentToken
            when (token) {
                is JsonToken.StartArray -> ParsedRecordValues.Multi(readValuesList(reader, serializer, context))
                is JsonToken.StartObject -> ParsedRecordValues.Single(
                    serializer.readJson(reader, context).also { ensureJsonInputEnded(reader) }
                )
                else -> throw IllegalArgumentException("Expected object or list at top level.")
            }
        }
        SaveFormat.JSON -> {
            val content = readTextInput(path)
            val iterator = content.iterator()
            val reader = JsonReader { if (iterator.hasNext()) iterator.nextChar() else null }
            val token = if (reader.currentToken == JsonToken.StartDocument) reader.nextToken() else reader.currentToken
            when (token) {
                is JsonToken.StartArray -> ParsedRecordValues.Multi(readValuesList(reader, serializer, context))
                is JsonToken.StartObject -> ParsedRecordValues.Single(
                    serializer.readJson(reader, context).also { ensureJsonInputEnded(reader) }
                )
                else -> throw IllegalArgumentException("Expected object or list at top level.")
            }
        }
        SaveFormat.PROTO -> ParsedRecordValues.Single(readRecordDataValues(dataModel, path, format))
        SaveFormat.KOTLIN -> throw IllegalArgumentException("Kotlin input is not supported.")
    }
}

private fun readRecordDataValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
): Values<IsRootDataModel> {
    @Suppress("UNCHECKED_CAST")
    val serializer = dataModel.Serializer as IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext
    >
    val context = dataModel.createRecordInputContext()

    return when (format) {
        SaveFormat.YAML -> {
            val content = readTextInput(path)
            val reader = singleYamlDocumentReader(content, "record")
            serializer.readJson(reader, context).also { ensureJsonInputEnded(reader) }
        }
        SaveFormat.JSON -> {
            val content = readTextInput(path)
            val iterator = content.iterator()
            val reader = JsonReader { if (iterator.hasNext()) iterator.nextChar() else null }
            serializer.readJson(reader, context).also { ensureJsonInputEnded(reader) }
        }
        SaveFormat.PROTO -> {
            val bytes = readBytesInput(path)
            readProtoInputPayload(bytes, "record") { reader ->
                serializer.readProtoBuf(bytes.size, reader = reader, context = context)
            }
        }
        SaveFormat.KOTLIN -> throw IllegalArgumentException("Kotlin input is not supported.")
    }
}

private fun readValuesList(
    reader: IsJsonLikeReader,
    serializer: IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext
    >,
    context: RequestContext,
): List<Values<IsRootDataModel>> {
    if (reader.currentToken == JsonToken.StartDocument) {
        reader.nextToken()
    }

    if (reader.currentToken !is JsonToken.StartArray) {
        throw IllegalArgumentException("Expected a list of objects at the top level.")
    }

    val values = mutableListOf<Values<IsRootDataModel>>()
    reader.nextToken()

    while (true) {
        when (val token = reader.currentToken) {
            is JsonToken.EndArray -> {
                ensureJsonInputEnded(reader)
                break
            }
            is JsonToken.StartObject -> {
                values.add(serializer.readJson(reader, context))
                reader.nextToken()
            }
            is JsonToken.StartArray -> {
                throw IllegalArgumentException("Nested lists are not supported.")
            }
            is JsonToken.Value<*> -> {
                throw IllegalArgumentException("Expected object in list, found value.")
            }
            is JsonToken.EndDocument -> throw IllegalArgumentException("Unexpected end of input in list.")
            else -> {
                throw IllegalArgumentException("Expected object or end of list, found ${token::class.simpleName}.")
            }
        }
    }

    return values
}

internal fun ensureJsonInputEnded(reader: IsJsonLikeReader) {
    when (val token = reader.nextToken()) {
        is JsonToken.EndDocument -> Unit
        else -> throw IllegalArgumentException("Unexpected JSON token after input: $token")
    }
}

private fun singleYamlDocumentReader(content: String, label: String): IsJsonLikeReader {
    val documents = yamlDocumentStartMarker.split(content).filterNot(String::isBlank)
    if (documents.size != 1) {
        throw IllegalArgumentException("Expected one YAML $label document, found ${documents.size}.")
    }
    val document = documents.single()
    ensureYamlDocumentTerminatedAtEnd(document)
    return MarykYamlReader(document)
}

private val yamlDocumentStartMarker = Regex("(?m)^---[ \\t]*(?:\\r?\\n|$)")

private fun ensureYamlDocumentTerminatedAtEnd(document: String) {
    val endMarker = yamlDocumentEndMarker.find(document) ?: return
    val trailingContent = document.substring(endMarker.range.last + 1)
        .lineSequence()
        .map(String::trim)
        .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
    if (trailingContent != null) {
        throw IllegalArgumentException("Unexpected YAML content after document end marker.")
    }
}

private val yamlDocumentEndMarker = Regex("(?m)^\\.\\.\\.[ \\t]*(?:#.*)?$")

private fun readRecordMetaValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
): LoadedRecordValues {
    val requestContext = dataModel.createRecordInputContext()

    val metaValues = when (format) {
        SaveFormat.YAML -> {
            val content = readTextInput(path)
            val reader = singleYamlDocumentReader(content, "record metadata")
            ValuesWithMetaData.Serializer.readJson(reader, requestContext).also { ensureJsonInputEnded(reader) }
        }
        SaveFormat.JSON -> {
            val content = readTextInput(path)
            val iterator = content.iterator()
            val reader = JsonReader { if (iterator.hasNext()) iterator.nextChar() else null }
            ValuesWithMetaData.Serializer.readJson(reader, requestContext).also { ensureJsonInputEnded(reader) }
        }
        SaveFormat.PROTO -> {
            val bytes = readBytesInput(path)
            readProtoInputPayload(bytes, "record metadata") { reader ->
                ValuesWithMetaData.Serializer.readProtoBuf(bytes.size, reader = reader, context = requestContext)
            }
        }
        SaveFormat.KOTLIN -> throw IllegalArgumentException("Kotlin input is not supported.")
    }

    val meta = ValuesWithMetaData(metaValues)
    return LoadedRecordValues(meta.values, meta)
}

private fun IsRootDataModel.createRecordInputContext() = createRequestContext().also {
    it.requireKnownJsonFields = true
    it.rejectUnknownProtoBufFields = true
}

private fun readTextInput(path: String): String = readBytesInput(path).decodeToString(throwOnInvalidSequence = true)

internal fun readBytesInput(path: String, maxBytes: Int = MAX_STDIN_BYTES): ByteArray {
    return if (path == "-") {
        readStdinBytes()
    } else {
        val bytes = File.readBytes(path, maxBytes)
        if (bytes != null) {
            bytes
        } else {
            val size = File.size(path) ?: throw IllegalArgumentException("File not found: $path")
            if (size > maxBytes) {
                throw IllegalArgumentException("input file exceeds max size: $size > $maxBytes bytes")
            }
            throw IllegalArgumentException("Could not read input file within max size: $maxBytes bytes")
        }
    }
}

internal inline fun <T> readProtoInputPayload(
    bytes: ByteArray,
    label: String,
    read: (() -> Byte) -> T,
): T {
    var index = 0
    val value = try {
        read {
            if (index >= bytes.size) {
                throw IllegalArgumentException("Invalid proto $label: attempted to read past ${bytes.size} bytes.")
            }
            bytes[index++]
        }
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        throw IllegalArgumentException("Invalid proto $label.", error)
    }
    if (index != bytes.size) {
        throw IllegalArgumentException("Invalid proto $label: consumed $index of ${bytes.size} bytes.")
    }
    return value
}
