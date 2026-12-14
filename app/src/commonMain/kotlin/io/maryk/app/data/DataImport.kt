package io.maryk.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.query.createRequestContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.validateRecordIdentity
import maryk.core.properties.types.Key
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.values.ObjectValues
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
import maryk.datastore.shared.requireMatchingAddAcknowledgements
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.migration.matchesDataExportSchemaIdentity
import maryk.file.File
import maryk.file.verifyManagedExportFile
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.json.IsJsonLikeReader
import maryk.core.yaml.MarykYamlReader
import maryk.core.yaml.marykYamlDocumentBody
import maryk.core.yaml.splitMarykYamlDocuments
import maryk.lib.bytes.decodeUtf8Strict

enum class DataImportScope {
    SINGLE,
    MULTIPLE,
}

// A zero first byte is neither a valid raw Protobuf tag nor a positive frame length.
private val emptyCurrentProtoCorpus = "\u0000Maryk-data\u0001".encodeToByteArray()
private val emptyHistoryProtoCorpus = "\u0000Maryk-data\u0002".encodeToByteArray()

private fun ByteArray.isEmptyProtoModelCorpus(scope: DataImportScope, includeVersionHistory: Boolean): Boolean {
    require(isNotEmpty()) { "Empty Protobuf input is missing a record or an empty model marker." }
    if (this[0] != 0.toByte()) return false

    val expected = if (includeVersionHistory) emptyHistoryProtoCorpus else emptyCurrentProtoCorpus
    require(scope == DataImportScope.MULTIPLE && contentEquals(expected)) {
        "Invalid empty Protobuf model marker for the selected import scope and history mode."
    }
    return true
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
    val legacyProtoSource: IsRootDataModel?,
    val verifiedRevision: String?,
) {
    private val utf8Start = if (bytes.size >= 3 && bytes[0] == 0xef.toByte() &&
        bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()) 3 else 0

    internal fun bytes(): ByteArray = bytes
    internal fun text(): String = bytes.decodeUtf8Strict(utf8Start, bytes.size)

    internal fun jsonReader(): JsonReader {
        var offset = utf8Start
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
        fun read(path: String, legacyProtoSource: IsRootDataModel? = null): ImportSnapshot {
            val bytes = File.readBytes(path, MAX_IMPORT_FILE_BYTES.toInt()) ?: run {
                if (File.size(path) != null) {
                    throw IllegalArgumentException("Import file exceeds max size: $MAX_IMPORT_FILE_BYTES bytes")
                }
                throw IllegalArgumentException("File not found: $path")
            }
            return ImportSnapshot(bytes, legacyProtoSource, verifyManagedExportFile(path, bytes))
        }
    }
}

internal data class ImportPreview(val records: Int, val revisions: Int? = null, val verifiedRevision: String? = null)

/** Check the selected file against the chosen model without writing or retaining parsed records. */
internal suspend fun ImportSnapshot.preview(
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
): ImportPreview {
    val history = detectVersionedImport(this, format, model.createRequestContext())
    val reader = openRecords(model, format, scope, history)
    if (!history) return ImportPreview(reader.validateCurrent(), verifiedRevision = verifiedRevision)

    var records = 0
    var revisions = 0
    reader.validateHistory { count, _, _ ->
        records++
        revisions += count
    }
    return ImportPreview(records, revisions, verifiedRevision)
}

private suspend fun ImportSnapshot.openRecords(
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    history: Boolean,
) = ImportRecords(
    this, model, model.createImportRequestContext(), format, scope,
    if (format == DataExportFormat.PROTO) requireProtoSchema(model, scope, history) else null,
)

private class ImportRecords(
    private val snapshot: ImportSnapshot,
    private val model: IsRootDataModel,
    private val requestContext: RequestContext,
    private val format: DataExportFormat,
    private val scope: DataImportScope,
    private val protoEnvelope: ProtoDataEnvelope?,
) {
    suspend fun readCurrent(
        onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
    ) {
        when (format) {
            DataExportFormat.JSON -> readJsonRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.YAML -> readYamlRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.PROTO -> readProtoRecords(snapshot, requestContext, scope, protoEnvelope, onRecord)
        }
    }

    suspend fun readHistory(
        onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
    ) {
        when (format) {
            DataExportFormat.JSON -> readVersionedJsonRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.YAML -> readVersionedYamlRecords(snapshot, requestContext, scope, onRecord)
            DataExportFormat.PROTO -> readVersionedProtoRecords(snapshot, requestContext, scope, protoEnvelope, onRecord)
        }
    }

    suspend fun validateCurrent(): Int {
        var count = 0
        readCurrent { values ->
            currentCoroutineContext().ensureActive()
            val record = ValuesWithMetaData(values)
            require(!record.isDeleted) {
                "Current-row import would reactivate a soft-deleted record. Import its version history to retain its deletion state."
            }
            record.values.validate()
            model.validateRecordIdentity(record.key, record.values)
            count++
        }
        return count
    }

    suspend fun validateHistory(onRecord: (revisions: Int, creation: ULong, boundary: ULong) -> Unit) {
        readHistory { values ->
            currentCoroutineContext().ensureActive()
            val record = DataObjectVersionedChange(values)
            require(record.changes.isNotEmpty()) { "Import record has no version history" }
            var creation = record.changes.first()
            var latest = creation.version
            for (change in record.changes) {
                if (change.version < creation.version) creation = change
                if (change.version > latest) latest = change.version
            }
            if (ObjectCreate !in creation.changes) throw RequestException("Import record is missing its creation history")
            val afterLastVersion = latest.also(::requireSafeUpdateVersion) + 1uL
            onRecord(record.changes.size, creation.version, afterLastVersion)
        }
    }
}

internal suspend fun importDataFromFile(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    path: String,
    legacyProtoSource: IsRootDataModel? = null,
): ImportResult = importDataFromSnapshot(dataStore, model, format, scope, ImportSnapshot.read(path, legacyProtoSource))

internal suspend fun importDataFromSnapshot(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    snapshot: ImportSnapshot,
    beforeWrite: () -> Unit = {},
): ImportResult {
    val reader = snapshot.openRecords(model, format, scope, history = false)
    var imported = 0
    var failed = 0
    var writeUnconfirmed = false
    val records = mutableListOf<Pair<Key<IsRootDataModel>, Values<IsRootDataModel>>>()

    suspend fun importBatch(batch: List<Pair<Key<IsRootDataModel>, Values<IsRootDataModel>>>) {
        beforeWrite()
        writeUnconfirmed = true
        val request = model.add(*batch.toTypedArray())
        val response = dataStore.execute(request)
        response.requireMatchingAddAcknowledgements(model.Meta.name, request.objects.size, request.keysForObjects)
        var serverFailure: ServerFail<*>? = null
        for (status in response.statuses) {
            when (status) {
                is AddSuccess -> imported++
                is ServerFail -> if (serverFailure == null) serverFailure = status
                else -> failed++
            }
        }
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

    reader.validateCurrent()
    try {
        reader.readCurrent(::handleRecord)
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
    legacyProtoSource: IsRootDataModel? = null,
): ImportResult = importVersionedDataFromSnapshot(dataStore, model, format, scope, ImportSnapshot.read(path, legacyProtoSource))

internal suspend fun importVersionedDataFromSnapshot(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    format: DataExportFormat,
    scope: DataImportScope,
    snapshot: ImportSnapshot,
    beforeWrite: () -> Unit = {},
): ImportResult {
    val reader = snapshot.openRecords(model, format, scope, history = true)
    var imported = 0
    var writeUnconfirmed = false

    val recordsByCreationVersion = mutableMapOf<ULong, Int>()
    var boundary = 0uL
    reader.validateHistory { _, creationVersion, afterLastVersion ->
        boundary = maxOf(boundary, afterLastVersion)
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
    val backupReader = object : DataStoreBackupReader {
        override val manifest = DataStoreBackupManifest(
            formatVersion = 3u,
            snapshotVersion = boundary,
            modelNames = listOf(modelName),
            modelMajorVersions = mapOf(modelName to model.Meta.version.major),
        )

        override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
            val batch = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
            reader.readHistory { values ->
                val record = DataObjectVersionedChange(values)
                // Shared restore applies the original creation changes in order.
                val changes = record.changes
                batch += if ((1 until changes.size).all { changes[it - 1].version <= changes[it].version }) {
                    record
                } else record.copy(changes = changes.sortedBy { it.version })
                if (batch.size == IMPORT_BATCH_SIZE) {
                    consumer(DataStoreBackupChunk(modelName, batch))
                    batch.clear()
                }
            }
            if (batch.isNotEmpty()) consumer(DataStoreBackupChunk(modelName, batch))
        }
    }
    try {
        guardedStore.restore(backupReader)
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        if (writeUnconfirmed || imported > 0) throw ImportPartialFailure(ImportResult(imported, 0), e, writeUnconfirmed)
        throw e
    }
    return ImportResult(imported, 0)
}

private suspend fun ImportSnapshot.requireProtoSchema(
    model: IsRootDataModel,
    scope: DataImportScope,
    includesHistory: Boolean,
): ProtoDataEnvelope? {
    val bytes = bytes()
    val envelope = bytes.readProtoDataEnvelope()
    if (envelope != null) {
        require(envelope.scope == scope && envelope.includesHistory == includesHistory) {
            "Maryk Protobuf export does not match the requested scope and history mode."
        }
        if (!matchesDataExportSchemaIdentity(model, envelope.schemaIdentity)) {
            throw ProtoDataSchemaMismatch(model.Meta.name)
        }
    } else if (!bytes.isEmptyProtoModelCorpus(scope, includesHistory)) {
        val source = requireNotNull(legacyProtoSource) {
            "Legacy Protobuf input has no source schema identity. Re-export it from its original store."
        }
        require(matchesDataExportSchemaIdentity(model, migrationTargetIdentity(source))) {
            "Legacy Protobuf source schema does not match ${model.Meta.name}."
        }
    }
    return envelope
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
    val extension = path.substringAfterLast('/').substringAfterLast('\\').substringAfterLast('.', "").lowercase()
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
    val text = snapshot.text()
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
            if (content.isEmptyYamlModelCorpus() || splitMarykYamlDocuments(content).drop(1).any()) {
                DataImportScope.MULTIPLE
            } else DataImportScope.SINGLE
        }
        DataExportFormat.PROTO -> {
            val bytes = snapshot.bytes()
            bytes.readProtoDataEnvelope()?.scope ?: detectProtoScope(bytes, requestContext)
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

private fun String.isEmptyYamlModelCorpus(): Boolean = trim() == "[]"

internal fun splitYamlDocuments(content: String): Sequence<String> =
    if (content.isEmptyYamlModelCorpus()) emptySequence() else splitMarykYamlDocuments(content)

private suspend fun forEachYamlDocument(content: String, scope: DataImportScope, onDocument: suspend (IsJsonLikeReader) -> Unit) {
    if (content.isEmptyYamlModelCorpus()) {
        require(scope == DataImportScope.MULTIPLE) { "An empty YAML model export requires multiple-record scope." }
        return
    }
    var documents = 0
    for ((index, document) in splitYamlDocuments(content).withIndex()) {
        require(scope == DataImportScope.MULTIPLE || index == 0) { "Expected a single YAML record" }
        onDocument(MarykYamlReader(marykYamlDocumentBody(document)))
        documents++
    }
    require(documents > 0) { "YAML import contains no record. Use [] for an empty model export." }
}

internal const val MAX_IMPORT_FILE_BYTES = 64L * 1024L * 1024L

private suspend fun readProtoRecords(
    snapshot: ImportSnapshot,
    requestContext: RequestContext,
    scope: DataImportScope,
    envelope: ProtoDataEnvelope?,
    onRecord: suspend (ObjectValues<ValuesWithMetaData<*>, ValuesWithMetaData.Companion>) -> Unit,
) {
    val bytes = snapshot.bytes()
    if (envelope == null && bytes.isEmptyProtoModelCorpus(scope, includeVersionHistory = false)) return
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = readSingleProtoRecord(
                bytes = bytes,
                envelope = envelope,
                label = "record",
                validate = ::validateProtoRecord,
            ) { length, reader ->
                ValuesWithMetaData.Serializer.readProtoBuf(length, reader = reader, context = requestContext)
            }
            onRecord(values)
        }
        DataImportScope.MULTIPLE -> {
            for (frame in bytes.protoDataFrames(envelope)) {
                val values = readProtoPayload(
                    bytes = bytes,
                    start = frame.start,
                    length = frame.length,
                    label = "record at byte ${frame.start}",
                ) { reader ->
                    ValuesWithMetaData.Serializer.readProtoBuf(frame.length, reader = reader, context = requestContext)
                }
                onRecord(values)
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
    envelope: ProtoDataEnvelope?,
    onRecord: suspend (ObjectValues<DataObjectVersionedChange<*>, DataObjectVersionedChange.Companion>) -> Unit,
) {
    val bytes = snapshot.bytes()
    if (envelope == null && bytes.isEmptyProtoModelCorpus(scope, includeVersionHistory = true)) return
    when (scope) {
        DataImportScope.SINGLE -> {
            val values = readSingleProtoRecord(
                bytes = bytes,
                envelope = envelope,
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
            for (frame in bytes.protoDataFrames(envelope)) {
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
            }
        }
    }
}

private fun ByteArray.protoDataFrames(envelope: ProtoDataEnvelope?): Sequence<ProtoFrame> = sequence {
    val end = if (envelope == null) size else {
        require(size > envelope.payloadOffset && last() == 0.toByte()) {
            "Maryk Protobuf export is missing its end marker."
        }
        lastIndex
    }
    var index = envelope?.payloadOffset ?: 0
    while (index < end) {
        val frame = readLengthPrefixedFrame(this@protoDataFrames, index)
        require(frame.end <= end) { "Protobuf record crosses the export end marker." }
        yield(frame)
        index = frame.end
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
                is JsonToken.StartObject -> hasExplicitVersionedChanges(reader, requestContext)
                else -> false
            }
            is JsonToken.StartObject -> hasExplicitVersionedChanges(reader, requestContext)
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
        hasExplicitVersionedChanges(MarykYamlReader(marykYamlDocumentBody(doc)), requestContext)
    }.onFailure {
        it.rethrowIfFatal()
    }.getOrDefault(false)
}

private fun hasExplicitVersionedChanges(reader: IsJsonLikeReader, requestContext: RequestContext): Boolean {
    val values = DataObjectVersionedChange.Serializer.readJson(reader, requestContext)
    // Both export types have a key, and an omitted changes field defaults to an empty list.
    return values.original(DataObjectVersionedChange.changes.index) is List<*>
}

private fun detectVersionedProto(snapshot: ImportSnapshot, requestContext: RequestContext): Boolean {
    val bytes = snapshot.bytes()
    bytes.readProtoDataEnvelope()?.let { return it.includesHistory }
    if (bytes.firstOrNull() == 0.toByte()) return bytes.contentEquals(emptyHistoryProtoCorpus)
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

private inline fun <T> readSingleProtoRecord(
    bytes: ByteArray,
    envelope: ProtoDataEnvelope?,
    label: String,
    validate: (T) -> Unit,
    read: (length: Int, reader: () -> Byte) -> T,
): T {
    if (envelope != null) {
        val length = bytes.size - envelope.payloadOffset
        return readProtoPayload(bytes, envelope.payloadOffset, length, label) { reader ->
            read(length, reader)
        }.also(validate)
    }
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
    if (bytes.firstOrNull() == 0.toByte() &&
        (bytes.contentEquals(emptyCurrentProtoCorpus) || bytes.contentEquals(emptyHistoryProtoCorpus))
    ) {
        return DataImportScope.MULTIPLE
    }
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
