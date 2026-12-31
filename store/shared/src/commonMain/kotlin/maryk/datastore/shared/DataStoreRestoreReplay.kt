package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.protobuf.WriteCache
import maryk.core.protobuf.LengthOnlyWriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.InitialChangesUpdate

/** Resource bounds for serialized input staging and replaying one complete source-version group. */
data class DataStoreRestoreOptions(
    val maxStagedBytes: Int = 64 * 1024 * 1024,
    val maxStagedRecords: Int = 100_000,
    val maxReplayBytes: Int = 8 * 1024 * 1024,
) {
    init {
        require(maxStagedBytes > 0 && maxStagedRecords > 0 && maxReplayBytes > 0) {
            "Restore resource bounds must be positive"
        }
    }
}

internal class RestoreCodec(private val models: Map<String, IsRootDataModel>) {
    private val modelReferences = models.mapValues { DataModelReference(it.value) }
    private val replayEnvelopeBounds = mutableMapOf<String, Long>()

    private fun context(modelName: String) = RequestContext(
        DefinitionsContext(modelReferences.toMutableMap()),
        models.getValue(modelName),
    ).also { it.rejectUnknownProtoBufFields = true }

    fun encode(modelName: String, record: DataObjectVersionedChange<IsRootDataModel>, remainingBytes: Int): ByteArray =
        encode(modelName, record, remainingBytes, null)

    fun encode(
        modelName: String,
        record: DataObjectVersionedChange<IsRootDataModel>,
        remainingBytes: Int,
        prefix: ByteArray?,
    ): ByteArray {
        val context = context(modelName)
        val cache = WriteCache()
        val size = DataObjectVersionedChange.Serializer.calculateObjectProtoBufLength(record, cache, context)
        val prefixSize = prefix?.size ?: 0
        if (size < 0 || size > minOf(remainingBytes, Int.MAX_VALUE - prefixSize)) {
            throw RequestException("Serialized restore input exceeds the configured byte limit")
        }
        var index = prefixSize
        return ByteArray(prefixSize + size).also { bytes ->
            prefix?.copyInto(bytes)
            DataObjectVersionedChange.Serializer.writeObjectProtoBuf(record, cache, { bytes[index++] = it }, context)
        }
    }

    fun decode(modelName: String, bytes: ByteArray): DataObjectVersionedChange<IsRootDataModel> {
        var index = 0
        return DataObjectVersionedChange.Serializer.readProtoBuf(bytes.size, { bytes[index++] }, context(modelName)).toDataObject()
    }

    fun decode(event: RestoreEvent): DataObjectVersionedChange<IsRootDataModel> {
        var index = event.changeOffset
        val revision = if (index < 0) VersionedChanges(event.version, emptyList()) else
            VersionedChanges.Serializer.readProtoBuf(event.changeLength, { event.bytes[index++] }, context(event.modelName)).toDataObject()
        return DataObjectVersionedChange(event.key, event.sortingKey, listOf(revision))
    }

    fun historyRevisionSizer(modelName: String): (VersionedChanges) -> Int {
        val context = context(modelName)
        return { change -> VersionedChanges.Serializer.calculateObjectProtoBufLength(change, LengthOnlyWriteCache, context) }
    }

    /** A version subset cannot exceed its staged record; only the replay envelope is added. */
    fun replayByteUpperBound(modelName: String, events: List<RestoreEvent>): Long {
        require(events.all { it.serializedRecordBytes >= 0 })
        return replayEnvelopeBounds.getOrPut(modelName) {
            // Maximum version width plus room for growth of the nested length prefixes.
            replaySize(modelName, ULong.MAX_VALUE, emptyList()).toLong() + 64L
        } + events.sumOf { it.serializedRecordBytes.toLong() + 10L } // At most five bytes each for a field key and length.
    }

    fun replaySize(modelName: String, snapshotVersion: ULong, changes: List<DataObjectVersionedChange<IsRootDataModel>>): Int =
        UpdateResponse.Serializer.calculateObjectProtoBufLength(
            UpdateResponse(models.getValue(modelName), InitialChangesUpdate(snapshotVersion, changes)),
            LengthOnlyWriteCache,
            context(modelName),
        )
}

internal data class RestoreEvent(
    val modelName: String,
    val version: ULong,
    val key: Key<IsRootDataModel>,
    val sortingKey: Bytes?,
    val bytes: ByteArray,
    val changeOffset: Int,
    val changeLength: Int,
    val serializedRecordBytes: Int,
    val allocations: HistoryRestoreAllocation?,
)

/** Serialized staging bounds retained bytes and prevents a reader's mutable buffers being retained. */
internal class StagedBackupReader(
    private val codec: RestoreCodec,
    private val options: DataStoreRestoreOptions,
) {
    private data class StagedRecord(
        val modelName: String,
        val key: Key<IsRootDataModel>,
        val creationVersion: ULong,
        val bytes: ByteArray,
        val allocations: HistoryBackupAllocations,
    )

    private val records = mutableListOf<StagedRecord>()
    private var bytes = 0
    private val identities = mutableSetOf<Pair<String, Bytes>>()
    private val compatibleDefinitions = mutableMapOf<String, MutableMap<UInt, IsPropertyDefinition<*>>>()

    fun add(
        model: IsRootDataModel,
        record: DataObjectVersionedChange<IsRootDataModel>,
        allocations: HistoryBackupAllocations,
        snapshotVersion: ULong,
    ) {
        val modelName = model.Meta.name
        if (records.size >= options.maxStagedRecords) {
            throw RequestException("Backup exceeds restore staging record limit; increase maxStagedRecords")
        }
        if (!identities.add(modelName to record.key)) {
            throw RequestException("Backup contains duplicate record identities")
        }
        fun validateReference(reference: AnyPropertyReference) {
            var root = reference
            while (root is IsPropertyReferenceWithParent<*, *, *, *>) {
                root = root.parentReference ?: break
            }
            if (root !is IsPropertyReferenceForValues<*, *, *, *>) return
            val source = root.propertyDefinition.definition
            // The strict decoder reports references missing from the target.
            val target = model[root.index]?.definition ?: return
            if (source === target) return
            val accepted = compatibleDefinitions.getOrPut(modelName) { mutableMapOf() }
            if (accepted[root.index] !== source) {
                if (!target.compatibleWith(source)) {
                    throw RequestException("History backup uses an incompatible definition for `$modelName`")
                }
                accepted[root.index] = source
            }
        }
        for (version in record.changes) {
            validateReplicationChangeList(version.changes)
            for (change in version.changes) when (change) {
                is Change -> change.referenceValuePairs.forEach { validateReference(it.reference) }
                is ListChange -> change.listValueChanges.forEach { validateReference(it.reference) }
                is SetChange -> change.setValueChanges.forEach { validateReference(it.reference) }
                is IncMapChange -> change.valueChanges.forEach { validateReference(it.reference) }
                is IncMapAddition -> change.additions.forEach { validateReference(it.reference) }
                else -> Unit
            }
        }
        val ownedAllocations = if (allocations.isEmpty()) emptyMap() else stageAllocations(model, record, allocations, snapshotVersion)
        val encoded = codec.encode(modelName, record, options.maxStagedBytes - bytes)
        records += StagedRecord(modelName, record.key, record.changes.first().version, encoded, ownedAllocations)
        bytes += encoded.size
    }

    fun creationBatches(recordCount: Int, batchSize: Int): Sequence<Map<Key<IsRootDataModel>, ULong>> =
        records.subList(records.size - recordCount, records.size).asSequence()
            .chunked(batchSize) { batch -> batch.associate { it.key to it.creationVersion } }

    /** Merge checks must inspect the owned bytes that will be replayed. */
    fun snapshotLastChunk(modelName: String, recordCount: Int): DataStoreBackupChunk {
        require(recordCount >= 0) { "Record count must be non-negative" }
        val allocations = mutableMapOf<Key<IsRootDataModel>, HistoryBackupAllocations>()
        val decoded = records.subList((records.size - recordCount).coerceAtLeast(0), records.size).map { staged ->
            check(staged.modelName == modelName)
            val record = codec.decode(modelName, staged.bytes)
            if (staged.allocations.isNotEmpty()) allocations[record.key] = staged.allocations
            record
        }
        return DataStoreBackupChunk(modelName, decoded, allocations)
    }

    private fun stageAllocations(
        model: IsRootDataModel,
        record: DataObjectVersionedChange<IsRootDataModel>,
        allocations: HistoryBackupAllocations,
        snapshotVersion: ULong,
    ): HistoryBackupAllocations {
        val collector = HistoryAllocationCollector(model, record.changes.first().version, snapshotVersion - 1uL, Int.MAX_VALUE.toUInt())
        for ((version, maxima) in allocations) {
            if (version >= snapshotVersion || maxima.isEmpty()) throw RequestException("Invalid allocation revision in history backup")
            bytes += (8L + stateAllocationBytes(maxima)).let {
                if (it > options.maxStagedBytes - bytes) throw RequestException("Backup allocations exceed restore staging byte limit")
                it.toInt()
            }
            for ((reference, maximum) in maxima) collector.add(version, reference.bytes, maximum.bytes)
        }
        return collector.snapshot()
    }

    fun replay(
        checkActive: () -> Unit = {},
        validateStableCreation: (String, Key<IsRootDataModel>, VersionedChanges) -> Unit = { _, _, _ -> },
    ): StagedBackupReplay = StagedBackupReplay(
        records.map { (modelName, _, _, bytes, allocations) ->
            checkActive()
            val record = codec.decode(modelName, bytes)
            val stable = record.hasStableStringPayload()
            if (stable) validateStableCreation(modelName, record.key, record.changes.first())
            StagedReplayRecord(modelName, record.key, record.sortingKey, bytes, record.changes.first().version,
                record.changes.size, stable, allocations)
        },
        checkActive,
    )
}

/** These concrete payloads round-trip without filling context-derived values or object defaults. */
private fun DataObjectVersionedChange<*>.hasStableStringPayload(): Boolean = changes.all { version ->
    version.changes.all { change ->
        when (change) {
            ObjectCreate, is ObjectSoftDeleteChange -> true
            is Change -> change.referenceValuePairs.all { pair ->
                val reference = pair.reference
                if (reference !is IsPropertyReferenceForValues<*, *, *, *> || reference.parentReference != null) false
                else when (val definition = reference.propertyDefinition.definition) {
                    is StringDefinition -> pair.value == null || pair.value is String
                    is ListDefinition<*, *> -> definition.valueDefinition is StringDefinition &&
                        (pair.value == null || (pair.value as? List<*>)?.all { it is String } == true)
                    else -> false
                }
            }
            else -> false
        }
    }
}
