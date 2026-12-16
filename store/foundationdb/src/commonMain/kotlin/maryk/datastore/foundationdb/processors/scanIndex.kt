package maryk.datastore.foundationdb.processors

import maryk.datastore.shared.IndexScanPositions
import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.exceptions.StorageException
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.findByteIndexAndSizeByPartIndex
import maryk.core.processors.datastore.scanRange.IndexableScanRanges
import maryk.core.processors.datastore.scanRange.IndexValueMatch
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetReference
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByIndexScan
import maryk.datastore.shared.OrderedIndexLookup
import maryk.datastore.shared.admitsOrderedSingleton
import maryk.core.values.IsValuesGetter
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.PreparedFilterRead
import maryk.datastore.foundationdb.processors.helpers.filterReadQualifiers
import maryk.datastore.foundationdb.processors.helpers.ByteArrayKey
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.RangeBatchResult
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.concatArrays
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01OrNull
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.AdaptiveRangeBatch
import maryk.datastore.foundationdb.processors.helpers.advanceAfterMiss
import maryk.datastore.foundationdb.processors.helpers.forEachInRangeBatch
import maryk.datastore.foundationdb.processors.helpers.getValue
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packDescendingExclusiveEnd
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.readFilterStructure
import maryk.datastore.foundationdb.processors.helpers.readMapByReference
import maryk.datastore.foundationdb.processors.helpers.readSetByReference
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.asByteArrayKey
import maryk.datastore.foundationdb.processors.helpers.TransactionRunner
import maryk.datastore.shared.ScanType
import maryk.datastore.shared.accepts
import maryk.datastore.shared.ascendingIndexStartKey
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.indexScanWindow
import maryk.datastore.shared.frozenIndexStart
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.primaryStartInEqualityIndex
import maryk.datastore.shared.requiredIndexReadSelection
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.rethrowIfFatal
import maryk.lib.extensions.compare.compareDefinedRange
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.matchesRange
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.exceptions.ParseException
import kotlin.math.min

internal fun <DM : IsRootDataModel> scanIndex(
    transactionRunner: TransactionRunner,
    tableDirs: IsTableDirectories,
    scanRequest: IsScanRequest<DM, *>,
    indexScan: ScanType.IndexScan,
    keyScanRange: KeyScanRanges,
    continuation: ScanContinuation?,
    decryptValue: DecryptValue? = null,
    onIndexWindow: ((IndexScanWindow?) -> Unit)? = null,
    orderedLookup: OrderedIndexLookup<DM>? = null,
    scanCapture: ScanPageCapture? = null,
    pageBudget: ReadPageBudget? = null,
    processStoreValue: (Transaction, Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
    fun pageFull(count: UInt) = count >= scanRequest.limit || pageBudget?.isFull == true
    val batches = AdaptiveRangeBatch(scanRequest.limit)
    val indexReference = indexScan.index.referenceStorageByteArray.bytes
    val indexScanRange = indexScan.index.createScanRange(scanRequest.where, keyScanRange)
    if (indexScanRange.ranges.isEmpty()) {
        return FetchByIndexScan(indexReference, indexScan.direction, null, null)
    }

    val keySize = scanRequest.dataModel.Meta.keyByteSize
    val baseOffset = tableDirs.indexPrefix.size
    val valueOffset = baseOffset + indexReference.size
    val useHistoric = scanRequest.toVersion != null
    if (useHistoric && tableDirs !is HistoricTableDirectories) {
        throw StorageException("No historic table stored so toVersion in query cannot be processed")
    }
    val indexPartCount = indexScan.index.indexPartCount

    // Compute response metadata start/stop
    // Build a helper valuesGetter for computing index start from the startKey (respecting toVersion)
    val frozenStart = scanRequest.frozenIndexStart
    val startIndexKey: ByteArray? = if (frozenStart != null) frozenStart.window?.orderKey?.bytes else continuation?.let {
        it.orderKey?.bytes ?: throw RequestException("Scan cursor has no index ordering boundary")
    } ?: scanRequest.primaryStartInEqualityIndex(indexScan, indexScanRange) ?: scanRequest.startKey?.let { startKey -> transactionRunner.run { tr ->
        val startKeyBytes = startKey.bytes
        try {
            val toVersion = scanRequest.toVersion
            val model = scanRequest.dataModel
            val getter = if (toVersion != null && model.requiredIndexReadSelection(indexScan.index) == null) {
                val creationVersion = tr.readCreationVersion(tableDirs, startKeyBytes, toVersion) ?: return@run null
                model.readTransactionIntoValuesWithMetaData(
                    tr, creationVersion, tableDirs, startKey, select = null, toVersion = toVersion,
                    cachedRead = { _, _, read -> read() }, decryptValue = decryptValue,
                )?.values ?: return@run null
            } else {
                createIndexValuesGetter(tr, tableDirs, startKeyBytes, toVersion, decryptValue)
            }
            selectIndexKeyForScan(
                valuesGetter = getter,
                index = indexScan.index,
                direction = indexScan.direction,
                keyBytes = startKeyBytes,
                indexScanRange = indexScanRange
            )
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (!error.isSkippableDataError()) {
                throw error
            }
            val toVersion = scanRequest.toVersion
            if (toVersion != null) {
                findHistoricIndexEntryForKey(
                    transactionRunner = transactionRunner,
                    tableDirs = tableDirs as HistoricTableDirectories,
                    indexReference = indexReference,
                    indexPartCount = indexScan.index.indexPartCount,
                    key = startKeyBytes,
                    toVersion = toVersion,
                    direction = indexScan.direction
                ) ?: throw StorageException("Cannot recover the index scan boundary at version $toVersion", error)
            } else findCurrentIndexEntryForKey(
                tr = tr,
                tableDirs = tableDirs,
                indexReference = indexReference,
                key = startKey.bytes,
                direction = indexScan.direction
            )
        }
    } }
    val originalWindow = indexScanWindow(continuation, scanRequest, startIndexKey)
    onIndexWindow?.invoke(originalWindow)

    val responseStartKey = when (indexScan.direction) {
        ASC -> startIndexKey?.let {
            indexScanRange.ranges.first().ascendingIndexStartKey(it, keyScanRange.includeStart)
        } ?: indexScanRange.ranges.first().start
        DESC -> indexScanRange.ranges.last().getDescendingStartKey(startIndexKey)
    }
    val responseStopKey = when (indexScan.direction) {
        ASC -> indexScanRange.ranges.last().getDescendingStartKey()
        DESC -> indexScanRange.ranges.first().getAscendingStartKey()
    }
    val responseFetchType = FetchByIndexScan(
        index = indexReference,
        direction = indexScan.direction,
        startKey = responseStartKey,
        stopKey = responseStopKey,
        startKeyExclusive = indexScan.direction == DESC && startIndexKey != null &&
            responseStartKey === startIndexKey && !keyScanRange.includeStart,
    ).withOpeningIndexWindow(originalWindow)

    if (orderedLookup != null && indexScanRange.valueMatches.isNullOrEmpty()) {
        val key = orderedLookup.key
        if (key != null && continuation?.key != key && scanRequest.limit > 0u) {
            transactionRunner.run { tr ->
                val bytes = key.bytes
                val getter = createIndexValuesGetter(tr, tableDirs, bytes, null, decryptValue)
                val sortKey = selectIndexKeyForScan(getter, indexScan.index, indexScan.direction, bytes, indexScanRange)
                if (sortKey != null && continuation.admitsOrderedSingleton(key, sortKey, indexScan.direction) &&
                    tr.get(packKey(tableDirs.indexPrefix, indexReference, sortKey)).awaitResult() != null
                ) {
                    scanCapture?.visitIndexEntry()
                    val created = tr.readCreationVersion(tableDirs, bytes, null)
                    if (created != null && !scanRequest.shouldBeFiltered(
                            tr, tableDirs, bytes, 0, bytes.size, created, null, decryptValue, indexScan.index,
                        )
                    ) {
                        val _ = processStoreValue(tr, key, created, sortKey)
                    }
                }
            }
        }
        return responseFetchType
    }

    if (!useHistoric) {
        val base = packKey(tableDirs.indexPrefix, indexReference)
        val baseEnd = Range.startsWith(base).end
        val ranges = indexScanRange.rangesForScan(indexScan.direction, startIndexKey)
        var emitted = 0u
        val seenKeys = IndexScanPositions<Key<DM>>(indexScan.direction, continuation?.orderKey)
        val additionalMatches = indexScanRange.valueMatches
        val continuationKey = continuation?.key?.bytes
        val filterQualifiers = filterReadQualifiers(scanRequest.where, scanRequest.filterSoftDeleted)
        fun matchesIndexRow(indexKey: ByteArray, valueSize: Int): Boolean {
            scanCapture?.visitIndexEntry()
            if (startIndexKey != null) {
                val comparison = compareDefinedRange(indexKey, valueOffset, indexKey.size - valueOffset, startIndexKey)
                if (comparison == 0 && !keyScanRange.includeStart) return false
                if (indexScan.direction == ASC && comparison < 0 || indexScan.direction == DESC && comparison > 0) return false
            }
            return indexScanRange.matchesPartials(indexKey, valueOffset, valueSize) &&
                (continuationKey == null || !indexKey.matchesRange(indexKey.size - keySize, continuationKey, sourceLength = keySize))
        }

        when (indexScan.direction) {
            ASC -> {
                // Continuation must bound every range, including those after the first.
                for (range in ranges) {
                    if (pageFull(emitted)) break
                    val effectiveStartKey = startIndexKey

                    val startSeg = effectiveStartKey?.let {
                        range.ascendingIndexStartKey(it, keyScanRange.includeStart)
                    } ?: range.start
                    val begin = concatArrays(base, startSeg)
                    val end = when (val endExclusiveSeg = range.getDescendingStartKey()) {
                        null -> baseEnd
                        else -> if (endExclusiveSeg.isEmpty()) baseEnd else concatArrays(base, endExclusiveSeg)
                    }

                    val cmpLength = min(begin.size, end.size)
                    val beginGteEnd = when (val cmp = begin.compareDefinedRange(end, 0, cmpLength)) {
                        0 -> begin.size >= end.size
                        else -> cmp > 0
                    }
                    if (beginGteEnd) continue

                    val before = emitted
                    var nextBegin = begin
                    while (!pageFull(emitted)) {
                        val result = transactionRunner.run { tr ->
                            tr.forEachCurrentIndexBatch(
                                Range(nextBegin, end), false, batches.nextSize(), tableDirs,
                                valueOffset, keySize, indexPartCount, filterQualifiers, ::matchesIndexRow,
                            ) { kv, candidate, filterRead ->
                                if (pageFull(emitted)) return@forEachCurrentIndexBatch false
                                (val keyBytes, val creationRead) = candidate
                                val indexKeyBytes = kv.key
                                val totalLen = indexKeyBytes.size
                                if (additionalMatches.isNotEmpty() &&
                                    !hasAdditionalMatches(transactionRunner, tr, tableDirs, indexReference, keyBytes, additionalMatches, null)
                                ) return@forEachCurrentIndexBatch true
                                val createdVersion = creationRead.awaitResult()?.readHLCTimestampIfExact()
                                    ?: return@forEachCurrentIndexBatch true
                                if (scanRequest.shouldBeFiltered(tr, tableDirs, keyBytes, 0, keySize, createdVersion, scanRequest.toVersion, decryptValue, indexScan.index, filterRead)) {
                                    return@forEachCurrentIndexBatch true
                                }
                                val key = scanRequest.dataModel.key(keyBytes)
                                if (continuation != null) {
                                    if (key in seenKeys) return@forEachCurrentIndexBatch true
                                    val getter = createIndexValuesGetter(
                                        tr = tr,
                                        tableDirs = tableDirs,
                                        keyBytes = keyBytes,
                                        toVersion = null,
                                        decryptValue = decryptValue,
                                    )
                                    val canonicalIndexValue = selectIndexKeyForScan(
                                        valuesGetter = getter,
                                        index = indexScan.index,
                                        direction = indexScan.direction,
                                        keyBytes = keyBytes,
                                        indexScanRange = indexScanRange,
                                        window = originalWindow,
                                    )
                                    if (!seenKeys.matches(key, indexKeyBytes, valueOffset, canonicalIndexValue)) {
                                        return@forEachCurrentIndexBatch true
                                    }
                                }
                                if (!seenKeys.add(key)) return@forEachCurrentIndexBatch true

                                val sortingKey = indexKeyBytes.copyOfRange(valueOffset, totalLen)
                                if (processStoreValue(tr, key, createdVersion, sortingKey)) emitted++
                                !pageFull(emitted)
                            }
                        }

                        if (result.completed || pageFull(emitted)) break
                        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: break
                    }
                    if (emitted == before && !transactionRunner.advanceAfterMiss(ranges, begin, end, false, base, baseEnd)) break
                }
            }
            DESC -> {
                var startUpperBoundApplied = false
                for (range in ranges) {
                    if (pageFull(emitted)) break

                    if (!startUpperBoundApplied && startIndexKey != null &&
                        range.keyBeforeStart(startIndexKey, 0, startIndexKey.size)
                    ) {
                        continue
                    }

                    val startSeg = range.getAscendingStartKey(null, true)
                    val begin = concatArrays(base, startSeg)
                    val rangeEnd = when (val endExclusiveSeg = range.getDescendingStartKey()) {
                        null -> baseEnd
                        else -> if (endExclusiveSeg.isEmpty()) baseEnd else concatArrays(base, endExclusiveSeg)
                    }
                    val startEnd = startIndexKey?.let {
                        packDescendingExclusiveEnd(keyScanRange.includeStart, base, it)
                    }
                    // Compare exclusive storage boundaries: an inclusive prefix's raw
                    // end sorts before every complete index value inside that prefix.
                    val end = if (!startUpperBoundApplied && startEnd != null && startEnd <= rangeEnd) {
                        startUpperBoundApplied = true
                        startEnd
                    } else {
                        rangeEnd
                    }

                    val cmpLength = min(begin.size, end.size)
                    val beginGteEnd = when (val cmp = begin.compareDefinedRange(end, 0, cmpLength)) {
                        0 -> begin.size >= end.size
                        else -> cmp > 0
                    }
                    if (beginGteEnd) continue

                    val before = emitted
                    var nextEnd = end
                    while (!pageFull(emitted)) {
                        val result = transactionRunner.run { tr ->
                            tr.forEachCurrentIndexBatch(
                                Range(begin, nextEnd), true, batches.nextSize(), tableDirs,
                                valueOffset, keySize, indexPartCount, filterQualifiers, ::matchesIndexRow,
                            ) { kv, candidate, filterRead ->
                                if (pageFull(emitted)) return@forEachCurrentIndexBatch false
                                (val keyBytes, val creationRead) = candidate
                                val indexKeyBytes = kv.key
                                val totalLen = indexKeyBytes.size
                                if (additionalMatches.isNotEmpty() &&
                                    !hasAdditionalMatches(transactionRunner, tr, tableDirs, indexReference, keyBytes, additionalMatches, null)
                                ) return@forEachCurrentIndexBatch true
                                val createdVersion = creationRead.awaitResult()?.readHLCTimestampIfExact()
                                    ?: return@forEachCurrentIndexBatch true
                                if (scanRequest.shouldBeFiltered(tr, tableDirs, keyBytes, 0, keySize, createdVersion, scanRequest.toVersion, decryptValue, indexScan.index, filterRead)) {
                                    return@forEachCurrentIndexBatch true
                                }
                                val key = scanRequest.dataModel.key(keyBytes)
                                if (continuation != null) {
                                    if (key in seenKeys) return@forEachCurrentIndexBatch true
                                    val getter = createIndexValuesGetter(
                                        tr = tr,
                                        tableDirs = tableDirs,
                                        keyBytes = keyBytes,
                                        toVersion = null,
                                        decryptValue = decryptValue,
                                    )
                                    val canonicalIndexValue = selectIndexKeyForScan(
                                        valuesGetter = getter,
                                        index = indexScan.index,
                                        direction = indexScan.direction,
                                        keyBytes = keyBytes,
                                        indexScanRange = indexScanRange,
                                        window = originalWindow,
                                    )
                                    if (!seenKeys.matches(key, indexKeyBytes, valueOffset, canonicalIndexValue)) {
                                        return@forEachCurrentIndexBatch true
                                    }
                                }
                                if (!seenKeys.add(key)) return@forEachCurrentIndexBatch true

                                val sortingKey = indexKeyBytes.copyOfRange(valueOffset, totalLen)
                                if (processStoreValue(tr, key, createdVersion, sortingKey)) emitted++
                                !pageFull(emitted)
                            }
                        }

                        if (result.completed || pageFull(emitted)) break
                        nextEnd = result.lastKey ?: break
                    }
                    if (emitted == before && !transactionRunner.advanceAfterMiss(ranges, begin, end, true, base, baseEnd)) break
                }
            }
        }
    } else {
        require(tableDirs is HistoricTableDirectories)
        val histBase = tableDirs.historicIndexPrefix
        val basePrefix = encodeZeroFreeUsing01(indexReference)
        val base = packKey(histBase, basePrefix)
        val baseEnd = Range.startsWith(base).end
        val toVersion = checkNotNull(scanRequest.toVersion)
        val versionFloor = toVersion.toReversedVersionBytes()
        val reverse = indexScan.direction == DESC
        val seenKeys = HashSet<ByteArrayKey>()
        val continuationKey = continuation?.key?.bytes
        var lastExamined: ByteArrayKey? = null
        var emitted = 0u

        // A multi-entry record can have entries on both sides of the cursor.
        // Revisit its original window so only its first entry in scan order counts.
        val canSeekFromLastPage = continuation != null &&
            scanRequest.dataModel.requiredIndexReadSelection(indexScan.index) != null
        val rangeBoundary = if (canSeekFromLastPage) startIndexKey
            else originalWindow?.orderKey?.bytes ?: startIndexKey.takeIf { continuation == null }
        val includeRangeBoundary = if (canSeekFromLastPage) keyScanRange.includeStart
            else originalWindow?.includeStart ?: keyScanRange.includeStart
        val descendingEnd = if (reverse && rangeBoundary != null) {
            val qualifier = encodeZeroFreeUsing01(concatArrays(indexReference, rangeBoundary))
            // Revision keys start with the complete qualifier and a zero separator.
            packKey(histBase, qualifier, byteArrayOf(if (includeRangeBoundary) 1 else 0))
        } else null

        fun visit(tr: Transaction, row: KeyValue): Boolean {
            scanCapture?.visitIndexEntry()
            if (!isHistoricIndexVisible(row.value)) return true
            val qualifierLength = row.key.size - histBase.size - 1 - versionFloor.size
            val qualifier = decodeZeroFreeUsing01OrNull(row.key, histBase.size, qualifierLength) ?: return true
            if (qualifier.size <= indexReference.size) return true
            val valueSize = findIndexValueSize(qualifier, indexReference.size, qualifier.size, keySize, indexPartCount)
            if (valueSize < 0 || !indexScanRange.matchesPartials(qualifier, indexReference.size, valueSize)) return true
            val sortSize = qualifier.size - indexReference.size
            if (originalWindow?.accepts(qualifier, indexScan.direction, indexReference.size, sortSize) == false) return true

            val keyBytes = qualifier.copyOfRange(qualifier.size - keySize, qualifier.size)
            if (continuationKey?.contentEquals(keyBytes) == true) return true
            // Entry-specific checks are complete. At this pinned revision, creation,
            // deletion and the remaining filters depend only on the record. Skip
            // earlier matches and remember one adjacent miss without retaining all misses.
            val recordKey = keyBytes.asByteArrayKey()
            if (recordKey == lastExamined || recordKey in seenKeys) return true
            lastExamined = recordKey
            val created = tr.readCreationVersion(tableDirs, keyBytes, toVersion) ?: return true
            if (!hasHistoricAdditionalMatches(
                    transactionRunner, tr, tableDirs, indexReference, keyBytes, indexScanRange.valueMatches, toVersion,
                )
            ) return true
            if (scanRequest.shouldBeFiltered(
                    tr, tableDirs, keyBytes, 0, keySize, created, toVersion, decryptValue, indexScan.index,
                )
            ) return true

            // Remember only matching records, including those before the page cut.
            seenKeys.add(recordKey)
            if (startIndexKey != null) {
                val comparison = compareDefinedRange(qualifier, indexReference.size, sortSize, startIndexKey)
                if (comparison == 0 && !keyScanRange.includeStart) return true
                if (reverse && comparison > 0 || !reverse && comparison < 0) return true
            }

            val sort = qualifier.copyOfRange(indexReference.size, qualifier.size)
            if (processStoreValue(tr, scanRequest.dataModel.key(keyBytes), created, sort)) emitted++
            return !pageFull(emitted)
        }

        val ranges = indexScanRange.rangesForScan(indexScan.direction, rangeBoundary)
        fun advanceToHistoricRow(key: ByteArray) {
            val size = key.size - histBase.size - 1 - versionFloor.size
            if (size <= basePrefix.size || key[histBase.size + size] != 0.toByte()) return
            val qualifier = decodeZeroFreeUsing01OrNull(key, histBase.size, size) ?: return
            if (qualifier.size > indexReference.size) ranges.skipTo(qualifier, indexReference.size)
        }
        for (range in ranges) {
            if (pageFull(emitted)) break
            val start = if (!reverse && rangeBoundary != null) {
                range.ascendingIndexStartKey(rangeBoundary, includeRangeBoundary)
            } else range.getAscendingStartKey()
            val beginQualifier = encodeZeroFreeUsing01(concatArrays(indexReference, start))
            val begin = packKey(histBase, beginQualifier, byteArrayOf(0), versionFloor)
            val upper = range.getDescendingStartKey()
            val rangeEnd = if (upper == null || upper.isEmpty()) baseEnd else {
                packKey(histBase, encodeZeroFreeUsing01(concatArrays(indexReference, upper)))
            }
            val end = if (descendingEnd != null && descendingEnd < rangeEnd) descendingEnd else rangeEnd
            if (begin >= end) continue
            val before = emitted
            transactionRunner.forEachHistoricIndexEntry(
                begin, end, reverse, histBase.size, versionFloor, batches, ::visit,
            )
            if (emitted == before && !transactionRunner.advanceAfterMiss(
                    ranges, begin, end, reverse, base, baseEnd, ::advanceToHistoricRow,
                )
            ) break
        }
    }

    return responseFetchType
}

/**
 * The zero-free qualifier preserves index order. Within each qualifier revisions
 * sort newest first. In reverse order keep replacing the pending marker until the
 * qualifier changes, even when one record's history spans several read batches.
 */
private fun TransactionRunner.forEachHistoricIndexEntry(
    begin: ByteArray,
    end: ByteArray,
    reverse: Boolean,
    prefixSize: Int,
    versionFloor: ByteArray,
    batches: AdaptiveRangeBatch,
    visit: (Transaction, KeyValue) -> Boolean,
) {
    var nextBegin = begin
    var nextEnd = end
    var marker: KeyValue? = null
    val overhead = prefixSize + 1 + versionFloor.size
    while (true) {
        val result = run { tr ->
            tr.forEachInRangeBatch(Range(nextBegin, nextEnd), reverse, batchSize = batches.nextSize()) { row ->
                val key = row.key
                val versionOffset = key.size - versionFloor.size
                if (key.size < overhead || key[versionOffset - 1] != 0.toByte()) return@forEachInRangeBatch true

                val previous = marker
                if (previous != null) {
                    if (qualifierMatches(
                            previous.key, prefixSize, previous.key.size - overhead,
                            key, prefixSize, key.size - overhead,
                        )) {
                        if (!reverse) return@forEachInRangeBatch true
                    } else {
                        marker = null
                        if (reverse && !visit(tr, previous)) return@forEachInRangeBatch false
                    }
                }
                if (versionFloor.compareToRange(key, versionOffset) > 0 ||
                    !row.value.isHistoricIndexMarker()
                ) return@forEachInRangeBatch true
                marker = row
                reverse || visit(tr, row)
            }
        }
        if (result.stoppedByCallback) return
        if (result.completed) break
        val lastKey = result.lastKey ?: break
        if (reverse) nextEnd = lastKey else nextBegin = lastKey + 0.toByte()
    }
    if (reverse) marker?.let { last -> run { tr -> visit(tr, last) } }
}

private fun createIndexValuesGetter(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    keyBytes: ByteArray,
    toVersion: ULong?,
    decryptValue: DecryptValue?,
): IsValuesGetter = object : IsValuesGetter {
    private val cache = HashMap<IsPropertyReference<*, *, *>, Any?>(8)

    override fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(
        propertyReference: IsPropertyReference<T, D, C>,
    ): T? {
        if (cache.containsKey(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            return cache[propertyReference] as T?
        }

        val value = if (propertyReference is IsMapReference<*, *, *, *>) {
            @Suppress("UNCHECKED_CAST")
            tr.readMapByReference(
                tableDirs,
                keyBytes,
                propertyReference as IsMapReference<Any, Any, IsPropertyContext, *>,
                decryptValue, toVersion,
            ) as T?
        } else if (propertyReference is SetReference<*, *> && toVersion == null) {
            @Suppress("UNCHECKED_CAST")
            tr.readSetByReference(
                tableDirs.tablePrefix,
                keyBytes,
                propertyReference as SetReference<Any, IsPropertyContext>,
            ) as T?
        } else if (requiresStoredReferenceStructure(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            tr.readFilterStructure(tableDirs, keyBytes, propertyReference, toVersion, decryptValue) as T?
        } else {
            tr.getValue(
                tableDirs,
                toVersion,
                keyBytes,
                propertyReference.toStorageByteArray(),
                decryptValue = decryptValue,
            ) { valueBytes, offset, length ->
                valueBytes.convertToValue(propertyReference, offset, length) as T?
            }
        }

        cache[propertyReference] = value
        return value
    }
}

private fun selectIndexKeyForScan(
    valuesGetter: IsValuesGetter,
    index: IsIndexable,
    direction: Direction,
    keyBytes: ByteArray,
    indexScanRange: IndexableScanRanges,
    window: IndexScanWindow? = null,
): ByteArray? {
    val allIndexValues = index.toStorageByteArraysForIndex(valuesGetter, keyBytes)
    return allIndexValues
        .filter { indexValue ->
            if (window?.accepts(indexValue, direction) == false) return@filter false
            resolveIndexRangeValueSize(indexValue, index.indexPartCount, indexScanRange.keyScanRange.keySize)?.let { valueSize ->
                indexScanRange.matchesPartials(indexValue, length = valueSize) &&
                    indexScanRange.containsIndexValue(indexValue, valueSize)
            } == true
        }
        .let { candidateIndexValues ->
            when (direction) {
                ASC -> candidateIndexValues.minWithOrNull { a, b -> a compareTo b }
                DESC -> candidateIndexValues.maxWithOrNull { a, b -> a compareTo b }
            }
        }
}

private fun findCurrentIndexEntryForKey(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    indexReference: ByteArray,
    key: ByteArray,
    direction: Direction
): ByteArray? {
    val prefix = packKey(tableDirs.indexPrefix, indexReference)
    val iterator = tr.getRange(Range.startsWith(prefix)).iterator()
    var matchedValueAndKey: ByteArray? = null

    while (iterator.hasNext()) {
        val kv = iterator.nextBlocking()
        val indexKeyBytes = kv.key
        val keyOffset = indexKeyBytes.size - key.size
        if (indexKeyBytes.size < prefix.size + key.size) {
            continue
        }
        if (indexKeyBytes.matchesRangePart(keyOffset, key, length = key.size)) {
            matchedValueAndKey = indexKeyBytes.copyOfRange(prefix.size, indexKeyBytes.size)
            if (direction == ASC) {
                break
            }
        }
    }

    return matchedValueAndKey
}

private fun findHistoricIndexEntryForKey(
    transactionRunner: TransactionRunner,
    tableDirs: HistoricTableDirectories,
    indexReference: ByteArray,
    indexPartCount: Int,
    key: ByteArray,
    toVersion: ULong,
    direction: Direction
): ByteArray? {
    val scanPrefix = packKey(tableDirs.historicIndexPrefix, encodeZeroFreeUsing01(indexReference))
    val toVersionBytes = toVersion.toReversedVersionBytes()
    var settledQualifierSource: ByteArray? = null
    var settledQualifierOffset = 0
    var settledQualifierLength = 0
    var matchedValueAndKey: ByteArray? = null
    val range = Range.startsWith(scanPrefix)
    var nextBegin = range.begin

    while (true) {
        var foundAscendingMatch = false
        val result = transactionRunner.run { tr ->
            tr.forEachInRangeBatch(Range(nextBegin, range.end), false) { kv ->
                val historicKey = kv.key
                val versionOffset = historicKey.size - toVersionBytes.size
                val sepIndex = versionOffset - 1
                if (sepIndex < tableDirs.historicIndexPrefix.size || historicKey[sepIndex] != 0.toByte()) return@forEachInRangeBatch true

                val encodedQualifierOffset = tableDirs.historicIndexPrefix.size
                val encodedQualifierLength = sepIndex - encodedQualifierOffset
                if (!historicKey.matchesRangePart(0, scanPrefix, length = scanPrefix.size)) {
                    return@forEachInRangeBatch false
                }
                if (toVersionBytes.compareToRange(historicKey, versionOffset) > 0) return@forEachInRangeBatch true
                if (!kv.value.isHistoricIndexMarker()) return@forEachInRangeBatch true

                if (
                    settledQualifierSource != null &&
                    qualifierMatches(
                        settledQualifierSource!!,
                        settledQualifierOffset,
                        settledQualifierLength,
                        historicKey,
                        encodedQualifierOffset,
                        encodedQualifierLength
                    )
                ) return@forEachInRangeBatch true

                settledQualifierSource = historicKey
                settledQualifierOffset = encodedQualifierOffset
                settledQualifierLength = encodedQualifierLength

                if (!isHistoricIndexVisible(kv.value)) return@forEachInRangeBatch true

                val qualifier = decodeZeroFreeUsing01OrNull(historicKey, encodedQualifierOffset, encodedQualifierLength) ?: return@forEachInRangeBatch true
                if (findIndexValueSize(qualifier, indexReference.size, qualifier.size, key.size, indexPartCount) < 0) return@forEachInRangeBatch true

                val keyOffset = qualifier.size - key.size
                if (!qualifier.matchesRangePart(keyOffset, key, length = key.size)) return@forEachInRangeBatch true

                matchedValueAndKey = qualifier.copyOfRange(indexReference.size, qualifier.size)
                if (direction == ASC) {
                    foundAscendingMatch = true
                    return@forEachInRangeBatch false
                }
                true
            }
        }

        if (foundAscendingMatch || result.stoppedByCallback) {
            return matchedValueAndKey
        }
        if (result.completed) {
            return matchedValueAndKey
        }
        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: return matchedValueAndKey
    }
}

private fun isHistoricIndexVisible(value: ByteArray) = value.isEmpty()

private fun hasAdditionalMatches(
    transactionRunner: TransactionRunner,
    tr: Transaction,
    tableDirs: IsTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    matches: List<IndexValueMatch>,
    toVersion: ULong?
) = matches.all { match ->
    if (toVersion == null) {
        if (match.partialMatch) {
            hasMatchingPrefixValue(transactionRunner, tableDirs, indexReference, recordKey, match.toMatch)
        } else {
            hasMatchingExactValue(tr, tableDirs, indexReference, recordKey, match.toMatch)
        }
    } else {
        val historicTableDirs = tableDirs as? HistoricTableDirectories ?: return@all false
        if (match.partialMatch) {
            hasHistoricMatchingPrefixValue(transactionRunner, historicTableDirs, indexReference, recordKey, match.toMatch, toVersion)
        } else {
            hasHistoricMatchingExactValue(transactionRunner, historicTableDirs, indexReference, recordKey, match.toMatch, toVersion)
        }
    }
}

private fun hasMatchingExactValue(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    value: ByteArray
) = tr.get(
    packKey(tableDirs.indexPrefix, indexReference, createIndexValue(value, recordKey))
).awaitResult() != null

private fun hasMatchingPrefixValue(
    transactionRunner: TransactionRunner,
    tableDirs: IsTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    prefix: ByteArray
): Boolean {
    val prefixKey = packKey(tableDirs.indexPrefix, indexReference, prefix)
    val range = Range.startsWith(prefixKey)
    var nextBegin = range.begin

    while (true) {
        var found = false
        val result = transactionRunner.run { tr ->
            tr.forEachInRangeBatch(Range(nextBegin, range.end), false) {
                val indexKeyBytes = it.key
                val keyOffset = indexKeyBytes.size - recordKey.size
                if (indexKeyBytes.size < prefixKey.size + recordKey.size) return@forEachInRangeBatch true
                if (indexKeyBytes.matchesRangePart(keyOffset, recordKey, length = recordKey.size)) {
                    found = true
                    return@forEachInRangeBatch false
                }
                true
            }
        }

        if (found) return true
        if (result.stoppedByCallback) return false
        if (result.completed) return false
        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: return false
    }
}

private fun hasHistoricAdditionalMatches(
    transactionRunner: TransactionRunner,
    tr: Transaction,
    tableDirs: HistoricTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    matches: List<IndexValueMatch>,
    toVersion: ULong
) = matches.all { match ->
    if (match.partialMatch) {
        hasHistoricMatchingPrefixValue(transactionRunner, tableDirs, indexReference, recordKey, match.toMatch, toVersion)
    } else {
        hasHistoricMatchingExactValue(transactionRunner, tableDirs, indexReference, recordKey, match.toMatch, toVersion)
    }
}

private fun hasHistoricMatchingExactValue(
    transactionRunner: TransactionRunner,
    tableDirs: HistoricTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    value: ByteArray,
    toVersion: ULong
): Boolean {
    val qualifier = encodeZeroFreeUsing01(concatArrays(indexReference, createIndexValue(value, recordKey)))
    val prefix = packKey(tableDirs.historicIndexPrefix, qualifier)
    val toVersionBytes = toVersion.toReversedVersionBytes()
    val range = Range.startsWith(prefix)
    var nextBegin = range.begin

    while (true) {
        var matchedValue: Boolean? = null
        val result = transactionRunner.run { tr ->
            tr.forEachInRangeBatch(Range(nextBegin, range.end), false) { kv ->
                val versionOffset = prefix.size + 1
                if (kv.key.size != versionOffset + VERSION_BYTE_SIZE || kv.key[prefix.size] != 0.toByte()) return@forEachInRangeBatch true
                if (!kv.value.isHistoricIndexMarker()) return@forEachInRangeBatch true
                if (toVersionBytes.compareToRange(kv.key, versionOffset) <= 0) {
                    matchedValue = isHistoricIndexVisible(kv.value)
                    return@forEachInRangeBatch false
                }
                true
            }
        }

        matchedValue?.let { return it }
        if (result.stoppedByCallback) return false
        if (result.completed) return false
        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: return false
    }
}

private fun createIndexValue(value: ByteArray, key: ByteArray): ByteArray {
    val valueLength = value.size
    val valueLengthBytes = valueLength.calculateVarByteLength()
    return ByteArray(valueLength + valueLengthBytes + key.size).also { output ->
        value.copyInto(output, 0)
        var index = valueLength
        valueLength.writeVarBytes { output[index++] = it }
        key.copyInto(output, index)
    }
}

internal fun findIndexValueSize(
    indexRecord: ByteArray,
    valueOffset: Int,
    sourceEnd: Int,
    keySize: Int,
    indexPartCount: Int
): Int {
    if (sourceEnd <= valueOffset + keySize || indexPartCount <= 0) {
        return -1
    }

    val (lastPartOffset, lastPartSize) = try {
        findByteIndexAndSizeByPartIndex(
            indexPartCount - 1,
            indexRecord,
            keySize,
            sourceStart = valueOffset,
            sourceEnd = sourceEnd,
            indexPartCount = indexPartCount
        )
    } catch (_: ParseException) {
        // Skip malformed index rows instead of aborting the whole scan.
        return -1
    }
    return lastPartOffset + lastPartSize
}

private fun resolveIndexRangeValueSize(indexValue: ByteArray, indexPartCount: Int, keySize: Int): Int? =
    try {
        val (lastPartOffset, lastPartSize) = findByteIndexAndSizeByPartIndex(
            indexPartCount - 1,
            indexValue,
            keySize,
            indexPartCount = indexPartCount
        )
        lastPartOffset + lastPartSize
    } catch (_: ParseException) {
        null
    }


private fun compareDefinedRange(
    source: ByteArray,
    offset: Int,
    length: Int,
    other: ByteArray
): Int {
    val minSize = min(other.size, length)
    var index = 0
    while (index < minSize) {
        val a = source[offset + index].toInt() and 0xFF
        val b = other[index].toInt() and 0xFF
        if (a != b) {
            return a - b
        }
        index++
    }
    return length - other.size
}

private fun hasHistoricMatchingPrefixValue(
    transactionRunner: TransactionRunner,
    tableDirs: HistoricTableDirectories,
    indexReference: ByteArray,
    recordKey: ByteArray,
    prefix: ByteArray,
    toVersion: ULong
): Boolean {
    val qualifierPrefix = encodeZeroFreeUsing01(concatArrays(indexReference, prefix))
    val scanPrefix = packKey(tableDirs.historicIndexPrefix, qualifierPrefix)
    val toVersionBytes = toVersion.toReversedVersionBytes()
    var settledQualifierSource: ByteArray? = null
    var settledQualifierOffset = 0
    var settledQualifierLength = 0
    val range = Range.startsWith(scanPrefix)
    var nextBegin = range.begin

    while (true) {
        var matchedValue: Boolean? = null
        val result = transactionRunner.run { tr ->
            tr.forEachInRangeBatch(Range(nextBegin, range.end), false) { kv ->
                val key = kv.key
                val versionOffset = key.size - toVersionBytes.size
                val sepIndex = versionOffset - 1
                if (sepIndex < tableDirs.historicIndexPrefix.size || key[sepIndex] != 0.toByte()) return@forEachInRangeBatch true

                val encodedQualifierOffset = tableDirs.historicIndexPrefix.size
                val encodedQualifierLength = sepIndex - encodedQualifierOffset
                if (!key.matchesRangePart(encodedQualifierOffset, qualifierPrefix, sourceLength = encodedQualifierLength, length = qualifierPrefix.size)) {
                    return@forEachInRangeBatch false
                }
                if (
                    settledQualifierSource != null &&
                    qualifierMatches(
                        settledQualifierSource!!,
                        settledQualifierOffset,
                        settledQualifierLength,
                        key,
                        encodedQualifierOffset,
                        encodedQualifierLength
                    )
                ) return@forEachInRangeBatch true

                if (toVersionBytes.compareToRange(key, versionOffset) > 0) {
                    return@forEachInRangeBatch true
                }
                if (!kv.value.isHistoricIndexMarker()) return@forEachInRangeBatch true

                val qualifier = decodeZeroFreeUsing01OrNull(key, encodedQualifierOffset, encodedQualifierLength) ?: return@forEachInRangeBatch true
                if (qualifier.size <= indexReference.size + recordKey.size) {
                    settledQualifierSource = key
                    settledQualifierOffset = encodedQualifierOffset
                    settledQualifierLength = encodedQualifierLength
                    return@forEachInRangeBatch true
                }

                val keyOffset = qualifier.size - recordKey.size
                if (keyOffset < indexReference.size || !qualifier.matchesRangePart(keyOffset, recordKey, length = recordKey.size)) {
                    settledQualifierSource = key
                    settledQualifierOffset = encodedQualifierOffset
                    settledQualifierLength = encodedQualifierLength
                    return@forEachInRangeBatch true
                }

                if (isHistoricIndexVisible(kv.value)) {
                    matchedValue = true
                    return@forEachInRangeBatch false
                }

                settledQualifierSource = key
                settledQualifierOffset = encodedQualifierOffset
                settledQualifierLength = encodedQualifierLength
                true
            }
        }

        matchedValue?.let { return it }
        if (result.stoppedByCallback) return false
        if (result.completed) return false
        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: return false
    }
}

private fun qualifierMatches(
    left: ByteArray,
    leftOffset: Int,
    leftLength: Int,
    right: ByteArray,
    rightOffset: Int,
    rightLength: Int
): Boolean {
    if (leftLength != rightLength) return false
    return left.matchesRange(leftOffset, right, sourceLength = leftLength, offset = rightOffset, length = rightLength)
}

private class CurrentIndexCandidate(
    val keyBytes: ByteArray,
    val creationRead: FdbFuture<ByteArray?>,
)

/** Read independent candidate metadata together, and decode/filter in index order. */
private fun Transaction.forEachCurrentIndexBatch(
    range: Range,
    reverse: Boolean,
    batchSize: Int,
    directories: IsTableDirectories,
    valueOffset: Int,
    keySize: Int,
    indexPartCount: Int,
    filterQualifiers: List<ByteArray>,
    matchesIndexRow: (ByteArray, Int) -> Boolean,
    process: (KeyValue, CurrentIndexCandidate, PreparedFilterRead?) -> Boolean,
): RangeBatchResult {
    val candidates = ArrayList<CurrentIndexCandidate?>()
    val filters = if (filterQualifiers.isEmpty()) null else arrayOfNulls<PreparedFilterRead>(8)
    var position = 0
    try {
        return forEachInRangeBatch(range, reverse, batchSize, prepareBatch = { rows ->
            for (row in rows) {
                val indexKey = row.key
                val valueSize = findIndexValueSize(indexKey, valueOffset, indexKey.size, keySize, indexPartCount)
                candidates += if (valueSize < 0 || !matchesIndexRow(indexKey, valueSize)) null else {
                    val key = indexKey.copyOfRange(indexKey.size - keySize, indexKey.size)
                    CurrentIndexCandidate(key, get(packKey(directories.keysPrefix, key)))
                }
            }
        }) { row ->
            val filterSlot = position % 8
            if (filterSlot == 0 && filters != null) {
                for (slot in filters.indices) {
                    filters[slot]?.cancel()
                    filters[slot] = null
                }
                for (index in position until minOf(position + filters.size, candidates.size)) {
                    val candidate = candidates[index] ?: continue
                    filters[index - position] = PreparedFilterRead(this, directories, candidate.keyBytes, filterQualifiers)
                }
            }
            val candidate = candidates[position++]
            candidate == null || process(row, candidate, filters?.get(filterSlot))
        }
    } finally {
        try { filters?.forEach { it?.cancel() } } finally { candidates.forEach { it?.creationRead?.cancel() } }
    }
}
