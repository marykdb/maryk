package maryk.datastore.shared

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.datastore.shared.migration.CurrentStorageFormatStamp
import maryk.datastore.shared.migration.migrationTargetIdentity

// The envelope evolves independently of the portable state record and allocation format.
private val StateArchiveMagic = "MARYK-STATE-3\n".encodeToByteArray()
private val LegacyStateArchiveMagic = "MARYK-STATE-2\n".encodeToByteArray()
private const val MaximumArchiveFrameBytes = 2 * MAX_ATOMIC_BYTES
internal const val MaximumArchiveSchemaBytes = 32 * 1024 * 1024
private const val ArchiveChecksumBytes = 32
private const val ArchiveHeaderBytes = 8
internal const val ArchivePayloadOffset = ArchiveChecksumBytes + ArchiveHeaderBytes
internal const val ManifestFrame = 1
internal const val RecordsFrame = 2
internal const val CompleteFrame = 3
internal const val SchemaFrame = 4

internal fun archiveModelsByName(dataModelsById: Map<UInt, IsRootDataModel>): Map<String, IsRootDataModel> =
    dataModelsById.values.associateBy { it.Meta.name }.also {
        if (it.keys.any { name -> !name.isPersistableModelName() }) {
            throw RequestException("Invalid archive model name")
        }
        if (it.size != dataModelsById.size) throw RequestException("State archive model names must be unique")
    }

/** V2 needs external source definitions. V3 includes them and is the default for new archives. */
enum class StateArchiveFormat { V2, V3 }

/**
 * Bounded binary state archive with chained SHA-256 checksums and a required completion frame.
 * [writeBytes] appends to private output. [publish] must durably finish and atomically publish it.
 * [beforeChunk] and [beforeComplete] run before writing their corresponding frames.
 * Supply encryption/compression through the transport when needed. Checksums do not authenticate
 * an archive against deliberate replacement. A failed writer is single-use; discard its output.
 * An overlapping call is rejected while the current operation continues.
 */
class StateBackupArchiveWriter(
    dataModelsById: Map<UInt, IsRootDataModel>,
    private val writeBytes: suspend (ByteArray) -> Unit,
    private val publish: suspend () -> Unit,
    private val beforeChunk: suspend (String) -> Unit = {},
    private val beforeComplete: suspend () -> Unit = {},
    private val format: StateArchiveFormat,
) : DataStoreStateBackupWriter {
    constructor(
        dataModelsById: Map<UInt, IsRootDataModel>,
        writeBytes: suspend (ByteArray) -> Unit,
        publish: suspend () -> Unit,
        beforeChunk: suspend (String) -> Unit,
        beforeComplete: suspend () -> Unit,
    ) : this(dataModelsById, writeBytes, publish, beforeChunk, beforeComplete, StateArchiveFormat.V3)

    constructor(
        dataModelsById: Map<UInt, IsRootDataModel>,
        writeBytes: suspend (ByteArray) -> Unit,
        publish: suspend () -> Unit,
    ) : this(dataModelsById, writeBytes, publish, {}, {})

    private val models = archiveModelsByName(dataModelsById)
    private val codec = StateBackupCodec(models)
    private val operationActive = atomic(false)
    private var started = false
    private var finished = false
    private var failed = false
    private var checksum = ByteArray(ArchiveChecksumBytes)
    private lateinit var order: StateBackupOrder

    private suspend fun frame(type: Int, fields: List<ByteArray>, payloadSize: Int = archivePayloadSize(fields)) {
        try {
            checksum = writeArchiveFrame(checksum, type, fields, payloadSize, writeBytes)
        } catch (error: Throwable) {
            failed = true
            throw error
        }
    }

    override suspend fun begin(manifest: DataStoreStateBackupManifest) = withOperation {
        check(!started && !failed) { "Archive writer is single-use" }
        started = true
        try {
            if (manifest.modelNames.size > 10_000 || manifest.formatVersion != DATA_STORE_STATE_BACKUP_FORMAT_VERSION ||
                manifest.modelNames.distinct().size != manifest.modelNames.size ||
                manifest.modelMajorVersions.keys != manifest.modelNames.toSet()
            ) throw RequestException("Invalid state archive manifest")
            val names = manifest.modelNames.toList()
            order = StateBackupOrder(names)
            val fields = mutableListOf(archiveInt(manifest.formatVersion.toInt()), archiveInt(names.size))
            for (name in names) {
                if (name.isEmpty() || models[name]?.Meta?.version?.major != manifest.modelMajorVersions.getValue(name)) throw RequestException("State archive model `$name` is not registered at its required version")
                fields.addLengthPrefixed(name.encodeToByteArray())
                fields += archiveInt(manifest.modelMajorVersions.getValue(name).toInt())
            }
            val payloadSize = archivePayloadSize(fields)
            val magic = if (format == StateArchiveFormat.V2) LegacyStateArchiveMagic else StateArchiveMagic
            writeBytes(magic.copyOf())
            checksum = CryptographyProvider.Default.get(SHA256).hasher().hash(magic)
            frame(ManifestFrame, fields, payloadSize)
            if (format == StateArchiveFormat.V3) writeSchemas(names)
        } catch (error: Throwable) { failed = true; throw error }
    }

    private suspend fun writeSchemas(names: List<String>) {
        var remaining = MaximumArchiveSchemaBytes
        for (name in names) {
            currentCoroutineContext().ensureActive()
            val model = models.getValue(name)
            val fields = archiveSchemaFields(model)
            val size = archivePayloadSize(fields)
            if (size > remaining) throw RequestException("State archive schemas exceed byte limit")
            remaining -= size
            frame(SchemaFrame, fields, size)
        }
    }

    internal suspend fun checkSourceModels(sources: Collection<IsRootDataModel>) {
        for (source in sources) {
            val name = source.Meta.name
            val registered = models[name] ?: throw RequestException("State archive model `$name` is not registered")
            if (source !== registered && !migrationTargetIdentity(source).contentEquals(migrationTargetIdentity(registered))) {
                throw RequestException("State archive model `$name` differs from the capture schema")
            }
        }
    }

    internal fun usesModel(model: IsRootDataModel) = models[model.Meta.name] === model

    /** Only capture's already validated, privately owned encodings may take this path. */
    internal suspend fun writeCaptured(chunk: DataStoreStateBackupChunk, encoded: List<ByteArray>) = writeChunk(chunk, encoded)

    override suspend fun write(chunk: DataStoreStateBackupChunk) = writeChunk(chunk, null)

    private suspend fun writeChunk(chunk: DataStoreStateBackupChunk, encoded: List<ByteArray>?) = withOperation {
        check(started && !finished && !failed) { "Archive writer is not active" }
        try {
            beforeChunk(chunk.modelName)
            order.startChunk(chunk.modelName)
            if (chunk.records.size > 1000) throw RequestException("Invalid state archive chunk")
            val fields = mutableListOf<ByteArray>()
            fields.addLengthPrefixed(chunk.modelName.encodeToByteArray())
            fields += archiveInt(chunk.records.size)
            if (encoded != null && encoded.size != chunk.records.size) throw RequestException("Invalid encoded state record count")
            if (chunk.allocations.isNotEmpty()) {
                val keys = chunk.records.mapTo(HashSet(chunk.records.size)) { it.key }
                if (chunk.allocations.keys.any { it !in keys }) throw RequestException("State allocations refer to a missing record")
            }
            var remaining = MAX_ATOMIC_BYTES
            for ((index, record) in chunk.records.withIndex()) {
                order.acceptKey(record.key)
                if (encoded == null) validateStateRecord(record)
                val allocations = snapshotStateAllocations(models.getValue(chunk.modelName), chunk.allocations[record.key].orEmpty())
                remaining -= stateAllocationBytes(allocations)
                val bytes = encoded?.get(index) ?: codec.encode(chunk.modelName, record, remaining)
                if (bytes.size > remaining) throw RequestException("Serialized state backup exceeds chunk byte limit")
                remaining -= bytes.size
                fields.addLengthPrefixed(bytes)
                fields += archiveInt(allocations.size)
                for ((reference, maximum) in allocations.entries.sortedBy { it.key }) {
                    fields.addLengthPrefixed(reference.bytes)
                    fields.addLengthPrefixed(maximum.bytes)
                }
            }
            frame(RecordsFrame, fields)
        } catch (error: Throwable) { failed = true; throw error }
    }

    override suspend fun complete() = withOperation {
        check(started && !finished && !failed) { "Archive writer is not active" }
        try {
            beforeComplete()
            frame(CompleteFrame, emptyList())
            currentCoroutineContext().ensureActive()
            publish()
            finished = true
        } catch (error: Throwable) { failed = true; throw error }
    }

    private suspend inline fun withOperation(action: () -> Unit) {
        check(operationActive.compareAndSet(false, true)) { "Another state archive writer operation is active" }
        try {
            action()
        } finally {
            operationActive.value = false
        }
    }
}

/** The original registry is available before the first records frame, even for an empty model. */
internal interface StateArchiveReader : DataStoreStateBackupReader {
    fun sourceModel(name: String): IsRootDataModel

    /** A verified identical target can decode fresh records directly into its own model objects. */
    suspend fun readWithTarget(
        targets: Map<String, IsRootDataModel>?,
        consumer: suspend (DataStoreStateBackupChunk) -> Unit,
    )

    override suspend fun read(consumer: suspend (DataStoreStateBackupChunk) -> Unit) = readWithTarget(null, consumer)
}

internal class ArchiveSchemas(
    val models: Map<String, IsRootDataModel>,
    val identities: Map<String, ByteArray> = emptyMap(),
)

/**
 * Opens a self-describing v3 archive using its embedded source definitions. All schemas
 * and identities are checked before the first record can reach a restore target.
 * [readBytes] returns up to the requested byte count, or empty at EOF.
 * Reads are bounded even for malformed lengths. The reader is consumed once and requires both
 * its completion frame and EOF. A late checksum failure can leave an isolated restore partial.
 */
suspend fun openStateBackupArchive(
    readBytes: suspend (Int) -> ByteArray,
): DataStoreStateBackupReader = openStateArchive(null, readBytes)

/**
 * Decode with the original typed definitions. V3 checks each supplied definition against
 * the archive. Legacy v2 has only names and major versions, so its original registry
 * must come from the same backup as the bytes. Never substitute the restore target.
 */
suspend fun openStateBackupArchive(
    dataModelsById: Map<UInt, IsRootDataModel>,
    readBytes: suspend (Int) -> ByteArray,
): DataStoreStateBackupReader = openStateArchive(archiveModelsByName(dataModelsById), readBytes)

private suspend fun openStateArchive(
    registered: Map<String, IsRootDataModel>?,
    readBytes: suspend (Int) -> ByteArray,
): DataStoreStateBackupReader {
    val input = StateArchiveInput(readBytes)
    val magic = input.exact(StateArchiveMagic.size)
    val legacy = magic.contentEquals(LegacyStateArchiveMagic)
    if (!legacy && !magic.contentEquals(StateArchiveMagic)) throw RequestException("Invalid state archive signature")
    if (legacy && registered == null) throw RequestException("State archive v2 requires its original source definitions")
    input.checksum = CryptographyProvider.Default.get(SHA256).hasher().hash(magic)
    val (type, bytes) = input.frame()
    if (type != ManifestFrame) throw RequestException("State archive is missing its manifest")
    val fields = ArchiveFields(bytes, ArchivePayloadOffset)
    val version = fields.int()
    if (version.toUInt() != DATA_STORE_STATE_BACKUP_FORMAT_VERSION) throw RequestException("Unsupported state archive format $version")
    val count = fields.int()
    if (count !in 0..10_000) throw RequestException("Invalid state archive model count")
    val names = mutableListOf<String>()
    val versions = mutableMapOf<String, UShort>()
    repeat(count) {
        val name = fields.bytes().decodeToString(throwOnInvalidSequence = true)
        val major = fields.int()
        if (name.isEmpty() || name in versions || major !in 0..65535) throw RequestException("Invalid state archive model definition")
        names += name
        versions[name] = major.toUShort()
    }
    fields.end()
    val schemas = if (legacy) ArchiveSchemas(checkNotNull(registered)) else input.readSchemas(names, registered)
    val models = schemas.models
    for (name in names) {
        val model = models[name] ?: throw RequestException("State archive model `$name` is not registered")
        if (model.Meta.version.major != versions.getValue(name)) {
            throw RequestException("State archive model `$name` has an incompatible major version")
        }
    }
    return object : StateArchiveReader {
        override fun sourceModel(name: String) = models.getValue(name)

        override val manifest: DataStoreStateBackupManifest
            get() = DataStoreStateBackupManifest(names.toList(), versions.toMap(), version.toUInt())
        private val consumed = atomic(false)
        override suspend fun readWithTarget(
            targets: Map<String, IsRootDataModel>?,
            consumer: suspend (DataStoreStateBackupChunk) -> Unit,
        ) {
            check(consumed.compareAndSet(false, true)) { "State archive reader is single-use" }
            val bindings = if (targets == null) models else models.mapValues { (name, source) ->
                val target = targets[name]
                val identity = schemas.identities[name]
                if (target != null && target !== source && identity != null &&
                    identity.contentEquals(migrationTargetIdentity(target))
                ) target else source
            }
            val codec = StateBackupCodec(bindings)
            val order = StateBackupOrder(names)
            while (true) {
                val (frameType, bytes) = input.frame()
                if (frameType == CompleteFrame) {
                    if (bytes.size != ArchivePayloadOffset || readBytes(1).isNotEmpty()) throw RequestException("State archive has trailing content")
                    return
                }
                if (frameType != RecordsFrame) throw RequestException("Unexpected state archive frame $frameType")
                val recordFields = ArchiveFields(bytes, ArchivePayloadOffset)
                val name = recordFields.bytes().decodeToString(throwOnInvalidSequence = true)
                order.startChunk(name)
                val records = recordFields.int()
                if (records !in 0..1000) throw RequestException("Invalid state archive record count")
                var remaining = MAX_ATOMIC_BYTES
                val allocations = mutableMapOf<Key<IsRootDataModel>, StateBackupAllocations>()
                val values = List(records) {
                    val value = recordFields.readSized { offset, length ->
                        if (length > remaining) throw RequestException("State archive chunk exceeds byte limit")
                        remaining -= length
                        codec.decode(name, bytes, offset, length)
                    }
                    order.acceptKey(value.key)
                    val count = recordFields.int()
                    if (count < 0 || count > remaining / 8) throw RequestException("Invalid state allocation count")
                    val collector = StateBackupAllocationCollector(bindings.getValue(name))
                    val seen = mutableSetOf<Bytes>()
                    repeat(count) {
                        val reference = recordFields.bytes()
                        val maximum = recordFields.bytes()
                        if (!seen.add(Bytes(reference))) throw RequestException("Duplicate state allocation reference")
                        collector.add(reference, maximum)
                    }
                    val maxima = collector.snapshot()
                    remaining -= stateAllocationBytes(maxima)
                    if (remaining < 0) throw RequestException("State archive chunk exceeds byte limit")
                    allocations[value.key] = maxima
                    value
                }
                recordFields.end()
                val chunk = DataStoreStateBackupChunk(name, values, allocations)
                val target = targets?.getValue(name)
                if (target != null && target === bindings.getValue(name)) {
                    // This reader owns the decoded values. The frame parser already
                    // checked byte limits, ordering and allocation encodings.
                    values.forEach(::validateStateRecord)
                    consumer(chunk)
                } else if (target != null) {
                    consumer(prepareStateBackupChunk(target, chunk))
                } else consumer(chunk)
            }
        }
    }
}

internal suspend fun StateArchiveInput.readSchemas(
    names: List<String>,
    registered: Map<String, IsRootDataModel>?,
): ArchiveSchemas {
    val definitions = mutableMapOf<String, StoredModelDefinitionBytes>()
    val identities = mutableMapOf<String, ByteArray>()
    var remaining = MaximumArchiveSchemaBytes
    for (name in names) {
        currentCoroutineContext().ensureActive()
        val (type, bytes) = frame()
        if (type != SchemaFrame) throw RequestException("Missing state archive schema for `$name`")
        val size = bytes.size - ArchivePayloadOffset
        if (size > remaining) throw RequestException("State archive schemas exceed byte limit")
        remaining -= size
        val fields = ArchiveFields(bytes, ArchivePayloadOffset)
        if (!fields.bytes().contentEquals(CurrentStorageFormatStamp)) {
            throw RequestException("Unsupported state archive schema codec for `$name`")
        }
        val identity = fields.bytes()
        if (identity.size != ArchiveChecksumBytes) throw RequestException("Invalid state archive schema identity for `$name`")
        identities[name] = identity
        definitions[name] = StoredModelDefinitionBytes(fields.bytes(), fields.bytes().takeIf { it.isNotEmpty() })
        fields.end()
    }

    // Resolve cross-model references against the archived roots, never against the target.
    val context = StoredModelDefinitionsContext()
    val decoded = loadStoredModelDefinitions(names) { name ->
        definitions.getValue(name).decode(context, CurrentStorageFormatStamp).also {
            if (it.Meta.name != name) throw RequestException("Unexpected state archive schema for `$name`")
        }
    }
    for (name in names) {
        currentCoroutineContext().ensureActive()
        val identity = identities.getValue(name)
        if (!identity.contentEquals(migrationTargetIdentity(decoded.getValue(name)))) {
            throw RequestException("State archive schema identity mismatch for `$name`")
        }
        if (registered != null) {
            val model = registered[name] ?: throw RequestException("State archive model `$name` is not registered")
            if (!identity.contentEquals(migrationTargetIdentity(model))) {
                throw RequestException("Supplied source definition for `$name` differs from the state archive")
            }
        }
    }
    return ArchiveSchemas(registered ?: decoded, identities)
}

internal class StateArchiveInput(private val read: suspend (Int) -> ByteArray) {
    var checksum = ByteArray(ArchiveChecksumBytes)

    suspend fun exact(size: Int): ByteArray = ByteArray(size).also { fill(it, 0) }

    private suspend fun fill(result: ByteArray, offset: Int) {
        var position = offset
        while (position < result.size) {
            val remaining = result.size - position
            val bytes = read(remaining)
            if (bytes.isEmpty() || bytes.size > remaining) throw RequestException("Truncated or invalid state archive stream")
            bytes.copyInto(result, position)
            position += bytes.size
        }
    }

    suspend fun frame(maxBytes: Int = MaximumArchiveFrameBytes): Pair<Int, ByteArray> {
        val header = exact(ArchiveHeaderBytes)
        val fields = ArchiveFields(header)
        val type = fields.int()
        val length = fields.int()
        if (length !in 0..maxBytes) throw RequestException("State archive frame length is out of bounds")
        val frame = checksumFrameBuffer(checksum, header, length)
        fill(frame, ArchivePayloadOffset)
        val expected = exact(ArchiveChecksumBytes)
        val actual = CryptographyProvider.Default.get(SHA256).hasher().hash(frame)
        if (!actual.contentEquals(expected)) throw RequestException("State archive checksum mismatch")
        checksum = actual
        return type to frame
    }
}

private fun checksumFrameBuffer(checksum: ByteArray, header: ByteArray, payloadSize: Int): ByteArray =
    ByteArray(ArchivePayloadOffset + payloadSize).also {
        checksum.copyInto(it)
        header.copyInto(it, ArchiveChecksumBytes)
    }

internal fun archiveInt(value: Int): ByteArray = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }
internal fun MutableList<ByteArray>.addLengthPrefixed(bytes: ByteArray) {
    add(archiveInt(bytes.size))
    add(bytes)
}
internal fun archivePayloadSize(fields: List<ByteArray>): Int {
    val size = fields.sumOf { it.size.toLong() }
    if (size > MaximumArchiveFrameBytes) throw RequestException("State archive frame exceeds byte limit")
    return size.toInt()
}
internal class ArchiveFields(private val bytes: ByteArray, private var offset: Int = 0) {
    fun int(): Int {
        if (bytes.size - offset < 4) throw RequestException("Truncated state archive field")
        var value = 0
        repeat(4) { value = (value shl 8) or (bytes[offset++].toInt() and 255) }
        return value
    }
    fun bytes(): ByteArray = readSized { start, length -> bytes.copyOfRange(start, start + length) }
    fun <T> readSized(read: (start: Int, length: Int) -> T): T {
        val length = int()
        if (length < 0 || length > bytes.size - offset) throw RequestException("Invalid state archive field length")
        val start = offset
        offset += length
        return read(start, length)
    }
    fun end() {
        if (offset != bytes.size) throw RequestException("Unexpected state archive fields")
    }
}

internal suspend fun writeArchiveFrame(
    checksum: ByteArray, type: Int, fields: List<ByteArray>, payloadSize: Int, writeBytes: suspend (ByteArray) -> Unit,
): ByteArray {
    val header = archiveInt(type) + archiveInt(payloadSize)
    val frame = checksumFrameBuffer(checksum, header, payloadSize)
    var offset = ArchivePayloadOffset
    for (field in fields) {
        field.copyInto(frame, offset)
        offset += field.size
    }
    val next = CryptographyProvider.Default.get(SHA256).hasher().hash(frame)
    // Replace the previous checksum prefix with the new checksum suffix in the same buffer.
    frame.copyInto(frame, startIndex = ArchiveChecksumBytes)
    next.copyInto(frame, ArchiveHeaderBytes + payloadSize)
    writeBytes(frame)
    return next
}

internal suspend fun archiveSchemaFields(model: IsRootDataModel): List<ByteArray> {
    val definition = encodeStoredModelDefinition(model)
    val fields = mutableListOf<ByteArray>()
    fields.addLengthPrefixed(CurrentStorageFormatStamp)
    fields.addLengthPrefixed(migrationTargetIdentity(model))
    fields.addLengthPrefixed(definition.model)
    fields.addLengthPrefixed(definition.dependents ?: byteArrayOf())
    return fields
}
