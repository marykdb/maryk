package maryk.datastore.rocksdb

import maryk.rocksdb.ColumnFamilyConfiguration
import maryk.rocksdb.RocksDBVersion

/** When the engine may acknowledge a successful record or transaction write. */
enum class RocksDBWriteDurability {
    /** Use RocksDB's ordinary write-ahead log setting without requesting a sync per commit. */
    AsyncWal,

    /** Request a write-ahead log sync before reporting a successful commit. */
    SyncWal,
}

/** Resource limits are shared by all column families in one store. */
data class RocksDBTuning(
    val blockCacheBytes: Long = 64L * 1024 * 1024,
    val memtableBudgetBytes: Long = 128L * 1024 * 1024,
    val enableStatistics: Boolean = true,
) {
    init {
        require(blockCacheBytes > 0) { "Block cache budget must be positive" }
        require(memtableBudgetBytes > 0) { "Memtable budget must be positive" }
    }
}

/** Approximate engine accounting, not process RSS. Read-cache and memtable budgets are separate. */
data class RocksDBDiagnostics(
    val blockCacheCapacityBytes: Long,
    val blockCacheUsageBytes: Long,
    val blockCachePinnedBytes: Long,
    val memtableBytes: Long,
    val unflushedMemtableBytes: Long,
    val tableReaderBytes: Long,
    val pendingCompactionBytes: Long,
    val immutableMemtables: Long,
    val writeStopped: Boolean,
    val memtableBudgetManaged: Boolean,
    val counters: Map<String, Long>,
)

/** Copied live-file inventories, sampled separately; concurrent flush/compaction can change them. */
data class RocksDBStorageDiagnostics(
    val liveSstFiles: Int,
    val liveSstBytes: Long,
    val liveSstBytesByLevel: Map<Int, Long>,
    val walFiles: Int,
    val walBytes: Long,
)

/** Live engine configuration captured while the datastore is open. */
data class RocksDBConfigurationDiagnostics(
    val engineVersion: RocksDBVersion,
    val sstFormatVersion: Int,
    val columnFamilies: List<ColumnFamilyConfiguration>,
)
