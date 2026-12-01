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

private val StateArchiveMagic = "MARYK-STATE-2\n".encodeToByteArray()
private const val MaximumArchiveFrameBytes = 2 * MAX_ATOMIC_BYTES
private const val ArchiveChecksumBytes = 32
private const val ArchiveHeaderBytes = 8
private const val ArchivePayloadOffset = ArchiveChecksumBytes + ArchiveHeaderBytes
private const val ManifestFrame = 1
private const val RecordsFrame = 2
private const val CompleteFrame = 3

private fun archiveModelsByName(dataModelsById: Map<UInt, IsRootDataModel>): Map<String, IsRootDataModel> =
    dataModelsById.values.associateBy { it.Meta.name }.also {
        if (it.size != dataModelsById.size) throw RequestException("State archive model names must be unique")
    }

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
    private val beforeChunk: suspend (String) -> Unit,
    private val beforeComplete: suspend () -> Unit,
) : DataStoreStateBackupWriter {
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
        val header = archiveInt(type) + archiveInt(payloadSize)
        val frame = checksumFrameBuffer(checksum, header, payloadSize)
        var offset = ArchivePayloadOffset
        for (field in fields) {
            field.copyInto(frame, offset)
            offset += field.size
        }
        val next = CryptographyProvider.Default.get(SHA256).hasher().hash(frame)
        try {
            // Replace the previous checksum prefix with the new checksum suffix in the same buffer.
            frame.copyInto(frame, startIndex = ArchiveChecksumBytes)
            next.copyInto(frame, ArchiveHeaderBytes + payloadSize)
            writeBytes(frame)
            checksum = next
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
            order = StateBackupOrder(manifest.modelNames)
            val fields = mutableListOf(archiveInt(manifest.formatVersion.toInt()), archiveInt(manifest.modelNames.size))
            for (name in manifest.modelNames) {
                if (name.isEmpty() || models[name]?.Meta?.version?.major != manifest.modelMajorVersions.getValue(name)) throw RequestException("State archive model `$name` is not registered at its required version")
                fields.addLengthPrefixed(name.encodeToByteArray())
                fields += archiveInt(manifest.modelMajorVersions.getValue(name).toInt())
            }
            val payloadSize = archivePayloadSize(fields)
            writeBytes(StateArchiveMagic.copyOf())
            checksum = CryptographyProvider.Default.get(SHA256).hasher().hash(StateArchiveMagic)
            frame(ManifestFrame, fields, payloadSize)
        } catch (error: Throwable) { failed = true; throw error }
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

/**
 * Opens one finite archive. [readBytes] returns up to the requested byte count, or empty at EOF.
 * Reads are bounded even for malformed lengths. The reader is consumed once and requires both
 * its completion frame and EOF. A late checksum failure can leave an isolated restore partial.
 */
suspend fun openStateBackupArchive(
    dataModelsById: Map<UInt, IsRootDataModel>,
    readBytes: suspend (Int) -> ByteArray,
): DataStoreStateBackupReader {
    val models = archiveModelsByName(dataModelsById)
    val input = StateArchiveInput(readBytes)
    val magic = input.exact(StateArchiveMagic.size)
    if (!magic.contentEquals(StateArchiveMagic)) throw RequestException("Invalid state archive signature")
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
    for (name in names) {
        val model = models[name] ?: throw RequestException("State archive model `$name` is not registered")
        if (model.Meta.version.major != versions.getValue(name)) {
            throw RequestException("State archive model `$name` has an incompatible major version")
        }
    }
    val codec = StateBackupCodec(models)
    return object : DataStoreStateBackupReader {
        override val manifest: DataStoreStateBackupManifest
            get() = DataStoreStateBackupManifest(names.toList(), versions.toMap(), version.toUInt())
        private val consumed = atomic(false)
        override suspend fun read(consumer: suspend (DataStoreStateBackupChunk) -> Unit) {
            check(consumed.compareAndSet(false, true)) { "State archive reader is single-use" }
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
                    val collector = StateBackupAllocationCollector(models.getValue(name))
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
                consumer(DataStoreStateBackupChunk(name, values, allocations))
            }
        }
    }
}

private class StateArchiveInput(private val read: suspend (Int) -> ByteArray) {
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

    suspend fun frame(): Pair<Int, ByteArray> {
        val header = exact(ArchiveHeaderBytes)
        val fields = ArchiveFields(header)
        val type = fields.int()
        val length = fields.int()
        if (length !in 0..MaximumArchiveFrameBytes) throw RequestException("State archive frame length is out of bounds")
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

private fun archiveInt(value: Int): ByteArray = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }
private fun MutableList<ByteArray>.addLengthPrefixed(bytes: ByteArray) {
    add(archiveInt(bytes.size))
    add(bytes)
}
private fun archivePayloadSize(fields: List<ByteArray>): Int {
    val size = fields.sumOf { it.size.toLong() }
    if (size > MaximumArchiveFrameBytes) throw RequestException("State archive frame exceeds byte limit")
    return size.toInt()
}
private class ArchiveFields(private val bytes: ByteArray, private var offset: Int = 0) {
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
