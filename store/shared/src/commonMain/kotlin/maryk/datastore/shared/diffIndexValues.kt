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
    // A single insertion, deletion or up to two replacements leave the rest aligned.
    // Check each candidate against the entire opposite list to preserve duplicates.
    if (oldValues is RandomAccess && newValues is RandomAccess && oldValues.size - newValues.size in -1..1) {
        val size = minOf(oldValues.size, newValues.size)
        var at = 0
        while (at < size && oldValues[at].contentEquals(newValues[at])) at++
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
        }
        if (left == oldValues.size) {
            return IndexValueDiff(
                if (removed != null && newValues.none { it.contentEquals(removed) }) listOf(removed) else emptyList(),
                if (added != null && oldValues.none { it.contentEquals(added) }) listOf(added) else emptyList()
            )
        }
    }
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
    val missingA = other.none { it.contentEquals(a) }
    val missingB = other.none { it.contentEquals(b) }
    return when {
        missingA && missingB -> listOf(a, b)
        missingA -> listOf(a)
        missingB -> listOf(b)
        else -> emptyList()
    }
}
