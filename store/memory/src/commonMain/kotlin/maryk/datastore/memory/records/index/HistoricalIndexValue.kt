package maryk.datastore.memory.records.index

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.toPersistentList
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.datastore.memory.records.lastVersionIndex

/** Ownership changes for one indexed value, retained in applied order. */
internal class HistoricalIndexValue<DM : IsRootDataModel, T : Any>(
    override val value: T,
    records: List<IsRecordAtVersion<DM>>,
    private val orderedByVersion: Boolean = records.isSortedWith { first, second ->
        first.version.compareTo(second.version)
    },
) : IsIndexItem<DM, T> {
    val records = records.toPersistentList()
    private var orderedRecords: PersistentList<IsRecordAtVersion<DM>>? = null
    private var unorderedLookups = 0

    override val owner get() = records.last().owner
    override val version get() = records.last().version

    /** Keep write-only replay cheap and prepare the ordered view only when it is needed. */
    val historyByVersion: List<IsRecordAtVersion<DM>>
        get() = if (orderedByVersion) records else orderedRecords ?: buildOrderedHistory().also { orderedRecords = it }

    fun appending(entry: IsRecordAtVersion<DM>): HistoricalIndexValue<DM, T> {
        val ordered = orderedByVersion && (records.isEmpty() || records.last().version <= entry.version)
        return HistoricalIndexValue(value, records.adding(entry), ordered).also { next ->
            orderedRecords?.let { next.orderedRecords = insert(it, entry) }
            next.unorderedLookups = unorderedLookups
        }
    }

    private fun insert(
        history: PersistentList<IsRecordAtVersion<DM>>,
        entry: IsRecordAtVersion<DM>,
    ): PersistentList<IsRecordAtVersion<DM>> {
        if (history.isEmpty() || history.last().version <= entry.version) {
            return history.adding(resolve(entry, history.lastOrNull()?.owner))
        }
        // Insert after equal versions to retain last-write ordering within a version.
        val position = history.lastVersionIndex(entry.version) { it.version } + 1
        return history.mutate { entries ->
            entries.add(position, resolve(entry, entries.getOrNull(position - 1)?.owner))
            var previous = entries[position].owner
            for (index in position + 1 until entries.size) {
                val old = entries[index]
                val resolved = resolve(old, previous)
                if (resolved === old) break
                entries[index] = resolved
                previous = resolved.owner
            }
        }
    }

    override fun ownerAtVersion(version: HLC): IndexOwner<DM>? {
        if (orderedByVersion) return records.getOrNull(records.lastVersionIndex(version) { it.version })?.owner
        if (orderedRecords == null && ++unorderedLookups <= 8) return findUnordered(version)
        return historyByVersion.let { it.getOrNull(it.lastVersionIndex(version) { entry -> entry.version })?.owner }
    }

    private fun findUnordered(version: HLC): IndexOwner<DM>? {
        var claimIndex = -1
        var hasRelease = false
        for (index in records.indices) {
            val entry = records[index]
            if (entry.version > version) continue
            if (entry.releasedOwner != null) {
                hasRelease = true
            } else if (claimIndex < 0 || entry.version >= records[claimIndex].version) {
                claimIndex = index
            }
        }
        if (claimIndex < 0) return null
        val claim = records[claimIndex]
        val owner = checkNotNull(claim.owner)
        if (!hasRelease) return owner
        for (index in records.indices) {
            val entry = records[index]
            if (entry.releasedOwner === owner && entry.version <= version &&
                (entry.version > claim.version || entry.version == claim.version && index > claimIndex)
            ) return null
        }
        return owner
    }

    private fun buildOrderedHistory(): PersistentList<IsRecordAtVersion<DM>> {
        val history = records.toMutableList()
        history.sortWith { first, second -> first.version.compareTo(second.version) }
        var previous: IndexOwner<DM>? = null
        for (index in history.indices) {
            val resolved = resolve(history[index], previous)
            history[index] = resolved
            previous = resolved.owner
        }
        return history.toPersistentList()
    }

    private fun resolve(entry: IsRecordAtVersion<DM>, previous: IndexOwner<DM>?): IsRecordAtVersion<DM> {
        val releasedOwner = entry.releasedOwner ?: return entry
        val owner = if (releasedOwner === previous) null else previous
        return if (owner === entry.owner) entry else OwnedIndexRelease(owner, entry.version, releasedOwner)
    }

    fun forgetting(erased: IndexOwner<DM>): HistoricalIndexValue<DM, T> =
        HistoricalIndexValue(value, records.mutate { changes -> changes.removeAll { it.owner === erased } }, orderedByVersion)
}
