package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import maryk.datastore.shared.rethrowIfFatal

/** A prepared attempt, before the native commit. Only explicit journals have a request byte count. */
data class FoundationDBWriteSample(
    val kind: FoundationDBTransactionKind,
    val estimatedNativeBytes: Long,
    val journalBytes: Int?,
)

/** Successful transfers of chunk rows. Includes preview and retry work, excludes manifest cells. */
data class FoundationDBChunkTraffic(
    val fields: Long = 0,
    val rows: Long = 0,
    val payloadBytes: Long = 0,
    val keyBytes: Long = 0,
) {
    internal fun add(count: Int, length: Int, keyLength: Int) =
        FoundationDBChunkTraffic(fields + 1, rows + count, payloadBytes + length, keyBytes + count.toLong() * keyLength)
}

data class FoundationDBWorkSnapshot(
    val measuredAttempts: Long = 0,
    val failedMeasurements: Long = 0,
    val totalEstimatedNativeBytes: Long = 0,
    val maxEstimatedNativeBytes: Long = 0,
    val attemptsAboveOneMB: Long = 0,
    val lastAttempt: FoundationDBWriteSample? = null,
    val chunkReads: FoundationDBChunkTraffic = FoundationDBChunkTraffic(),
    val chunkWrites: FoundationDBChunkTraffic = FoundationDBChunkTraffic(),
)

/**
 * Store-local counters for application writes and restores. Disabled by default. Sampling adds a
 * native getApproximateSize call and, for explicit transactions, a journal length calculation.
 * Native work includes mutations and conflict ranges. A prepared attempt can still abort or retry.
 * No keys, identifiers, payloads or unbounded per-request history are retained.
 */
class FoundationDBWorkMetrics internal constructor() {
    private val active = atomic(false)
    private val counters = atomic(FoundationDBWorkSnapshot())

    var enabled: Boolean
        get() = active.value
        set(value) { active.value = value }

    fun snapshot(): FoundationDBWorkSnapshot = counters.value

    /** Atomically start a new measurement window and return the previous counters. */
    fun reset(): FoundationDBWorkSnapshot = counters.getAndSet(FoundationDBWorkSnapshot())

    internal inline fun measure(sample: () -> FoundationDBWriteSample) {
        if (!enabled) return
        try {
            record(sample())
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            // Optional instrumentation must not turn a successful transaction into an error.
            missed()
        }
    }

    internal fun missed() = counters.update { it.copy(failedMeasurements = it.failedMeasurements + 1) }

    internal fun record(sample: FoundationDBWriteSample) = counters.update {
        it.copy(
            measuredAttempts = it.measuredAttempts + 1,
            totalEstimatedNativeBytes = it.totalEstimatedNativeBytes + sample.estimatedNativeBytes,
            maxEstimatedNativeBytes = maxOf(it.maxEstimatedNativeBytes, sample.estimatedNativeBytes),
            attemptsAboveOneMB = it.attemptsAboveOneMB + if (sample.estimatedNativeBytes > 1_000_000) 1 else 0,
            lastAttempt = sample,
        )
    }

    internal fun chunksRead(count: Int, length: Int, keyLength: Int) {
        if (enabled) counters.update { it.copy(chunkReads = it.chunkReads.add(count, length, keyLength)) }
    }

    internal fun chunksWritten(count: Int, length: Int, keyLength: Int) {
        if (enabled) counters.update { it.copy(chunkWrites = it.chunkWrites.add(count, length, keyLength)) }
    }
}
