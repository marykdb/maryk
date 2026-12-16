package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalUpdate

/**
 * History indexes yield descending revisions but ascending keys within a revision.
 * Only the last revision can overflow the window. Keep its newest scan positions
 * and discard their predecessors before decoding another page of payloads.
 */
class HistoryScanWindow<DM : IsRootDataModel>(
    private val limit: Int,
    private val keys: MutableList<Key<DM>>,
    private val versions: MutableMap<Key<DM>, ULong>,
    private val updates: MutableList<IsUpdateResponse<DM>>,
    private val seen: MutableSet<Key<DM>>,
) {
    private var nextIndex = 0
    private val filtered = ScanLookupCache<Key<DM>, Unit>()

    init { require(limit > 0) }

    operator fun contains(key: Key<DM>): Boolean = key in seen || key in filtered

    /** A cache miss only repeats the same selection against the scan's fixed read view. */
    fun reject(key: Key<DM>) {
        filtered[key] = Unit
    }

    fun add(key: Key<DM>, version: ULong): Int {
        if (keys.size / 2 >= limit) trim()
        keys += key
        versions[key] = version
        seen += key
        return nextIndex++
    }

    private fun trim() {
        val overflow = keys.size - limit
        if (overflow <= 0) return
        val cutoff = versions.getValue(keys.last())
        val firstTie = keys.indexOfFirst { versions.getValue(it) == cutoff }
        val removed = keys.subList(firstTie, firstTie + overflow)
        for (key in removed) {
            versions.remove(key)
            // Each (version, key) occurs once. The scan stops before the next older revision.
            seen.remove(key)
        }
        removed.clear()
        updates.removeAll { update ->
            when (update) {
                is AdditionUpdate<*> -> update.key !in versions
                is ChangeUpdate<*> -> update.key !in versions
                is RemovalUpdate<*> -> update.key !in versions
                else -> false
            }
        }
    }

    fun finish() {
        trim()
        // Stable ordering retains the reversed encounter order for equal versions.
        keys.reverse()
        keys.sortByDescending { versions.getValue(it) }
    }
}
