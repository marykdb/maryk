package maryk.datastore.rocksdb

import kotlin.uuid.Uuid
import maryk.datastore.shared.MAX_ATOMIC_WORK_BYTES
import maryk.datastore.shared.rejectAtomicLimit
import maryk.datastore.shared.currentAtomicContext
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.GetStatus
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.RocksDBException
import maryk.rocksdb.StatusCode
import maryk.rocksdb.Transaction as RocksDBTransaction
import maryk.rocksdb.getRequiredSize
import maryk.rocksdb.getStatus
import maryk.rocksdb.rocksDBNotFound

internal val LegacyTransactionRevisionKey = "maryk.transaction/revision".encodeToByteArray()
internal val TransactionRevisionKey = "maryk.storage/transaction-revision".encodeToByteArray()
internal val TransactionReceiptPrefix = "maryk.transaction/".encodeToByteArray()
private const val DELETE_RANGE_BATCH_SIZE = 1024

class Transaction(val rocksDBDataStore: RocksDBDataStore): DBAccessor(rocksDBDataStore) {
    internal var atomicOwner = false
    private var atomicWorkBytes = 0L
    private fun budget(bytes: Int) {
        if (!atomicOwner) return
        atomicWorkBytes += bytes
        if (atomicWorkBytes > MAX_ATOMIC_WORK_BYTES) rejectAtomicLimit("workBytes", MAX_ATOMIC_WORK_BYTES.toULong(), atomicWorkBytes.toULong())
    }
    private var nativeTransaction: RocksDBTransaction? = null
    private var hasWrites = false

    fun put(columnFamilyHandle: ColumnFamilyHandle, key: ByteArray, value: ByteArray) {
        budget(key.size + value.size)
        if (columnFamilyHandle !== rocksDBDataStore.transactionMetadataHandle) hasWrites = true
        currentTransaction().put(columnFamilyHandle, key, value)
    }

    fun delete(columnFamilyHandle: ColumnFamilyHandle, key: ByteArray) {
        budget(key.size)
        if (columnFamilyHandle !== rocksDBDataStore.transactionMetadataHandle) hasWrites = true
        currentTransaction().delete(columnFamilyHandle, key)
    }

    fun deleteRange(columnFamilyHandle: ColumnFamilyHandle, start: ByteArray, end: ByteArray) {
        val transaction = currentTransaction()
        do {
            val keysToDelete = ArrayList<ByteArray>(DELETE_RANGE_BATCH_SIZE)
            transaction.getIterator(rocksDBDataStore.sequentialReadOptions, columnFamilyHandle).use { iterator ->
                iterator.seek(start)
                while (iterator.isValid() && keysToDelete.size < DELETE_RANGE_BATCH_SIZE) {
                    val key = iterator.key()
                    if (key >= end) break
                    budget(key.size)
                    keysToDelete.add(key)
                    iterator.next()
                }
                iterator.status()
            }

            for (key in keysToDelete) {
                budget(key.size)
                if (columnFamilyHandle !== rocksDBDataStore.transactionMetadataHandle) hasWrites = true
                transaction.delete(columnFamilyHandle, key)
            }
        } while (keysToDelete.size == DELETE_RANGE_BATCH_SIZE)
    }

    fun deletePrefix(columnFamilyHandle: ColumnFamilyHandle, prefix: ByteArray) =
        deletePrefix(columnFamilyHandle, prefix, exactKeySize = null)

    internal fun deletePrefix(columnFamilyHandle: ColumnFamilyHandle, prefix: ByteArray, exactKeySize: Int?) {
        val transaction = currentTransaction()
        // Versioned families compare the final eight bytes separately. The seek key
        // must carry that suffix to start at the first revision for the full prefix.
        val seekKey = exactKeySize?.let(prefix::copyOf) ?: prefix
        do {
            val keysToDelete = ArrayList<ByteArray>(DELETE_RANGE_BATCH_SIZE)
            transaction.getIterator(rocksDBDataStore.sequentialReadOptions, columnFamilyHandle).use { iterator ->
                iterator.seek(seekKey)
                while (iterator.isValid() && keysToDelete.size < DELETE_RANGE_BATCH_SIZE) {
                    val key = iterator.key()
                    if (!key.matchesRangePart(0, prefix)) break
                    if (exactKeySize == null || key.size == exactKeySize) {
                        budget(key.size)
                        keysToDelete.add(key)
                    }
                    iterator.next()
                }
                iterator.status()
            }

            for (key in keysToDelete) {
                budget(key.size)
                if (columnFamilyHandle !== rocksDBDataStore.transactionMetadataHandle) hasWrites = true
                transaction.delete(columnFamilyHandle, key)
            }
        } while (keysToDelete.size == DELETE_RANGE_BATCH_SIZE)
    }

    override fun get(columnFamilyHandle: ColumnFamilyHandle, readOptions: ReadOptions, key: ByteArray): ByteArray? =
        (if (atomicOwner) currentTransaction().getForUpdate(readOptions, columnFamilyHandle, key, true)
        else currentTransaction().get(readOptions, columnFamilyHandle, key)).also { budget(key.size + (it?.size ?: 0)) }

    override fun get(columnFamilyHandle: ColumnFamilyHandle, readOptions: ReadOptions, key: ByteArray, offset: Int, len: Int, value: ByteArray, vOffset: Int, vLen: Int): Int {
        val readKey = if (offset == 0 && len == key.size) key else key.copyOfRange(offset, offset + len)
        if (atomicOwner) {
            val bytes = get(columnFamilyHandle, readOptions, readKey) ?: return rocksDBNotFound
            bytes.copyInto(value, vOffset, 0, minOf(bytes.size, vLen, value.size - vOffset))
            return bytes.size
        }
        val targetSize = minOf(vLen, value.size - vOffset)
        val status = if (vOffset == 0 && targetSize == value.size) {
            currentTransaction().get(readOptions, columnFamilyHandle, readKey, value)
        } else {
            val buffer = ByteArray(targetSize)
            currentTransaction().get(readOptions, columnFamilyHandle, readKey, buffer).also {
                if (it.getStatus().getCode() != StatusCode.Ok) return it.requiredSizeOrNotFound()
                buffer.copyInto(value, vOffset, 0, minOf(buffer.size, value.size - vOffset))
            }
        }
        return status.requiredSizeOrNotFound()
    }

    // DB-level keyExists cannot see pending writes or track optimistic conflicts.
    internal override fun keyExists(columnFamilyHandle: ColumnFamilyHandle, readOptions: ReadOptions, key: ByteArray): Boolean =
        get(columnFamilyHandle, readOptions, key) != null

    override fun getIterator(readOptions: ReadOptions, columnFamilyHandle: ColumnFamilyHandle) =
        if (atomicOwner) object : DBIterator(currentTransaction().getIterator(readOptions, columnFamilyHandle)) {
            override fun key() = super.key().also { budget(it.size) }
            override fun readKey(target: ByteArray) = super.readKey(target).also(::budget)
            override fun value() = super.value().also { budget(it.size) }
        } else DBIterator(currentTransaction().getIterator(readOptions, columnFamilyHandle))

    fun getForUpdate(
        readOptions: ReadOptions,
        columnFamilyHandle: ColumnFamilyHandle,
        key: ByteArray
    ) = currentTransaction().getForUpdate(readOptions, columnFamilyHandle, key, true).also { budget(key.size + (it?.size ?: 0)) }

    fun commit() = commit(null)

    internal fun commit(watermark: MutationClockWatermark?) {
        if (atomicOwner) return
        val transaction = nativeTransaction ?: return
        nativeTransaction = null
        try {
            // Adds and soft deletes can commit multiple members of the same request separately.
            val pendingWatermark = watermark?.takeIf { hasWrites && it.isPending }
            if (hasWrites) {
                transaction.put(rocksDBDataStore.transactionMetadataHandle, TransactionRevisionKey, Uuid.random().toByteArray())
                pendingWatermark?.stage(transaction)
            }
            transaction.commit()
            pendingWatermark?.committed()
            hasWrites = false
        } finally {
            transaction.close()
        }
    }

    fun setSavePoint() {
        currentTransaction().setSavePoint()
    }

    fun rollbackToSavePoint() {
        currentTransaction().rollbackToSavePoint()
    }

    override fun close() {
        nativeTransaction?.close()
        nativeTransaction = null
    }

    private fun currentTransaction() =
        nativeTransaction ?: rocksDBDataStore.db.beginTransaction(rocksDBDataStore.defaultWriteOptions).also {
            nativeTransaction = it
        }
}

private fun GetStatus.requiredSizeOrNotFound() = when (getStatus().getCode()) {
    StatusCode.Ok -> getRequiredSize()
    StatusCode.NotFound -> rocksDBNotFound
    else -> throw RocksDBException(getStatus())
}

internal suspend fun <T> RocksDBDataStore.withTransaction(
    block: suspend (Transaction) -> T
): T {
    currentAtomicContext(this)?.let { return block(it.transaction as Transaction) }
    val transaction = Transaction(this)
    try {
        return block(transaction)
    } finally {
        transaction.close()
    }
}
