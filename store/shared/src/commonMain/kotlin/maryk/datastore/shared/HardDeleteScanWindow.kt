package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate

/** Unfiltered catch-up reserves primary-key window slots for retained deletions. */
fun ScanUpdatesRequest<*>.includesHardDeletesInTableWindow(): Boolean =
    where == null && fromVersion > 0uL

/** Merge version-ordered hard deletes into a primary-key ordered scan window. */
class HardDeleteScanWindow<DM : IsRootDataModel>(
    private val liveKeys: MutableList<Key<DM>>,
    private val ranges: KeyScanRanges,
    private val direction: Direction,
    private val limit: Int,
) {
    private val deletions = mutableMapOf<Key<DM>, ULong>()
    private val keyOrder = Comparator<Key<DM>> { first, second ->
        val comparison = first compareTo second
        if (direction == ASC) comparison else -comparison
    }
    private var lastEligibleKey = liveKeys.lastOrNull().takeIf { liveKeys.size == limit }

    /** Accept deletes in descending revision order. Keep the newest delete for each key. */
    fun offer(key: Key<DM>, version: ULong) {
        if (!ranges.matchesScanKey(key.bytes, direction)) return
        if (lastEligibleKey?.let { keyOrder.compare(key, it) > 0 } == true) return
        if (key in deletions) return
        deletions[key] = version
        if (deletions.size == 2 * limit) {
            val kept = deletions.keys.sortedWith(keyOrder).take(limit)
            lastEligibleKey = kept.last()
            deletions.keys.retainAll(kept.toSet())
        }
    }

    /** Remove displaced live rows, append their window's deletions and return its newest revision. */
    fun mergeInto(updates: MutableList<IsUpdateResponse<DM>>, liveVersions: Map<Key<DM>, ULong>): ULong {
        if (deletions.isEmpty()) return liveVersions.values.maxOrNull() ?: 0uL
        val live = liveKeys.toHashSet()
        val selected = live.union(deletions.keys).sortedWith(keyOrder).take(limit)
        val liveCount = selected.count { it in live }
        if (liveCount < liveKeys.size) {
            // Inserting keys into a sorted window can only displace a suffix of its live rows.
            val excluded = liveKeys.subList(liveCount, liveKeys.size)
            val excludedKeys = excluded.toHashSet()
            updates.removeAll { update ->
                when (update) {
                    is AdditionUpdate<DM> -> update.key in excludedKeys
                    is ChangeUpdate<DM> -> update.key in excludedKeys
                    is RemovalUpdate<DM> -> update.key in excludedKeys
                    else -> false
                }
            }
            excluded.clear()
        }
        var lastVersion = liveKeys.maxOfOrNull { liveVersions[it] ?: 0uL } ?: 0uL
        val reportedDeletes = updates.filterIsInstance<RemovalUpdate<DM>>().toHashSet()
        for (key in selected) {
            val version = deletions[key] ?: continue
            val removal = RemovalUpdate(key, version, HardDelete)
            if (removal !in reportedDeletes) updates += removal
            lastVersion = maxOf(lastVersion, version)
        }
        return lastVersion
    }
}

/** Prefer the point tombstone for current reconciliation and retain history across compaction. */
fun <DM : IsRootDataModel> findHardDeleteRevisions(
    keys: Collection<Key<DM>>,
    fromVersion: ULong,
    toVersion: ULong?,
    readLatest: (Key<DM>) -> ULong?,
    visitHistory: ((Key<DM>, ULong) -> Boolean) -> Unit,
): Map<Key<DM>, ULong> = findHardDeleteRevisions(keys, fromVersion, toVersion, readLatest, visitHistory, null)

/** Each retained source visits deletion revisions in descending order. */
fun <DM : IsRootDataModel> findHardDeleteRevisions(
    keys: Collection<Key<DM>>,
    fromVersion: ULong,
    toVersion: ULong?,
    readLatest: (Key<DM>) -> ULong?,
    visitHistory: ((Key<DM>, ULong) -> Boolean) -> Unit,
    visitRetainedHistory: (((Key<DM>, ULong) -> Boolean) -> Unit)?,
): Map<Key<DM>, ULong> {
    val upper = toVersion ?: ULong.MAX_VALUE
    if (keys.isEmpty() || fromVersion > upper) return emptyMap()
    val retained = mutableMapOf<Key<DM>, ULong>()
    val unresolved = mutableSetOf<Key<DM>>()
    for (key in keys) {
        val version = readLatest(key)
        if (version != null && version in fromVersion..upper) retained[key] = version
        else unresolved += key
    }
    if (unresolved.isNotEmpty()) {
        val requested = if (visitRetainedHistory != null) unresolved.toSet() else unresolved
        fun accept(key: Key<DM>, version: ULong): Boolean {
            if (version in fromVersion..upper && unresolved.remove(key)) {
                retained[key] = maxOf(retained[key] ?: 0uL, version)
            }
            return unresolved.isNotEmpty()
        }
        visitHistory(::accept)
        if (visitRetainedHistory != null) {
            // A match in one source can have a newer counterpart in the other.
            unresolved.addAll(requested)
            visitRetainedHistory(::accept)
        }
    }
    return retained
}

/** Apply releases and existing-record changes before additions at the same revision. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.sortChronologicalUpdates() {
    sortWith(compareBy<IsUpdateResponse<DM>> { it.version }.thenBy {
        when (it) {
            is RemovalUpdate<DM> -> if (it.reason == HardDelete || it.reason == SoftDelete) 0 else 2
            is ChangeUpdate<DM> -> it.changes.replayOrderAtSameVersion()
            else -> 2
        }
    })
}

/** A membership removal describes the final query window rather than a recorded deletion. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.stampMembershipRemovals(checkpoint: ULong) {
    for (index in indices) {
        val event = this[index]
        if (event is RemovalUpdate<DM> && event.reason == NotInRange && event.version != checkpoint) {
            this[index] = event.copy(version = checkpoint)
        }
    }
}
