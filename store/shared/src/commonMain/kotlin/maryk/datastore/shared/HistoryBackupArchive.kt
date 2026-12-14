package maryk.datastore.shared

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Bytes

private val historyMagic = "MARYK-HISTORY-1\n".encodeToByteArray()

private fun MutableList<ByteArray>.addVersion(value: ULong) {
    add(archiveInt((value shr 32).toInt()))
    add(archiveInt(value.toInt()))
}

private fun ArchiveFields.version() = (int().toUInt().toULong() shl 32) or int().toUInt().toULong()

private class HistoryCounts {
    var records = 0uL
    var revisions = 0uL
    fun include(size: Int) {
        records++
        revisions += size.toULong()
    }
}

/** Capture to private output. Only [publish] may make the completed archive visible. */
suspend fun IsDataStore.backupHistoryArchive(
    writeBytes: suspend (ByteArray) -> Unit,
    publish: suspend () -> Unit,
    snapshotVersion: ULong? = null,
): DataStoreBackupManifest {
    val models = archiveModelsByName(dataModelsById)
    val codec = RestoreCodec(models)
    val counts = linkedMapOf<String, HistoryCounts>()
    var checksum = CryptographyProvider.Default.get(SHA256).hasher().hash(historyMagic)
    suspend fun frame(type: Int, fields: List<ByteArray>) {
        currentCoroutineContext().ensureActive()
        val size = fields.sumOf { it.size.toLong() }
        if (size > DEFAULT_HISTORY_BYTES_PER_RECORD) throw RequestException("History archive frame exceeds byte limit")
        checksum = writeArchiveFrame(checksum, type, fields, size.toInt(), writeBytes)
    }
    return backup(object : DataStoreBackupWriter {
        override suspend fun begin(manifest: DataStoreBackupManifest) {
            if (manifest.modelNames.size > 10_000) throw RequestException("Too many history models")
            val fields = mutableListOf(archiveInt(manifest.formatVersion.toInt()))
            fields.addVersion(manifest.snapshotVersion)
            fields.add(archiveInt(manifest.modelNames.size))
            for (name in manifest.modelNames) {
                counts[name] = HistoryCounts()
                fields.addLengthPrefixed(name.encodeToByteArray())
            }
            archivePayloadSize(fields)
            writeBytes(historyMagic.copyOf())
            frame(ManifestFrame, fields)
            var remaining = MaximumArchiveSchemaBytes
            for (name in manifest.modelNames) {
                val schema = archiveSchemaFields(models.getValue(name))
                remaining -= archivePayloadSize(schema)
                if (remaining < 0) throw RequestException("History schemas exceed byte limit")
                frame(SchemaFrame, schema)
            }
        }

        override suspend fun write(chunk: DataStoreBackupChunk) {
            for (record in chunk.records) {
                val fields = mutableListOf<ByteArray>()
                fields.addLengthPrefixed(chunk.modelName.encodeToByteArray())
                fields.addLengthPrefixed(codec.encode(chunk.modelName, record, DEFAULT_HISTORY_BYTES_PER_RECORD))
                val allocations = chunk.allocations[record.key]
                fields.add(archiveInt(allocations?.size ?: -1))
                allocations?.forEach { (version, maxima) ->
                    fields.addVersion(version)
                    fields.add(archiveInt(maxima.size))
                    for ((reference, maximum) in maxima) {
                        fields.addLengthPrefixed(reference.bytes)
                        fields.addLengthPrefixed(maximum.bytes)
                    }
                }
                frame(RecordsFrame, fields)
                counts.getValue(chunk.modelName).include(record.changes.size)
            }
        }

        override suspend fun complete() {
            val fields = mutableListOf<ByteArray>()
            for (count in counts.values) {
                fields.addVersion(count.records)
                fields.addVersion(count.revisions)
            }
            frame(CompleteFrame, fields)
            currentCoroutineContext().ensureActive()
            publish()
        }
    }, snapshotVersion)
}

/**
 * Restore an archive into an isolated store with matching source definitions.
 * [readBytes] returns up to the requested length, or empty at EOF. The standard
 * history restore stages and verifies the whole stream before replay begins.
 */
suspend fun IsDataStore.restoreHistoryArchive(
    options: DataStoreRestoreOptions = DataStoreRestoreOptions(),
    readBytes: suspend (Int) -> ByteArray,
): DataStoreRestoreResult {
    val input = StateArchiveInput(readBytes)
    if (!input.exact(historyMagic.size).contentEquals(historyMagic)) throw RequestException("Invalid history archive signature")
    input.checksum = CryptographyProvider.Default.get(SHA256).hasher().hash(historyMagic)
    val (type, header) = input.frame()
    if (type != ManifestFrame) throw RequestException("Missing history manifest")
    val fields = ArchiveFields(header, ArchivePayloadOffset)
    if (fields.int().toUInt() != DATA_STORE_BACKUP_FORMAT_VERSION) throw RequestException("Unsupported history format")
    val cutoff = fields.version()
    val size = fields.int()
    if (size !in 0..10_000) throw RequestException("Invalid history model count")
    val counts = linkedMapOf<String, HistoryCounts>()
    repeat(size) {
        val name = fields.bytes().decodeToString(throwOnInvalidSequence = true)
        if (name.isEmpty() || counts.put(name, HistoryCounts()) != null) throw RequestException("Invalid history model name")
    }
    fields.end()
    val names = counts.keys.toList()
    val models = input.readSchemas(names, archiveModelsByName(dataModelsById)).models
    val codec = RestoreCodec(models)
    return restore(object : DataStoreBackupReader {
        override val manifest = DataStoreBackupManifest(
            snapshotVersion = cutoff, modelNames = names,
            modelMajorVersions = names.associateWith { models.getValue(it).Meta.version.major },
        )

        override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
            while (true) {
                currentCoroutineContext().ensureActive()
                val (kind, bytes) = input.frame(DEFAULT_HISTORY_BYTES_PER_RECORD)
                val row = ArchiveFields(bytes, ArchivePayloadOffset)
                if (kind == CompleteFrame) {
                    for (count in counts.values) {
                        if (row.version() != count.records || row.version() != count.revisions) {
                            throw RequestException("History archive count mismatch")
                        }
                    }
                    row.end()
                    if (readBytes(1).isNotEmpty()) throw RequestException("Trailing history archive content")
                    return
                }
                if (kind != RecordsFrame) throw RequestException("Unexpected history archive frame")
                val name = row.bytes().decodeToString(throwOnInvalidSequence = true)
                val count = counts[name] ?: throw RequestException("Unknown history model")
                val record = codec.decode(name, row.bytes())
                val events = row.int()
                if (events < -1) throw RequestException("Invalid history allocation count")
                val allocations = if (events == -1) emptyMap() else mapOf(record.key to row.allocations(events))
                row.end()
                count.include(record.changes.size)
                consumer(DataStoreBackupChunk(name, listOf(record), allocations))
            }
        }
    }, requireEmpty = true, options = options)
}

private fun ArchiveFields.allocations(events: Int): HistoryBackupAllocations = buildMap {
    repeat(events) {
        val version = version()
        val count = int()
        if (count < 0 || containsKey(version)) throw RequestException("Invalid history allocation event")
        val maxima = mutableMapOf<Bytes, Bytes>()
        repeat(count) {
            if (maxima.put(Bytes(bytes()), Bytes(bytes())) != null) throw RequestException("Duplicate allocation reference")
        }
        put(version, maxima)
    }
}
