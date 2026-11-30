package maryk.datastore.foundationdb

import maryk.core.exceptions.StorageException
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.foundationdb.MutationType
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.tuple.Tuple

private const val CLOCK_BUCKET_COUNT = 64
private val clockLayoutSuffix = "maryk.clock/layout".encodeToByteArray()
private val clockLayoutVersion = byteArrayOf(2)

internal class FoundationDBClockWatermarks(private val metadataPrefix: ByteArray, bucketPrefix: ByteArray) {
    internal val layoutKey = metadataPrefix + clockLayoutSuffix
    private val bucketRange = Range.startsWith(bucketPrefix)
    private val bucketKeys = Array(CLOCK_BUCKET_COUNT) { bucket -> bucketPrefix + Tuple.from(bucket).pack() }

    fun requireLayout(transaction: Transaction, hasStoredModels: Boolean) {
        val version = transaction.get(layoutKey).awaitResult()
        if (version?.contentEquals(clockLayoutVersion) == true) return
        if (version == null && !hasStoredModels &&
            transaction.get(metadataPrefix + StorageFormatMetadataKey).awaitResult() == null &&
            transaction.get(metadataPrefix + StorageFormatUpgradeStateKey).awaitResult() == null
        ) {
            transaction.set(layoutKey, clockLayoutVersion)
        } else {
            throw StorageException("FoundationDB clock layout is unsupported. Use a new store with the current clock layout.")
        }
    }

    fun record(transaction: Transaction, modelId: UInt, recordKey: ByteArray, versionBytes: ByteArray) {
        val bucket = shardForModelKey(modelId, recordKey, CLOCK_BUCKET_COUNT)
        // Fixed-width unsigned big-endian HLCs sort in version order. The atomic
        // mutation needs no read conflict on a bucket shared by unrelated writers.
        transaction.mutate(MutationType.BYTE_MAX, bucketKeys[bucket], versionBytes)
    }

    fun readMaximum(transaction: Transaction): ULong {
        val rows = transaction.getRange(bucketRange, CLOCK_BUCKET_COUNT + 1).asList().awaitResult()
        if (rows.size > CLOCK_BUCKET_COUNT) throw StorageException("Too many FoundationDB clock buckets")
        return rows.maxOfOrNull { row ->
            row.value.readHLCTimestampIfExact() ?: throw StorageException("Invalid FoundationDB clock watermark")
        } ?: 0uL
    }
}

internal fun shardForModelKey(modelId: UInt, keyBytes: ByteArray, shardCount: Int): Int {
    var hash = 0x811C9DC5u
    fun mix(byte: Int) {
        hash = (hash xor (byte.toUInt() and 0xFFu)) * 0x01000193u
    }
    val id = modelId.toInt()
    mix(id ushr 24)
    mix(id ushr 16)
    mix(id ushr 8)
    mix(id)
    for (byte in keyBytes) mix(byte.toInt())
    return (hash % shardCount.toUInt()).toInt()
}
