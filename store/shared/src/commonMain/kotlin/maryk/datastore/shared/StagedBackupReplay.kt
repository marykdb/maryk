package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.DataObjectVersionedChange

internal class StagedReplayRecord(
    val modelName: String,
    val key: Key<IsRootDataModel>,
    val sortingKey: Bytes?,
    val bytes: ByteArray,
    val creationVersion: ULong,
    val versionCount: Int,
    val stablePayload: Boolean,
    val allocations: HistoryBackupAllocations,
)

/** Merge already ordered record histories with one cursor per record. */
internal class StagedBackupReplay(private val records: List<StagedReplayRecord>, private val checkActive: () -> Unit) {
    fun groups(maxRecords: UInt): Sequence<List<RestoreEvent>> = sequence {
        var group = ArrayList<RestoreEvent>()
        for (event in events()) {
            if (group.isNotEmpty() && group.first().version != event.version) {
                yield(group)
                group = ArrayList()
            }
            if (group.size.toUInt() >= maxRecords) {
                throw RequestException("One source version exceeds atomic restore limits; a version group cannot be split")
            }
            group += event
        }
        if (group.isNotEmpty()) yield(group)
    }

    fun events(): Sequence<RestoreEvent> = sequence {
        val queue = ArrayList<ReplayCursor>(records.size)
        records.forEachIndexed { index, record ->
            checkActive()
            queue.add(ReplayCursor(record, index))
        }
        for (index in queue.size / 2 - 1 downTo 0) queue.siftDown(index)
        while (queue.isNotEmpty()) {
            val first = queue.first()
            yield(first.event())
            if (!first.advance()) {
                val last = queue.removeAt(queue.lastIndex)
                if (queue.isEmpty()) break
                queue[0] = last
            }
            queue.siftDown(0)
        }
    }
}

private class ReplayCursor(private val record: StagedReplayRecord, private val recordOrder: Int) : Comparable<ReplayCursor> {
    private val frames = DataObjectVersionedChange.versionedChangeFrames(record.bytes)
    private var frameCount = 0
    private var frameVersion = 0uL
    private var frameActive = advanceFrame()
    // Staging's allocation collector produces a map in ascending revision order.
    private val allocationIterator = record.allocations.entries.iterator()
    private var allocation = nextAllocation()

    private val version: ULong
        get() {
            val allocated = allocation?.key ?: return frameVersion
            return if (frameActive) minOf(frameVersion, allocated) else allocated
        }

    private fun advanceFrame(): Boolean {
        if (frames.advance()) {
            frameCount++
            frameVersion = frames.readVersion()
            return true
        }
        check(frameCount == record.versionCount) { "Staged versioned record did not preserve its change frames" }
        return false
    }

    private fun nextAllocation() = if (allocationIterator.hasNext()) allocationIterator.next() else null

    fun event(): RestoreEvent {
        val revision = version
        val hasFrame = frameActive && frameVersion == revision
        val length = if (hasFrame) frames.length else 0
        val upperBound = if (record.stablePayload) {
            // Room for field headers and for the version in an allocation-only event.
            minOf(Int.MAX_VALUE.toLong(), length.toLong() + record.key.size + (record.sortingKey?.size ?: 0) + 32).toInt()
        } else -1
        val maxima = allocation?.takeIf { it.key == revision }?.value
        return RestoreEvent(record.modelName, revision, record.key, record.sortingKey, record.bytes,
            if (hasFrame) frames.offset else -1, length, hasFrame && revision == record.creationVersion,
            upperBound, maxima?.let { HistoryRestoreAllocation(record.creationVersion, it) })
    }

    fun advance(): Boolean {
        val revision = version
        if (frameActive && frameVersion == revision) frameActive = advanceFrame()
        if (allocation?.key == revision) allocation = nextAllocation()
        return frameActive || allocation != null
    }

    override fun compareTo(other: ReplayCursor): Int {
        val comparison = version.compareTo(other.version)
        return if (comparison == 0) recordOrder.compareTo(other.recordOrder) else comparison
    }
}

private fun ArrayList<ReplayCursor>.siftDown(start: Int) {
    var parent = start
    val value = this[parent]
    while (true) {
        val left = parent * 2 + 1
        if (left >= size) break
        val right = left + 1
        val child = if (right < size && this[right] < this[left]) right else left
        if (value <= this[child]) break
        this[parent] = this[child]
        parent = child
    }
    this[parent] = value
}
