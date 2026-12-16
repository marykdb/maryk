package maryk.datastore.shared

/**
 * Count a revision once even when several qualifiers changed together. Input is grouped
 * by record, but revisions within a record can occur in any order. Ordinary histories
 * need one pass. For a deep record, finish a bounded range of the newest revisions and
 * revisit only that record below the range. Replays must use the original read view
 * and scan order. A descending history needs at most one replay.
 */
class HistoryRevisionWindow<K : Any>(
    private val replay: (K, (ULong) -> Unit) -> Unit,
    private val visit: (K, ULong) -> Unit,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 8192
    }

    init { require(pageSize > 0) }

    private var owner: K? = null
    private var ceiling = ULong.MAX_VALUE
    private var floor = 0uL
    private var anchor = 0uL
    private var previous = ULong.MAX_VALUE
    private var descending = true
    private var versions = HashSet<ULong>()
    internal val retainedCount get() = versions.size

    fun add(key: K, version: ULong) {
        if (owner != key) {
            finish()
            owner = key
            anchor = version
            previous = ULong.MAX_VALUE
            descending = true
        } else if (version != anchor) {
            if (version > previous) descending = false
            previous = version
        }
        offer(version)
    }

    private fun offer(version: ULong) {
        if (version < floor || version > ceiling) return
        versions.add(version)
        if (versions.size / 2 >= pageSize) {
            // At least one strictly older value exists, so the floor cannot be zero.
            floor = versions.sortedDescending()[pageSize - 1]
            versions.removeAll { it < floor }
        }
    }

    fun finish() {
        val key = owner ?: return
        if (floor != 0uL && descending) {
            // The creation anchor precedes the qualifiers. If all other revisions
            // descend, equal versions are adjacent once that anchor is excluded.
            // Stream the tail in one pass instead of rescanning once per page.
            for (version in versions) visit(key, version)
            versions = HashSet()
            var last: ULong? = null
            var anchorVisited = false
            replay(key) { version ->
                if (version < floor) {
                    if (version == anchor) {
                        if (!anchorVisited) visit(key, version)
                        anchorVisited = true
                    } else if (version != last) {
                        visit(key, version)
                        last = version
                    }
                }
            }
            floor = 0uL
            owner = null
            return
        }
        while (true) {
            for (version in versions) visit(key, version)
            // A single deep history must not leave a large hash table to clear for every later record.
            if (floor == 0uL && (versions.size > 256 || ceiling != ULong.MAX_VALUE)) {
                versions = HashSet()
            } else versions.clear()
            if (floor == 0uL) break
            ceiling = floor - 1uL
            floor = 0uL
            replay(key, ::offer)
        }
        ceiling = ULong.MAX_VALUE
        owner = null
    }
}
