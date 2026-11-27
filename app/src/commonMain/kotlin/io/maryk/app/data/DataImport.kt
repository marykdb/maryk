package io.maryk.app.data

import maryk.core.exceptions.RequestException
import maryk.core.query.createRequestContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.emptyValues
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.ListItemReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.references.toListIndex
import maryk.core.properties.types.Key
import maryk.core.properties.types.MutableTypedValue
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.pairs.IsReferenceValueOrNullPair
import maryk.core.query.pairs.ReferenceNullPair
import maryk.core.query.pairs.with
import maryk.core.values.ObjectValues
import maryk.core.values.MutableValueItems
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.restore
import maryk.datastore.shared.rethrowIfFatal
import maryk.file.File
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.json.IsJsonLikeReader
import maryk.core.yaml.MarykYamlReader
import maryk.lib.bytes.decodeUtf8Strict

enum class DataImportScope {
    SINGLE,
    MULTIPLE,
}

internal data class ImportResult(
    val imported: Int,
    val failed: Int,
)

internal class ImportPartialFailure(
    val outcome: ImportResult,
    cause: Throwable,
    val outcomeUncertain: Boolean = false,
) : IllegalStateException(
    "Import stopped after ${outcome.imported} confirmed imports and ${outcome.failed} rejected records." +
        (if (outcomeUncertain) " The last write may have committed." else "") +
        " ${cause.message ?: cause::class.simpleName}",
    cause,
)

internal class ImportSnapshot private constructor(
    private val bytes: ByteArray,
) {
    internal fun bytes(): ByteArray = bytes
    internal fun text(): String = bytes.decodeUtf8Strict()

    internal fun jsonReader(): JsonReader {
        var offset = 0
        var chunk = ""
        var position = 0
        return JsonReader {
            if (position == chunk.length) {
                if (offset == bytes.size) return@JsonReader null
                val boundary = minOf(offset + 16 * 1024, bytes.size)
                var end = boundary
                // Finish a character that straddles the buffer boundary.
                while (end < bytes.size && end < boundary + 3 && (bytes[end].toInt() and 0xc0) == 0x80) end++
                chunk = bytes.decodeUtf8Strict(offset, end)
                offset = end
                position = 0
            }
            chunk[position++]
        }
    }

    companion object {
        fun read(path: String): ImportSnapshot {
            val bytes = File.readBytes(path, MAX_IMPORT_FILE_BYTES.toInt()) ?: run {
                if (File.size(path) != null) {
                    throw IllegalArgumentException("Import file exceeds max size: $MAX_IMPORT_FILE_BYTES bytes")
                }
                throw IllegalArgumentException("File not found: $path")
            }
            return ImportSnapshot(bytes)
        }
    }
}

internal suspend fun importDataFromFile(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    path: String,
): ImportResult = importDataFromSnapshot(dataStore, model, format, scope, ImportSnapshot.read(path))

internal suspend fun importDataFromSnapshot(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    snapshot: ImportSnapshot,
    beforeWrite: () -> Unit = {},
): ImportResult {
    val requestContext = model.createImportRequestContext()
    var imported = 0
    var failed = 0
    var writeUnconfirmed = false
    val records = mutableListOf<Pair<Key<IsRootDataModel>, Values<IsRootDataModel>>>()

    suspend fun importBatch(batch: List<Pair<Key<IsRootDataModel>, Values<IsRootDataModel>>>) {
        beforeWrite()
        writeUnconfirmed = true
        val response = dataStore.execute(model.add(*batch.toTypedArray()))
        check(response.statuses.size == batch.size) { "Import received an incomplete batch response" }
        for (status in response.statuses) {
            when (status) {
                is AddSuccess -> imported++
                is ServerFail -> Unit
                else -> failed++
            }
        }
        val serverFailure = response.statuses.filterIsInstance<ServerFail<*>>().firstOrNull()
        if (serverFailure != null) throw RequestException(serverFailure.reason)
        writeUnconfirmed = false
    }

    suspend fun handleRecord(values: ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) {
        val record = ValuesWithMetaData(values)
        records.add(record.key to record.values)
        if (records.size == IMPORT_BATCH_SIZE) {
            importBatch(records)
            records.clear()
        }
    }

    suspend fun readRecords(
        onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
    ) {
        when (format) {
            DataExportFormat.JSON -> readJsonRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.YAML -> readYamlRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.PROTO -> readProtoRecords(snapshot, requestContext, scope, onRecord)
        }
    }

    readRecords { values ->
        require(!ValuesWithMetaData(values).isDeleted) {
            "Current-row import would reactivate a soft-deleted record. Import its version history to retain its deletion state."
        }
    }
    try {
        readRecords(::handleRecord)
        if (records.isNotEmpty()) importBatch(records)
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        val outcome = ImportResult(imported = imported, failed = failed)
        if (writeUnconfirmed || outcome.imported > 0 || outcome.failed > 0) {
            throw ImportPartialFailure(outcome, e, writeUnconfirmed)
        }
        throw e
    }
    return ImportResult(imported = imported, failed = failed)
}

internal suspend fun importVersionedDataFromFile(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    path: String,
): ImportResult = importVersionedDataFromSnapshot(dataStore, model, format, scope, ImportSnapshot.read(path))

internal suspend fun importVersionedDataFromSnapshot(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    snapshot: ImportSnapshot,
    beforeWrite: () -> Unit = {},
): ImportResult {
    val requestContext = model.createImportRequestContext()
    var imported = 0
    var writeUnconfirmed = false

    suspend fun readRecords(
        onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
    ) {
        when (format) {
            DataExportFormat.JSON -> readVersionedJsonRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.YAML -> readVersionedYamlRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.PROTO -> readVersionedProtoRecords(snapshot, requestContext, scope, onRecord)
        }
    }

    val recordsByCreationVersion = mutableMapOf<ULong, Int>()
    var boundary = 0uL
    readRecords { values ->
        val record = DataObjectVersionedChange(values)
        require(record.changes.isNotEmpty()) { "Import record has no version history" }
        val creation = record.changes.minBy { it.version }
        if (ObjectCreate !in creation.changes) throw RequestException("Import record is missing its creation history")
        val afterLastVersion = record.changes.maxOf { it.version }.also(::requireSafeUpdateVersion) + 1uL
        boundary = maxOf(boundary, afterLastVersion)
        val creationVersion = creation.version
        recordsByCreationVersion[creationVersion] = recordsByCreationVersion.getOrElse(creationVersion) { 0 } + 1
    }
    if (recordsByCreationVersion.isEmpty()) return ImportResult(0, 0)

    val target = dataStore as? VersionedRestoreDataStore
        ?: error("This datastore does not support atomic history import")
    val guardedStore = object : IsDataStore by dataStore, VersionedRestoreDataStore by target {
        override suspend fun restoreVersion(request: RestoreVersionRequest) {
            beforeWrite()
            writeUnconfirmed = true
            target.restoreVersion(request)
            writeUnconfirmed = false
            imported += recordsByCreationVersion.getOrElse(request.version) { 0 }
        }
    }
    val modelName = model.Meta.name
    val reader = object : DataStoreBackupReader {
        override val manifest = DataStoreBackupManifest(
            formatVersion = 3u,
            snapshotVersion = boundary,
            modelNames = listOf(modelName),
            modelMajorVersions = mapOf(modelName to model.Meta.version.major),
        )

        override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
            val batch = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
            readRecords { values ->
                batch += normalizeVersionedRecord(model, DataObjectVersionedChange(values), requestContext)
                if (batch.size == IMPORT_BATCH_SIZE) {
                    consumer(DataStoreBackupChunk(modelName, batch))
                    batch.clear()
                }
            }
            if (batch.isNotEmpty()) consumer(DataStoreBackupChunk(modelName, batch))
        }
    }
    try {
        guardedStore.restore(reader)
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        if (writeUnconfirmed || imported > 0) throw ImportPartialFailure(ImportResult(imported, 0), e, writeUnconfirmed)
        throw e
    }
    return ImportResult(imported, 0)
}

private fun IsRootDataModel.createImportRequestContext() = createRequestContext().also {
    it.requireKnownJsonFields = true
    it.rejectUnknownProtoBufFields = true
}

private const val IMPORT_BATCH_SIZE = 100

internal fun detectVersionedImport(
    path: String,
    format: DataExportFormat,
    requestContext: RequestContext,
): Boolean = detectVersionedImport(ImportSnapshot.read(path), format, requestContext)

internal fun detectVersionedImport(
    snapshot: ImportSnapshot,
    format: DataExportFormat,
    requestContext: RequestContext,
): Boolean {
    return runCatching {
        when (format) {
            DataExportFormat.JSON -> detectVersionedJson(snapshot, requestContext)
            DataExportFormat.YAML -> detectVersionedYaml(snapshot, requestContext)
            DataExportFormat.PROTO -> detectVersionedProto(snapshot, requestContext)
        }
    }.onFailure {
        it.rethrowIfFatal()
    }.getOrDefault(false)
}

internal fun detectImportFormatFromPath(path: String): DataExportFormat? {
    val size = File.size(path) ?: return null
    if (size > MAX_IMPORT_FILE_BYTES) {
        throw IllegalArgumentException("Import file exceeds max size: $size > $MAX_IMPORT_FILE_BYTES bytes")
    }
    return detectImportFormat(path, ImportSnapshot.read(path))
}

internal fun detectImportFormat(path: String, snapshot: ImportSnapshot): DataExportFormat? {
    val extension = path.substringAfterLast('.', "").lowercase()
    if (extension.isNotEmpty()) {
        return when (extension) {
            "json" -> DataExportFormat.JSON
            "yaml", "yml" -> DataExportFormat.YAML
            "proto" -> DataExportFormat.PROTO
            else -> null
        }
    }
    val bytes = snapshot.bytes()
    if (bytes.any { it == 0.toByte() }) return DataExportFormat.PROTO
    val text = bytes.decodeToString()
    val first = text.firstNonWhitespaceChar() ?: return null
    return if (first == '{' || first == '[') DataExportFormat.JSON else DataExportFormat.YAML
}

internal fun detectImportScopeFromPath(
    path: String,
    format: DataExportFormat,
    requestContext: RequestContext? = null,
): DataImportScope = detectImportScope(ImportSnapshot.read(path), format, requestContext)

internal fun detectImportScope(
    snapshot: ImportSnapshot,
    format: DataExportFormat,
    requestContext: RequestContext? = null,
): DataImportScope {
    return when (format) {
        DataExportFormat.JSON -> {
            if (snapshot.jsonReader().nextToken() is JsonToken.StartArray) DataImportScope.MULTIPLE else DataImportScope.SINGLE
        }
        DataExportFormat.YAML -> {
            val content = snapshot.text()
            val docs = splitYamlDocuments(content)
            if (docs.drop(1).any()) DataImportScope.MULTIPLE else DataImportScope.SINGLE
        }
        DataExportFormat.PROTO -> {
            val bytes = snapshot.bytes()
            detectProtoScope(bytes, requestContext)
        }
    }
}

private suspend fun readJsonRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
) {
    val reader = snapshot.jsonReader()
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = ValuesWithMetaData.Serializer.readJson(reader, requestContext)
            ensureJsonDocumentEnded(reader)
            onRecord(values)
        }
        DataImportScope.MULTIPLE -> {
            val token = reader.nextToken()
            if (token !is JsonToken.StartArray) {
                throw IllegalArgumentException("Expected JSON array for multiple records.")
            }
            while (true) {
                when (val next = reader.nextToken()) {
                    is JsonToken.EndArray -> {
                        ensureJsonDocumentEnded(reader)
                        return
                    }
                    is JsonToken.ArraySeparator -> continue
                    is JsonToken.StartObject -> {
                        val values = ValuesWithMetaData.Serializer.readJson(reader, requestContext)
                        onRecord(values)
                    }
                    else -> throw IllegalArgumentException("Unexpected JSON token: $next")
                }
            }
        }
    }
}

private suspend fun readYamlRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
) {
    forEachYamlDocument(snapshot.text(), scope) { reader ->
        val record = ValuesWithMetaData.Serializer.readJson(reader, requestContext)
        ensureYamlDocumentEnded(reader)
        onRecord(record)
    }
}

private val yamlDocumentStartMarker = Regex("(?m)^---[ \\t]*(?:\\r?\\n|$)")

internal fun splitYamlDocuments(content: String): Sequence<String> =
    if (content.trim() == "[]") emptySequence() else yamlDocumentStartMarker.splitToSequence(content).filterNot(String::isBlank)

private suspend fun forEachYamlDocument(content: String, scope: DataImportScope, onDocument: suspend (IsJsonLikeReader) -> Unit) {
    for ((index, document) in splitYamlDocuments(content).withIndex()) {
        require(scope == DataImportScope.MULTIPLE || index == 0) { "Expected a single YAML record" }
        ensureYamlDocumentTerminatedAtEnd(document)
        onDocument(MarykYamlReader(document))
    }
}

private val yamlDocumentEndMarker = Regex("(?m)^\\.\\.\\.[ \\t]*(?:#.*)?$")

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

private const val MAX_IMPORT_FILE_BYTES = 64L * 1024L * 1024L

private suspend fun readProtoRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
) {
    val bytes = snapshot.bytes()
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = readSingleProtoPayloadOrFrame(
                bytes = bytes,
                label = "record",
                validate = ::validateProtoRecord,
            ) { length, reader ->
                ValuesWithMetaData.Serializer.readProtoBuf(length, reader = reader, context = requestContext)
            }
            onRecord(values)
        }
        DataImportScope.MULTIPLE -> {
            var index = 0
            while (index < bytes.size) {
                val frame = readLengthPrefixedFrame(bytes, index)
                val values = readProtoPayload(
                    bytes = bytes,
                    start = frame.start,
                    length = frame.length,
                    label = "record at byte ${frame.start}",
                ) { reader ->
                    ValuesWithMetaData.Serializer.readProtoBuf(frame.length, reader = reader, context = requestContext)
                }
                onRecord(values)
                index = frame.end
            }
        }
    }
}

private suspend fun readVersionedJsonRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
) {
    val reader = snapshot.jsonReader()
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
            ensureJsonDocumentEnded(reader)
            onRecord(values)
        }
        DataImportScope.MULTIPLE -> {
            val token = reader.nextToken()
            if (token !is JsonToken.StartArray) {
                throw IllegalArgumentException("Expected JSON array for multiple records.")
            }
            while (true) {
                when (val next = reader.nextToken()) {
                    is JsonToken.EndArray -> {
                        ensureJsonDocumentEnded(reader)
                        return
                    }
                    is JsonToken.ArraySeparator -> continue
                    is JsonToken.StartObject -> {
                        val values = DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
                        onRecord(values)
                    }
                    else -> throw IllegalArgumentException("Unexpected JSON token: $next")
                }
            }
        }
    }
}

private suspend fun readVersionedYamlRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
) {
    forEachYamlDocument(snapshot.text(), scope) { reader ->
        val record = DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
        ensureYamlDocumentEnded(reader)
        onRecord(record)
    }
}

private suspend fun readVersionedProtoRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
) {
    val bytes = snapshot.bytes()
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = readSingleProtoPayloadOrFrame(
                bytes = bytes,
                label = "versioned record",
                validate = ::validateVersionedProtoRecord,
            ) { length, reader ->
                DataObjectVersionedChange.Serializer.readProtoBuf(
                    length,
                    reader = reader,
                    context = requestContext
                )
            }
            onRecord(values)
        }
        DataImportScope.MULTIPLE -> {
            var index = 0
            while (index < bytes.size) {
                val frame = readLengthPrefixedFrame(bytes, index)
                val values = readProtoPayload(
                    bytes = bytes,
                    start = frame.start,
                    length = frame.length,
                    label = "versioned record at byte ${frame.start}",
                ) { reader ->
                    DataObjectVersionedChange.Serializer.readProtoBuf(
                        frame.length,
                        reader = reader,
                        context = requestContext
                    )
                }
                onRecord(values)
                index = frame.end
            }
        }
    }
}

internal fun ensureJsonDocumentEnded(reader: JsonReader) {
    when (val token = reader.nextToken()) {
        is JsonToken.EndDocument -> Unit
        else -> throw IllegalArgumentException("Unexpected JSON token after records: $token")
    }
}

private fun ensureYamlDocumentEnded(reader: IsJsonLikeReader) {
    when (val token = reader.nextToken()) {
        is JsonToken.EndDocument -> Unit
        else -> throw IllegalArgumentException("Unexpected YAML token after records: $token")
    }
}

private fun detectVersionedJson(snapshot: ImportSnapshot, requestContext: RequestContext): Boolean {
    return runCatching {
        val reader = snapshot.jsonReader()
        when (reader.nextToken()) {
            is JsonToken.StartArray -> when (reader.nextToken()) {
                is JsonToken.EndArray -> false
                is JsonToken.StartObject -> {
                    DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
                    true
                }
                else -> false
            }
            is JsonToken.StartObject -> {
                DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
                true
            }
            else -> false
        }
    }.onFailure {
        it.rethrowIfFatal()
    }.getOrDefault(false)
}

private fun detectVersionedYaml(snapshot: ImportSnapshot, requestContext: RequestContext): Boolean {
    val content = snapshot.text()
    val doc = splitYamlDocuments(content).firstOrNull() ?: return false
    return runCatching {
        DataObjectVersionedChange.Serializer.readJson(MarykYamlReader(doc), requestContext)
        true
    }.onFailure {
        it.rethrowIfFatal()
    }.getOrDefault(false)
}

private fun detectVersionedProto(snapshot: ImportSnapshot, requestContext: RequestContext): Boolean {
    val bytes = snapshot.bytes()
    if (isValidVersionedProtoPayload(bytes, 0, bytes.size, requestContext)) {
        return true
    }

    val frame = runCatching {
        readLengthPrefixedFrame(bytes, 0)
    }.onFailure {
        it.rethrowIfFatal()
    }.getOrNull() ?: return false

    return isValidVersionedProtoPayload(bytes, frame.start, frame.length, requestContext)
}

private fun isValidVersionedProtoPayload(
    bytes: ByteArray,
    start: Int,
    length: Int,
    requestContext: RequestContext,
): Boolean = runCatching {
    val values = readProtoPayload(
        bytes = bytes,
        start = start,
        length = length,
        label = "versioned record",
    ) { reader ->
        DataObjectVersionedChange.Serializer.readProtoBuf(length, reader = reader, context = requestContext)
    }
    validateVersionedProtoRecord(values)
    true
}.onFailure {
    it.rethrowIfFatal()
}.getOrDefault(false)

private fun isValidProtoRecordPayload(
    bytes: ByteArray,
    start: Int,
    length: Int,
    requestContext: RequestContext,
): Boolean = runCatching {
    val values = readProtoPayload(
        bytes = bytes,
        start = start,
        length = length,
        label = "record",
    ) { reader ->
        ValuesWithMetaData.Serializer.readProtoBuf(length, reader = reader, context = requestContext)
    }
    validateProtoRecord(values)
    true
}.onFailure {
    it.rethrowIfFatal()
}.getOrDefault(false)

private inline fun <T> readSingleProtoPayloadOrFrame(
    bytes: ByteArray,
    label: String,
    validate: (T) -> Unit,
    read: (length: Int, reader: () -> Byte) -> T,
): T {
    val unframed = runCatching {
        readProtoPayload(
            bytes = bytes,
            start = 0,
            length = bytes.size,
            label = label,
        ) { reader ->
            read(bytes.size, reader)
        }.also(validate)
    }.onFailure {
        it.rethrowIfFatal()
    }
    return unframed.getOrElse { unframedError ->
        val frame = runCatching {
            readLengthPrefixedFrame(bytes, 0)
        }.onFailure {
            it.rethrowIfFatal()
        }.getOrElse {
            throw unframedError
        }
        if (frame.end != bytes.size) {
            throw unframedError
        }
        readProtoPayload(bytes, frame.start, frame.length, "framed $label") { reader ->
            read(frame.length, reader)
        }.also(validate)
    }
}

private fun validateProtoRecord(
    values: ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>,
) {
    ValuesWithMetaData(values)
}

private fun validateVersionedProtoRecord(
    values: ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>,
) {
    DataObjectVersionedChange(values)
}

private fun normalizeVersionedRecord(
    model: IsRootDataModel,
    record: DataObjectVersionedChange<IsRootDataModel>,
    requestContext: RequestContext,
): DataObjectVersionedChange<IsRootDataModel> {
    if (record.changes.isEmpty()) return record
    val sorted = record.changes.sortedBy { it.version }
    val first = sorted.first()
    val snapshotItems = buildSnapshotItems(first.changes)
    val materialized = materializeItemsForModel(snapshotItems, requestContext)
    val firstChange = valuesToTopLevelChange(model, materialized)
    val normalizedChanges = buildList {
        add(
            VersionedChanges(
                first.version,
                buildList {
                    add(ObjectCreate)
                    firstChange?.let { add(it) }
                    first.changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.let { add(it) }
                }
            )
        )
        addAll(sorted.drop(1))
    }
    return record.copy(changes = normalizedChanges)
}

private fun buildSnapshotItems(
    changes: List<IsChange>,
): MutableValueItems {
    val items = MutableValueItems()
    changes.forEach { change ->
        when (change) {
            is Change -> change.referenceValuePairs.forEach { pair ->
                applyReferenceValue(items, pair.reference, pair.value, pair is ReferenceNullPair)
            }
            is SetChange -> change.setValueChanges.forEach { setChange ->
                val setValues = setChange.addValues?.toMutableSet() ?: mutableSetOf()
                applyReferenceValue(items, setChange.reference, setValues, false)
            }
            else -> Unit
        }
    }
    return items
}

private fun applyReferenceValue(
    items: MutableValueItems,
    reference: AnyPropertyReference,
    value: Any?,
    delete: Boolean,
) {
    val refs = reference.unwrap(mutableListOf())
    var current: Any = items
    refs.forEachIndexed { index, ref ->
        val isLast = index == refs.lastIndex
        val nextRef = refs.getOrNull(index + 1)
        when (ref) {
            is IsPropertyReferenceForValues<*, *, *, *> -> {
                val target = currentItems(current) ?: return
                if (isLast) {
                    if (delete) {
                        target.remove(ref.index)
                    } else if (value != null) {
                        target[ref.index] = value
                    }
                    return
                }
                val existing = target[ref.index]
                if (existing == null) {
                    val created = createContainerForDefinition(ref.propertyDefinition.definition, nextRef) ?: return
                    target[ref.index] = created
                    current = created
                } else {
                    current = existing
                }
            }
            is ListItemReference<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val list = current as? MutableList<Any?> ?: return
                val listIndex = ref.index.toListIndex()
                if (isLast) {
                    if (delete) {
                        if (listIndex >= list.size) return
                        list.removeAt(listIndex)
                    } else {
                        ensureListSize(list, listIndex, ref.listDefinition.maxSize)
                        list[listIndex] = value
                    }
                    return
                }
                ensureListSize(list, listIndex, ref.listDefinition.maxSize)
                val existing = list[listIndex]
                if (existing == null) {
                    val created = createContainerForDefinition(ref.listDefinition.valueDefinition, nextRef) ?: return
                    list[listIndex] = created
                    current = created
                } else {
                    current = existing
                }
            }
            is MapValueReference<*, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                val map = current as? MutableMap<Any?, Any?> ?: return
                val key = ref.key
                if (isLast) {
                    if (delete) {
                        map.remove(key)
                    } else {
                        map[key] = value
                    }
                    return
                }
                val existing = map[key]
                if (existing == null) {
                    val created = createContainerForDefinition(ref.mapDefinition.valueDefinition, nextRef) ?: return
                    map[key] = created
                    current = created
                } else {
                    current = existing
                }
            }
            is SetItemReference<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val set = current as? MutableSet<Any?> ?: return
                if (delete) {
                    set.remove(ref.value)
                } else {
                    set.add(ref.value)
                }
                return
            }
            is TypedValueReference<*, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                val typed = current as? MutableTypedValue<TypeEnum<Any>, Any> ?: return
                if (isLast) {
                    if (value != null) {
                        typed.value = value
                    }
                    return
                }
                val existing = typed.value
                if (existing == Unit) {
                    val created = createContainerForDefinition(ref.propertyDefinition, nextRef) ?: return
                    typed.value = created
                    current = created
                } else {
                    current = existing
                }
            }
            else -> return
        }
        current = when (current) {
            is EmbeddedBuffer -> current.items
            else -> current
        }
    }
}

private fun createContainerForDefinition(
    definition: Any,
    nextRef: IsPropertyReference<*, *, *>?,
): Any? {
    return when (definition) {
        is IsEmbeddedValuesDefinition<*, *> -> EmbeddedBuffer(definition.dataModel, MutableValueItems())
        is IsEmbeddedDefinition<*> -> when (val dataModel = definition.dataModel) {
            is IsValuesDataModel -> EmbeddedBuffer(dataModel, MutableValueItems())
            else -> null
        }
        is IsListDefinition<*, *> -> mutableListOf<Any?>()
        is IsSetDefinition<*, *> -> mutableSetOf<Any?>()
        is IsMapDefinition<*, *, *> -> mutableMapOf<Any?, Any?>()
        is IsMultiTypeDefinition<*, *, *> -> {
            val typedRef = nextRef as? TypedValueReference<*, *, *>
            if (typedRef != null) {
                val type = typedRef.type
                val nested = createContainerForDefinition(typedRef.propertyDefinition, null)
                MutableTypedValue(type, nested ?: Unit)
            } else {
                null
            }
        }
        else -> null
    }
}

private const val MAX_MATERIALIZED_IMPORT_LIST_ITEMS = 100_000

private fun ensureListSize(list: MutableList<Any?>, index: Int, maxSize: UInt?) {
    if (index < 0) {
        throw IllegalArgumentException("Invalid list index in imported data.")
    }
    val limit = maxSize?.let {
        minOf(it.toLong(), MAX_MATERIALIZED_IMPORT_LIST_ITEMS.toLong())
    } ?: MAX_MATERIALIZED_IMPORT_LIST_ITEMS.toLong()
    if (index.toLong() >= limit) {
        throw IllegalArgumentException("List index $index exceeds import materialization limit $limit.")
    }
    while (list.size <= index) {
        list.add(null)
    }
}

private fun currentItems(value: Any): MutableValueItems? =
    when (value) {
        is MutableValueItems -> value
        is EmbeddedBuffer -> value.items
        else -> null
    }

private fun materializeItemsForModel(
    items: MutableValueItems,
    requestContext: RequestContext,
): MutableValueItems {
    val materialized = MutableValueItems()
    items.forEach { item ->
        val value = materializeValue(item.value, requestContext)
        if (value != Unit && value != null) {
            materialized[item.index] = value
        }
    }
    return materialized
}

private fun materializeValue(
    value: Any?,
    requestContext: RequestContext,
): Any? {
    return when (value) {
        is EmbeddedBuffer -> {
            val materialized = materializeItemsForModel(value.items, requestContext)
            value.dataModel.emptyValues().copy(values = materialized)
        }
        is MutableList<*> -> value.map { item -> materializeValue(item, requestContext) }.toMutableList()
        is MutableSet<*> -> value.mapNotNull { item -> materializeValue(item, requestContext) }.toMutableSet()
        is MutableMap<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val map = value as MutableMap<Any?, Any?>
            map.entries.associate { (k, v) ->
                k to materializeValue(v, requestContext)
            }.toMutableMap()
        }
        is MutableTypedValue<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val typed = value as MutableTypedValue<TypeEnum<Any>, Any>
            val materialized = materializeValue(value.value, requestContext)
            typed.value = materialized ?: Unit
            typed
        }
        else -> value
    }
}

private fun valuesToTopLevelChange(
    model: IsRootDataModel,
    values: MutableValueItems,
): Change? {
    val pairs = mutableListOf<IsReferenceValueOrNullPair<Any>>()
    values.forEach { item ->
        val value = item.value
        if (value == Unit) return@forEach
        val def = model[item.index] ?: return@forEach
        @Suppress("UNCHECKED_CAST")
        val ref = def.ref(null) as IsPropertyReference<Any, IsValueDefinitionWrapper<Any, *, IsPropertyContext, *>, *>
        pairs += ref with value
    }
    return if (pairs.isEmpty()) null else Change(*pairs.toTypedArray())
}

private data class EmbeddedBuffer(
    val dataModel: IsValuesDataModel,
    val items: MutableValueItems,
)

private data class VarIntRead(
    val value: Int,
    val bytesRead: Int,
)

private data class ProtoFrame(
    val length: Int,
    val start: Int,
    val end: Int,
)

private fun readVarInt(bytes: ByteArray, startIndex: Int): VarIntRead? {
    var shift = 0
    var result = 0
    var index = startIndex
    while (index < bytes.size && shift < 32) {
        val b = bytes[index].toInt() and 0xFF
        if (shift == 28 && (b and 0xF0) != 0) return null
        result = result or ((b and 0x7F) shl shift)
        index += 1
        if (b and 0x80 == 0) {
            return VarIntRead(result, index - startIndex)
        }
        shift += 7
    }
    return null
}

private fun readLengthPrefixedFrame(bytes: ByteArray, index: Int): ProtoFrame {
    val read = readVarInt(bytes, index)
        ?: throw IllegalArgumentException("Invalid proto length at byte $index.")
    if (read.value <= 0) {
        throw IllegalArgumentException("Invalid proto length at byte $index.")
    }

    val frameStart = index + read.bytesRead
    if (read.value > bytes.size - frameStart) {
        throw IllegalArgumentException("Invalid proto length at byte $index.")
    }

    return ProtoFrame(
        length = read.value,
        start = frameStart,
        end = frameStart + read.value,
    )
}

internal inline fun <T> readProtoPayload(
    bytes: ByteArray,
    start: Int,
    length: Int,
    label: String,
    read: (() -> Byte) -> T,
): T {
    require(start >= 0 && start <= bytes.size) { "Invalid proto $label start." }
    require(length >= 0 && length <= bytes.size - start) { "Invalid proto $label length." }
    var index = start
    val end = start + length
    val value = try {
        read {
            if (index >= end) {
                throw IllegalArgumentException("Invalid proto $label: attempted to read past $length bytes.")
            }
            bytes[index++]
        }
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        throw IllegalArgumentException("Invalid proto $label.", error)
    }
    if (index != end) {
        throw IllegalArgumentException("Invalid proto $label: consumed ${index - start} of $length bytes.")
    }
    return value
}

private fun String.firstNonWhitespaceChar(): Char? = firstOrNull { !it.isWhitespace() }

private fun detectProtoScope(bytes: ByteArray, requestContext: RequestContext?): DataImportScope {
    val frameCount = countLengthPrefixedFrames(bytes) ?: return DataImportScope.SINGLE
    if (frameCount <= 1 || requestContext == null) return DataImportScope.SINGLE
    return if (
        isValidProtoRecordPayload(bytes, 0, bytes.size, requestContext) ||
        isValidVersionedProtoPayload(bytes, 0, bytes.size, requestContext)
    ) {
        DataImportScope.SINGLE
    } else {
        DataImportScope.MULTIPLE
    }
}

private fun countLengthPrefixedFrames(bytes: ByteArray): Int? {
    if (bytes.isEmpty()) return null

    var index = 0
    var frameCount = 0
    while (index < bytes.size) {
        val frame = runCatching {
            readLengthPrefixedFrame(bytes, index)
        }.onFailure {
            it.rethrowIfFatal()
        }.getOrNull() ?: return null

        frameCount += 1
        index = frame.end
    }
    return if (index == bytes.size) frameCount else null
}
