package maryk.datastore.shared

import kotlin.random.Random

/**
 * Cache a repeatable lookup within one fixed read view. Eviction may repeat a
 * read, so this must never be used to track already emitted results.
 */
class ScanLookupCache<K : Any, V>(private val capacity: Int = 256) {
    init { require(capacity > 0) }

    private val entries = mutableMapOf<K, V>()
    private var eviction: Eviction<K>? = null
    internal val size get() = entries.size

    operator fun contains(key: K) = key in entries
    operator fun get(key: K): V? = entries[key]

    operator fun set(key: K, value: V) {
        if (entries.size == capacity && key !in entries) {
            val slots = eviction ?: Eviction(entries.keys.toMutableList()).also { eviction = it }
            entries.remove(slots.replace(key))
        }
        entries[key] = value
    }

    fun getOrPut(key: K, load: () -> V): V {
        val existing = entries[key]
        if (existing != null) return existing
        if (key in entries) return entries.getValue(key)
        return load().also { this[key] = it }
    }

    // Adjacent revisions often revisit the same keys in the same order. FIFO
    // and clearing the table miss every lookup on a cycle of capacity + 1 keys.
    private class Eviction<K>(private val slots: MutableList<K>) {
        private val random = Random(0)
        fun replace(key: K): K = slots.set(random.nextInt(slots.size), key)
    }
}
