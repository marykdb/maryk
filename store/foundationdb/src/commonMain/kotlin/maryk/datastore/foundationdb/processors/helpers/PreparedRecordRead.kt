package maryk.datastore.foundationdb.processors.helpers

import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Bytes
import maryk.datastore.foundationdb.FoundationDBReadBudget
import maryk.datastore.foundationdb.FoundationDBReadLimitExceededException
import maryk.datastore.foundationdb.foundationDbFuture
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.EMPTY_BYTEARRAY
import maryk.datastore.foundationdb.processors.REPLAY_WATERMARK_INDICATOR
import maryk.datastore.foundationdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.shared.simpleScalarReadProperty
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.StreamingMode
import maryk.foundationdb.Transaction
import maryk.foundationdb.async.AsyncIterable
import maryk.foundationdb.async.AsyncIterator
import maryk.foundationdb.async.CloseableAsyncIterator
import maryk.lib.extensions.compare.compareTo

/** Native reads are started together, but decoded in request order in the owning transaction. */
internal class PreparedRecordRead(
    private var points: List<Pair<ByteArray, FdbFuture<ByteArray?>>>,
    private var ranges: List<PreparedRangeRead>,
    private val budget: FoundationDBReadBudget,
    private val currentSoftDeleteKey: ByteArray? = null,
    private var historicQualifierPrefixes: List<ByteArray>? = null,
    private val readHistoricFallbackMarker: (suspend () -> KeyValue?)? = null,
    private val historicMetadataOnly: Boolean = false,
) {
    private var preparedRows: List<KeyValue>? = null
    private var historicalProjectionBytes = 0L
    private var released = false

    /** Structural rereads share the record limit already charged by these rows. */
    val readBudget: FoundationDBReadBudget get() = budget

    /** Same logical row bytes charged by the original read, before raw buffers are released. */
    val materializedBytes: Long
        get() = (preparedRows?.sumOf { it.key.size.toLong() + it.value.size } ?: 0L) + historicalProjectionBytes

    private fun consumeHistoricalProjectionBytes(bytes: Int) {
        budget.consumeMemoizedBytes(bytes.toLong())
        historicalProjectionBytes += bytes
    }

    fun historicQualifierReader(
        transaction: Transaction,
        recordPrefix: ByteArray,
        toVersion: ULong,
        fromVersion: ULong = 0uL,
        maxVersions: UInt = 1u,
        prefetchNext: Boolean = false,
    ): HistoricProjectedQualifierReader? = historicQualifierPrefixes?.let { prefixes ->
        HistoricProjectedQualifierReader(
            transaction, recordPrefix, toVersion, ::consumeHistoricalProjectionBytes, fromVersion, maxVersions, prefixes, prefetchNext,
        )
    }

    fun awaitRows(): List<KeyValue> = preparedRows ?: runBlocking { awaitRowsSuspending() }

    suspend fun awaitRowsSuspending(): List<KeyValue> {
        check(!released) { "Prepared record read has been released" }
        preparedRows?.let { return it }
        return try {
            val rows = if (readHistoricFallbackMarker != null) awaitHistoricalSnapshot(readHistoricFallbackMarker)
            else if (points.isEmpty() && ranges.size == 1) ranges.single().awaitRows() else {
                val collected = ArrayList<KeyValue>()
                points.forEach { (key, future) -> future.await()?.let { value ->
                    val row = KeyValue(key, value)
                    budget.consume(row)
                    collected += row
                } }
                ranges.forEach { collected.addAll(it.awaitRows()) }
                collected.sortWith { first, second -> first.key.compareTo(second.key) }
                collected
            }
            preparedRows = rows
            rows
        } finally {
            cancel()
        }
    }

    private suspend fun awaitHistoricalSnapshot(readMarker: suspend () -> KeyValue?): List<KeyValue> {
        // A structural read starts the marker separately. A whole-record range includes it.
        val marker = if (points.isEmpty()) null else readMarker()
        // Charge only the completed range read or the qualifier fallback.
        val trial = FoundationDBReadBudget(budget.remainingBytes)
        val rows = try {
            if (marker == null && ranges.size == 1) ranges.single().awaitRows(trial)
            else buildList {
                if (marker != null) {
                    trial.consume(marker)
                    add(marker)
                }
                for (range in ranges) addAll(range.awaitRows(trial))
            }
        } catch (error: FoundationDBReadLimitExceededException) {
            if (error.suppressedExceptions.isNotEmpty()) throw error
            null
        }
        if (rows != null) {
            historicQualifierPrefixes = null
            if (!historicMetadataOnly) {
                budget.consumeMemoizedBytes(trial.consumedBytes)
                return rows
            }
            // Metadata needs the anchor and qualifier versions. Discard values
            // after the bounded trial so they do not consume the scan page's budget.
            ranges = emptyList()
            return rows.mapIndexed { index, row ->
                (if (index == 0) row else KeyValue(row.key, EMPTY_BYTEARRAY)).also(budget::consume)
            }
        }
        ranges.forEach { it.cancel() }
        ranges = emptyList()
        val fallbackMarker = if (points.isEmpty()) readMarker() else marker
        return listOfNotNull(fallbackMarker?.also(budget::consume))
    }

    /** Current ranges already contain this marker; retain their prefix rows for later decoding. */
    suspend fun awaitCurrentSoftDeleteValue(): ByteArray? {
        check(!released) { "Prepared record read has been released" }
        val key = checkNotNull(currentSoftDeleteKey)
        preparedRows?.let { rows -> return rows.firstOrNull { it.key.contentEquals(key) }?.value }
        points.firstOrNull { it.first.contentEquals(key) }?.let { return it.second.await() }
        return ranges.single().awaitPrefixValue(key)
    }

    fun cancel() {
        points.forEach { it.second.cancel() }
        ranges.forEach { it.cancel() }
    }

    /** Discard raw rows after decoding, even while the request still owns this batch. */
    fun release() {
        released = true
        preparedRows = null
        try {
            cancel()
        } finally {
            points = emptyList()
            ranges = emptyList()
        }
    }
}

internal data class PreparedRecordSelection(
    val qualifiers: List<ByteArray>?,
    val contiguousEnd: ByteArray?,
    val walkHistoricQualifiers: Boolean = false,
    val historicFromVersion: ULong = 0uL,
    val tryHistoricRange: Boolean = false,
    val historicMetadataOnly: Boolean = false,
)

private val fullRecordSelection = PreparedRecordSelection(null, null)
private val historicQualifierSelection = PreparedRecordSelection(null, null, walkHistoricQualifiers = true)
internal val fullHistoricSelection = historicQualifierSelection.copy(tryHistoricRange = true)
private val historicMetadataSelection = fullHistoricSelection.copy(historicMetadataOnly = true)

/** Structural replay needs complete selected subtrees, not unrelated record payloads. */
internal fun <DM : IsRootDataModel> DM.prepareStructuralRecordRead(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: ByteArray,
    select: RootPropRefGraph<DM>,
    toVersion: ULong?,
    requestBudget: FoundationDBReadBudget,
): PreparedRecordRead {
    val budget = FoundationDBReadBudget(tableDirs.dataStore.executionConfiguration.maxRecordReadBytes, requestBudget)
    val prefix = if (toVersion == null) tableDirs.tablePrefix else {
        (tableDirs as? HistoricTableDirectories)?.historicTablePrefix
            ?: throw RequestException("No historic table present so cannot use `toVersion` on get")
    }
    val recordPrefix = packKey(prefix, key)
    val prefixes = ArrayList<ByteArray>(select.properties.size + 1)
    val seen = mutableSetOf<Bytes>()
    fun addPrefix(qualifier: ByteArray) {
        if (seen.add(Bytes(qualifier))) {
            prefixes.add(packKey(recordPrefix, if (toVersion == null) qualifier else encodeZeroFreeUsing01(qualifier)))
        }
    }
    for (node in select.properties) {
        addPrefix((this[node.index] ?: throw RequestException("Unknown structural root ${node.index}")).ref().toStorageByteArray())
    }
    addPrefix(byteArrayOf(SOFT_DELETE_INDICATOR))
    prefixes.sortWith { first, second -> first.compareTo(second) }
    val marker = recordPrefix to tr.get(recordPrefix)
    val ranges = ArrayList<PreparedRangeRead>(prefixes.size)
    try {
        for (qualifierPrefix in prefixes) {
            ranges += tr.prepareBoundedRows(Range.startsWith(qualifierPrefix), budget)
        }
        return if (toVersion == null) PreparedRecordRead(listOf(marker), ranges, budget)
        else PreparedRecordRead(
            listOf(marker), ranges, budget,
            historicQualifierPrefixes = prefixes,
            readHistoricFallbackMarker = { marker.second.await()?.let { KeyValue(recordPrefix, it) } },
        )
    } catch (error: Throwable) {
        try { marker.second.cancel() } finally { ranges.forEach { it.cancel() } }
        throw error
    }
}

/** Snapshot metadata includes writes to unselected and retired qualifiers. */
internal fun <DM : IsRootDataModel> DM.prepareRecordSelection(
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
): PreparedRecordSelection {
    if (toVersion != null && select != null) {
        return if (select.properties.isEmpty()) historicMetadataSelection else historicQualifierSelection
    }
    return prepareScalarSelection(
        select, toVersion, if (toVersion == null) fullRecordSelection else fullHistoricSelection,
    )
}

/** Chronological changes need only the requested qualifiers and deletion markers. */
internal fun <DM : IsRootDataModel> DM.prepareChangeSelection(
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    fromVersion: ULong = 0uL,
): PreparedRecordSelection {
    val selection = prepareScalarSelection(
        select, toVersion, if (toVersion == null) fullRecordSelection else historicQualifierSelection,
    )
    return if (toVersion == null || fromVersion == 0uL || selection.walkHistoricQualifiers) selection
    else selection.copy(historicFromVersion = fromVersion)
}

private fun <DM : IsRootDataModel> DM.prepareScalarSelection(
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    fallback: PreparedRecordSelection,
): PreparedRecordSelection {
    // Retired qualifiers may still carry retained revision evidence.
    if (toVersion != null && !Meta.reservedIndices.isNullOrEmpty()) return fallback
    val selected = select?.properties ?: if (toVersion != null && size <= 16) this.toList() else null
    if (selected == null || selected.size > 16) return fallback
    val softDeleteQualifier = byteArrayOf(SOFT_DELETE_INDICATOR)
    if (selected.isEmpty()) {
        return if (toVersion == null) PreparedRecordSelection(listOf(softDeleteQualifier), softDeleteQualifier)
        else fallback
    }
    val qualifiers = ArrayList<ByteArray>(selected.size + 2)
    var lastQualifier = softDeleteQualifier
    for (node in selected) {
        val property = simpleScalarReadProperty(node) ?: return fallback
        if (this[property.index] !== property) return fallback
        val qualifier = property.ref().toStorageByteArray()
        if (qualifiers.any { it.contentEquals(qualifier) }) continue
        qualifiers.add(qualifier)
        if (qualifier.compareTo(lastQualifier) > 0) lastQualifier = qualifier
    }
    qualifiers.add(softDeleteQualifier)
    if (toVersion != null && select == null) qualifiers.add(byteArrayOf(REPLAY_WATERMARK_INDICATOR))
    var contiguousEnd = if (toVersion == null) lastQualifier else null
    if (contiguousEnd != null) {
        for (property in this) {
            var isSelected = false
            // At most sixteen scalar properties; avoid a temporary set and duplicate qualifiers.
            for (selection in selected) {
                if (selection.index == property.index) {
                    isSelected = true
                    break
                }
            }
            if (!isSelected && property.ref().toStorageByteArray().compareTo(lastQualifier) <= 0) {
                contiguousEnd = null
                break
            }
        }
    }
    return PreparedRecordSelection(qualifiers, contiguousEnd)
}

internal fun <DM : IsRootDataModel> DM.prepareRecordRead(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: ByteArray,
    select: RootPropRefGraph<DM>?,
    toVersion: ULong?,
    requestBudget: FoundationDBReadBudget? = null,
    reuseCurrentSoftDelete: Boolean = false,
): PreparedRecordRead {
    if (toVersion != null && tableDirs !is HistoricTableDirectories) {
        throw RequestException("No historic table present so cannot use `toVersion` on get")
    }
    return prepareRecordRead(tr, tableDirs, key, prepareRecordSelection(select, toVersion), toVersion, requestBudget, reuseCurrentSoftDelete)
}

internal fun <DM : IsRootDataModel> DM.prepareRecordRead(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: ByteArray,
    selection: PreparedRecordSelection,
    toVersion: ULong?,
    requestBudget: FoundationDBReadBudget? = null,
    reuseCurrentSoftDelete: Boolean = false,
): PreparedRecordRead {
    val budget = FoundationDBReadBudget(tableDirs.dataStore.executionConfiguration.maxRecordReadBytes, requestBudget)
    val prefix = if (toVersion == null) tableDirs.tablePrefix else {
        (tableDirs as? HistoricTableDirectories)?.historicTablePrefix
            ?: throw RequestException("No historic table present so cannot use `toVersion` on get")
    }
    val recordPrefix = packKey(prefix, key)
    val softDeleteKey = if (reuseCurrentSoftDelete && toVersion == null) packKey(recordPrefix, byteArrayOf(SOFT_DELETE_INDICATOR)) else null
    if (selection.walkHistoricQualifiers) {
        if (selection.tryHistoricRange) {
            return PreparedRecordRead(
                emptyList(), listOf(tr.prepareBoundedRows(Range.startsWith(recordPrefix), budget)), budget,
                historicQualifierPrefixes = listOf(recordPrefix),
                readHistoricFallbackMarker = { tr.get(recordPrefix).await()?.let { KeyValue(recordPrefix, it) } },
                historicMetadataOnly = selection.historicMetadataOnly,
            )
        }
        return PreparedRecordRead(
            listOf(recordPrefix to tr.get(recordPrefix)), emptyList(), budget, historicQualifierPrefixes = listOf(recordPrefix),
        )
    }
    val qualifiers = selection.qualifiers
        ?: return PreparedRecordRead(emptyList(), listOf(tr.prepareBoundedRows(Range.startsWith(recordPrefix), budget)), budget, softDeleteKey)
    val contiguousEnd = selection.contiguousEnd
    if (toVersion == null && contiguousEnd != null) {
        return PreparedRecordRead(emptyList(), listOf(tr.prepareBoundedRows(Range(
            recordPrefix, packKey(recordPrefix, contiguousEnd, byteArrayOf(0)),
        ), budget)), budget, softDeleteKey)
    }
    val marker = recordPrefix to tr.get(recordPrefix)
    return if (toVersion == null) {
        val points = ArrayList<Pair<ByteArray, FdbFuture<ByteArray?>>>(qualifiers.size + 1)
        points.add(marker)
        for (qualifier in qualifiers) {
            val storageKey = packKey(recordPrefix, qualifier)
            points.add(storageKey to tr.get(storageKey))
        }
        PreparedRecordRead(points, emptyList(), budget, softDeleteKey)
    } else {
        val historicFromVersion = selection.historicFromVersion
        if (historicFromVersion > toVersion) return PreparedRecordRead(listOf(marker), emptyList(), budget)
        val reversedVersion = toVersion.toReversedVersionBytes()
        val reversedBeforeFrom = if (historicFromVersion == 0uL) null else (historicFromVersion - 1uL).toReversedVersionBytes()
        PreparedRecordRead(listOf(marker), qualifiers.map { qualifier ->
            val qualifierPrefix = packKey(recordPrefix, encodeZeroFreeUsing01(qualifier))
            tr.prepareBoundedRows(historicQualifierRange(qualifierPrefix, reversedVersion, reversedBeforeFrom), budget, limit = 1)
        }, budget)
    }
}

/** Read up to [maxVersions] changes for each exact qualifier, including both version endpoints. */
internal fun Transaction.readHistoricChangeRows(
    recordPrefix: ByteArray,
    qualifiers: List<ByteArray>,
    fromVersion: ULong,
    toVersion: ULong,
    maxVersions: UInt,
    budget: FoundationDBReadBudget,
): List<KeyValue> {
    val rows = ArrayList<KeyValue>()
    get(recordPrefix).awaitResult()?.let {
        val marker = KeyValue(recordPrefix, it)
        budget.consume(marker)
        rows.add(marker)
    }
    val maxRows = maxVersions.toInt()
    if (fromVersion > toVersion || maxRows <= 0) return rows
    val reversedTo = toVersion.toReversedVersionBytes()
    val reversedBeforeFrom = if (fromVersion == 0uL) null else (fromVersion - 1uL).toReversedVersionBytes()
    runBlocking {
        // Start a small number of independent exact ranges together. Admit their
        // rows in qualifier order against the original shared read budget.
        for (window in qualifiers.chunked(4)) {
            val prefixes = window.map { packKey(recordPrefix, encodeZeroFreeUsing01(it)) }
            val ranges = prefixes.map { historicQualifierRange(it, reversedTo, reversedBeforeFrom) }
            val prepared = ArrayList<PreparedRangeRead>(ranges.size)
            var failure: Throwable? = null
            try {
                for (range in ranges) prepared += prepareBoundedRows(range, budget, maxRows)
                for ((index, prefix) in prefixes.withIndex()) {
                    val keySize = prefix.size + 1 + VERSION_BYTE_SIZE
                    var range = ranges[index]
                    var remaining = maxRows
                    var batch = prepared[index].awaitRows()
                    while (true) {
                        val exhausted = batch.size < remaining
                        for (row in batch) {
                            if (row.key.size == keySize) {
                                rows.add(row)
                                remaining--
                            }
                        }
                        if (exhausted || remaining == 0) break
                        // A malformed key took a place in this batch.
                        range = Range(packKey(batch.last().key, byteArrayOf(0)), range.end)
                        batch = prepareBoundedRows(range, budget, remaining).awaitRows()
                    }
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                var cleanupFailure: Throwable? = failure
                for (read in prepared) {
                    try {
                        read.cancel()
                    } catch (cleanup: Throwable) {
                        val primary = cleanupFailure
                        if (primary == null) cleanupFailure = cleanup
                        else if (cleanup !== primary) primary.addSuppressed(cleanup)
                    }
                }
                if (failure == null) cleanupFailure?.let { throw it }
            }
        }
    }
    rows.sortWith { first, second -> first.key.compareTo(second.key) }
    return rows
}

internal fun Transaction.boundedRows(range: Range, budget: FoundationDBReadBudget, limit: Int = 0): FdbFuture<List<KeyValue>> =
    foundationDbFuture { getRange(range, limit).collectBoundedRows(budget) }

/** Start native read-ahead immediately, but collect in the owning request instead of another coroutine. */
internal fun Transaction.prepareBoundedRows(range: Range, budget: FoundationDBReadBudget, limit: Int = 0) =
    PreparedRangeRead(getRange(range, limit).iterator(), budget)

internal class PreparedRangeRead(
    private val iterator: AsyncIterator<KeyValue>,
    private val budget: FoundationDBReadBudget,
) {
    private var released = false
    private val rows = ArrayList<KeyValue>()
    private var ready = try {
        iterator.onHasNext()
    } catch (error: Throwable) {
        try { cancel() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        throw error
    }

    /** The record marker and first following row decide whether its soft-delete key exists. */
    suspend fun awaitPrefixValue(key: ByteArray): ByteArray? {
        check(!released) { "Prepared range read has been released" }
        var failure: Throwable? = null
        try {
            for (row in rows) {
                val order = row.key.compareTo(key)
                if (order >= 0) return if (order == 0) row.value else null
            }
            while (ready.await()) {
                val row = iterator.next()
                rows += row
                ready = iterator.onHasNext()
                val order = row.key.compareTo(key)
                if (order >= 0) return if (order == 0) row.value else null
            }
            return null
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            // Keep a successful iterator open for the normal bounded collector.
            failure?.let { primary ->
                try { cancel() } catch (cleanup: Throwable) {
                    if (cleanup !== primary) primary.addSuppressed(cleanup)
                }
            }
        }
    }

    suspend fun awaitRows(readBudget: FoundationDBReadBudget = budget): List<KeyValue> {
        check(!released) { "Prepared range read has been released" }
        var failure: Throwable? = null
        try {
            // Filter peeks retain only the prefix. Charge it once when materializing the record.
            var prefixIndex = 0
            while (prefixIndex < rows.size) {
                readBudget.consume(rows[prefixIndex++])
            }
            while (ready.await()) {
                val row = iterator.next()
                readBudget.consume(row)
                rows += row
                ready = iterator.onHasNext()
            }
            return rows
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try { cancel() } catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                if (cleanup !== primary) primary.addSuppressed(cleanup)
            }
        }
    }

    fun cancel() {
        if (released) return
        released = true
        if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
    }
}

internal suspend fun AsyncIterable<KeyValue>.collectBoundedRows(budget: FoundationDBReadBudget): List<KeyValue> =
    PreparedRangeRead(iterator(), budget).awaitRows()

/** A full single current record is consumed completely; other read shapes keep their existing paths. */
internal fun prepareCurrentFullRecordRead(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: ByteArray,
    requestBudget: FoundationDBReadBudget,
    filterSoftDeleted: Boolean,
): PreparedRecordRead {
    val budget = FoundationDBReadBudget(tableDirs.dataStore.executionConfiguration.maxRecordReadBytes, requestBudget)
    val prefix = packKey(tableDirs.tablePrefix, key)
    val softDeleteKey = if (filterSoftDeleted) packKey(prefix, byteArrayOf(SOFT_DELETE_INDICATOR)) else null
    val iterator = tr.getRange(Range.startsWith(prefix), 0, false, StreamingMode.WANT_ALL).iterator()
    return PreparedRecordRead(emptyList(), listOf(PreparedRangeRead(iterator, budget)), budget, softDeleteKey)
}
