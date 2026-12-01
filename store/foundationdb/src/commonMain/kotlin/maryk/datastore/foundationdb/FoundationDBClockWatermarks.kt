package maryk.datastore.foundationdb

import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.models.migration.StorageFormat
import maryk.datastore.foundationdb.metadata.readStoredModelNames
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.foundationdb.MutationType
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.tuple.Tuple

private const val CLOCK_BUCKET_COUNT = 64
private val clockLayoutSuffix = "maryk.clock/layout".encodeToByteArray()
private val clockCleanupSuffix = "maryk.clock/legacy-cleanup".encodeToByteArray()
private val clockLayoutVersion = byteArrayOf(2)
private val receiptFloorPrefix = "maryk.clock/transaction-receipt/".encodeToByteArray()
private val legacyModelClockPrefix = byteArrayOf(12)
private const val LEGACY_CLOCK_RECOVERED = 1
private const val LEGACY_CLUSTER_PAGE_SIZE = 256

private enum class ClockOpening { Ready, Migrate, CleanUp }

internal fun transactionReceiptFloorKey(modelPrefix: ByteArray, recordKey: ByteArray): ByteArray =
    packKey(modelPrefix, receiptFloorPrefix, recordKey)

internal class FoundationDBClockWatermarks(private val metadataPrefix: ByteArray, bucketPrefix: ByteArray) {
    internal val layoutKey = metadataPrefix + clockLayoutSuffix
    private val cleanupKey = metadataPrefix + clockCleanupSuffix
    private val bucketRange = Range.startsWith(bucketPrefix)
    private val bucketKeys = Array(CLOCK_BUCKET_COUNT) { bucket -> bucketPrefix + Tuple.from(bucket).pack() }

    /** Upgrade a quiesced 0.14.0 store before admitting any writers. */
    fun openLayout(
        tc: TransactionContext,
        modelMetadataPrefix: ByteArray,
        modelPrefix: (Transaction, String) -> ByteArray,
    ): Map<UInt, String> {
        val (storedNames, opening) = tc.run { transaction ->
            val names = transaction.readStoredModelNames(modelMetadataPrefix)
            names to openingAction(transaction, names.isEmpty())
        }
        if (opening == ClockOpening.Ready) return storedNames
        if (opening == ClockOpening.Migrate) {
            var maximum = readLegacyClusterMaximum(tc)
            for (name in storedNames.values) {
                val modelMaximum = tc.run { transaction ->
                    if (hasCurrentLayout(transaction)) return@run 0uL
                    val prefix = modelPrefix(transaction, name)
                    val maintenance = transaction.get(packKey(prefix, StorageMaintenanceMetadataKey)).awaitResult()
                    if (maintenance?.firstOrNull() != StorageFormat.CURRENT.toByte() ||
                        maintenance.getOrNull(1)?.toInt()?.and(LEGACY_CLOCK_RECOVERED) != LEGACY_CLOCK_RECOVERED
                    ) {
                        throw StorageException("FoundationDB clock layout is unsupported for model $name. Complete clock recovery with the original runtime before upgrading.")
                    }
                    transaction.getRange(Range.startsWith(packKey(prefix, legacyModelClockPrefix)))
                        .asList().awaitResult().maxOfOrNull { readWatermark(it.value) } ?: 0uL
                }
                maximum = maxOf(maximum, modelMaximum)
            }
            tc.run { transaction ->
                if (!hasCurrentLayout(transaction)) {
                    // Legacy journal shards shared this directory and could have any positive count.
                    transaction.clear(bucketRange)
                    transaction.set(bucketKeys.first(), HLC.toStorageBytes(HLC(maximum)))
                    transaction.set(layoutKey, clockLayoutVersion)
                    if (storedNames.isNotEmpty()) transaction.set(cleanupKey, byteArrayOf(1))
                }
            }
        }
        for (name in storedNames.values) {
            tc.run { transaction ->
                val prefix = modelPrefix(transaction, name)
                transaction.clear(Range.startsWith(packKey(prefix, legacyModelClockPrefix)))
                val maintenanceKey = packKey(prefix, StorageMaintenanceMetadataKey)
                val maintenance = transaction.get(maintenanceKey).awaitResult()
                if (maintenance?.firstOrNull() == StorageFormat.CURRENT.toByte() && maintenance.size >= 2 &&
                    maintenance[1].toInt() and LEGACY_CLOCK_RECOVERED != 0
                ) {
                    transaction.set(maintenanceKey, maintenance.copyOf().also {
                        it[1] = (it[1].toInt() and LEGACY_CLOCK_RECOVERED.inv()).toByte()
                    })
                }
            }
        }
        tc.run { it.clear(cleanupKey) }
        return storedNames
    }

    private fun openingAction(transaction: Transaction, emptyCatalogue: Boolean): ClockOpening {
        if (hasCurrentLayout(transaction)) {
            return if (transaction.get(cleanupKey).awaitResult() == null) ClockOpening.Ready else ClockOpening.CleanUp
        }
        val format = transaction.get(metadataPrefix + StorageFormatMetadataKey).awaitResult()
        val checkpoint = transaction.get(metadataPrefix + StorageFormatUpgradeStateKey).awaitResult()
        if (emptyCatalogue && format == null && checkpoint == null) {
            transaction.set(layoutKey, clockLayoutVersion)
            return ClockOpening.Ready
        }
        if (decodeStorageFormat(format, checkpoint) != StorageFormat.CURRENT) {
            throw StorageException("Finish the FoundationDB storage upgrade with the original runtime before migrating the clock")
        }
        return ClockOpening.Migrate
    }

    private fun hasCurrentLayout(transaction: Transaction): Boolean {
        val version = transaction.get(layoutKey).awaitResult() ?: return false
        if (!version.contentEquals(clockLayoutVersion)) throw StorageException("FoundationDB clock layout is unsupported")
        return true
    }

    private fun readLegacyClusterMaximum(tc: TransactionContext): ULong {
        var maximum = 0uL
        var start = bucketRange.begin
        while (true) {
            val rows = tc.run { transaction ->
                if (hasCurrentLayout(transaction)) emptyList()
                else transaction.getRange(Range(start, bucketRange.end), LEGACY_CLUSTER_PAGE_SIZE).asList().awaitResult()
            }
            for (row in rows) maximum = maxOf(maximum, readWatermark(row.value))
            if (rows.size < LEGACY_CLUSTER_PAGE_SIZE) return maximum
            start = rows.last().key + 0.toByte()
        }
    }

    fun record(transaction: Transaction, modelId: UInt, recordKey: ByteArray, versionBytes: ByteArray) {
        val bucket = shardForModelKey(modelId, recordKey, CLOCK_BUCKET_COUNT)
        // Fixed-width unsigned big-endian HLCs sort in version order. The atomic
        // mutation needs no read conflict on a bucket shared by unrelated writers.
        transaction.mutate(MutationType.BYTE_MAX, bucketKeys[bucket], versionBytes)
    }

    fun recordReceipt(transaction: Transaction, transactionId: String, version: ULong) =
        record(transaction, 0u, transactionId.encodeToByteArray(), HLC.toStorageBytes(HLC(version)))

    fun recordAcknowledgedMutation(transaction: Transaction, modelPrefix: ByteArray, recordKey: ByteArray, version: ByteArray) {
        transaction.mutate(MutationType.BYTE_MAX, transactionReceiptFloorKey(modelPrefix, recordKey), version)
    }

    fun readMaximum(transaction: Transaction): ULong {
        val rows = transaction.getRange(bucketRange, CLOCK_BUCKET_COUNT + 1).asList().awaitResult()
        if (rows.size > CLOCK_BUCKET_COUNT) throw StorageException("Too many FoundationDB clock buckets")
        return rows.maxOfOrNull { readWatermark(it.value) } ?: 0uL
    }

    private fun readWatermark(value: ByteArray): ULong =
        value.readHLCTimestampIfExact() ?: throw StorageException("Invalid FoundationDB clock watermark")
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
