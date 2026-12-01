package maryk.datastore.memory.records.index

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.PersistentRecordList

/** Owns the sorted current and historical entries for one index. */
internal abstract class AbstractIndexValues<DM : IsRootDataModel, T : Any>(
    val indexReference: ByteArray
) {
    abstract val compareTo: T.(T) -> Int
    var indexValues = PersistentRecordList<IsIndexItem<DM, T>>()
        private set
    var chargeStaging: ((Int) -> Unit)? = null

    fun stageFrom(source: AbstractIndexValues<DM, T>, budget: (Int) -> Unit) {
        indexValues = source.indexValues.fork()
        chargeStaging = budget
    }

    /** Add [record] at [value], returning false when another record owns it. */
    fun addToIndex(record: DataRecord<DM>, value: T, version: HLC): Boolean {
        val index = indexValues.binarySearch { it.value.compareTo(value) }
        if (index < 0) {
            chargeStaging?.invoke(1)
            indexValues.add(-index - 1, IndexValue(value, record.indexOwner, version))
            return true
        }
        val current = indexValues[index]
        if (current is HistoricalIndexValue<DM, T> && current.owner == null) {
            chargeStaging?.invoke(1)
            indexValues[index] = current.appending(IndexValue(value, record.indexOwner, version))
            return true
        }
        return current is IndexValue<DM, T> && current.owner === record.indexOwner
    }

    /** Removes the current owner, recording the release when history is retained. */
    fun removeFromIndex(record: DataRecord<DM>, value: T, version: HLC, keepAllVersions: Boolean): Boolean {
        val index = indexValues.binarySearch { it.value.compareTo(value) }
        if (index < 0) return false
        val current = indexValues[index]
        if (current.owner !== record.indexOwner) return false
        chargeStaging?.invoke(1)
        if (keepAllVersions) {
            val release = OwnedIndexRelease(null, version, record.indexOwner)
            indexValues[index] = if (current is HistoricalIndexValue<DM, T>) current.appending(release)
                else HistoricalIndexValue(value, listOf(current, release))
        } else {
            indexValues.removeAt(index)
        }
        return true
    }

    /** Remove the indexed record without retaining a claim for its erased lifetime. */
    fun deleteHardFromIndex(record: DataRecord<DM>, value: T): Boolean {
        val index = indexValues.binarySearch { it.value.compareTo(value) }
        if (index < 0) return false
        val current = indexValues[index]
        if (current.owner !== record.indexOwner) return false
        if (current is HistoricalIndexValue<DM, T>) {
            chargeStaging?.invoke(current.records.size)
            val remaining = current.forgetting(record.indexOwner)
            if (remaining.records.isEmpty()) indexValues.removeAt(index) else indexValues[index] = remaining
        } else {
            chargeStaging?.invoke(1)
            indexValues.removeAt(index)
        }
        return true
    }

    operator fun get(value: T): IndexOwner<DM>? =
        indexValues.getOrNull(indexValues.binarySearch { it.value.compareTo(value) })?.owner

    operator fun get(value: T, version: HLC): IndexOwner<DM>? =
        indexValues.getOrNull(indexValues.binarySearch { it.value.compareTo(value) })?.ownerAtVersion(version)
}
