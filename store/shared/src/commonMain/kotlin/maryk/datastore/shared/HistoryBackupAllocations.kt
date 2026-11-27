package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse

/** Maximum IDs issued by each incrementing map within a source revision. */
typealias HistoryBackupAllocations = Map<ULong, StateBackupAllocations>

interface HistoryBackupAllocationSource {
    val supportsHistoryAllocations: Boolean get() = true

    suspend fun readHistoryAllocations(
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        creationVersion: ULong,
        toVersion: ULong,
        maxVersions: UInt,
    ): HistoryBackupAllocations
}

class HistoryAllocationsRequest(
    override val dataModel: IsRootDataModel,
    val key: Key<IsRootDataModel>,
    val creationVersion: ULong,
    val toVersion: ULong,
    val maxVersions: UInt,
) : IsStoreRequest<IsRootDataModel, HistoryAllocationsResponse>

class HistoryAllocationsResponse(val allocations: HistoryBackupAllocations) : IsResponse

fun incrementingMapHistoryPrefix(modelId: UInt, key: ByteArray): ByteArray =
    "maryk.incmap-history/$modelId/".encodeToByteArray() + key

fun allocationVersionBytes(version: ULong): ByteArray =
    ByteArray(8) { (version shr ((7 - it) * 8)).toByte() }

const val ALLOCATION_COVERAGE_VERSION = ULong.MAX_VALUE

fun allocationHistoryUpperBound(prefix: ByteArray, cutoff: ULong): ByteArray =
    prefix + allocationVersionBytes(cutoff.coerceAtMost(ALLOCATION_COVERAGE_VERSION - 1uL) + 1uL)

/** Validates input while retaining versioned maxima with a per-record byte and revision budget. */
class HistoryAllocationCollector(
    private val model: IsRootDataModel,
    private val creation: ULong,
    private val cutoff: ULong,
    private val maxVersions: UInt,
) {
    private val events = mutableMapOf<ULong, MutableMap<Bytes, Bytes>>()
    private var totalBytes = 0L

    fun add(version: ULong, reference: ByteArray, maximum: ByteArray) {
        if (version < creation) throw RequestException("Incrementing-map allocation predates record creation")
        if (version > cutoff) return
        requireSafeUpdateVersion(version)
        val entries = events.getOrPut(version) {
            if (events.size.toUInt() >= maxVersions) throw RequestException("Incrementing-map history exceeds the revision limit")
            mutableMapOf()
        }
        val ref = Bytes(reference)
        val prior = entries[ref]
        if (prior == null) {
            totalBytes += 16L + reference.size + maximum.size
            if (totalBytes > MAX_ATOMIC_BYTES) throw RequestException("Incrementing-map history exceeds the record byte limit")
        }
        val merged = mergeStateAllocation(model, ref, prior, Bytes(maximum))
        entries[ref] = merged
    }

    fun addRow(key: ByteArray, prefixSize: Int, maximum: ByteArray) {
        if (key.size <= prefixSize + 8) throw RequestException("Invalid incrementing-map history key")
        var version = 0uL
        repeat(8) { version = (version shl 8) or key[prefixSize + it].toUByte().toULong() }
        if (version != ALLOCATION_COVERAGE_VERSION) add(version, key.copyOfRange(prefixSize + 8, key.size), maximum)
    }

    fun snapshot(): HistoryBackupAllocations = events.entries.sortedBy { it.key }
        .associate { (version, entries) -> version to entries.toMap() }

    /** When the cutoff includes the live head, history must account for every issued counter. */
    fun snapshot(currentMaxima: StateBackupAllocations?): HistoryBackupAllocations {
        val history = snapshot()
        if (currentMaxima != null) {
            val recorded = StateBackupAllocationCollector(model)
            for (maxima in history.values) {
                for ((reference, maximum) in maxima) recorded.add(reference.bytes, maximum.bytes)
            }
            if (recorded.snapshot() != currentMaxima) {
                throw RequestException("Incrementing-map allocation history does not match the live counters")
            }
        }
        return history
    }
}


fun mergeStateAllocation(model: IsRootDataModel, reference: Bytes, previous: Bytes?, maximum: Bytes): Bytes {
    val validated = StateBackupAllocationCollector(model)
    if (previous != null) validated.add(reference.bytes, previous.bytes)
    validated.add(reference.bytes, maximum.bytes)
    return validated.snapshot().getValue(reference)
}

fun requireAllocationHistoryCoverage(covered: Boolean) {
    if (!covered) throw RequestException("Incrementing-map allocation history is unavailable for this record. Recover its source watermarks before exporting history.")
}

/** A replayed allocation is owned by one lifetime of a record key. */
data class HistoryRestoreAllocation(val creationVersion: ULong, val maxima: StateBackupAllocations)

internal fun historyRestoreAllocationBytes(key: Key<IsRootDataModel>, allocation: HistoryRestoreAllocation): Long =
    16L + key.size + stateAllocationBytes(allocation.maxima)

inline fun Map<IsRootDataModel, Map<Key<IsRootDataModel>, HistoryRestoreAllocation>>.forEachHistoryAllocation(
    write: (IsRootDataModel, Key<IsRootDataModel>, IncMapReference<out Comparable<Any>, out Any, *>, Bytes) -> Unit,
) {
    for ((model, records) in this) {
        for ((key, allocation) in records) {
            for ((reference, maximum) in allocation.maxima) {
                var offset = 0
                @Suppress("UNCHECKED_CAST")
                val map = model.getPropertyReferenceByStorageBytes(reference.size, { reference[offset++] })
                    as IncMapReference<out Comparable<Any>, out Any, *>
                write(model, key, map, maximum)
            }
        }
    }
}
