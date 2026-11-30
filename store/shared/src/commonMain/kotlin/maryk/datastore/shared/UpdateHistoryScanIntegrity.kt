package maryk.datastore.shared

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.lib.extensions.compare.compareTo
import kotlin.uuid.Uuid

/** Changed atomically with the erasure of a record's retained lifetime. */
val UpdateHistoryErasureRevisionKey = Bytes("maryk.history/erasure-revision".encodeToByteArray())
/** Changed atomically when replay or repair can add or replace an already paged event. */
val UpdateHistoryReplayRevisionKey = Bytes("maryk.history/replay-revision".encodeToByteArray())

private val updateHistoryLifetimePrefix = "maryk.history/lifetime/".encodeToByteArray()

/** The lifetime entry is stored and erased in the same transaction as the record. */
fun updateHistoryLifetimeKey(key: ByteArray): ByteArray = updateHistoryLifetimePrefix + key

/** Following a record reference can change a history filter without changing its own model's index. */
fun IsUpdateHistoryRequest<*>.usesReferencedHistoryFilter(): Boolean =
    where?.singleReference { reference ->
        when (val matcher = reference.toQualifierMatcher()) {
            is QualifierExactMatcher -> matcher.referencedQualifierMatcher != null
            is QualifierFuzzyMatcher -> matcher.referencedQualifierMatcher != null
        }
    } != null

/**
 * Reads raw index keys and deletion markers between an inclusive start and exclusive end.
 * The optional predicate selects the keys whose historical visibility and filter result must be read.
 */
typealias UpdateHistoryIndexRows = suspend (
    start: ByteArray?,
    end: ByteArray?,
    checkEligibility: ((ByteArray) -> Boolean)?,
    visit: suspend (row: ByteArray, hardDeleteMarker: Boolean, eligibility: UpdateHistoryIndexEligibility, lifetime: ByteArray?) -> Unit,
) -> Unit

enum class UpdateHistoryIndexEligibility {
    Excluded, Record, HardDelete,
}

/** Primary evidence that can contribute an index entry to this query. */
class UpdateHistoryVerificationScope(
    val key: ByteArray?,
    val fromVersion: ULong,
    val toVersion: ULong?,
) {
    fun includes(key: ByteArray, version: ULong): Boolean =
        version >= fromVersion && (toVersion == null || version <= toVersion) &&
            (this.key == null || this.key.contentEquals(key))

    fun includesRetainedVersion(key: ByteArray, version: ULong, creationVersion: ULong?): Boolean {
        if (!includes(key, version)) return false
        val creation = creationVersion
            ?: throw StorageException("Retained history for ${Bytes(key)} has no valid creation metadata at revision $version")
        return version >= creation
    }
}

/** Store-local verified windows. Each range keeps a boundary, an identity digest and optional filter evidence. */
class UpdateHistoryScanIntegrity {
    private val mutex = Mutex()
    private val scans = LinkedHashMap<Bytes, VerifiedWindow>()
    private var cachedBytes = 0L

    class VerifiedWindow internal constructor(
        internal val id: Bytes,
        internal val modelId: UInt,
        internal val fromVersion: ULong,
        internal val upperVersion: ULong?,
        internal val erasureRevision: Bytes?,
        internal val filterRevision: Bytes?,
        internal val replayRevision: Bytes?,
        internal val ranges: List<VerifiedRange>,
        internal val bytes: Long,
    ) {
        // Only the overlap with the cursor's own range needs a suffix proof.
        internal val suffixes = LinkedHashMap<Bytes, ByteArray>()
        internal var suffixBytes = 0L
    }

    internal class VerifiedRange(val start: ByteArray?, val identities: ByteArray, val eligibleEntries: ByteArray)

    suspend fun <DM : IsRootDataModel> prepare(
        modelId: UInt,
        request: IsUpdateHistoryRequest<DM>,
        paging: UpdateHistoryPaging<DM>,
        erasureRevision: Bytes?,
        filterRevision: Bytes?,
        replayRevision: Bytes?,
        readIndex: UpdateHistoryIndexRows,
        verifyPrimaryHistory: suspend (UpdateHistoryVerificationScope) -> Boolean,
    ): VerifiedWindow {
        val continuation = paging.continuation
        if (continuation?.readFence != null) paging.readFence(erasureRevision, filterRevision, replayRevision)
        val id = continuation?.verificationId
        if (id != null) {
            return mutex.withLock {
                val window = scans[id]
                if (window == null || window.modelId != modelId || window.fromVersion != request.fromVersion ||
                    window.upperVersion != continuation.upperVersion
                ) {
                    throw RequestException("Update history verification is unavailable for this cursor; restart the scan")
                }
                if (window.replayRevision != replayRevision) {
                    throw StorageException("Update history changed through replay or repair; restart the scan")
                }
                window
            }
        }

        val keyWidth = ULong.SIZE_BYTES + request.dataModel.Meta.keyByteSize
        val identities = RangeBuffer(keyWidth + 1)
        val eligible = RangeBuffer(keyWidth + eligibilityBytes)
        val ranges = mutableListOf<VerifiedRange>()
        val context = currentCoroutineContext()
        val scope = UpdateHistoryVerificationScope(request.historyKey?.bytes, request.fromVersion, paging.toVersion)
        fun inScope(row: ByteArray) = row.size == keyWidth && (scope.key == null || row.matchesHistoryKey(scope.key))
        val start = paging.toVersion?.let(::historyVersionKey)
        var upper = continuation?.upperVersion
        var rangeStart = start
        var bytes = 0L
        val hasher = CryptographyProvider.Default.get(SHA256).hasher()
        suspend fun appendRange() {
            val digest = hasher.hash(identities.take())
            val matchDigest = hasher.hash(eligible.take())
            bytes += 144L + (rangeStart?.size ?: 0)
            if (bytes > maxCachedBytes) throw RequestException("Update history verification is too large; narrow the revision range")
            ranges += VerifiedRange(rangeStart, digest, matchDigest)
        }

        readIndex(start, historyEnd(request.fromVersion), ::inScope) { row, hardDeleteMarker, eligibility, lifetime ->
            context.ensureActive()
            if (row.size != keyWidth) return@readIndex
            // Keep the unfiltered upper bound so tied and filtered queries retain the existing cutoff.
            if (upper == null) upper = readHistoryVersion(row)
            if (scope.key != null && !row.matchesHistoryKey(scope.key)) return@readIndex
            if (identities.isFull) {
                appendRange()
                rangeStart = row.copyOf()
            }
            identities.addIdentity(row, hardDeleteMarker)
            if (eligibility != UpdateHistoryIndexEligibility.Excluded) eligible.addEligible(row, eligibility, lifetime)
        }
        appendRange()
        if (!verifyPrimaryHistory(scope)) {
            throw StorageException("Update history index has missing or invalid entries for ${request.dataModel.Meta.name}; verify and repair the index")
        }
        paging.pinUpperVersion(upper)
        return VerifiedWindow(
            Bytes(Uuid.random().toByteArray()), modelId, request.fromVersion, upper,
            erasureRevision, filterRevision, replayRevision, ranges, bytes,
        )
    }

    suspend fun <DM : IsRootDataModel> completePage(
        request: IsUpdateHistoryRequest<DM>,
        paging: UpdateHistoryPaging<DM>,
        window: VerifiedWindow,
        updates: List<IsUpdateResponse<DM>>,
        erasureRevision: Bytes?,
        filterRevision: Bytes?,
        replayRevision: Bytes?,
        readIndex: UpdateHistoryIndexRows,
        publishCursorProof: suspend (suspend () -> Unit) -> Unit = { publish -> publish() },
    ): UpdatesResponse<DM> {
        if (window.replayRevision != replayRevision) {
            throw StorageException("Update history changed through replay or repair; restart the scan")
        }
        val ranges = window.ranges
        fun rangeOf(row: ByteArray): Int {
            val result = ranges.binarySearch { range -> range.start?.let { it compareTo row } ?: -1 }
            return (if (result >= 0) result else -result - 2).coerceAtLeast(0)
        }
        fun eventIdentity(event: IsUpdateResponse<DM>) = historyVersionKey(event.version) + historyUpdateKey(event).bytes

        val continuation = paging.continuation
        val boundary = continuation?.let { historyVersionKey(it.version) + it.key.bytes }
        val first = boundary?.let(::rangeOf) ?: 0
        val hasNext = updates.size.toUInt() >= paging.scanLimit
        val last = if (hasNext) rangeOf(eventIdentity(updates.last())) else ranges.lastIndex
        val nextBoundary = if (hasNext) eventIdentity(updates[request.limit.toInt() - 1]) else null
        val nextRange = nextBoundary?.let(::rangeOf)

        val historyKey = request.historyKey?.bytes
        val erasureOccurred = window.erasureRevision != erasureRevision
        val checkEligible = erasureOccurred || window.filterRevision != filterRevision
        val suffix = if (checkEligible && continuation?.verificationId != null && boundary != null) {
            mutex.withLock {
                window.suffixes[Bytes(boundary)]
                    ?: throw RequestException("Update history verification is unavailable for this cursor; restart the scan")
            }
        } else null
        val unreadBoundary = boundary.takeIf { suffix != null }

        val keyWidth = ULong.SIZE_BYTES + request.dataModel.Meta.keyByteSize
        val identities = RangeBuffer(keyWidth + 1)
        val eligible = RangeBuffer(keyWidth + eligibilityBytes)
        val nextSuffix = RangeBuffer(keyWidth + eligibilityBytes)
        val hasher = CryptographyProvider.Default.get(SHA256).hasher()
        val context = currentCoroutineContext()
        var active = first
        fun inScope(row: ByteArray) = row.size == keyWidth && (historyKey == null || row.matchesHistoryKey(historyKey))
        fun changed(): Nothing = throw StorageException(
            "Unread update history changed for ${request.dataModel.Meta.name}; restart the scan",
        )
        suspend fun finishRange() {
            val range = ranges[active]
            if (!erasureOccurred && !hasher.hash(identities.take()).contentEquals(range.identities)) changed()
            if (checkEligible) {
                val expected = if (active == first && suffix != null) suffix else range.eligibleEntries
                if (!hasher.hash(eligible.take()).contentEquals(expected)) changed()
            }
            active++
        }

        val start = if (first == 0 && continuation != null) {
            window.upperVersion?.let(::historyVersionKey) ?: ranges[first].start
        } else ranges[first].start
        val nextRangeEnd = nextRange?.let { ranges.getOrNull(it + 1)?.start }
        val checkEligibility: ((ByteArray) -> Boolean)? = if (checkEligible || nextBoundary != null) {
            { row ->
                inScope(row) && ((checkEligible && (unreadBoundary == null || row > unreadBoundary)) ||
                    (nextBoundary != null && row > nextBoundary && (nextRangeEnd == null || row < nextRangeEnd)))
            }
        } else null
        readIndex(
            start,
            ranges.getOrNull(last + 1)?.start ?: historyEnd(window.fromVersion),
            checkEligibility,
        ) { row, hardDeleteMarker, eligibility, lifetime ->
            context.ensureActive()
            if (!inScope(row)) return@readIndex
            while (active < last && row >= requireNotNull(ranges[active + 1].start)) finishRange()
            if (!erasureOccurred) {
                if (identities.isFull) changed()
                identities.addIdentity(row, hardDeleteMarker)
            }
            if (eligibility == UpdateHistoryIndexEligibility.Excluded) return@readIndex
            if (checkEligible && (unreadBoundary == null || row > unreadBoundary)) {
                if (eligible.isFull) changed()
                eligible.addEligible(row, eligibility, lifetime)
            }
            if (active == nextRange && row > nextBoundary) {
                if (nextSuffix.isFull) changed()
                nextSuffix.addEligible(row, eligibility, lifetime)
            }
        }
        while (active <= last) finishRange()

        val response = paging.response(updates, window.id)
        if (nextBoundary != null) {
            val nextDigest = hasher.hash(nextSuffix.take())
            publishCursorProof {
                mutex.withLock {
                    val next = Bytes(nextBoundary)
                    if (window.suffixes.remove(next) == null) window.suffixBytes += suffixCost(next)
                    window.suffixes[next] = nextDigest
                    while (window.suffixes.size > maxCachedSuffixes || window.suffixBytes > maxCachedSuffixBytes) {
                        val oldest = window.suffixes.keys.first()
                        window.suffixes.remove(oldest)
                        window.suffixBytes -= suffixCost(oldest)
                    }

                    if (scans.remove(window.id) == null) cachedBytes += window.bytes
                    scans[window.id] = window
                    while (scans.size > maxCachedScans || cachedBytes > maxCachedBytes) {
                        val oldest = scans.entries.first()
                        cachedBytes -= oldest.value.bytes
                        scans.remove(oldest.key)
                    }
                }
            }
        }
        return response
    }
}

private const val rangeSize = 128
private const val maxCachedScans = 32
private const val maxCachedBytes = 8L * 1024 * 1024

private const val maxCachedSuffixes = 256
private const val maxCachedSuffixBytes = 256L * 1024
private fun suffixCost(key: Bytes): Long = 96L + key.size

private const val lifetimeBytes = 16
private const val eligibilityBytes = 1 + lifetimeBytes

private class RangeBuffer(width: Int) {
    private val buffer = ByteArray(rangeSize * width)
    private var offset = 0
    val isFull get() = offset == buffer.size

    private fun add(row: ByteArray) {
        row.copyInto(buffer, offset)
        offset += row.size
    }

    fun addIdentity(row: ByteArray, hardDeleteMarker: Boolean) {
        add(row)
        buffer[offset++] = if (hardDeleteMarker) 1 else 0
    }

    fun addEligible(row: ByteArray, eligibility: UpdateHistoryIndexEligibility, lifetime: ByteArray?) {
        add(row)
        buffer[offset++] = eligibility.ordinal.toByte()
        val end = offset + lifetimeBytes
        if (lifetime == null) {
            // Older records have no lifetime entry. A new lifetime always gets one.
            buffer.fill(0, offset, end)
        } else {
            if (lifetime.size != lifetimeBytes || lifetime.all { it == 0.toByte() }) {
                throw StorageException("Invalid update history record lifetime")
            }
            lifetime.copyInto(buffer, offset)
        }
        offset = end
    }

    fun take(): ByteArray {
        val bytes = if (isFull) buffer else buffer.copyOf(offset)
        offset = 0
        return bytes
    }
}

private fun historyVersionKey(version: ULong): ByteArray = (ULong.MAX_VALUE - version).toByteArray()

private fun historyEnd(fromVersion: ULong): ByteArray? =
    if (fromVersion == 0uL) null else historyVersionKey(fromVersion - 1uL)

private fun readHistoryVersion(row: ByteArray): ULong {
    var reversed = 0uL
    for (i in 0 until ULong.SIZE_BYTES) reversed = (reversed shl 8) or row[i].toUByte().toULong()
    return ULong.MAX_VALUE - reversed
}

private fun ByteArray.matchesHistoryKey(key: ByteArray): Boolean =
    key.indices.all { this[ULong.SIZE_BYTES + it] == key[it] }
