package io.maryk.cli

import kotlinx.coroutines.runBlocking
import maryk.core.definitions.Definitions
import maryk.core.query.createRequestContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.core.yaml.MarykYamlReader
import maryk.core.yaml.marykYamlDocumentBody
import maryk.core.yaml.splitMarykYamlDocuments
import maryk.file.File
import maryk.json.ExceptionWhileReadingJson
import maryk.json.InvalidJsonContent
import maryk.json.IsJsonLikeReader
import maryk.json.JsonToken
import maryk.json.JsonReader
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.ModelBoundProtoKind
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.migration.matchesDataExportSchemaIdentity
import maryk.datastore.shared.readModelBoundProtoHeader

internal data class LoadedRecordValues(
    val values: Values<IsRootDataModel>,
    val meta: ValuesWithMetaData<IsRootDataModel>? = null,
)

internal sealed class ParsedRecordValues {
    data class Single(val values: Values<IsRootDataModel>) : ParsedRecordValues()
    data class Multi(val values: List<Values<IsRootDataModel>>) : ParsedRecordValues()
}

internal inline fun <T> parseStructuredInput(read: () -> T): T = try {
    read()
} catch (error: InvalidJsonContent) {
    throw IllegalArgumentException(error.toString(), error)
} catch (error: ExceptionWhileReadingJson) {
    throw IllegalArgumentException("Unexpected end of input.", error)
}

internal fun readRecordValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
    useMeta: Boolean,
    legacyProtoSchemaPath: String? = null,
    rejectNullJsonFields: Boolean = false,
): LoadedRecordValues = parseStructuredInput {
    val context = dataModel.createRecordInputContext().also { it.rejectNullJsonFields = rejectNullJsonFields }
    if (useMeta) {
        readRecordMetaValues(dataModel, path, format, legacyProtoSchemaPath, context)
    } else {
        LoadedRecordValues(readRecordDataValues(dataModel, path, format, legacyProtoSchemaPath, context))
    }
}

internal fun readRecordValuesInput(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
    legacyProtoSchemaPath: String? = null,
): ParsedRecordValues = parseStructuredInput {
    @Suppress("UNCHECKED_CAST")
    val serializer = dataModel.Serializer as IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext
    >
    val context = dataModel.createRecordInputContext()

    when (format) {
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
        SaveFormat.PROTO -> ParsedRecordValues.Single(readRecordDataValues(dataModel, path, format, legacyProtoSchemaPath, context))
        SaveFormat.KOTLIN -> throw IllegalArgumentException("Kotlin input is not supported.")
    }
}

private fun readRecordDataValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
    legacyProtoSchemaPath: String?,
    context: RequestContext,
): Values<IsRootDataModel> {
    @Suppress("UNCHECKED_CAST")
    val serializer = dataModel.Serializer as IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext
    >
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
            val bytes = readBoundRecordProto(dataModel, path, ModelBoundProtoKind.SingleRecordValues, legacyProtoSchemaPath)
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

internal fun singleYamlDocumentReader(content: String, label: String): IsJsonLikeReader {
    val documents = splitMarykYamlDocuments(content).toList()
    if (documents.size != 1) {
        throw IllegalArgumentException("Expected one YAML $label document, found ${documents.size}.")
    }
    val document = documents.single()
    return MarykYamlReader(marykYamlDocumentBody(document))
}

private fun readRecordMetaValues(
    dataModel: IsRootDataModel,
    path: String,
    format: SaveFormat,
    legacyProtoSchemaPath: String?,
    requestContext: RequestContext,
): LoadedRecordValues {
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
            val bytes = readBoundRecordProto(dataModel, path, ModelBoundProtoKind.SingleRecord, legacyProtoSchemaPath)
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

private fun readBoundRecordProto(
    model: IsRootDataModel,
    path: String,
    kind: ModelBoundProtoKind,
    legacyProtoSchemaPath: String?,
): ByteArray {
    val bytes = readBytesInput(path)
    val header = bytes.readModelBoundProtoHeader()
    val sourceIdentity = if (header != null) {
        require(header.kind == kind) { "Protobuf export metadata mode does not match the command. Check --meta." }
        header.schemaIdentity
    } else {
        val sourcePath = requireNotNull(legacyProtoSchemaPath) {
            "Legacy Protobuf input has no source schema identity. Provide --legacy-proto-schema with the original YAML model definitions."
        }
        require(sourcePath != "-") { "The original Protobuf schema must be a YAML file." }
        val reader = singleYamlDocumentReader(readTextInput(sourcePath), "model definitions")
        val definitions = Definitions.Serializer.readJson(reader, DefinitionsConversionContext(DefinitionsContext()))
            .also { ensureJsonInputEnded(reader) }.toDataObject()
        val source = definitions.definitions.filterIsInstance<IsRootDataModel>().singleOrNull { it.Meta.name == model.Meta.name }
            ?: throw IllegalArgumentException("The legacy Protobuf schema does not define ${model.Meta.name} exactly once.")
        runBlocking { migrationTargetIdentity(source) }
    }
    require(runBlocking { matchesDataExportSchemaIdentity(model, sourceIdentity) }) {
        "Maryk Protobuf source schema does not match ${model.Meta.name}."
    }
    return if (header == null) bytes else bytes.copyOfRange(header.payloadOffset, bytes.size)
}

internal fun readBytesInput(path: String, maxBytes: Int = MAX_STDIN_BYTES): ByteArray {
    return if (path == "-") {
        readStdinBytes(maxBytes)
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
