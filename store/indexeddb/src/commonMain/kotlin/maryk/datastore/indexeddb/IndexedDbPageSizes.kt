package maryk.datastore.indexeddb

import maryk.core.properties.types.Bytes

/**
 * Remember measured page counts and conservative widths for one locally populated directory.
 * The caller must read the revision and the records in the same native transaction.
 * No keys from individual writes or record payloads survive the transaction here.
 */
internal class IndexedDbPageSizes(databaseName: String? = null) {
    // JS and Wasm each have a single-threaded runtime. Keep only the last committed
    // width proof per database across opens. Page windows contain keys and stay local.
    private companion object {
        val recent = linkedMapOf<String, Widths>()
    }

    private val database = databaseName?.takeIf { it.length <= 256 }
    internal data class Window(
        val store: String, val start: Bytes?, val includeStart: Boolean, val end: Bytes?,
        val includeEnd: Boolean, val reverse: Boolean, val limit: UInt, val byteLimit: Int,
    )

    private var revision: Bytes? = null
    private val counts = linkedMapOf<Window, Int>()
    private var widths: Widths? = database?.let { recent[it] }
    private val untrackedStores = mutableSetOf<String>()

    internal data class Widths(
        val store: String, val previous: Bytes?, val next: Bytes, val min: Long, val max: Long,
    )

    /** A local sequence of writes can bound the first read only from a proven empty directory. */
    fun plan(writes: List<IndexedDbWriteOperation>): Widths? {
        var store: String? = null
        var next: ByteArray? = null
        var min = Long.MAX_VALUE
        var max = 0L
        for (write in writes) {
            if (write.storeName == "meta" && write.key.contentEquals(TransactionRevisionKey)) {
                next = (write as? IndexedDbWriteOperation.Put)?.value?.takeIf { it.size == 16 }
            }
            if (!write.storeName.startsWith("k:")) continue
            if (store != null && store != write.storeName) return null
            store = write.storeName
            if (store in untrackedStores || untrackedStores.size >= 64) return null
            if (write is IndexedDbWriteOperation.Put) {
                val size = write.key.size.toLong() + write.value.size
                min = minOf(min, size)
                max = maxOf(max, size)
            }
        }
        if (store == null || next == null || max == 0L) return null
        val prior = widths?.takeIf { it.store == store }
        return Widths(store, prior?.next, Bytes(next), minOf(min, prior?.min ?: min), maxOf(max, prior?.max ?: max))
    }

    fun committed(plan: Widths, empty: Boolean, prior: Bytes?) {
        val verified = if (plan.previous == null) empty else plan.previous == prior
        if (verified) {
            widths = plan
            if (database != null && plan.store.length <= 64) {
                recent.remove(database)
                if (recent.size >= 64) recent.remove(recent.keys.first())
                recent[database] = plan
            }
        } else {
            widths = null
            // Reopening an existing directory or missing a peer write invalidates
            // the bound. Avoid adding another probe to every subsequent write.
            if (untrackedStores.size < 64) untrackedStores.add(plan.store)
        }
    }

    fun window(
        store: String, start: ByteArray?, includeStart: Boolean, end: ByteArray?, includeEnd: Boolean,
        reverse: Boolean, limit: UInt, byteLimit: Int,
    ): Window? {
        if (byteLimit <= 0 || limit !in 2u..256u || !store.startsWith("k:") ||
            (start?.size ?: 0) > 256 || (end?.size ?: 0) > 256) return null
        return Window(store, start?.let(::Bytes), includeStart, end?.let(::Bytes), includeEnd, reverse, limit, byteLimit)
    }

    fun count(window: Window, observed: Bytes?): Int {
        if (observed != revision) {
            counts.clear()
            revision = observed
        }
        if (observed == null) return 0
        counts[window]?.let { return it }
        val bounds = widths?.takeIf { it.store == window.store && it.next == observed } ?: return 0
        val count = minOf(window.limit.toLong(), 1L + (window.byteLimit - 1L) / bounds.max)
        // Only the last row can cross the budget. A full bulk result must
        // either reach the row limit or be certain to cross that budget.
        return if (count == window.limit.toLong() || count * bounds.min >= window.byteLimit) count.toInt() else 0
    }

    fun remember(window: Window, observed: Bytes?, rows: List<Pair<ByteArray, ByteArray>>) {
        if (observed == null || revision != observed || rows.size < 2) return
        // Ask for one extra row on a short final page. Only a response shorter
        // than the bulk request proves exhaustion without another cursor walk.
        val count = if (rows.endsRange(window.limit, window.byteLimit)) rows.size + 1 else rows.size
        if (counts.size == 64 && window !in counts) counts.remove(counts.keys.first())
        counts[window] = count
    }
}
