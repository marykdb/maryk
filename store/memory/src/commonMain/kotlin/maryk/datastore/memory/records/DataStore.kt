package maryk.datastore.memory.records

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentListOf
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

    private var recordEntries = PersistentRecordList<DataRecord<DM>>()
    val records get() = recordEntries
    private var archivedByKey = persistentHashMapOf<Bytes, PersistentList<HardDeletedRecord<DM>>>()
    private var archivedKeys = PersistentRecordList<Bytes>()
    // Keep an append order for restore cursors, including multiple lifetimes of one key.
    private var archivedInApplyOrder = persistentListOf<HardDeletedRecord<DM>>()
    val hasArchivedRecords: Boolean get() = archivedByKey.isNotEmpty()

    fun archive(deleted: HardDeletedRecord<DM>) {
        val key = deleted.record.key
        val lifetimes = archivedByKey[key] ?: run {
            val index = archivedKeys.binarySearch { it compareTo key }
            check(index < 0)
            archivedKeys.add(-index - 1, key)
            persistentListOf()
        }
        archivedByKey = archivedByKey.putting(key, lifetimes.adding(deleted))
        archivedInApplyOrder = archivedInApplyOrder.adding(deleted)
    }

    fun retainedDeletedLifetimes(offset: Int): List<RetainedDeletedLifetime> {
        require(offset >= 0)
        if (offset >= archivedInApplyOrder.size) return emptyList()
        val pageSize = minOf(RETAINED_DELETED_LIFETIME_PAGE_SIZE, archivedInApplyOrder.size - offset)
        return archivedInApplyOrder.subList(offset, offset + pageSize).map { (record, deletion) ->
            RetainedDeletedLifetime(record.key, record.firstVersion.timestamp, deletion.timestamp)
        }
    }

    private var hardDeleteTombstones = persistentHashMapOf<Bytes, HLC>()
    // Keep the normal append path and avoid shifting the vector for replayed revisions.
    private var updateHistoryEntries = persistentListOf<UpdateHistoryRecord>()
    private var backdatedUpdateHistory: PersistentRecordList<UpdateHistoryRecord>? = null
    var historyReplayRevision: Bytes? = null
        private set

    fun onHistoryReplay(emit: FlowUpdateEmitter): FlowUpdateEmitter = { update ->
        if (keepUpdateHistoryIndex) historyReplayRevision = Bytes(Uuid.random().toByteArray())
        emit(update)
    }
    // Share immutable revision chains when staging a transaction.
    private var hardDeleteHistoryByKey = persistentHashMapOf<Bytes, HardDeleteRevision>()
    private val indexes: MutableList<IndexValues<DM>> = mutableListOf()
    private val uniqueIndices: MutableList<UniqueIndexValues<DM, Comparable<Any>>> = mutableListOf()

    private var chargeStaging: ((Int) -> Unit)? = null

    /** Only targeted records are deep-copied. Index owners and unchanged entries are shared. */
    fun copyForAtomic(targetKeys: Set<Bytes>, budget: (Int) -> Unit): DataStore<DM> {
        val copy = DataStore(keepAllVersions, keepUpdateHistoryIndex, dataModel)
        copy.chargeStaging = budget
        copy.recordEntries = recordEntries.fork()
        for (key in targetKeys) {
            val index = records.binarySearch { it.key compareTo key }
            if (index < 0) continue
            val original = records[index]
            budget(1 + original.values.size)
            copy.records[index] = original.copy(values = original.values.map { node ->
                if (node is DataRecordHistoricValues<*>) node.copyForChange() else node
            })
        }
        copy.archivedByKey = archivedByKey
        copy.archivedKeys = archivedKeys.fork()
        copy.archivedInApplyOrder = archivedInApplyOrder
        copy.hardDeleteTombstones = hardDeleteTombstones
        copy.updateHistoryEntries = updateHistoryEntries
        copy.backdatedUpdateHistory = backdatedUpdateHistory?.fork()
        copy.historyReplayRevision = historyReplayRevision
        copy.hardDeleteHistoryByKey = hardDeleteHistoryByKey
        for (source in indexes) {
            val staged = IndexValues<DM>(source.indexReference)
            staged.stageFrom(source, budget)
            copy.indexes.add(staged)
        }
        for (source in uniqueIndices) {
            val staged = UniqueIndexValues<DM, Comparable<Any>>(source.indexReference, source.numberType)
            staged.stageFrom(source, budget)
            copy.uniqueIndices.add(staged)
        }
        return copy
    }

    fun finishAtomicCopy() {
        chargeStaging = null
        indexes.forEach { it.chargeStaging = null }
        uniqueIndices.forEach { it.chargeStaging = null }
    }

    internal fun addToUpdateHistory(version: HLC, keyBytes: ByteArray, isHardDelete: Boolean = false) {
        if (!keepUpdateHistoryIndex) return
        val revision = version.timestamp
        val last = updateHistoryEntries.lastOrNull()
        val entry = if (last == null || last.version < revision ||
            last.version == revision && (last.keyBytes compareTo keyBytes) < 0
        ) {
            UpdateHistoryRecord(revision, keyBytes.copyOf(), isHardDelete).also {
                updateHistoryEntries = updateHistoryEntries.adding(it)
            }
        } else {
            replaceOrInsertEarlierHistory(revision, keyBytes, isHardDelete) ?: return
        }
        if (isHardDelete) {
            val key = Bytes(entry.keyBytes)
            hardDeleteHistoryByKey = hardDeleteHistoryByKey.putting(key, HardDeleteRevision(revision, hardDeleteHistoryByKey[key]))
        }
    }

    private fun replaceOrInsertEarlierHistory(revision: ULong, keyBytes: ByteArray, isHardDelete: Boolean): UpdateHistoryRecord? {
        val appendedIndex = updateHistoryEntries.binarySearch { it.comparePosition(revision, keyBytes) }
        if (appendedIndex >= 0) {
            val existing = updateHistoryEntries[appendedIndex]
            if (existing.isHardDelete == isHardDelete) return null
            return existing.copy(isHardDelete = isHardDelete).also {
                updateHistoryEntries = updateHistoryEntries.replacingAt(appendedIndex, it)
            }
        }

        val backdated = backdatedUpdateHistory
            ?: PersistentRecordList<UpdateHistoryRecord>().also { backdatedUpdateHistory = it }
        val index = backdated.binarySearch { it.comparePosition(revision, keyBytes) }
        if (index < 0) {
            return UpdateHistoryRecord(revision, keyBytes.copyOf(), isHardDelete).also { backdated.add(-index - 1, it) }
        }
        val existing = backdated[index]
        if (existing.isHardDelete == isHardDelete) return null
        return existing.copy(isHardDelete = isHardDelete).also { backdated[index] = it }
    }

    internal fun scanUpdateHistory(fromVersion: ULong, toVersion: ULong, afterKey: ByteArray?): Sequence<UpdateHistoryRecord> {
        val appended = updateHistoryEntries.asReversed().scanUpdateHistory(fromVersion, toVersion, afterKey)
        val backdated = backdatedUpdateHistory ?: return appended
        if (backdated.last().version < fromVersion) return appended
        val backdatedSnapshot = backdated.fork()
        return mergeUpdateHistory(
            appended,
            backdatedSnapshot.scanBackdatedHistory(fromVersion, toVersion, afterKey),
        ) { left, right ->
            if (left.version == right.version) left.keyBytes <= right.keyBytes else left.version > right.version
        }
    }

    internal fun updateHistoryAtOrBefore(toVersion: ULong): Sequence<UpdateHistoryRecord> {
        val appended = updateHistoryEntries.asReversed()
        val appendStart = if (toVersion == ULong.MAX_VALUE) 0 else appended.firstHistoryIndexAtOrBefore(toVersion)
        val descending = Sequence { appended.listIterator(appendStart) }
        val backdated = backdatedUpdateHistory?.fork() ?: return descending
        val treeStart = backdated.lastAtOrBefore(toVersion)
        return mergeUpdateHistory(descending, Sequence { backdated.iterateFrom(treeStart, reverse = true) }) { left, right ->
            left.comparePosition(right.version, right.keyBytes) >= 0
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
            if (it !== dataRecord.indexOwner) {
                throw UniqueException(dataRecordValue.reference, it.key)
            }
        }
    }

    /** Get unique index for [indexReference] or create it if it does not exist. */
    internal fun getOrCreateIndex(indexReference: ByteArray): IndexValues<DM> {
        val i = indexes.binarySearch { it.indexReference compareTo indexReference }
        return if (i < 0) {
            IndexValues<DM>(indexReference).also {
                it.chargeStaging = chargeStaging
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
                it.chargeStaging = chargeStaging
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

    internal fun getByKey(key: Bytes): DataRecord<DM>? = records.find { it.key compareTo key }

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
            hardDeleteTombstones = hardDeleteTombstones.putting(keyBytes, version)
        }
    }

    internal fun clearHardDeleteTombstone(key: ByteArray) {
        hardDeleteTombstones = hardDeleteTombstones.removing(Bytes(key))
    }

    internal fun compactHardDeleteTombstones(upToVersionInclusive: ULong) {
        hardDeleteTombstones = hardDeleteTombstones.mutate { entries ->
            entries.entries.removeAll { (_, version) -> version.timestamp <= upToVersionInclusive }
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

    /** Merge current and archived keys from the page boundary until the visitor returns false. */
    internal fun forEachHistoricalRecordFrom(
        toVersion: HLC,
        start: ByteArray?,
        inclusive: Boolean,
        reverse: Boolean,
        withinRange: (ByteArray) -> Boolean,
        visit: (DataRecord<DM>, ByteArray) -> Boolean,
    ) {
        val boundary = start?.let(::Bytes)
        fun <T> PersistentRecordList<T>.startIndex(key: (T) -> Bytes): Int {
            if (boundary == null) return if (reverse) lastIndex else 0
            val found = binarySearch { key(it) compareTo boundary }
            return when {
                found < 0 -> -found - (if (reverse) 2 else 1)
                inclusive -> found
                reverse -> found - 1
                else -> found + 1
            }
        }
        val step = if (reverse) -1 else 1
        val currentRecords = records.iterateFrom(records.startIndex { it.key }, reverse)
        val retainedKeys = archivedKeys.iterateFrom(archivedKeys.startIndex { it }, reverse)
        var current = if (currentRecords.hasNext()) currentRecords.next() else null
        var archived = if (retainedKeys.hasNext()) retainedKeys.next() else null
        while (true) {
            val comparison = if (current == null || archived == null) 0 else current.key.compareTo(archived) * step
            val takeCurrent = current != null && (archived == null || comparison <= 0)
            val takeArchived = archived != null && (current == null || comparison >= 0)
            val key = if (takeCurrent) requireNotNull(current).key else archived ?: break
            val keyBytes = key.bytes
            if (!withinRange(keyBytes)) break
            val visible = when {
                takeCurrent && current.firstVersion <= toVersion -> current
                takeArchived -> getHardDeletedRecordByKey(key, toVersion)
                else -> null
            }
            if (visible != null && !visit(visible, keyBytes)) break
            if (takeCurrent) current = if (currentRecords.hasNext()) currentRecords.next() else null
            if (takeArchived) archived = if (retainedKeys.hasNext()) retainedKeys.next() else null
        }
    }
}
