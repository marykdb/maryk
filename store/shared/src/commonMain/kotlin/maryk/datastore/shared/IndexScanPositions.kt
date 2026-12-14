package maryk.datastore.shared

import maryk.core.properties.types.Bytes
import maryk.core.query.orders.Direction
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange

/**
 * Tracks keys within one scan attempt. A fan-out index can visit the same key many times.
 * Rebuilding all of a record's entries for each visit would cost quadratic work.
 */
class IndexScanPositions<K : Any>(private val direction: Direction, cursor: Bytes?) {
    private val boundary = cursor?.bytes
    private val emitted = HashSet<K>()
    private var earlier: HashSet<K>? = null

    operator fun contains(key: K): Boolean = key in emitted || earlier?.contains(key) == true

    fun add(key: K) = emitted.add(key)

    /** Compare a complete ordering tuple, skipping the engine's index prefix. */
    fun matches(key: K, entry: ByteArray, offset: Int, canonical: ByteArray?): Boolean {
        if (canonical == null) return false
        if (canonical.compareToRange(entry, offset) == 0) return true

        // A mismatch alone is insufficient. The canonical entry may still be ahead of us.
        // Only remember keys whose first eligible entry belongs to a previous page.
        if (boundary != null) {
            val comparison = canonical compareTo boundary
            if (if (direction == Direction.ASC) comparison <= 0 else comparison >= 0) {
                val skipped = earlier ?: HashSet<K>().also { earlier = it }
                // A short page may cross arbitrarily many keys from the earlier pages.
                // Eviction costs a fresh check and cannot change the result.
                if (skipped.size >= 128) skipped.clear()
                skipped.add(key)
            }
        }
        return false
    }
}
