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
    // Most scalar indexes have one value. Keep bounded tiny comparisons allocation-light.
    if (oldValues.size <= 4 && newValues.size <= 4) {
        return IndexValueDiff(
            removed = oldValues.filter { old -> newValues.none { old.contentEquals(it) } },
            added = newValues.filter { new -> oldValues.none { new.contentEquals(it) } },
        )
    }
    if (oldValues.size == newValues.size && oldValues is RandomAccess && newValues is RandomAccess &&
        oldValues.last().contentEquals(newValues.last()) &&
        (0 until oldValues.lastIndex).all { oldValues[it].contentEquals(newValues[it]) }
    ) return IndexValueDiff(emptyList(), emptyList())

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
