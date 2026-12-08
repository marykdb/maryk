package maryk.datastore.shared.helpers

internal inline fun <T, K : Comparable<K>> Iterable<T>.isStrictlyIncreasingBy(key: (T) -> K): Boolean {
    val items = iterator()
    if (!items.hasNext()) return true

    var previous = key(items.next())
    while (items.hasNext()) {
        val current = key(items.next())
        if (previous >= current) return false
        previous = current
    }
    return true
}
