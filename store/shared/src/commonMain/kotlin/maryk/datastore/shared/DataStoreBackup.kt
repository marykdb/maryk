package maryk.datastore.shared

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.processors.datastore.StorageTypeEnum
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.MAX_ATOMIC_OPERATIONS
import maryk.core.query.requests.get
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.values.Values
import maryk.datastore.shared.helpers.isStrictlyIncreasingBy
import maryk.datastore.shared.migration.hasLegacyIncrementingMapStorage
import maryk.lib.bytes.combineToByteArray

const val DATA_STORE_BACKUP_FORMAT_VERSION = 4u
/** Maximum complete version history retained for one record during backup or export. */
const val DEFAULT_HISTORY_VERSIONS_PER_RECORD = 10_000u
const val DEFAULT_HISTORY_BYTES_PER_RECORD = 64 * 1024 * 1024
private const val HISTORY_BACKUP_SCAN_PAGE_SIZE = 250u

/** Metadata written before the chunks of a portable logical backup. */
data class DataStoreBackupManifest(
    val formatVersion: UInt = DATA_STORE_BACKUP_FORMAT_VERSION,
    val snapshotVersion: ULong,
    val modelNames: List<String>,
    /** Major schema versions required to safely decode each model's stored references. */
    val modelMajorVersions: Map<String, UShort> = emptyMap(),
    val includesVersionHistory: Boolean = true,
)

/** One bounded model-specific block in a portable logical backup. */
data class DataStoreBackupChunk(
    val modelName: String,
    val records: List<DataObjectVersionedChange<IsRootDataModel>>,
    /** Required for every record of a model with incrementing maps, even when empty. */
    val allocations: Map<Key<IsRootDataModel>, HistoryBackupAllocations>,
) {
    constructor(modelName: String, records: List<DataObjectVersionedChange<IsRootDataModel>>) :
        this(modelName, records, emptyMap())

    @Deprecated("Use the copy overload with allocation metadata", level = DeprecationLevel.HIDDEN)
    fun copy(
        modelName: String = this.modelName,
        records: List<DataObjectVersionedChange<IsRootDataModel>> = this.records,
    ): DataStoreBackupChunk = DataStoreBackupChunk(modelName, records, allocations)
}

/**
 * Optional provider for an exact creation and a complete live head co-read with
 * the guarded schema. The caller still verifies history and the final inventory.
 */
interface HistoryBackupSnapshotSource {
    suspend fun readBackupSnapshots(
        model: IsRootDataModel, key: Key<IsRootDataModel>, creation: ULong, last: ULong, deleted: Boolean,
    ): HistoryBackupSnapshots?
}

data class HistoryBackupSnapshots(
    val creation: ValuesWithMetaData<IsRootDataModel>,
    val head: ValuesWithMetaData<IsRootDataModel>,
)

/**
 * Streaming destination. Implementations can write files, object storage, or a network stream.
 *
 * A backup is complete only after [complete] returns. Writers should keep incomplete output
 * unpublished and use durable storage, checksums, and atomic publication where required.
 */
interface DataStoreBackupWriter {
    suspend fun begin(manifest: DataStoreBackupManifest)
    suspend fun write(chunk: DataStoreBackupChunk)
    suspend fun complete()
}

/** Streaming source for a backup previously written through [DataStoreBackupWriter]. */
interface DataStoreBackupReader {
    val manifest: DataStoreBackupManifest

    /**
     * Deliver the complete archive in order. Await each call before starting the next one,
     * propagate failures and reject incomplete input. The consumer is valid only during [read].
     */
    suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit)
}

private enum class ReaderPhase { Ready, Consuming, Closed }

/** A reader may catch a callback exception. It must never turn a failed restore into success. */
internal suspend fun <T> readBackupChunks(
    read: suspend (suspend (T) -> Unit) -> Unit,
    consume: suspend (T) -> Unit,
) {
    val phase = atomic(ReaderPhase.Ready)
    val failure = atomic<Throwable?>(null)
    fun reject(cause: Throwable): Nothing {
        failure.compareAndSet(null, cause)
        throw checkNotNull(failure.value)
    }

    val finished: ReaderPhase
    try {
        read { chunk ->
            if (!phase.compareAndSet(ReaderPhase.Ready, ReaderPhase.Consuming)) {
                reject(RequestException("Backup reader invoked the consumer concurrently or after it returned"))
            }
            try {
                failure.value?.let { throw it }
                consume(chunk)
            } catch (cause: Throwable) {
                reject(cause)
            } finally {
                phase.compareAndSet(ReaderPhase.Consuming, ReaderPhase.Ready)
            }
        }
    } finally {
        finished = phase.getAndSet(ReaderPhase.Closed)
    }
    failure.value?.let { throw it }
    if (finished == ReaderPhase.Consuming) throw RequestException("Backup reader did not await its consumer")
}

data class DataStoreRestoreResult(
    val models: Int,
    val records: ULong,
)

/**
 * Captures a read boundary for stores with historic reads.
 *
 * Stores must supply an authoritative watermark. Callers may alternatively pass
 * an explicit cluster version to [backup].
 */
suspend fun IsDataStore.captureSnapshotVersion(): ULong {
    if (!keepAllVersions) {
        throw RequestException("Point-in-time snapshots require keepAllVersions")
    }
    if (!supportsSnapshotVersion) {
        throw RequestException(
            "Data store does not provide an authoritative snapshot version; " +
                "pass an explicit cluster-authoritative snapshotVersion"
        )
    }
    return (this as SnapshotVersionProvider).captureSnapshotVersion()
}

/**
 * Streams a versioned, point-in-time logical backup.
 *
 * [snapshotVersion] is exclusive. To include a particular revision, pass a
 * boundary strictly after that revision. With no explicit boundary, the store
 * captures one before reading the data.
 *
 * The format is additive and versioned. Records are emitted in bounded chunks and
 * scans resume through opaque cursors.
 */
suspend fun IsDataStore.backup(
    writer: DataStoreBackupWriter,
    snapshotVersion: ULong? = null,
    batchSize: UInt = HISTORY_BACKUP_SCAN_PAGE_SIZE,
): DataStoreBackupManifest = backup(
    writer,
    snapshotVersion,
    batchSize,
    DEFAULT_HISTORY_VERSIONS_PER_RECORD,
)

/**
 * Streams a versioned, point-in-time logical backup with a bound for one record's history.
 *
 * [snapshotVersion] is exclusive, as in the three-argument overload.
 *
 * A record exceeding [maxHistoryVersionsPerRecord] stops the incomplete backup before it can
 * silently omit older versions.
 */
suspend fun IsDataStore.backup(
    writer: DataStoreBackupWriter,
    snapshotVersion: ULong?,
    batchSize: UInt,
    maxHistoryVersionsPerRecord: UInt,
): DataStoreBackupManifest = backup(writer, snapshotVersion, batchSize, maxHistoryVersionsPerRecord, DEFAULT_HISTORY_BYTES_PER_RECORD)

/** Also limits the materialized revision payload required for a single record. */
suspend fun IsDataStore.backup(
    writer: DataStoreBackupWriter,
    snapshotVersion: ULong?,
    batchSize: UInt,
    maxHistoryVersionsPerRecord: UInt,
    maxHistoryBytesPerRecord: Int,
): DataStoreBackupManifest {
    require(batchSize > 0u) { "Backup batch size must be at least 1" }
    require(maxHistoryVersionsPerRecord > 0u) { "Backup history limit must be at least 1" }
    require(maxHistoryBytesPerRecord > 0) { "Backup history byte limit must be at least 1" }
    if (!keepAllVersions) {
        throw RequestException("Portable point-in-time backup requires keepAllVersions")
    }

    val effectiveSnapshotVersion = snapshotVersion ?: captureSnapshotVersion()
    val models = dataModelsById.entries.sortedBy { it.key }.map { it.value }
    val allocationSource = (this as? HistoryBackupAllocationSource)?.takeIf { it.supportsHistoryAllocations }
    if (allocationSource == null && models.any { it.hasLegacyIncrementingMapStorage() }) {
        throw RequestException("This datastore cannot export versioned incrementing-map watermarks")
    }
    val manifest = DataStoreBackupManifest(
        snapshotVersion = effectiveSnapshotVersion,
        modelNames = models.map { it.Meta.name },
        modelMajorVersions = models.associate { it.Meta.name to it.Meta.version.major },
    )
    if (effectiveSnapshotVersion == 0uL || models.isEmpty()) {
        currentCoroutineContext().ensureActive()
        writer.begin(manifest)
        currentCoroutineContext().ensureActive()
        writer.complete()
        return manifest
    }
    // The backup boundary is exclusive. Scan and GetChanges both take an inclusive end.
    val lastIncludedVersion = effectiveSnapshotVersion - 1uL
    val codec = RestoreCodec(models.associateBy { it.Meta.name })
    val chunkByteTarget = minOf(maxHistoryBytesPerRecord, DEFAULT_HISTORY_BYTES_PER_RECORD).toLong()
    withVerifiedRecordInventory {
        currentCoroutineContext().ensureActive()
        writer.begin(manifest)
        for (model in models) {
            verifyHistoryCoverage(model, lastIncludedVersion)
            val tracksAllocations = model.hasLegacyIncrementingMapStorage()
            val pending = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
            val pendingAllocations = mutableMapOf<Key<IsRootDataModel>, HistoryBackupAllocations>()
            var chunkBytes = 0L
            suspend fun flush() {
                if (pending.isEmpty()) return
                val records = pending.toList()
                validateBackupRecords(model.Meta.name, records, effectiveSnapshotVersion)
                writer.write(DataStoreBackupChunk(model.Meta.name, records, pendingAllocations.toMap()))
                pending.clear()
                pendingAllocations.clear()
                chunkBytes = 0L
            }
            scanWithEvidence(model, lastIncludedVersion, minOf(batchSize, HISTORY_BACKUP_SCAN_PAGE_SIZE), filterSoftDeleted = false,
                select = model.graph { emptyList() },
                materialize = { value ->
                    val snapshots = (this@backup as? HistoryBackupSnapshotSource)?.readBackupSnapshots(
                        model, value.key, value.firstVersion, value.lastVersion, value.isDeleted,
                    )
                    val history = readCompleteRecordHistory(model, value.key, lastIncludedVersion, maxHistoryVersionsPerRecord,
                        select = null, maxHistoryBytes = maxHistoryBytesPerRecord, exactCreation = snapshots?.creation)
                        ?: throw RequestException("Backup record ${value.key} is missing its history")
                    val record = verifyBackupHistoryAtCutoff(model, history, lastIncludedVersion, maxHistoryVersionsPerRecord, snapshots?.head)
                    if (record.changes.first().version != value.firstVersion) {
                        throw RequestException("Backup record creation version differs from the scanned record")
                    }
                    val allocations = if (tracksAllocations) {
                        requireNotNull(allocationSource).readHistoryAllocations(
                            model, record.key, record.changes.first().version, lastIncludedVersion, maxHistoryVersionsPerRecord,
                        )
                    } else null
                    codec.measureBackupHistory(model.Meta.name, record, allocations)
                },
                encodeEvidence = { it.digest },
                consumeRecord = { (record, allocations, _, serializedBytes) ->
                    if (pending.size.toUInt() >= batchSize || chunkBytes + serializedBytes > chunkByteTarget) flush()
                    pending += record
                    if (allocations != null) pendingAllocations[record.key] = allocations
                    chunkBytes += serializedBytes
                },
            )
            flush()
        }
    }
    writer.complete()
    return manifest
}

private data class MeasuredHistoryBackupRecord(
    val record: DataObjectVersionedChange<IsRootDataModel>,
    val allocations: HistoryBackupAllocations?,
    val digest: ByteArray,
    val serializedBytes: Long,
)

private suspend fun RestoreCodec.measureBackupHistory(
    modelName: String,
    record: DataObjectVersionedChange<IsRootDataModel>,
    allocations: HistoryBackupAllocations?,
): MeasuredHistoryBackupRecord {
    val hasher = CryptographyProvider.Default.get(SHA256).hasher()
    var digest = ByteArray(32)
    var serializedBytes = 0L
    // Serialize one revision at a time so a long history needs no second full copy.
    for (revision in record.changes) {
        currentCoroutineContext().ensureActive()
        // Write the digest prefix and encoded properties in the same buffer.
        val prefix = digest.copyOf(digest.size + 1)
        val bytes = encode(modelName, record.copy(changes = listOf(revision)), Int.MAX_VALUE, prefix)
        // The repeated record envelope conservatively covers a combined record.
        serializedBytes += bytes.size - prefix.size
        digest = hasher.hash(bytes)
    }
    for ((version, entries) in allocations.orEmpty().entries.sortedBy { it.key }) {
        val fields = mutableListOf(digest, byteArrayOf(1), version.toByteArray(), entries.size.toVarBytes())
        for ((reference, maximum) in entries.entries.sortedBy { it.key }) {
            fields += reference.size.toVarBytes()
            fields += reference.bytes
            fields += maximum.size.toVarBytes()
            fields += maximum.bytes
        }
        val evidence = combineToByteArray(*fields.toTypedArray())
        serializedBytes += evidence.size - digest.size
        digest = hasher.hash(evidence)
    }
    return MeasuredHistoryBackupRecord(record, allocations, digest, serializedBytes)
}

/**
 * Restores versioned backup chunks through the normal replication path.
 *
 * By default the addressed models must be empty, avoiding accidental merges.
 * Merging rejects a revision that would overwrite a different lifetime of a record key.
 * Restore validates input before replaying bounded requests in global version order. It uses
 * bounded serialized staging so every reader is consumed exactly once before replay.
 * Keep the target isolated from other writers and publish it only after this function succeeds.
 */
suspend fun IsDataStore.restore(
    reader: DataStoreBackupReader,
    requireEmpty: Boolean = true,
): DataStoreRestoreResult = restore(reader, requireEmpty, DataStoreRestoreOptions())

/** Restore with explicit resource bounds. The original overload and backup format remain unchanged. */
suspend fun IsDataStore.restore(
    reader: DataStoreBackupReader,
    requireEmpty: Boolean,
    options: DataStoreRestoreOptions,
): DataStoreRestoreResult {
    if (!keepAllVersions) {
        throw RequestException("Portable backup restore requires keepAllVersions")
    }
    val inputManifest = reader.manifest
    val manifest = inputManifest.copy(
        modelNames = inputManifest.modelNames.toList(),
        modelMajorVersions = inputManifest.modelMajorVersions.toMap(),
    )
    if (manifest.formatVersion !in 3u..DATA_STORE_BACKUP_FORMAT_VERSION) {
        throw RequestException("Unsupported backup format version ${manifest.formatVersion}")
    }
    if (!manifest.includesVersionHistory) {
        throw RequestException("Backup does not contain version history")
    }
    if (manifest.modelNames.size != manifest.modelNames.toSet().size) {
        throw RequestException("Backup manifest contains duplicate model names")
    }
    if (manifest.modelMajorVersions.keys != manifest.modelNames.toSet()) {
        throw RequestException("Backup manifest has incomplete model version information")
    }

    val models = manifest.modelNames.associateWith { modelName ->
        val modelId = dataModelIdsByString[modelName]
            ?: throw RequestException("Backup model `$modelName` is not registered")
        dataModelsById[modelId]
            ?: throw RequestException("Backup model `$modelName` is not registered")
    }.also { registeredModels ->
        registeredModels.forEach { (modelName, model) ->
            if (model.Meta.version.major != manifest.modelMajorVersions.getValue(modelName)) {
                throw RequestException(
                    "Backup model `$modelName` requires major version " +
                        "${manifest.modelMajorVersions.getValue(modelName)}, but target has ${model.Meta.version.major}"
                )
            }
        }
    }

    if (manifest.formatVersion == 3u && models.values.any { it.hasLegacyIncrementingMapStorage() }) {
        throw RequestException("History backup format 3 omits incrementing-map allocation evidence. Restore requires a format 4 backup.")
    }

    val target = (this as? VersionedRestoreDataStore)?.takeIf { it.restoreCapabilities != null }
        ?: throw RequestException("This datastore does not support atomic version-group restore")

    if (models.values.any { it.hasLegacyIncrementingMapStorage() } &&
        (this as? HistoryBackupAllocationSource)?.supportsHistoryAllocations != true
    ) throw RequestException("This datastore cannot restore versioned incrementing-map watermarks")

    if (requireEmpty) {
        for (model in models.values) verifyEmptyRestoreTarget(model)
    }

    val codec = RestoreCodec(dataModelsById.values.associateBy { it.Meta.name })
    val staged = StagedBackupReader(codec, options)
    val uniqueMergeModels = if (requireEmpty) emptySet() else models.values.filterTo(mutableSetOf()) { it.mayContainUniqueValues() }
    val uniqueOwnership = if (uniqueMergeModels.isEmpty()) null else HistoryMergeUniqueOwnership()
    val creationVerifier = (restoreTargetAbsenceVerifier as? RestoreTargetCreationVerifier)
        ?.takeIf { requireEmpty && it.supportsRestoreTargetCreation }
    var restored = 0uL
    readBackupChunks(reader::read) { chunk ->
        currentCoroutineContext().ensureActive()
        val model = models[chunk.modelName]
            ?: throw RequestException("Backup chunk references undeclared model `${chunk.modelName}`")
        validateBackupRecords(chunk.modelName, chunk.records, manifest.snapshotVersion)
        val expectedAllocationKeys = if (model.hasLegacyIncrementingMapStorage()) chunk.records.map { it.key }.toSet() else emptySet()
        if (chunk.allocations.keys != expectedAllocationKeys) throw RequestException("Backup has incomplete or unexpected incrementing-map allocation records")
        var stagedCount = 0
        for (record in chunk.records) {
            staged.add(model, record, chunk.allocations[record.key].orEmpty(), manifest.snapshotVersion)
            stagedCount++
        }
        restored += stagedCount.toULong()
        if (!requireEmpty) {
            verifyHistoryMergeLifetimes(
                model, staged.snapshotLastChunk(chunk.modelName, stagedCount), uniqueOwnership.takeIf { model in uniqueMergeModels },
            )
        } else if (creationVerifier != null) {
            for (batch in staged.creationBatches(stagedCount, RestoreTargetKeysTransportCodec.MAX_KEYS)) {
                creationVerifier.verifyRestoreTargetCreation(model, batch)
            }
        }
    }
    currentCoroutineContext().ensureActive()
    uniqueOwnership?.verify(this)
    fun validateCreation(name: String, key: Key<IsRootDataModel>, creation: VersionedChanges) {
        if (ObjectCreate in creation.changes) {
            val values = models.getValue(name).fromReplicationChanges(null, normalizeReplicationChanges(creation.changes))
            validateBackupRecord(key, values)
        }
    }
    val replay = staged.replay(currentCoroutineContext()::ensureActive, ::validateCreation)
    val capabilities = requireNotNull(target.restoreCapabilities)
    val maxMutations = minOf(capabilities.maxMutations, MAX_ATOMIC_OPERATIONS)
    val maxUpdateBytes = minOf(options.maxReplayBytes.toLong(), capabilities.maxRequestBytes.toLong(), MAX_ATOMIC_BYTES.toLong())
    fun updatesFor(byModel: Map<String, List<RestoreEvent>>, checkCreations: Boolean): List<UpdateResponse<IsRootDataModel>> =
        byModel.map { (name, records) ->
            val changes = records.map(codec::decode)
            if (checkCreations) {
                changes.forEach { validateCreation(name, it.key, it.changes.single()) }
            }
            UpdateResponse(models.getValue(name), InitialChangesUpdate(manifest.snapshotVersion, changes))
        }

    fun allocationsFor(byModel: Map<String, List<RestoreEvent>>) = byModel.mapNotNull { (name, modelEvents) ->
        val allocatedRecords = modelEvents.mapNotNull { event -> event.allocations?.let { event.key to it } }.toMap()
        if (allocatedRecords.isEmpty()) null else models.getValue(name) to allocatedRecords
    }.toMap()

    data class ReplayGroup(
        val byModel: Map<String, List<RestoreEvent>>,
        val allocations: Map<IsRootDataModel, Map<Key<IsRootDataModel>, HistoryRestoreAllocation>>,
        val updateByteLimit: Long,
        val optimisticUpdateSize: Long,
    )
    fun planGroup(events: List<RestoreEvent>): ReplayGroup {
        val byModel = events.groupBy { it.modelName }
        val allocations = allocationsFor(byModel)
        val allocationBytes = allocations.values.sumOf { records ->
            records.entries.sumOf { (key, allocation) -> historyRestoreAllocationBytes(key, allocation) }
        }
        val upperBound = if (events.any { it.serializedRecordBytes < 0 }) Long.MAX_VALUE else {
            byModel.entries.sumOf { (name, records) -> codec.replayByteUpperBound(name, records) }
        }
        return ReplayGroup(byModel, allocations, maxUpdateBytes - allocationBytes, upperBound)
    }
    fun ReplayGroup.checkedUpdateSize(updates: List<UpdateResponse<IsRootDataModel>>): Long {
        if (optimisticUpdateSize <= updateByteLimit) return optimisticUpdateSize
        val exact = updates.sumOf { update ->
            val size = codec.replaySize(update.dataModel.Meta.name, manifest.snapshotVersion, (update.update as InitialChangesUpdate).changes)
            if (size < 0) throw RequestException("Serialized restore group size exceeds the supported range")
            size.toLong()
        }
        if (exact > updateByteLimit) {
            throw RequestException("One source version exceeds atomic restore limits; a version group cannot be split")
        }
        return exact
    }

    // Validate every group before applying any; the second pass walks the same owned bytes.
    for (events in replay.groups(maxMutations)) {
        currentCoroutineContext().ensureActive()
        val group = planGroup(events)
        if (group.optimisticUpdateSize > group.updateByteLimit) {
            group.checkedUpdateSize(updatesFor(group.byModel, checkCreations = true))
        }
    }
    for (events in replay.groups(maxMutations)) {
        currentCoroutineContext().ensureActive()
        val group = planGroup(events)
        val updates = updatesFor(group.byModel, checkCreations = false)
        target.restoreVersion(RestoreVersionRequest.stagedWithByteUpperBound(updates, group.checkedUpdateSize(updates)).also {
            it.setHistoryAllocations(group.allocations)
        })
    }

    return DataStoreRestoreResult(models.size, restored)
}

/** A stale archive is harmless, but a newer revision can only update its own record lifetime. */
private suspend fun IsDataStore.verifyHistoryMergeLifetimes(
    model: IsRootDataModel,
    chunk: DataStoreBackupChunk,
    uniqueOwnership: HistoryMergeUniqueOwnership?,
) {
    val identitiesOnly = model.graph { emptyList() }
    val absenceVerifier = restoreTargetAbsenceVerifier
    for (batch in chunk.records.chunked(RestoreTargetKeysTransportCodec.MAX_KEYS)) {
        val sourceByKey = batch.associateBy { it.key }
        val existing = execute(model.get(
            *sourceByKey.keys.toTypedArray(), select = identitiesOnly, filterSoftDeleted = false,
        )).values.associateBy { it.key }
        if (absenceVerifier != null && existing.size != sourceByKey.size) {
            if (!absenceVerifier.supportsRestoreTargetAbsence) {
                throw RequestException("Restore target cannot verify missing records before a history merge")
            }
            val absent = sourceByKey.keys.filterNot(existing::containsKey)
            if (absenceVerifier is RestoreTargetCreationVerifier && absenceVerifier.supportsRestoreTargetCreation) {
                absenceVerifier.verifyRestoreTargetCreation(model, absent.associateWith { sourceByKey.getValue(it).changes.first().version })
            } else {
                absenceVerifier.verifyRestoreTargetAbsence(model, absent)
            }
        }
        for (archived in batch) {
            val record = existing[archived.key]
            if (record == null) {
                uniqueOwnership?.include(model, archived, null)
                continue
            }
            val allocations = chunk.allocations[record.key].orEmpty()
            val lastVersion = maxOf(archived.changes.last().version, allocations.keys.maxOrNull() ?: 0uL)
            val archivedCreationVersion = archived.changes.first().version
            fun lifetimeConflict(): Nothing =
                throw RequestException("History restore conflicts with another lifetime for `${model.Meta.name}` record ${record.key}")

            if (archivedCreationVersion != record.firstVersion) {
                // Only an archive entirely before the current lifetime can be skipped.
                if (lastVersion < record.firstVersion) continue
                lifetimeConflict()
            }

            // A projected read may omit the revisions of unselected fields.
            val head = execute(model.get(record.key, filterSoftDeleted = false)).values.singleOrNull()
            if (head == null || head.key != record.key || head.firstVersion != record.firstVersion) lifetimeConflict()
            verifyOverlappingHistory(model, archived, allocations, head)
            uniqueOwnership?.include(model, archived, head)
        }
    }
}

/** A newer head can supersede writes, but it cannot attest an earlier revision of the same lifetime. */
private suspend fun IsDataStore.verifyOverlappingHistory(
    model: IsRootDataModel,
    archived: DataObjectVersionedChange<IsRootDataModel>,
    allocations: HistoryBackupAllocations,
    head: ValuesWithMetaData<IsRootDataModel>,
) {
    var expected: Values<IsRootDataModel>? = null
    var deleted = false
    for (revision in archived.changes) {
        if (revision.version > head.lastVersion) break
        val changes = normalizeReplicationChanges(revision.changes)
        if (changes.isNotEmpty() || expected == null) {
            val previous = expected
            expected = model.fromReplicationChanges(null, if (previous == null) changes else previous.toChanges().toList() + changes)
        }
        changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.let { deleted = it.isDeleted }
        val actual = if (revision.version == head.lastVersion) head else {
            execute(model.get(head.key, toVersion = revision.version, filterSoftDeleted = false)).values.singleOrNull()
        }
        if (actual == null || actual.key != head.key || actual.firstVersion != head.firstVersion ||
            actual.lastVersion != revision.version || actual.isDeleted != deleted ||
            !actual.values.hasSameHistoryBackupValues(expected)) {
            throw RequestException("History restore cannot verify revision ${revision.version} for `${model.Meta.name}` record ${head.key}")
        }
    }

    val overlappingAllocations = allocations.filterKeys { it <= head.lastVersion }
    if (overlappingAllocations.isNotEmpty()) {
        val target = (this as HistoryBackupAllocationSource).readHistoryAllocations(
            model, head.key, head.firstVersion, overlappingAllocations.keys.max(), UInt.MAX_VALUE,
        )
        if (overlappingAllocations.any { (version, maxima) -> target[version] != maxima }) {
            throw RequestException("History restore conflicts with allocation history for `${model.Meta.name}` record ${head.key}")
        }
    }
}

/** Compare complete stored qualifiers independent of map iteration order and floating-point equality. */
@Suppress("UNCHECKED_CAST")
private fun Values<IsRootDataModel>.storedHistoryCells() = buildMap {
    writeToStorage { type, qualifier, definition, value ->
        val payload = when (type) {
            StorageTypeEnum.Value -> Bytes(StorageTypeEnum.Value.castDefinition(definition).toStorageBytes(value))
            StorageTypeEnum.TypeValue -> if (value is TypedValue<*, *>) {
                val enum = value.type
                val branch = StorageTypeEnum.TypeValue.castDefinition(definition).definition(enum) as IsSimpleValueDefinition<Any, *>
                enum.index to Bytes(branch.toStorageBytes(value.value))
            } else (value as TypeEnum<*>).index
            else -> value
        }
        put(Bytes(qualifier), type to payload)
    }
}

/** Compare two replay snapshots by persisted qualifiers and encoded values. */
fun Values<IsRootDataModel>.hasSameHistoryBackupValues(other: Values<IsRootDataModel>): Boolean =
    hasEqualStringStorageValues(other) || storedHistoryCells() == other.storedHistoryCells()

/** Identical strings in the same qualifiers necessarily have identical storage encodings. */
private fun Values<IsRootDataModel>.hasEqualStringStorageValues(other: Values<IsRootDataModel>): Boolean {
    if (dataModel !== other.dataModel || size != other.size) return false
    val otherItems = other.iterator()
    for ((index, value) in this) {
        val (otherIndex, otherValue) = otherItems.next()
        if (index != otherIndex) return false
        when (val definition = dataModel[index]?.definition) {
            is StringDefinition -> {
                if (value !is String || otherValue !is String || value != otherValue) return false
                definition.calculateStorageByteLength(value)
            }
            is ListDefinition<*, *> -> {
                val itemDefinition = definition.valueDefinition
                if (itemDefinition !is StringDefinition || value !is List<*> ||
                    otherValue !is List<*> || value.size != otherValue.size) return false
                val otherIterator = otherValue.iterator()
                for (item in value) {
                    val otherItem = otherIterator.next()
                    if (item !is String || otherItem !is String || item != otherItem) return false
                    itemDefinition.calculateStorageByteLength(item)
                }
            }
            else -> return false
        }
    }
    return true
}

private fun validateBackupRecords(
    modelName: String,
    records: List<DataObjectVersionedChange<IsRootDataModel>>,
    snapshotVersion: ULong,
) {
    records.forEach { record ->
        if (record.changes.isEmpty()) {
            throw RequestException("Backup record for `$modelName` has no version history")
        }
        if (ObjectCreate !in record.changes.first().changes ||
            record.changes.drop(1).any { ObjectCreate in it.changes }
        ) {
            throw RequestException("Backup record for `$modelName` has invalid creation history")
        }
        for (change in record.changes) {
            requireSafeUpdateVersion(change.version)
            if (change.version >= snapshotVersion) {
                throw RequestException("Backup record for `$modelName` exceeds its snapshot version")
            }
        }
        if (!record.changes.isStrictlyIncreasingBy { it.version }) {
            throw RequestException("Backup record for `$modelName` has unordered or duplicate versions")
        }
    }
}

/**
 * Validate already-collected history against the requested inclusive cutoff, or the live head
 * when [toVersion] is null. Preserve a newer watermark only when both snapshots agree.
 */
suspend fun IsDataStore.verifyBackupHistoryAtCutoff(
    model: IsRootDataModel,
    record: DataObjectVersionedChange<IsRootDataModel>,
    toVersion: ULong?,
    maxHistoryVersions: UInt = DEFAULT_HISTORY_VERSIONS_PER_RECORD,
): DataObjectVersionedChange<IsRootDataModel> =
    verifyBackupHistoryAtCutoff(model, record, toVersion, maxHistoryVersions, null)

private suspend fun IsDataStore.verifyBackupHistoryAtCutoff(
    model: IsRootDataModel,
    record: DataObjectVersionedChange<IsRootDataModel>,
    toVersion: ULong?,
    maxHistoryVersions: UInt,
    suppliedHead: ValuesWithMetaData<IsRootDataModel>?,
): DataObjectVersionedChange<IsRootDataModel> {
    val creation = record.changes.firstOrNull()
        ?.takeIf { ObjectCreate in it.changes }
        ?: throw RequestException("Backup record is missing its creation history")
    val latestArchivedVersion = record.changes.last().version
    if (toVersion != null && latestArchivedVersion > toVersion) {
        throw RequestException("Backup history exceeds its requested cutoff")
    }

    val key = record.key
    // A live head is evidence only while it still belongs to this lifetime and cutoff.
    fun eligible(head: ValuesWithMetaData<IsRootDataModel>): Boolean =
        head.values.dataModel == model && head.key == key && head.firstVersion == creation.version &&
            head.lastVersion >= latestArchivedVersion && (toVersion == null || head.lastVersion <= toVersion)
    val matchingLive = suppliedHead?.takeIf(::eligible) ?: execute(model.get(key, filterSoftDeleted = false)).let { response ->
        response.values.singleOrNull()?.takeIf { response.dataModel == model && eligible(it) }
    }
    val snapshot = if (matchingLive == null && toVersion != null) {
        val response = execute(model.get(key, toVersion = toVersion, filterSoftDeleted = false))
        response.values.singleOrNull()?.takeIf {
            response.dataModel == model && it.key == key && it.firstVersion == creation.version &&
                it.lastVersion in latestArchivedVersion..toVersion
        }
    } else matchingLive
    val head = snapshot ?: throw RequestException("Backup record does not match its history at the requested cutoff")
    val changes = record.changes.flatMap { revision ->
        currentCoroutineContext().ensureActive()
        normalizeReplicationChanges(revision.changes)
    }
    val isDeleted = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted == true
    val restored = model.fromReplicationChanges(null, changes)
    if (isDeleted != head.isDeleted || !restored.hasSameHistoryBackupValues(head.values)) {
        throw RequestException("Backup history does not reproduce the record at the requested cutoff")
    }
    if (head.lastVersion == latestArchivedVersion) return record

    // A replicated no-op can advance the head without leaving a change row.
    val response = execute(model.get(key, toVersion = latestArchivedVersion, filterSoftDeleted = false))
    val archived = response.values.singleOrNull()
    if (response.dataModel != model || archived == null || archived.key != key ||
        archived.firstVersion != head.firstVersion || archived.lastVersion != latestArchivedVersion ||
        archived.isDeleted != isDeleted || !restored.hasSameHistoryBackupValues(archived.values)) {
        throw RequestException("Backup history is missing a revision required for the requested cutoff")
    }
    if (record.changes.size.toUInt() >= maxHistoryVersions) {
        throw RequestException("Backup record history exceeds the configured limit of $maxHistoryVersions versions")
    }
    return record.copy(changes = record.changes + VersionedChanges(head.lastVersion, emptyList()))
}
