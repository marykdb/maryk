package maryk.datastore.shared

/**
 * Calculates index value membership changes without comparing every old value to every new value.
 */
fun diffIndexValues(oldValues: List<ByteArray>, newValues: List<ByteArray>): IndexValueDiff {
    if (oldValues.isEmpty()) return IndexValueDiff(emptyList(), newValues.toList())
    if (newValues.isEmpty()) return IndexValueDiff(oldValues.toList(), emptyList())
    if (oldValues.size == 1 && newValues.size == 1) {
        val old = oldValues.first()
        val new = newValues.first()
        return if (old.contentEquals(new)) IndexValueDiff(emptyList(), emptyList())
        else IndexValueDiff(listOf(old), listOf(new))
    }
    if (oldValues.size <= 4 && newValues.size <= 4) {
        return IndexValueDiff(oldValues.absentIn(newValues), newValues.absentIn(oldValues))
    }
    // A single insertion, deletion or up to four replacements leave the rest aligned.
    // Check each candidate against the entire opposite list to preserve duplicates.
    if (oldValues is RandomAccess && newValues is RandomAccess && oldValues.size - newValues.size in -1..1) {
        val size = minOf(oldValues.size, newValues.size)
        val at = commonPrefix(oldValues, newValues, size)
        if (at == size && oldValues.size == newValues.size) return IndexValueDiff(emptyList(), emptyList())
        val removed = if (oldValues.size >= newValues.size) oldValues.getOrNull(at) else null
        val added = if (newValues.size >= oldValues.size) newValues.getOrNull(at) else null
        var left = at + if (removed == null) 0 else 1
        var right = at + if (added == null) 0 else 1
        while (left < oldValues.size && oldValues[left].contentEquals(newValues[right])) {
            left++
            right++
        }
        if (left < oldValues.size && oldValues.size == newValues.size) {
            val second = left
            left++
            while (left < oldValues.size && oldValues[left].contentEquals(newValues[left])) left++
            if (left == oldValues.size) {
                return IndexValueDiff(
                    oldValues.missingPair(newValues, at, second),
                    newValues.missingPair(oldValues, at, second),
                )
            }
            if (size > 8) return diffSparseOrDense(oldValues, newValues, at, second, left)
        }
        if (left == oldValues.size) {
            return IndexValueDiff(
                if (removed != null && newValues.misses(removed)) listOf(removed) else emptyList(),
                if (added != null && oldValues.misses(added)) listOf(added) else emptyList()
            )
        }
    }
    return if (oldValues.size <= 8 && newValues.size <= 8) {
        diffSmall(oldValues, newValues)
    } else diffByMembership(oldValues, newValues)
}

// Track every matching occurrence, including duplicates on either side.
private fun diffSmall(old: List<ByteArray>, new: List<ByteArray>): IndexValueDiff {
    var retained = 0
    var present = 0
    for (i in old.indices) {
        val value = old[i]
        for (j in new.indices) {
            if (value.contentEquals(new[j])) {
                retained = retained or (1 shl i)
                present = present or (1 shl j)
            }
        }
    }
    return IndexValueDiff(old.unmarked(retained), new.unmarked(present))
}

private fun List<ByteArray>.unmarked(mask: Int): List<ByteArray> =
    if (mask == (1 shl size) - 1) emptyList()
    else filterIndexed { index, _ -> mask and (1 shl index) == 0 }

private fun diffByMembership(oldValues: List<ByteArray>, newValues: List<ByteArray>): IndexValueDiff {
    // Mark membership once per distinct old value. Filtering the original lists
    // preserves duplicate occurrences, encounter order and the actual byte arrays.
    val membership = HashMap<IndexValueKey, IndexValueKey>(oldValues.size)
    for (bytes in oldValues) {
        val key = IndexValueKey(bytes)
        membership[key] = key
    }
    val added = newValues.filter { bytes ->
        val old = membership[IndexValueKey(bytes)]
        if (old != null) old.retained = true
        old == null
    }
    val removed = oldValues.filter { !membership.getValue(IndexValueKey(it)).retained }
    return IndexValueDiff(removed, added)
}

data class IndexValueDiff(
    val removed: List<ByteArray>,
    val added: List<ByteArray>,
)

private class IndexValueKey(private val bytes: ByteArray) {
    var retained = false

    override fun equals(other: Any?) = other is IndexValueKey && bytes.contentEquals(other.bytes)

    override fun hashCode() = bytes.contentHashCode()
}

private fun List<ByteArray>.absentIn(other: List<ByteArray>): List<ByteArray> {
    var missing: ArrayList<ByteArray>? = null
    loop@ for (i in indices) {
        val value = this[i]
        for (j in other.indices) if (other[j].contentEquals(value)) continue@loop
        if (missing == null) missing = ArrayList(size)
        missing.add(value)
    }
    return missing ?: emptyList()
}

private fun List<ByteArray>.missingPair(other: List<ByteArray>, first: Int, second: Int): List<ByteArray> {
    val a = this[first]
    val b = this[second]
    val missingA = other.misses(a)
    val missingB = other.misses(b)
    return when {
        missingA && missingB -> listOf(a, b)
        missingA -> listOf(a)
        missingB -> listOf(b)
        else -> emptyList()
    }
}

// Up to four candidate scans per side remain linear. Stop at the fifth
// mismatch so dense changes still use the general membership table.
private fun diffSparseOrDense(
    old: List<ByteArray>, new: List<ByteArray>, first: Int, second: Int, third: Int,
): IndexValueDiff {
    var fourth = -1
    for (i in third + 1 until old.size) {
        if (old[i].contentEquals(new[i])) continue
        if (fourth >= 0) return diffByMembership(old, new)
        fourth = i
    }
    val changes = intArrayOf(first, second, third, fourth)
    return IndexValueDiff(old.missingAt(new, changes), new.missingAt(old, changes))
}

private fun List<ByteArray>.missingAt(other: List<ByteArray>, changes: IntArray): List<ByteArray> {
    val result = ArrayList<ByteArray>(changes.size)
    for (index in changes) {
        if (index < 0) break
        val candidate = this[index]
        if (other.misses(candidate)) result.add(candidate)
    }
    return result
}

// Called only for random-access inputs so candidate checks need no iterators.
private fun List<ByteArray>.misses(value: ByteArray): Boolean {
    for (i in indices) if (this[i].contentEquals(value)) return false
    return true
}

// Compare two positions per iteration on long unchanged prefixes. The shorter
// list bounds both reads and an odd final element is checked separately.
private fun commonPrefix(old: List<ByteArray>, new: List<ByteArray>, size: Int): Int {
    var i = 0
    while (i < size - 1) {
        if (!old[i].contentEquals(new[i])) return i
        if (!old[i + 1].contentEquals(new[i + 1])) return i + 1
        i += 2
    }
    return if (i < size && !old[i].contentEquals(new[i])) i else size
}
