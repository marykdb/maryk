package maryk.datastore.indexeddb

import kotlin.uuid.Uuid
import maryk.core.properties.types.Bytes
import maryk.datastore.indexeddb.processors.keyPrefixUpperBound
import maryk.datastore.shared.rejectAtomicLimit
import maryk.datastore.shared.DEFAULT_READ_PAGE_BYTES
import maryk.datastore.shared.MAX_ATOMIC_WORK_BYTES
import maryk.datastore.shared.MAX_ATOMIC_SCAN_ROWS
import maryk.datastore.shared.currentAtomicContext
import maryk.lib.extensions.compare.compareTo

internal val TransactionRevisionKey = "transaction/revision".encodeToByteArray()

/** Explicit opt-in: writeBatch must use one native transaction and transaction must fence all Maryk writers. */
interface AtomicIndexedDbByteStore : IndexedDbByteStore

/** Coroutine-local routing keeps background readers out of uncommitted staging state. */
internal class AtomicAwareIndexedDbByteStore(
    private val delegate: IndexedDbByteStore,
    private val owner: Any,
) : IndexedDbByteStore by delegate, IndexedDbPageReader, IndexedDbBatchReadStore, IndexedDbKeyReadStore, IndexedDbKeyRangeProbe,
    IndexedDbPairReadStore, IndexedDbAddTargetReadStore, IndexedDbBatchKeyProbe {
    internal var onReadBatch: ((String, Int) -> Unit)? = null
    private suspend fun active() = currentAtomicContext(owner)?.transaction as? StagedIndexedDbByteStore ?: delegate
    internal suspend fun supportsKeyOnlyReads() = active() is IndexedDbKeyReadStore
    internal suspend fun supportsByteLimitedReads() = active() is IndexedDbPageReader
    override suspend fun <T> transaction(storeNames: Set<String>, mode: IndexedDbTransactionMode, block: suspend (IndexedDbByteStore) -> T): T =
        if (active() !== delegate) block(this) else delegate.transaction(storeNames, mode) { block(this) }
    override suspend fun getBatchValues(storeName: String, keys: List<ByteArray>) = active().getBatch(storeName, keys)
    override suspend fun <T> mapBatchValues(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> {
        val target = active()
        return if (target is IndexedDbBatchReadStore) target.mapBatchValues(storeName, keys, transform)
        else target.getBatch(storeName, keys).mapIndexed(transform)
    }
    override suspend fun <T> mapSnapshotWindow(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> {
        val target = active()
        return if (target is IndexedDbBatchReadStore) target.mapSnapshotWindow(storeName, keys, transform)
        else target.getBatch(storeName, keys.take(1)).mapIndexed(transform)
    }
    override suspend fun getPair(firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray) =
        active().getPair(firstStore, firstKey, secondStore, secondKey)
    override suspend fun readAddTarget(directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?) =
        active().readAddTarget(directory, tombstones, primary, key, start, end)
    override suspend fun getAllKeys(storeName: String, startKey: ByteArray?, endKey: ByteArray?, includeStart: Boolean, limit: Int?) =
        active().getAllKeys(storeName, startKey, endKey, includeStart, limit).also { onReadBatch?.invoke(storeName, it.size) }
    override suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray?, endExclusive: ByteArray?) =
        active().hasAnyKeyInRange(stores, start, endExclusive)
    override suspend fun probeKeys(stores: List<String>, probes: List<IndexedDbKeyProbe>) =
        active().probeKeys(stores, probes)
    override suspend fun get(storeName: String, key: ByteArray) = active().get(storeName, key)
    override suspend fun put(storeName: String, key: ByteArray, value: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Put(storeName, key, value)))
    override suspend fun delete(storeName: String, key: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Delete(storeName, key)))
    override suspend fun writeBatch(operations: List<IndexedDbWriteOperation>) {
        val target = active()
        val changesData = operations.any { it.storeName != "meta" && it.storeName != CommitJournalStoreName && it.storeName != CommitConsumerStoreName }
        target.writeBatch(if (target === delegate && changesData) operations +
            IndexedDbWriteOperation.Put("meta", TransactionRevisionKey, Uuid.random().toByteArray()) else operations)
    }
    override suspend fun scan(storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?, includeEnd: Boolean, reverse: Boolean, limit: UInt) =
        active().scan(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit).also { onReadBatch?.invoke(storeName, it.size) }
    override suspend fun scanPage(
        storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
        includeEnd: Boolean, reverse: Boolean, limit: UInt, byteLimit: Int,
    ) = active().readPage(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit, byteLimit)
        .also { onReadBatch?.invoke(storeName, it.size) }
}

internal class StagedIndexedDbByteStore(private val delegate: IndexedDbByteStore) : IndexedDbByteStore by delegate, IndexedDbPageReader,
    IndexedDbPairReadStore, IndexedDbKeyRangeProbe, IndexedDbAddTargetReadStore, IndexedDbBatchReadStore {
    private val pending = linkedMapOf<Pair<String, Bytes>, IndexedDbWriteOperation>()
    private val primaryPrefixes = mutableMapOf<String, PendingPrefixes>()
    val operations: List<IndexedDbWriteOperation> get() = pending.values.toList()
    var journalKey: ByteArray? = null
    private var workBytes = 0L
    private fun budget(bytes: Long) {
        workBytes += bytes
        if (workBytes > MAX_ATOMIC_WORK_BYTES) rejectAtomicLimit("workBytes", MAX_ATOMIC_WORK_BYTES.toULong(), workBytes.toULong())
    }
    override suspend fun get(storeName: String, key: ByteArray): ByteArray? =
        when (val operation = pending[storeName to Bytes(key)]) {
            is IndexedDbWriteOperation.Put -> operation.value
            is IndexedDbWriteOperation.Delete -> null
            null -> delegate.get(storeName, key)?.also { budget(it.size.toLong() + key.size) }
        }

    override suspend fun getBatchValues(storeName: String, keys: List<ByteArray>): List<ByteArray?> {
        if (delegate !is IndexedDbBatchReadStore) return keys.map { get(storeName, it) }
        // Charge native values as each request completes, so a batch cannot
        // accumulate an unbounded response before the atomic budget is checked.
        fun stored(index: Int, value: ByteArray?): ByteArray? {
            if (value != null) budget(keys[index].size.toLong() + value.size)
            return value
        }
        if (pending.isEmpty()) return delegate.mapBatchValues(storeName, keys, ::stored)

        // Never fetch a shadowed value. The staged operation already paid for
        // its bytes, while each repeated native read still counts separately.
        val result = MutableList<ByteArray?>(keys.size) { null }
        val positions = ArrayList<Int>(keys.size)
        keys.forEachIndexed { index, key ->
            when (val operation = pending[storeName to Bytes(key)]) {
                is IndexedDbWriteOperation.Put -> result[index] = operation.value
                is IndexedDbWriteOperation.Delete -> Unit
                null -> positions += index
            }
        }
        if (positions.isNotEmpty()) {
            delegate.mapBatchValues(storeName, positions.map(keys::get)) { offset, value ->
                val index = positions[offset]
                result[index] = stored(index, value)
            }
        }
        return result
    }

    override suspend fun getPair(
        firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray,
    ): Pair<ByteArray?, ByteArray?> {
        if (delegate !is IndexedDbPairReadStore ||
            (firstStore to Bytes(firstKey)) in pending || (secondStore to Bytes(secondKey)) in pending
        ) return get(firstStore, firstKey) to get(secondStore, secondKey)
        val result = delegate.getPair(firstStore, firstKey, secondStore, secondKey)
        result.first?.let { budget(it.size.toLong() + firstKey.size) }
        result.second?.let { budget(it.size.toLong() + secondKey.size) }
        return result
    }

    override suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray?, endExclusive: ByteArray?): Boolean {
        if (stores.isEmpty()) return false
        if (delegate is IndexedDbKeyRangeProbe && pending.keys.none { it.first in stores }) {
            return delegate.hasAnyKeyInRange(stores, start, endExclusive)
        }
        return stores.any { scan(it, startKey = start, endKey = endExclusive, includeEnd = false, limit = 1u).isNotEmpty() }
    }

    override suspend fun readAddTarget(
        directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?,
    ): IndexedDbAddTarget {
        // An unrelated insert in the same store must not turn every later probe
        // into one scan of all pending operations per primary store.
        if (delegate is IndexedDbAddTargetReadStore &&
            !hasPendingAddTarget(directory, tombstones, primary, key, start, end)
        ) {
            val result = delegate.readAddTarget(directory, tombstones, primary, key, start, end)
            result.record?.let { budget(it.size.toLong() + key.size) }
            result.tombstone?.let { budget(it.size.toLong() + key.size) }
            return result
        }
        val (record, tombstone) = getPair(directory, key, tombstones, key)
        return IndexedDbAddTarget(record, tombstone, record == null && hasAnyKeyInRange(primary, start, end))
    }

    private fun hasPendingAddTarget(
        directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?,
    ): Boolean {
        if (pending.isEmpty()) return false
        val record = Bytes(key)
        if (directory to record in pending || tombstones to record in pending) return true
        if (!keyPrefixUpperBound(start).contentEquals(end)) return true
        val prefix = Bytes(start)
        return primary.any { store ->
            val index = primaryPrefixes.getOrPut(store) {
                PendingPrefixes(start.size).also { prefixes ->
                    for (op in pending.values) if (op.storeName == store) prefixes.add(op.key)
                }
            }
            index.mayContain(prefix)
        }
    }

    // Both puts and deletes shadow the native view. Shorter keys can sort
    // inside a fixed-width range when its upper bound carries, so fall back
    // to the full merge for those stores and for a different prefix width.
    private class PendingPrefixes(private val width: Int) {
        private val keys = mutableSetOf<Bytes>()
        private var hasShortKey = false

        fun add(key: ByteArray) {
            if (key.size < width) hasShortKey = true else keys.add(Bytes(key.copyOf(width)))
        }

        fun mayContain(prefix: Bytes) = hasShortKey || prefix.size != width || prefix in keys
    }

    override suspend fun put(storeName: String, key: ByteArray, value: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Put(storeName, key, value)))
    override suspend fun delete(storeName: String, key: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Delete(storeName, key)))
    override suspend fun writeBatch(operations: List<IndexedDbWriteOperation>) {
        operations.forEach { operation ->
            budget(operation.key.size.toLong() + ((operation as? IndexedDbWriteOperation.Put)?.value?.size ?: 0))
            pending[operation.storeName to Bytes(operation.key)] = operation
            primaryPrefixes[operation.storeName]?.add(operation.key)
        }
    }
    // Each pending key has one final operation. Only the first limit puts can enter
    // the merged prefix. Look up deletes in pending as their native rows arrive.
    internal fun stagedPuts(
        storeName: String, reverse: Boolean, limit: UInt, inRange: (ByteArray) -> Boolean,
    ): List<IndexedDbWriteOperation.Put> {
        val order = Comparator<IndexedDbWriteOperation.Put> { a, b ->
            if (reverse) b.key.compareTo(a.key) else a.key.compareTo(b.key)
        }
        val puts = mutableListOf<IndexedDbWriteOperation.Put>()
        fun trim() {
            puts.sortWith(order)
            if (puts.size.toUInt() > limit) puts.subList(limit.toInt(), puts.size).clear()
        }
        for (op in pending.values) {
            if (op !is IndexedDbWriteOperation.Put || op.storeName != storeName || !inRange(op.key)) continue
            puts += op
            if (puts.size.toUInt() / 2u >= limit) trim()
        }
        trim()
        return puts
    }

    override suspend fun scan(storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?, includeEnd: Boolean, reverse: Boolean, limit: UInt) =
        scanPage(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit, 0)

    override suspend fun scanPage(
        storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
        includeEnd: Boolean, reverse: Boolean, limit: UInt, byteLimit: Int,
    ): List<Pair<ByteArray, ByteArray>> {
        val storedByteLimit = if (byteLimit > 0) byteLimit else DEFAULT_READ_PAGE_BYTES
        var remainingBytes = byteLimit.toLong()
        if (limit == 0u) return emptyList()
        fun inRange(key: ByteArray) =
            (startKey == null || key > startKey || includeStart && key.contentEquals(startKey)) &&
                (endKey == null || key < endKey || includeEnd && key.contentEquals(endKey))
        val overlay = stagedPuts(storeName, reverse, limit, ::inRange)
        var overlayIndex = 0
        var cursor: ByteArray? = null
        var page = emptyList<Pair<ByteArray, ByteArray>>()
        var pageIndex = 0
        var exhausted = false
        var scanned = 0L
        val result = mutableListOf<Pair<ByteArray, ByteArray>>()
        suspend fun nextStored(): Pair<ByteArray, ByteArray>? {
            if (pageIndex == page.size && !exhausted) {
                val pageLimit = minOf(256u, limit - result.size.toUInt())
                page = delegate.readPage(storeName,
                    if (reverse) startKey else cursor ?: startKey,
                    if (reverse || cursor == null) includeStart else false,
                    if (reverse) cursor ?: endKey else endKey,
                    if (!reverse || cursor == null) includeEnd else false,
                    reverse, pageLimit, storedByteLimit)
                pageIndex = 0
                exhausted = page.endsRange(pageLimit, storedByteLimit)
                if (page.isNotEmpty()) cursor = page.last().first
                scanned += page.size
                if (scanned > MAX_ATOMIC_SCAN_ROWS) rejectAtomicLimit("scanRows", MAX_ATOMIC_SCAN_ROWS.toULong(), scanned.toULong())
                page.forEach { budget(it.first.size.toLong() + it.second.size) }
            }
            return page.getOrNull(pageIndex++)
        }
        var stored = nextStored()
        while (result.size.toUInt() < limit) {
            val staged = overlay.getOrNull(overlayIndex)
            if (stored == null && staged == null) break
            val comparison = if (stored != null && staged != null) {
                if (reverse) staged.key.compareTo(stored.first) else stored.first.compareTo(staged.key)
            } else if (stored == null) 1 else -1
            if (comparison >= 0) {
                overlayIndex++
                val put = requireNotNull(staged)
                result += put.key to put.value
                remainingBytes -= put.key.size.toLong() + put.value.size
            } else {
                val row = requireNotNull(stored)
                if (pending.isEmpty() || (storeName to Bytes(row.first)) !in pending) {
                    result += row
                    remainingBytes -= row.first.size.toLong() + row.second.size
                }
            }
            if (byteLimit > 0 && remainingBytes <= 0) break
            // Don't fetch a page beyond the requested result boundary.
            if (comparison <= 0 && result.size.toUInt() < limit) stored = nextStored()
        }
        return result
    }
}
