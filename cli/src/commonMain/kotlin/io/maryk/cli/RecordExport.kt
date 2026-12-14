package io.maryk.cli

import kotlinx.coroutines.runBlocking
import maryk.core.query.createRequestContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.asValues
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.protobuf.WriteCache
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.ObjectValues
import maryk.core.values.Values
import maryk.datastore.shared.ModelBoundProtoKind
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.modelBoundProtoHeader
import maryk.yaml.YamlWriter

internal class RecordExport(
    private val dataModel: IsRootDataModel,
    private val record: ValuesWithMetaData<IsRootDataModel>,
) {
    private val values = record.values
    @Suppress("UNCHECKED_CAST")
    private val serializer =
        dataModel.Serializer as IsDataModelSerializer<Values<IsRootDataModel>, IsRootDataModel, IsPropertyContext>

    private val schemaIdentity by lazy { runBlocking { migrationTargetIdentity(dataModel) } }
    private val requestContext by lazy { dataModel.createRequestContext() }
    private val metaValues by lazy { ValuesWithMetaData.asValues(record, requestContext) }

    fun saveContext(keyToken: String) = SaveContext(
        key = keyToken,
        dataYaml = yaml(metadata = false),
        dataJson = json(metadata = false),
        dataProto = proto(metadata = false),
        metaYaml = yaml(metadata = true),
        metaJson = json(metadata = true),
        metaProto = proto(metadata = true),
    )

    fun displayLines(
        keyToken: String,
        toVersion: ULong? = null,
        preview: Boolean = false,
        yaml: String? = null,
    ): List<String> {
        val terminalYaml = if (yaml == null) {
            renderTerminalYaml(preview) { write -> writeYaml(metadata = false, write) }
        } else {
            renderTerminalYaml(yaml, preview)
        }

        return buildList {
            add("Model: ${dataModel.Meta.name}")
            add("Key: $keyToken")
            if (toVersion != null) add("As of version: $toVersion (read-only)")
            add("First version: ${record.firstVersion}")
            add("Last version: ${record.lastVersion}")
            add("Deleted: ${record.isDeleted}")
            add("Lines: ${terminalYaml.lines.size}")
            if (terminalYaml.shortened) add("Long lines are shortened here. Use `save` for the complete record.")
            add("----- Data -----")
            addAll(terminalYaml.lines)
            add("----- End of record: ${dataModel.Meta.name} $keyToken -----")
        }
    }

    fun yaml(metadata: Boolean): String = buildString {
        writeYaml(metadata) { append(it) }
    }

    private fun writeYaml(metadata: Boolean, write: (String) -> Unit) {
        val writer = YamlWriter(write)
        if (metadata) {
            ValuesWithMetaData.Serializer.writeJson(metaValues, writer, requestContext)
        } else {
            serializer.writeJson(values, writer)
        }
    }

    private fun json(metadata: Boolean): String = if (metadata) {
        ValuesWithMetaData.Serializer.writeJson(metaValues, requestContext)
    } else {
        serializer.writeJson(values)
    }

    private fun proto(metadata: Boolean): ByteArray = if (metadata) {
        modelBoundProtoHeader(schemaIdentity, ModelBoundProtoKind.SingleRecord) + writeMetaProto(metaValues, requestContext)
    } else {
        modelBoundProtoHeader(schemaIdentity, ModelBoundProtoKind.SingleRecordValues) + writeDataProto(serializer, values)
    }

    fun save(fileStem: String, options: SaveOptions): String {
        val dataContents = serialize(options.format, metadata = false)
        val metaContents = if (options.includeMeta) serialize(options.format, metadata = true) else null
        return writeSavedOutput(options.directory, fileStem, options.format, dataContents, metaContents, options.legacyDirect)
    }

    private fun serialize(format: SaveFormat, metadata: Boolean): ByteArray = when (format) {
        SaveFormat.YAML -> yaml(metadata).encodeToByteArray(throwOnInvalidSequence = true)
        SaveFormat.JSON -> json(metadata).encodeToByteArray(throwOnInvalidSequence = true)
        SaveFormat.PROTO -> proto(metadata)
        SaveFormat.KOTLIN -> error("Kotlin output is not available for a record.")
    }
}

private fun writeDataProto(
    serializer: IsDataModelSerializer<Values<IsRootDataModel>, IsRootDataModel, IsPropertyContext>,
    values: Values<IsRootDataModel>,
): ByteArray {
    val cache = WriteCache()
    val length = serializer.calculateProtoBufLength(values, cache, null)
    val bytes = ByteArray(length)
    var index = 0
    serializer.writeProtoBuf(values, cache, { bytes[index++] = it }, null)
    check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
    return bytes
}

private fun writeMetaProto(
    valuesWithMetaData: ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>,
    context: RequestContext,
): ByteArray {
    val cache = WriteCache()
    val length = ValuesWithMetaData.Serializer.calculateProtoBufLength(valuesWithMetaData, cache, context)
    val bytes = ByteArray(length)
    var index = 0
    ValuesWithMetaData.Serializer.writeProtoBuf(valuesWithMetaData, cache, { bytes[index++] = it }, context)
    check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
    return bytes
}
