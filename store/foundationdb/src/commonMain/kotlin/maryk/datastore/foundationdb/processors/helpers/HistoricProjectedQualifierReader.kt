package maryk.datastore.foundationdb.processors.helpers

import maryk.core.exceptions.StorageException
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeySelector
import maryk.foundationdb.Transaction
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

/** Visits visible versions in qualifier order and reads their payloads only on demand. */
internal class HistoricProjectedQualifierReader(
    private val transaction: Transaction,
    private val recordPrefix: ByteArray,
    private val toVersion: ULong,
    private val consumeBytes: (Int) -> Unit,
    private val fromVersion: ULong = 0uL,
    private val maxVersions: UInt = 1u,
    private val prefixes: List<ByteArray> = listOf(recordPrefix),
    private val prefetchNext: Boolean = false,
) : AutoCloseable {
    private class Qualifier(
        val bytes: ByteArray,
        val start: ByteArray,
        val end: ByteArray,
        val separator: Int,
        var remaining: UInt,
    )

    private val reversedVersion = toVersion.toReversedVersionBytes()
    private var prefixIndex = 0
    private var nextStart = prefixes.first().let { if (it === recordPrefix) it + 0.toByte() else it }
    private var nextKey: ByteArray? = null
    private var nextKeyRead: FdbFuture<ByteArray>? = null
    private var activeQualifier: Qualifier? = null
    lateinit var key: ByteArray
        private set

    val version: ULong get() = key.readReversedVersionBytes(key.size - VERSION_BYTE_SIZE)

    fun next(emit: ((Int) -> Byte, Int) -> Unit): Boolean {
        if (fromVersion > toVersion || maxVersions == 0u) return false
        while (prefixIndex < prefixes.size) {
            val pending = nextKeyRead
            nextKeyRead = null
            var candidate = nextKey ?: if (pending == null) seek(nextStart) else readKey(pending)
            nextKey = null
            if (!candidate.matchesPrefix()) {
                prefixIndex++
                activeQualifier = null
                if (prefixIndex < prefixes.size) nextStart = prefixes[prefixIndex]
                continue
            }

            if (activeQualifier == null) {
                val separator = candidate.size - VERSION_BYTE_SIZE - 1
                val decoded = if (separator > recordPrefix.size && candidate[separator] == 0.toByte()) {
                    decodeZeroFreeUsing01OrNull(candidate, recordPrefix.size, separator - recordPrefix.size)
                } else null
                if (decoded == null) {
                    nextStart = candidate + 0.toByte()
                    continue
                }
                val qualifierPrefix = candidate.copyOf(separator)
                val exactStart = qualifierPrefix + 0.toByte()
                // A child qualifier sorts after this exact qualifier's version rows.
                activeQualifier = Qualifier(decoded, exactStart, qualifierPrefix + 1.toByte(), separator, maxVersions)
                if (candidate.readReversedVersionBytes(separator + 1) > toVersion) {
                    candidate = seek(exactStart + reversedVersion)
                }
            }

            val qualifier = checkNotNull(activeQualifier)
            if (candidate >= qualifier.end) {
                nextKey = candidate
                activeQualifier = null
                continue
            }
            if (candidate.size != qualifier.start.size + VERSION_BYTE_SIZE ||
                !candidate.matchesRangePart(0, qualifier.start)
            ) {
                nextStart = candidate + 0.toByte()
                continue
            }
            if (candidate.readReversedVersionBytes(qualifier.separator + 1) < fromVersion) {
                nextStart = qualifier.end
                activeQualifier = null
                continue
            }
            key = candidate
            qualifier.remaining--
            if (qualifier.remaining == 0u) {
                nextStart = qualifier.end
                activeQualifier = null
            } else {
                nextStart = key + 0.toByte()
            }
            emit({ qualifier.bytes[it] }, qualifier.bytes.size)
            return true
        }
        return false
    }

    fun value(): ByteArray {
        // A complete snapshot usually needs this value and the next qualifier.
        // Start both reads before waiting while retaining a single key of lookahead.
        if (prefetchNext && nextKeyRead == null) {
            nextKeyRead = transaction.getKey(KeySelector.firstGreaterOrEqual(nextStart))
        }
        val value = transaction.get(key).awaitResult()
            ?: throw StorageException("Historic qualifier disappeared during the record read")
        consumeBytes(value.size)
        return value
    }

    override fun close() {
        nextKeyRead?.cancel()
        nextKeyRead = null
    }

    private fun seek(start: ByteArray): ByteArray = readKey(transaction.getKey(KeySelector.firstGreaterOrEqual(start)))

    private fun readKey(future: FdbFuture<ByteArray>): ByteArray = future.awaitResult()
        .also { if (it.matchesPrefix()) consumeBytes(it.size) }

    private fun ByteArray.matchesPrefix() = matchesRangePart(0, prefixes[prefixIndex])
}
