package maryk.datastore.memory.records

import maryk.datastore.memory.records.index.AbstractIndexValues
import maryk.datastore.memory.records.index.HistoricalIndexValue
import maryk.datastore.memory.records.index.IndexValue
import maryk.datastore.memory.records.index.RecordAtVersion
import maryk.datastore.memory.records.index.OwnedIndexRelease
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.Bytes
import maryk.datastore.memory.processors.changers.getValue
import maryk.datastore.memory.records.index.IndexValues
import maryk.datastore.memory.records.index.UniqueIndexValues
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.RETAINED_DELETED_LIFETIME_PAGE_SIZE
import maryk.datastore.shared.RetainedDeletedLifetime
import maryk.datastore.shared.updates.FlowUpdateEmitter
import kotlin.uuid.Uuid
import maryk.lib.extensions.compare.compareTo

/**
 * An in memory data store containing records and indexes
 */
internal class DataStore<DM : IsRootDataModel>(
    val keepAllVersions: Boolean,
    val keepUpdateHistoryIndex: Boolean,
    private val dataModel: DM? = null,
) {
    data class HardDeletedRecord<DM : IsRootDataModel>(
        val record: DataRecord<DM>,
        val deletedAtVersion: HLC
    )

    data class UpdateHistoryRecord(
        val version: ULong,
        val keyBytes: ByteArray,
        val isHardDelete: Boolean = false
    )

    private class HardDeleteRevision(val version: ULong, val previous: HardDeleteRevision?)

    val records: MutableList<DataRecord<DM>> = mutableListOf()
    private val archivedByKey = mutableMapOf<Bytes, MutableList<HardDeletedRecord<DM>>>()
    // Keep an append order for restore cursors, including multiple lifetimes of one key.
    private val archivedInApplyOrder = mutableListOf<HardDeletedRecord<DM>>()
    val hasArchivedRecords: Boolean get() = archivedByKey.isNotEmpty()

    fun archive(deleted: HardDeletedRecord<DM>) {
        archivedByKey.getOrPut(deleted.record.key) { ArrayList(1) }.add(deleted)
        archivedInApplyOrder.add(deleted)
    }

    fun retainedDeletedLifetimes(offset: Int): List<RetainedDeletedLifetime> {
        require(offset >= 0)
        if (offset >= archivedInApplyOrder.size) return emptyList()
        val pageSize = minOf(RETAINED_DELETED_LIFETIME_PAGE_SIZE, archivedInApplyOrder.size - offset)
        return archivedInApplyOrder.subList(offset, offset + pageSize).map { (record, deletion) ->
            RetainedDeletedLifetime(record.key, record.firstVersion.timestamp, deletion.timestamp)
        }
    }

    private val hardDeleteTombstones = mutableMapOf<Bytes, HLC>()
    private val updateHistoryEntries = mutableListOf<UpdateHistoryRecord>()
    val updateHistory: List<UpdateHistoryRecord> get() = updateHistoryEntries
    var historyReplayRevision: Bytes? = null
        private set

    fun onHistoryReplay(emit: FlowUpdateEmitter): FlowUpdateEmitter = { update ->
        if (keepUpdateHistoryIndex) historyReplayRevision = Bytes(Uuid.random().toByteArray())
        emit(update)
    }
    // Share immutable revision chains when staging a transaction.
    private val hardDeleteHistoryByKey = mutableMapOf<Bytes, HardDeleteRevision>()
    private val indexes: MutableList<IndexValues<DM>> = mutableListOf()
    private val uniqueIndices: MutableList<UniqueIndexValues<DM, Comparable<Any>>> = mutableListOf()

    /** Only targeted records are deep-copied. Untouched records and immutable history remain shared. */
    fun copyForAtomic(targetKeys: Set<Bytes>, budget: (Int) -> Unit): DataStore<DM> {
        val copy = DataStore<DM>(keepAllVersions, keepUpdateHistoryIndex, dataModel)
        val originals = targetKeys.mapNotNull { key -> getByKey(key)?.let { key to it } }.toMap()
        val copies = mutableMapOf<Bytes, DataRecord<DM>>()
        fun record(original: DataRecord<DM>): DataRecord<DM> {
            if (originals[original.key] !== original) return original
            return copies.getOrPut(original.key) {
                budget(1 + original.values.size)
                original.copy(values = original.values.map { node ->
                    if (node is DataRecordHistoricValues<*>) {
                        budget(node.history.size)
                        node.copyForChange()
                    } else node
                })
            }
        }
        copy.records.addAll(records)
        for (original in originals.values) {
            val index = records.binarySearch { it.key compareTo original.key }
            check(index >= 0)
            copy.records[index] = record(original)
        }
        for (deleted in archivedInApplyOrder) {
            val mapped = record(deleted.record)
            copy.archive(if (mapped === deleted.record) deleted else HardDeletedRecord(mapped, deleted.deletedAtVersion))
        }
        copy.hardDeleteTombstones.putAll(hardDeleteTombstones)
        copy.updateHistoryEntries.addAll(updateHistoryEntries)
        copy.historyReplayRevision = historyReplayRevision
        copy.hardDeleteHistoryByKey.putAll(hardDeleteHistoryByKey)
        fun <T : Any> index(from: AbstractIndexValues<DM, T>, to: AbstractIndexValues<DM, T>) {
            for (item in from.indexValues) {
                val copied = if (item is HistoricalIndexValue<DM, T>) {
                    val history = if (item.records.any { entry ->
                        entry.record?.let { originals[it.key] === it } == true
                    }) {
                        budget(item.records.size)
                        item.records.map { entry ->
                            val mapped = entry.record?.let(::record)
                            val releasedOwner = entry.releasedOwner
                            when {
                                mapped === entry.record -> entry
                                releasedOwner != null -> OwnedIndexRelease(mapped, entry.version, releasedOwner)
                                else -> RecordAtVersion(mapped, entry.version)
                            }
                        }.toMutableList()
                    } else AtomicHistoryList(item.records, budget)
                    HistoricalIndexValue(item.value, history, item.orderedByVersion)
                } else {
                    val mapped = item.record?.let(::record)
                    if (mapped === item.record) item else IndexValue(item.value, mapped, item.version)
                }
                to.indexValues.add(copied)
            }
        }
        indexes.forEach { from ->
            IndexValues<DM>(from.indexReference).also { index(from, it); copy.indexes.add(it) }
        }
        uniqueIndices.forEach { from ->
            UniqueIndexValues<DM, Comparable<Any>>(from.indexReference, from.numberType).also { index(from, it); copy.uniqueIndices.add(it) }
        }
        return copy
    }

    fun finishAtomicCopy() {
        fun <T : Any> finish(index: AbstractIndexValues<DM, T>) {
            index.indexValues.forEachIndexed { i, item ->
                if (item is HistoricalIndexValue<DM, T>) {
                    val records = item.records as? AtomicHistoryList ?: return@forEachIndexed
                    index.indexValues[i] = HistoricalIndexValue(item.value, records.committed(), item.orderedByVersion)
                }
            }
        }
        indexes.forEach(::finish)
        uniqueIndices.forEach(::finish)
    }

    internal fun addToUpdateHistory(version: HLC, keyBytes: ByteArray, isHardDelete: Boolean = false) {
        if (keepUpdateHistoryIndex) {
            val historyRecord = UpdateHistoryRecord(version.timestamp, keyBytes.copyOf(), isHardDelete)
            var low = 0
            var high = updateHistoryEntries.size
            while (low < high) {
                val middle = low + (high - low) / 2
                val entry = updateHistoryEntries[middle]
                if (entry.version < version.timestamp ||
                    entry.version == version.timestamp && (entry.keyBytes compareTo keyBytes) <= 0
                ) high = middle else low = middle + 1
            }
            val existing = updateHistoryEntries.getOrNull(low)
            if (existing?.version == version.timestamp && existing.keyBytes.contentEquals(keyBytes)) {
                if (existing.isHardDelete == isHardDelete) return
                updateHistoryEntries[low] = historyRecord
            } else {
                updateHistoryEntries.add(low, historyRecord)
            }
            if (isHardDelete) {
                val key = Bytes(keyBytes)
                hardDeleteHistoryByKey[key] = HardDeleteRevision(version.timestamp, hardDeleteHistoryByKey[key])
            }
        }
    }

    /** Add [record] to index for [value] and pass [previousValue] so that index reference can be deleted */
    internal fun addToIndex(
        record: DataRecord<DM>,
        indexName: ByteArray,
        value: ByteArray,
        version: HLC,
        previousValue: ByteArray? = null
    ) {
        val index = getOrCreateIndex(indexName)
        previousValue?.let {
            index.removeFromIndex(record, previousValue, version, keepAllVersions)
        }
        index.addToIndex(record, value, version)
    }

    /** Remove [record] for [previousValue] from index */
    internal fun removeFromIndex(
        record: DataRecord<DM>,
        indexName: ByteArray,
        version: HLC,
        previousValue: ByteArray? = null
    ) {
        val index = getOrCreateIndex(indexName)
        previousValue?.let {
            index.removeFromIndex(record, previousValue, version, keepAllVersions)
        }
    }

    /** Delete [value] completely from given [indexName] for [record] */
    internal fun deleteHardFromIndex(
        indexName: ByteArray,
        value: ByteArray,
        record: DataRecord<DM>
    ) {
        val index = getOrCreateIndex(indexName)
        index.deleteHardFromIndex(record, value)
    }

    /** Add [record] to unique index for [value] and pass [previousValue] so that index reference can be deleted */
    internal fun addToUniqueIndex(
        record: DataRecord<DM>,
        indexName: ByteArray,
        value: Comparable<Any>,
        version: HLC,
        previousValue: Comparable<Any>? = null
    ) {
        val index = getOrCreateUniqueIndex(indexName)
        previousValue?.let {
            index.removeFromIndex(record, previousValue, version, keepAllVersions)
        }
        index.addToIndex(record, value, version)
    }

    /** Remove [record] from a unique index for its [previousValue]. */
    internal fun removeFromUniqueIndex(
        record: DataRecord<DM>,
        indexName: ByteArray,
        previousValue: Comparable<Any>,
        version: HLC
    ) {
        getOrCreateUniqueIndex(indexName).removeFromIndex(record, previousValue, version, keepAllVersions)
    }

    /** Remove [dataRecord] from all unique indexes and register removal below [version] */
    internal fun removeFromUniqueIndices(
        dataRecord: DataRecord<DM>,
        version: HLC,
        hardDelete: Boolean = false
    ) {
        for (indexValues in uniqueIndices) {
            getValue<Comparable<Any>>(dataRecord.values, indexValues.indexReference)?.let {
                if (hardDelete) {
                    indexValues.deleteHardFromIndex(dataRecord, it.value)
                } else {
                    indexValues.removeFromIndex(dataRecord, it.value, version, keepAllVersions)
                }
            }
        }
    }

    /** Validate if value in [dataRecordValue] does not already exist and if it exists it is not [dataRecord] */
    internal fun validateUniqueNotExists(
        dataRecordValue: DataRecordValue<Comparable<Any>>,
        dataRecord: DataRecord<DM>,
        definition: IsComparableDefinition<*, *>? = null,
    ) {
        getOrCreateUniqueIndex(dataRecordValue.reference, definition)[dataRecordValue.value]?.let {
            // if not deleted and not the given record it already exists.
            if (it != dataRecord) {
                throw UniqueException(dataRecordValue.reference, it.key)
            }
        }
    }

    /** Get unique index for [indexReference] or create it if it does not exist. */
    internal fun getOrCreateIndex(indexReference: ByteArray): IndexValues<DM> {
        val i = indexes.binarySearch { it.indexReference compareTo indexReference }
        return if (i < 0) {
            IndexValues<DM>(indexReference).also {
                indexes.add(
                    i * -1 - 1,
                    it
                )
            }
        } else {
            indexes[i]
        }
    }

    /** Get unique index for [indexReference] or create it if it does not exist. */
    internal fun getOrCreateUniqueIndex(
        indexReference: ByteArray,
        definition: IsComparableDefinition<*, *>? = null,
    ): UniqueIndexValues<DM, Comparable<Any>> {
        val i = uniqueIndices.binarySearch { it.indexReference compareTo indexReference }
        return if (i < 0) {
            var offset = 0
            val valueDefinition = definition ?: dataModel?.getPropertyReferenceByStorageBytes(indexReference.size, { indexReference[offset++] })
                ?.comparablePropertyDefinition
            UniqueIndexValues<DM, Comparable<Any>>(indexReference, (valueDefinition as? NumberDefinition<*>)?.type?.type).also {
                uniqueIndices.add(
                    i * -1 - 1,
                    it
                )
            }
        } else {
            uniqueIndices[i]
        }
    }

    /** Get DataRecord by [key] */
    internal fun getByKey(key: ByteArray): DataRecord<DM>? {
        return getByKey(Bytes(key))
    }

    internal fun getByKey(key: Bytes): DataRecord<DM>? {
        val index = this.records.binarySearch { it.key compareTo key }

        return if (index >= 0) this.records[index] else null
    }

    internal fun lastAppliedVersion(key: ByteArray): HLC? {
        val recordVersion = getByKey(key)?.lastVersion
        val tombstoneVersion = hardDeleteTombstones[Bytes(key)]
        return when {
            recordVersion == null -> tombstoneVersion
            tombstoneVersion == null || recordVersion >= tombstoneVersion -> recordVersion
            else -> tombstoneVersion
        }
    }

    internal fun retainedHardDelete(key: Bytes, fromVersion: ULong, toVersion: ULong?): ULong? {
        val upper = toVersion ?: ULong.MAX_VALUE
        if (fromVersion > upper) return null
        val versions = fromVersion..upper
        hardDeleteTombstones[key]?.timestamp?.takeIf { it in versions }?.let { return it }
        if (keepUpdateHistoryIndex) {
            var latest: ULong? = null
            var revision = hardDeleteHistoryByKey[key]
            while (revision != null) {
                if (revision.version in versions && (latest == null || revision.version > latest)) {
                    latest = revision.version
                }
                revision = revision.previous
            }
            return latest
        }
        return archivedByKey[key].orEmpty().asSequence()
            .filter { it.deletedAtVersion.timestamp in versions }
            .maxOfOrNull { it.deletedAtVersion.timestamp }
    }

    /** Replaying more than one lifetime requires the deletion between each pair of creations. */
    internal fun deletionsBetweenLifetimes(
        records: List<DataRecord<DM>>, fromVersion: ULong, toVersion: ULong?,
    ): List<ULong> {
        if (records.size < 2) return emptyList()
        val key = records.last().key
        val archivedCreations = records.subList(0, records.lastIndex).mapTo(HashSet()) { it.firstVersion }
        val versions = fromVersion..(toVersion ?: ULong.MAX_VALUE)
        return archivedByKey[key].orEmpty().mapNotNull { archived ->
            archived.deletedAtVersion.timestamp.takeIf {
                it in versions && archived.record.firstVersion in archivedCreations
            }
        }
    }

    internal fun recordHardDelete(key: ByteArray, version: HLC) {
        val keyBytes = Bytes(key)
        val previous = hardDeleteTombstones[keyBytes]
        if (previous == null || version > previous) {
            hardDeleteTombstones[keyBytes] = version
        }
    }

    internal fun clearHardDeleteTombstone(key: ByteArray) {
        hardDeleteTombstones.remove(Bytes(key))
    }

    internal fun compactHardDeleteTombstones(upToVersionInclusive: ULong) {
        hardDeleteTombstones.entries.removeAll { (_, version) ->
            version.timestamp <= upToVersionInclusive
        }
    }

    /** Get DataRecord by [key] visible at [toVersion] */
    internal fun getByKeyAtVersion(key: ByteArray, toVersion: HLC?): DataRecord<DM>? {
        return getByKeyAtVersion(Bytes(key), toVersion)
    }

    internal fun getByKeyAtVersion(key: Bytes, toVersion: HLC?): DataRecord<DM>? {
        val currentRecord = getByKey(key)
        if (currentRecord != null && (toVersion == null || currentRecord.firstVersion <= toVersion)) {
            return currentRecord
        }

        return getHardDeletedRecordByKey(key, toVersion)
    }

    /** Get hard deleted DataRecord by [key] when [toVersion] still points before its deletion */
    internal fun getHardDeletedRecordByKey(key: ByteArray, toVersion: HLC?): DataRecord<DM>? =
        getHardDeletedRecordByKey(Bytes(key), toVersion)

    private fun getHardDeletedRecordByKey(key: Bytes, toVersion: HLC?): DataRecord<DM>? {
        if (toVersion == null) return null

        for (deletedRecord in archivedByKey[key].orEmpty().asReversed()) {
            if (
                deletedRecord.record.firstVersion <= toVersion &&
                toVersion < deletedRecord.deletedAtVersion
            ) {
                return deletedRecord.record
            }
        }

        return null
    }

    /** Return the lifetime visible at the cutoff and every retained lifetime preceding it. */
    internal fun getRecordHistoryByKey(key: ByteArray, toVersion: HLC?): List<DataRecord<DM>> {
        val lookupKey = Bytes(key)
        val visible = getByKeyAtVersion(lookupKey, toVersion) ?: return emptyList()
        val archived = archivedByKey[lookupKey] ?: return listOf(visible)
        val previous = archived.mapNotNull { it.record.takeIf { record -> record.firstVersion < visible.firstVersion } }
        return (previous + visible).sortedBy { it.firstVersion.timestamp }
    }

    internal fun hasArchivedLifetime(key: Bytes) = key in archivedByKey

    /** Get all records visible at [toVersion], sorted by key */
    internal fun getRecordsAtVersion(toVersion: HLC?): List<DataRecord<DM>> {
        if (toVersion == null) return records
        // Current records are already ordered by key; only archived incarnations require merging.
        if (!hasArchivedRecords) return records.filter { it.firstVersion <= toVersion }

        val visibleRecords = mutableListOf<DataRecord<DM>>()
        val visibleKeys = mutableSetOf<Bytes>()

        for (record in records) {
            if (record.firstVersion <= toVersion) {
                visibleRecords += record
                visibleKeys += record.key
            }
        }

        for (lifetimes in archivedByKey.values) for (deletedRecord in lifetimes.asReversed()) {
            if (deletedRecord.record.firstVersion > toVersion || toVersion >= deletedRecord.deletedAtVersion) continue
            val key = deletedRecord.record.key
            if (visibleKeys.add(key)) {
                visibleRecords += deletedRecord.record
            }
        }

        visibleRecords.sortBy { it.key }
        return visibleRecords
    }
}
