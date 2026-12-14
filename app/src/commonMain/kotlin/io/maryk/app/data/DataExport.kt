package io.maryk.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.exceptions.RequestException
import maryk.datastore.shared.migration.hasLegacyIncrementingMapStorage
import maryk.core.models.IsRootDataModel
import maryk.core.models.asValues
import maryk.core.models.graph
import maryk.core.properties.types.Key
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.get
import maryk.core.protobuf.WriteCache
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RecordInventoryCapture
import maryk.datastore.shared.DEFAULT_HISTORY_VERSIONS_PER_RECORD
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.readCompleteRecordHistoryWithinByteLimit
import maryk.datastore.shared.verifyBackupHistoryAtCutoff
import maryk.datastore.shared.withVerifiedRecordInventory
import maryk.datastore.shared.readVerifiedExportRecord
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.datastore.shared.transactionCapabilities
import maryk.file.File
import maryk.file.publishManagedRevisionStreaming
import maryk.file.resolveFilePath
import maryk.json.JsonWriter
import maryk.core.query.pairs.ReferenceValuePair
import maryk.yaml.YamlWriter
import kotlin.uuid.Uuid

enum class DataExportFormat(
    val label: String,
    val extension: String,
) {
    JSON("JSON", "json"),
    YAML("YAML", "yaml"),
    PROTO("Proto", "proto"),
}

internal fun DataExportFormat.extensionsForImport(): List<String> = when (this) {
    DataExportFormat.JSON -> listOf("json")
    DataExportFormat.YAML -> listOf("yaml", "yml")
    DataExportFormat.PROTO -> listOf("proto")
}

private fun requirePortableHistoryForAllocations(model: IsRootDataModel) {
    if (model.hasLegacyIncrementingMapStorage()) {
        throw RequestException("Use portable history backup to preserve incrementing-map allocation history for ${model.Meta.name}")
    }
}

private suspend fun IsDataStore.captureExportReadVersion(): ULong {
    val boundary = captureSnapshotVersion()
    if (boundary == 0uL) throw RequestException("The export snapshot has no inclusive read version")
    return boundary - 1uL
}

private suspend fun IsDataStore.resolveExportReadVersion(
    requestedVersion: ULong?,
    includeVersionHistory: Boolean,
): ULong? {
    if (requestedVersion != null) return requestedVersion
    if (includeVersionHistory || keepAllVersions && (supportsSnapshotVersion || transactionCapabilities == null)) {
        return captureExportReadVersion()
    }
    return null
}

internal suspend fun exportRowDataToFolder(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    keyText: String,
    format: DataExportFormat,
    folder: String,
    includeVersionHistory: Boolean = false,
    toVersion: ULong? = null,
) {
    if (includeVersionHistory) {
        requirePortableHistoryForAllocations(model)
        val snapshotVersion = toVersion ?: dataStore.captureExportReadVersion()
        val requestContext = buildRequestContext(model)
        val bytes = dataStore.readVerifiedExportRecord {
            val change = loadFullChangesForKey(dataStore, model, key, snapshotVersion)
                ?: throw RequestException("No history found for the requested ${model.Meta.name} record")
            when (format) {
                DataExportFormat.JSON -> serializeVersionedToJson(change, requestContext).encodeToByteArray(throwOnInvalidSequence = true)
                DataExportFormat.YAML -> serializeVersionedToYaml(change, requestContext).encodeToByteArray(throwOnInvalidSequence = true)
                DataExportFormat.PROTO -> protoDataHeader(model, DataImportScope.SINGLE, true) +
                    serializeVersionedToProto(change, requestContext)
            }
        }
        val fileName = rowDataExportFileName(model, keyText, format, true)
        exportToTemporaryPath(folder, fileName) { temporaryPath ->
            File.writeBytes(temporaryPath, bytes)
        }
    } else {
        val response = dataStore.execute(
            model.get(key, toVersion = toVersion, filterSoftDeleted = false)
        )
        val record = response.values.singleOrNull()
            ?: throw RequestException("Expected one ${model.Meta.name} record for export")
        if (response.dataModel != model || record.key != key) {
            throw RequestException("Export response did not match the requested ${model.Meta.name} record")
        }
        val fileName = rowDataExportFileName(model, keyText, format, false)
        val requestContext = buildRequestContext(model)
        exportToTemporaryPath(folder, fileName) { temporaryPath ->
            when (format) {
                DataExportFormat.JSON -> File.writeText(temporaryPath, serializeRecordToJson(record, requestContext))
                DataExportFormat.YAML -> File.writeText(temporaryPath, serializeRecordToYaml(record, requestContext))
                DataExportFormat.PROTO -> File.writeBytes(temporaryPath,
                    protoDataHeader(model, DataImportScope.SINGLE, false) + serializeRecordToProto(record, requestContext))
            }
        }
    }
}

internal suspend fun exportModelDataToFolder(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    folder: String,
    includeVersionHistory: Boolean = false,
    snapshotVersion: ULong? = null,
) {
    val readVersion = dataStore.resolveExportReadVersion(snapshotVersion, includeVersionHistory)
    val fileName = dataExportFileName(model, format, includeVersionHistory)
    exportToTemporaryPath(folder, fileName) { temporaryPath ->
        dataStore.withVerifiedRecordInventory {
            if (readVersion == null && dataStore.keepAllVersions) requireTransactionRevision()
            writeModelData(dataStore, model, format, temporaryPath, includeVersionHistory, readVersion)
        }
    }
}

internal suspend fun exportAllDataToManagedRevision(
    dataStore: IsDataStore,
    models: Iterable<IsRootDataModel>,
    format: DataExportFormat,
    folder: String,
    includeVersionHistory: Boolean = false,
    snapshotVersion: ULong? = null,
) {
    val exportModels = models.toList()
    val fileNames = dataExportFileNames(exportModels.map { it.Meta.name }, format, includeVersionHistory)
    val readVersion = if (exportModels.isEmpty()) snapshotVersion
    else dataStore.resolveExportReadVersion(snapshotVersion, includeVersionHistory)
    val publicationContext = currentCoroutineContext()
    publishManagedRevisionStreaming(folder, beforePublish = { publicationContext.ensureActive() }) {
        val staging = this
        dataStore.withVerifiedRecordInventory {
            if (exportModels.isNotEmpty() && readVersion == null && dataStore.keepAllVersions) requireTransactionRevision()
            for (model in exportModels) {
                val fileName = fileNames.getValue(model.Meta.name)
                writeModelData(dataStore, model, format, staging.path(fileName), includeVersionHistory, readVersion)
            }
        }
    }
}

private fun serializeRecordToJson(
    record: ValuesWithMetaData<IsRootDataModel>,
    requestContext: RequestContext,
): String {
    val metaValues = ValuesWithMetaData.asValues(record, requestContext)
    return buildString {
        val writer = JsonWriter(pretty = true) { append(it) }
        ValuesWithMetaData.Serializer.writeJson(metaValues, writer, requestContext)
    }
}

private fun serializeRecordToYaml(
    record: ValuesWithMetaData<IsRootDataModel>,
    requestContext: RequestContext,
): String {
    val metaValues = ValuesWithMetaData.asValues(record, requestContext)
    return buildString {
        val writer = YamlWriter { append(it) }
        ValuesWithMetaData.Serializer.writeJson(metaValues, writer, requestContext)
    }
}

private fun serializeRecordToProto(
    record: ValuesWithMetaData<IsRootDataModel>,
    requestContext: RequestContext,
): ByteArray {
    val metaValues = ValuesWithMetaData.asValues(record, requestContext)
    val cache = WriteCache()
    val length = ValuesWithMetaData.Serializer.calculateProtoBufLength(metaValues, cache, requestContext)
    val bytes = ByteArray(length)
    var index = 0
    ValuesWithMetaData.Serializer.writeProtoBuf(metaValues, cache, { byte ->
        bytes[index++] = byte
    }, requestContext)
    check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
    return bytes
}

internal fun rowDataExportFileName(
    model: IsRootDataModel,
    keyText: String,
    format: DataExportFormat,
    includeVersionHistory: Boolean,
): String {
    val safeModel = dataExportModelPart(model.Meta.name)
    val extra = if (includeVersionHistory) ".versions" else ""
    // Reserve model and history markers. Base64 keys are case-sensitive, unlike some filesystems.
    val keySuffix = when {
        keyText == "data" || keyText == "versions" -> "~row"
        keyText.any { it in 'A'..'Z' } -> "~${keyText.fileNameHash()}"
        else -> ""
    }
    val keyLengthLimit = minOf(MAX_FILE_PART_LENGTH, 255 - safeModel.length - extra.length - format.extension.length - 2)
    val safeKey = sanitizeFilePart(keyText, keyLengthLimit - keySuffix.length) + keySuffix
    return "$safeModel.$safeKey$extra.${format.extension}"
}

// The same model must get the same path even when exported from a different catalog.
// The separator is unavailable to sanitized source names.
internal fun dataExportModelPart(name: String): String =
    "${sanitizeFilePart(name, MAX_FILE_PART_LENGTH - 17)}~${name.fileNameHash()}"

internal fun rowExportModelFileParts(modelNames: Iterable<String>): Map<String, String> =
    modelNames.associateWith(::dataExportModelPart)

private fun buildModelFileName(
    modelName: String,
    format: DataExportFormat,
    suffix: String? = null,
): String {
    val safeModel = dataExportModelPart(modelName)
    val extra = suffix?.let { ".$it" }.orEmpty()
    return "$safeModel.data$extra.${format.extension}"
}

internal fun dataExportFileName(
    model: IsRootDataModel,
    format: DataExportFormat,
    includeVersionHistory: Boolean,
): String = buildModelFileName(model.Meta.name, format, if (includeVersionHistory) "versions" else null)

internal fun dataExportFileNames(
    modelNames: Iterable<String>,
    format: DataExportFormat,
    includeVersionHistory: Boolean = false,
): Map<String, String> = modelNames.associateWith { modelName ->
    buildModelFileName(modelName, format, if (includeVersionHistory) "versions" else null)
}

private suspend fun RecordInventoryCapture.writeModelData(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    path: String,
    includeVersionHistory: Boolean,
    readVersion: ULong?,
) {
    if (includeVersionHistory) {
        requirePortableHistoryForAllocations(model)
        if (readVersion != null && dataStore.keepAllVersions) verifyHistoryCoverage(model, readVersion)
    }
    val selection = if (includeVersionHistory) model.graph { emptyList() } else null
    val requestContext = buildRequestContext(model)
    writeBufferedFile(path) { appendToFile ->
        var size = 0L
        fun append(bytes: ByteArray) {
            size += bytes.size
            requireImportableExportSize(size)
            appendToFile(bytes)
        }
        var hasAny = false
        if (format == DataExportFormat.JSON) append("[\n".encodeToByteArray())
        if (format == DataExportFormat.PROTO) append(protoDataHeader(model, DataImportScope.MULTIPLE, includeVersionHistory))

        val batchSize = if (includeVersionHistory) 250u else 16u
        scanWithEvidence(model, readVersion, batchSize = batchSize, filterSoftDeleted = !includeVersionHistory, select = selection,
            materialize = { record ->
                val change = if (includeVersionHistory) {
                    val history = loadFullChangesForKey(dataStore, model, record.key, readVersion)
                        ?: throw RequestException("Discovered export record is missing its history")
                    if (history.changes.firstOrNull()?.version != record.firstVersion) {
                        throw RequestException("Export record creation version differs from the scanned record")
                    }
                    history
                } else null

                when (format) {
                    DataExportFormat.JSON -> {
                        val json = if (change == null) serializeRecordToJson(record, requestContext)
                            else serializeVersionedToJson(change, requestContext)
                        json.encodeToByteArray(throwOnInvalidSequence = true)
                    }
                    DataExportFormat.YAML -> {
                        val yaml = if (change == null) serializeRecordToYaml(record, requestContext)
                            else serializeVersionedToYaml(change, requestContext)
                        yaml.encodeToByteArray(throwOnInvalidSequence = true)
                    }
                    DataExportFormat.PROTO -> {
                        if (change == null) serializeRecordToProto(record, requestContext)
                            else serializeVersionedToProto(change, requestContext)
                    }
                }
            },
            encodeEvidence = { it },
            consumeRecord = { bytes ->
                when (format) {
                    DataExportFormat.JSON -> if (hasAny) append(",\n".encodeToByteArray())
                    DataExportFormat.YAML -> append((if (hasAny) "\n---\n" else "---\n").encodeToByteArray())
                    DataExportFormat.PROTO -> append(bytes.size.toVarBytes())
                }
                append(bytes)
                hasAny = true
            },
        )

        when (format) {
            DataExportFormat.JSON -> append("\n]\n".encodeToByteArray())
            DataExportFormat.YAML -> append((if (hasAny) "\n" else "[]\n").encodeToByteArray())
            DataExportFormat.PROTO -> append(byteArrayOf(0))
        }
    }
}

private suspend fun exportToTemporaryPath(
    folder: String,
    fileName: String,
    write: suspend (temporaryPath: String) -> Unit,
) {
    val path = resolveFilePath(folder, fileName)
    val temporaryPath = resolveFilePath(folder, ".maryk-${Uuid.random()}.tmp")
    try {
        write(temporaryPath)
        requireImportableExportSize(checkNotNull(File.size(temporaryPath)))
        check(File.syncFile(temporaryPath)) { "Could not sync temporary export: $temporaryPath" }
        currentCoroutineContext().ensureActive()
        File.moveReplace(temporaryPath, path)
        File.syncParentDirectory(path)
    } finally {
        File.delete(temporaryPath)
    }
}

private fun requireImportableExportSize(size: Long) {
    require(size <= MAX_IMPORT_FILE_BYTES) {
        "Data export exceeds the import limit of $MAX_IMPORT_FILE_BYTES bytes."
    }
}

private suspend fun loadFullChangesForKey(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong? = null,
): DataObjectVersionedChange<IsRootDataModel>? {
    val complete = loadCompleteChangesForKey(dataStore, model, key, toVersion) ?: return null
    val verified = dataStore.verifyBackupHistoryAtCutoff(model, complete, toVersion)
    return verified.copy(
        changes = verified.changes.mapNotNull(::sanitizeVersionedChanges),
    )
}

internal suspend fun loadCompleteChangesForKey(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong? = null,
    maxHistoryVersions: UInt = DEFAULT_HISTORY_VERSIONS_PER_RECORD,
    maxHistoryBytes: Int = MAX_IMPORT_FILE_BYTES.toInt(),
): DataObjectVersionedChange<IsRootDataModel>? =
    dataStore.readCompleteRecordHistoryWithinByteLimit(model, key, maxHistoryBytes, toVersion, maxHistoryVersions,
        allowSingleVersionFallback = true)

private fun sanitizeVersionedChanges(versionedChanges: VersionedChanges): VersionedChanges? {
    if (versionedChanges.changes.isEmpty()) return versionedChanges
    val sanitized = versionedChanges.changes.mapNotNull(::sanitizeChange)
    if (sanitized.isEmpty()) return null
    return VersionedChanges(versionedChanges.version, sanitized)
}

private fun sanitizeChange(change: IsChange): IsChange? {
    return when (change) {
        is Change -> {
            val filtered = change.referenceValuePairs.filterNot { pair ->
                pair is ReferenceValuePair<*> && pair.value == Unit
            }
            if (filtered.isEmpty()) null else Change(*filtered.toTypedArray())
        }
        else -> change
    }
}

private fun serializeVersionedToJson(
    change: DataObjectVersionedChange<IsRootDataModel>,
    requestContext: RequestContext,
): String {
    val values = DataObjectVersionedChange.asValues(change, requestContext)
    return buildString {
        val writer = JsonWriter(pretty = true) { append(it) }
        DataObjectVersionedChange.Serializer.writeJson(values, writer, requestContext)
    }
}

private fun serializeVersionedToYaml(
    change: DataObjectVersionedChange<IsRootDataModel>,
    requestContext: RequestContext,
): String {
    val values = DataObjectVersionedChange.asValues(change, requestContext)
    return buildString {
        val writer = YamlWriter { append(it) }
        DataObjectVersionedChange.Serializer.writeJson(values, writer, requestContext)
    }
}

private fun serializeVersionedToProto(
    change: DataObjectVersionedChange<IsRootDataModel>,
    requestContext: RequestContext,
): ByteArray {
    val values = DataObjectVersionedChange.asValues(change, requestContext)
    val cache = WriteCache()
    val length = DataObjectVersionedChange.Serializer.calculateProtoBufLength(values, cache, requestContext)
    val bytes = ByteArray(length)
    var index = 0
    DataObjectVersionedChange.Serializer.writeProtoBuf(values, cache, { byte ->
        bytes[index++] = byte
    }, requestContext)
    check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
    return bytes
}

private const val MAX_FILE_PART_LENGTH = 120

private val windowsReservedFileNames = setOf(
    "CON",
    "PRN",
    "AUX",
    "NUL",
    "COM1",
    "COM2",
    "COM3",
    "COM4",
    "COM5",
    "COM6",
    "COM7",
    "COM8",
    "COM9",
    "LPT1",
    "LPT2",
    "LPT3",
    "LPT4",
    "LPT5",
    "LPT6",
    "LPT7",
    "LPT8",
    "LPT9",
)

internal fun sanitizeFilePart(value: String, maxLength: Int = MAX_FILE_PART_LENGTH): String {
    val encoded = buildString {
        value.trim().forEach { char ->
            append(if (char.isAsciiFileNameCharacter()) char.toString() else "_${char.code.toString(16)}_")
        }
    }
    val normalized = encoded
        .trim('.')
        .ifBlank { "data" }

    val reservedSafe = if (normalized.substringBefore('.').uppercase() in windowsReservedFileNames) {
        "_$normalized"
    } else {
        normalized
    }

    val disambiguated = if (value.isNotEmpty() && reservedSafe != value) {
        "$reservedSafe-${value.fileNameHash()}"
    } else {
        reservedSafe
    }

    return disambiguated
        .take(maxLength - if (disambiguated.length > maxLength) 17 else 0)
        .trimEnd('.')
        .ifBlank { "data" }
        .let { shortened ->
            if (disambiguated.length > maxLength) "$shortened-${value.fileNameHash()}" else shortened
        }
}

private fun Char.isAsciiFileNameCharacter(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '.' || this == '_' || this == '-'

internal fun String.fileNameHash(): String {
    var hash = 0xcbf29ce484222325uL
    forEach { char ->
        hash = (hash xor char.code.toULong()) * 0x100000001b3uL
    }
    return hash.toString(16)
}

internal fun portableFileNames(
    names: Iterable<String>,
    fileNameFor: (String) -> String,
): Map<String, String> {
    val baseNames = names.associateWith(fileNameFor)
    val collisions = baseNames.values.groupingBy { it.lowercase() }.eachCount()
    if (collisions.size == baseNames.size) return baseNames

    val occupied = collisions.keys.toMutableSet()
    val disambiguated = mutableMapOf<String, String>()
    for (name in baseNames.keys.sorted()) {
        val fileName = baseNames.getValue(name)
        if (collisions.getValue(fileName.lowercase()) == 1) continue
        val extensionIndex = fileName.lastIndexOf('.')
        val extension = fileName.substring(extensionIndex)
        val stem = "${fileName.substring(0, extensionIndex)}-${name.fileNameHash()}"
        var candidate = "$stem$extension"
        var attempt = 1
        while (!occupied.add(candidate.lowercase())) candidate = "$stem-${attempt++}$extension"
        disambiguated[name] = candidate
    }
    return baseNames + disambiguated
}
