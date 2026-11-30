package maryk.datastore.foundationdb.processors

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
import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.processors.datastore.scanRange.createScanRange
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
    processStoreValue: (Transaction, Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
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
    val versionSize = if (useHistoric) VERSION_BYTE_SIZE else 0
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

    data class Rec(val sort: ByteArray, val keyBytes: ByteArray, val created: ULong)

    if (!useHistoric) {
        val base = packKey(tableDirs.indexPrefix, indexReference)
        val baseEnd = Range.startsWith(base).end
        val ranges = indexScanRange.ranges
        var emitted = 0u
        val seenKeys = mutableSetOf<ByteArrayKey>()
        val filterQualifiers = filterReadQualifiers(scanRequest.where, scanRequest.filterSoftDeleted)

        when (indexScan.direction) {
            ASC -> {
                // Continuation must bound every range, including those after the first.
                for (range in ranges) {
                    if (emitted >= scanRequest.limit) break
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

                    var nextBegin = begin
                    while (emitted < scanRequest.limit) {
                        val result = transactionRunner.run { tr ->
                            tr.forEachCurrentIndexBatch(
                                Range(nextBegin, end), false, batches.nextSize(), tableDirs,
                                valueOffset, keySize, indexPartCount, filterQualifiers,
                            ) { kv, creationRead, filterRead ->
                                if (emitted >= scanRequest.limit) return@forEachCurrentIndexBatch false
                                val indexKeyBytes = kv.key
                                val totalLen = indexKeyBytes.size
                                val valueSize = findIndexValueSize(
                                    indexKeyBytes,
                                    valueOffset,
                                    totalLen - versionSize,
                                    keySize,
                                    indexPartCount
                                )
                                if (valueSize < 0) return@forEachCurrentIndexBatch true
                                if (!indexScanRange.matchesPartials(indexKeyBytes, valueOffset, valueSize, totalLen - versionSize)) return@forEachCurrentIndexBatch true
                                val keyOffset = totalLen - keySize - versionSize
                                var keyReadIndex = keyOffset
                                val key = scanRequest.dataModel.key { indexKeyBytes[keyReadIndex++] }
                                if (continuation?.key?.bytes?.contentEquals(key.bytes) == true) return@forEachCurrentIndexBatch true
                                if (!hasAdditionalMatches(transactionRunner, tr, tableDirs, indexReference, key.bytes, indexScanRange.valueMatches, null)) return@forEachCurrentIndexBatch true
                                val createdVersion = creationRead?.awaitResult()?.readHLCTimestampIfExact()
                                    ?: return@forEachCurrentIndexBatch true
                                if (scanRequest.shouldBeFiltered(tr, tableDirs, key.bytes, 0, keySize, createdVersion, scanRequest.toVersion, decryptValue, indexScan.index, filterRead)) {
                                    return@forEachCurrentIndexBatch true
                                }
                                if (effectiveStartKey != null) {
                                    val cmp = compareDefinedRange(
                                        indexKeyBytes,
                                        valueOffset,
                                        totalLen - versionSize - valueOffset,
                                        effectiveStartKey
                                    )
                                    if (cmp < 0) return@forEachCurrentIndexBatch true
                                    if (!keyScanRange.includeStart && cmp == 0) return@forEachCurrentIndexBatch true
                                }

                                if (continuation != null) {
                                    val getter = createIndexValuesGetter(
                                        tr = tr,
                                        tableDirs = tableDirs,
                                        keyBytes = key.bytes,
                                        toVersion = null,
                                        decryptValue = decryptValue,
                                    )
                                    val canonicalIndexValue = selectIndexKeyForScan(
                                        valuesGetter = getter,
                                        index = indexScan.index,
                                        direction = indexScan.direction,
                                        keyBytes = key.bytes,
                                        indexScanRange = indexScanRange,
                                        window = originalWindow,
                                    )
                                    val currentIndexValue = indexKeyBytes.copyOfRange(valueOffset, totalLen)
                                    if (canonicalIndexValue?.contentEquals(currentIndexValue) != true) {
                                        return@forEachCurrentIndexBatch true
                                    }
                                }

                                if (!seenKeys.add(key.bytes.asByteArrayKey(copy = true))) return@forEachCurrentIndexBatch true

                                val sortingKey = indexKeyBytes.copyOfRange(valueOffset, totalLen - versionSize)
                                if (processStoreValue(tr, key, createdVersion, sortingKey)) emitted++
                                emitted < scanRequest.limit
                            }
                        }

                        if (result.completed || emitted >= scanRequest.limit) break
                        nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: break
                    }
                }
            }
            DESC -> {
                var startUpperBoundApplied = false
                for (rangeIndex in ranges.indices.reversed()) {
                    if (emitted >= scanRequest.limit) break
                    val range = ranges[rangeIndex]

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

                    var nextEnd = end
                    while (emitted < scanRequest.limit) {
                        val result = transactionRunner.run { tr ->
                            tr.forEachCurrentIndexBatch(
                                Range(begin, nextEnd), true, batches.nextSize(), tableDirs,
                                valueOffset, keySize, indexPartCount, filterQualifiers,
                            ) { kv, creationRead, filterRead ->
                                if (emitted >= scanRequest.limit) return@forEachCurrentIndexBatch false
                                val indexKeyBytes = kv.key
                                val totalLen = indexKeyBytes.size
                                val valueSize = findIndexValueSize(
                                    indexKeyBytes,
                                    valueOffset,
                                    totalLen - versionSize,
                                    keySize,
                                    indexPartCount
                                )
                                if (valueSize < 0) return@forEachCurrentIndexBatch true
                                if (startIndexKey != null) {
                                    val cmp = compareDefinedRange(
                                        indexKeyBytes,
                                        valueOffset,
                                        totalLen - versionSize - valueOffset,
                                        startIndexKey
                                    )
                                    if (cmp > 0) return@forEachCurrentIndexBatch true
                                    if (!keyScanRange.includeStart && cmp == 0) return@forEachCurrentIndexBatch true
                                }
                                if (!indexScanRange.matchesPartials(indexKeyBytes, valueOffset, valueSize, totalLen - versionSize)) return@forEachCurrentIndexBatch true
                                val keyOffset = totalLen - keySize - versionSize
                                var keyReadIndex = keyOffset
                                val key = scanRequest.dataModel.key { indexKeyBytes[keyReadIndex++] }
                                if (continuation?.key?.bytes?.contentEquals(key.bytes) == true) return@forEachCurrentIndexBatch true
                                if (!hasAdditionalMatches(transactionRunner, tr, tableDirs, indexReference, key.bytes, indexScanRange.valueMatches, null)) return@forEachCurrentIndexBatch true
                                val createdVersion = creationRead?.awaitResult()?.readHLCTimestampIfExact()
                                    ?: return@forEachCurrentIndexBatch true
                                if (scanRequest.shouldBeFiltered(tr, tableDirs, key.bytes, 0, keySize, createdVersion, scanRequest.toVersion, decryptValue, indexScan.index, filterRead)) {
                                    return@forEachCurrentIndexBatch true
                                }
                                if (continuation != null) {
                                    val getter = createIndexValuesGetter(
                                        tr = tr,
                                        tableDirs = tableDirs,
                                        keyBytes = key.bytes,
                                        toVersion = null,
                                        decryptValue = decryptValue,
                                    )
                                    val canonicalIndexValue = selectIndexKeyForScan(
                                        valuesGetter = getter,
                                        index = indexScan.index,
                                        direction = indexScan.direction,
                                        keyBytes = key.bytes,
                                        indexScanRange = indexScanRange,
                                        window = originalWindow,
                                    )
                                    val currentIndexValue = indexKeyBytes.copyOfRange(valueOffset, totalLen)
                                    if (canonicalIndexValue?.contentEquals(currentIndexValue) != true) {
                                        return@forEachCurrentIndexBatch true
                                    }
                                }
                                if (!seenKeys.add(key.bytes.asByteArrayKey(copy = true))) return@forEachCurrentIndexBatch true

                                val sortingKey = indexKeyBytes.copyOfRange(valueOffset, totalLen - versionSize)
                                if (processStoreValue(tr, key, createdVersion, sortingKey)) emitted++
                                emitted < scanRequest.limit
                            }
                        }

                        if (result.completed || emitted >= scanRequest.limit) break
                        nextEnd = result.lastKey ?: break
                    }
                }
            }
        }
    } else {
        require(tableDirs is HistoricTableDirectories)
        val histBase = tableDirs.historicIndexPrefix
        val basePrefix = encodeZeroFreeUsing01(indexReference)
        val baseEnd = Range.startsWith(packKey(histBase, basePrefix)).end
        val versionFloor = scanRequest.toVersion!!.toReversedVersionBytes()
        val toVersionBytes = versionFloor
        val selectedByKey = mutableMapOf<ByteArrayKey, Rec>()
        var descendingUpperBoundApplied = false
        val ranges = indexScanRange.ranges
        val singleAscendingRange = indexScan.direction == ASC && ranges.size == 1 && scanRequest.limit > 0u
        val singleEntryIndex = (singleAscendingRange || continuation != null) &&
            scanRequest.dataModel.requiredIndexReadSelection(indexScan.index) != null
        // The zero-free encoding preserves qualifier order. Within one ascending
        // range, the first admitted qualifier for a key is its canonical entry.
        val seenKeys = if (singleAscendingRange && singleEntryIndex) HashSet<ByteArrayKey>() else null
        var streamedCount = 0u

        // Choose the best entry per record in the original window. An entry after
        // the page cut cannot stand in for a better entry before it.
        val canSeekFromLastPage = continuation != null && singleEntryIndex
        val rangeBoundary = if (canSeekFromLastPage) startIndexKey
            else originalWindow?.orderKey?.bytes ?: startIndexKey.takeIf { continuation == null }
        val includeRangeBoundary = if (canSeekFromLastPage) keyScanRange.includeStart
            else originalWindow?.includeStart ?: keyScanRange.includeStart
        for (range in ranges) {
            if (indexScan.direction == DESC && rangeBoundary != null &&
                range.keyBeforeStart(rangeBoundary, 0, rangeBoundary.size)
            ) {
                continue
            }

            val startSeg = when (indexScan.direction) {
                ASC -> rangeBoundary?.let {
                    range.ascendingIndexStartKey(it, includeRangeBoundary)
                } ?: range.start
                DESC -> range.getAscendingStartKey(null, true)
            }

            val beginQualifier = encodeZeroFreeUsing01(concatArrays(indexReference, startSeg))
            val begin = packKey(histBase, beginQualifier, byteArrayOf(0), versionFloor)
            val end = if (indexScan.direction == DESC && rangeBoundary != null &&
                !descendingUpperBoundApplied &&
                !range.keyOutOfRange(rangeBoundary, 0, rangeBoundary.size)
            ) {
                descendingUpperBoundApplied = true
                val qualifier = encodeZeroFreeUsing01(concatArrays(indexReference, rangeBoundary))
                // Every revision of the boundary row starts with its qualifier and a zero separator.
                // Apply the revision cutoff when choosing a marker within that group.
                packKey(histBase, qualifier, byteArrayOf(if (includeRangeBoundary) 1 else 0))
            } else {
                when (val endExclusiveSeg = range.getDescendingStartKey()) {
                    null -> baseEnd
                    else -> {
                        if (endExclusiveSeg.isEmpty()) {
                            baseEnd
                        } else {
                            val endQualifier = encodeZeroFreeUsing01(concatArrays(indexReference, endExclusiveSeg))
                            packKey(histBase, endQualifier)
                        }
                    }
                }
            }

            val cmpLength = min(begin.size, end.size)
            val beginGteEnd = when (val cmp = begin.compareDefinedRange(end, 0, cmpLength)) {
                0 -> begin.size >= end.size
                else -> cmp > 0
            }
            if (beginGteEnd) continue

            var lastQualifierSource: ByteArray? = null
            var lastQualifierOffset = 0
            var lastQualifierLength = 0
            var nextBegin = begin
            while (true) {
                val result = transactionRunner.run { tr ->
                    tr.forEachInRangeBatch(Range(nextBegin, end), false, batchSize = batches.nextSize()) { kv ->
                        val k = kv.key
                        val versionOffset = k.size - toVersionBytes.size
                        val sepIndex = versionOffset - 1
                        if (sepIndex < histBase.size || k[sepIndex] != 0.toByte()) return@forEachInRangeBatch true
                        if (toVersionBytes.compareToRange(k, versionOffset) > 0) return@forEachInRangeBatch true
                        if (!kv.value.isHistoricIndexMarker()) return@forEachInRangeBatch true

                        val encQualifierOffset = histBase.size
                        val encQualifierLength = sepIndex - histBase.size
                        if (
                            lastQualifierSource != null &&
                            qualifierMatches(
                                lastQualifierSource!!,
                                lastQualifierOffset,
                                lastQualifierLength,
                                k,
                                encQualifierOffset,
                                encQualifierLength
                            )
                        ) return@forEachInRangeBatch true
                        lastQualifierSource = k
                        lastQualifierOffset = encQualifierOffset
                        lastQualifierLength = encQualifierLength
                        if (!isHistoricIndexVisible(kv.value)) return@forEachInRangeBatch true
                        val qualifier = decodeZeroFreeUsing01OrNull(k, encQualifierOffset, encQualifierLength) ?: return@forEachInRangeBatch true
                        if (qualifier.size <= indexReference.size) return@forEachInRangeBatch true
                        val valueSize = findIndexValueSize(
                            qualifier,
                            indexReference.size,
                            qualifier.size,
                            keySize,
                            indexPartCount
                        )
                        if (valueSize < 0) return@forEachInRangeBatch true

                        if (!indexScanRange.matchesPartials(qualifier, indexReference.size, valueSize, qualifier.size)) return@forEachInRangeBatch true
                        if (originalWindow?.accepts(
                            qualifier, indexScan.direction, indexReference.size, qualifier.size - indexReference.size,
                        ) == false) return@forEachInRangeBatch true

                        val keyOffset = qualifier.size - keySize
                        val keyBytes = qualifier.copyOfRange(keyOffset, qualifier.size)
                        val createdVersion = tr.readCreationVersion(tableDirs, keyBytes, scanRequest.toVersion)
                            ?: return@forEachInRangeBatch true
                        if (!hasHistoricAdditionalMatches(transactionRunner, tr, tableDirs, indexReference, keyBytes, indexScanRange.valueMatches, scanRequest.toVersion!!)) return@forEachInRangeBatch true
                        if (scanRequest.shouldBeFiltered(tr, tableDirs, keyBytes, 0, keySize, createdVersion, scanRequest.toVersion, decryptValue, indexScan.index)) {
                            return@forEachInRangeBatch true
                        }

                        val keyRef = keyBytes.asByteArrayKey()
                        val sort = qualifier.copyOfRange(indexReference.size, qualifier.size)
                        if (seenKeys != null) {
                            if (!seenKeys.add(keyRef)) return@forEachInRangeBatch true
                            if (startIndexKey != null) {
                                val comparison = sort compareTo startIndexKey
                                if (comparison < 0 || (comparison == 0 && !keyScanRange.includeStart)) {
                                    return@forEachInRangeBatch true
                                }
                            }
                            if (continuation?.key?.bytes?.contentEquals(keyBytes) == true) return@forEachInRangeBatch true
                            val key = scanRequest.dataModel.key(keyBytes)
                            val emittedRecord = transactionRunner.run { transaction ->
                                processStoreValue(transaction, key, createdVersion, sort)
                            }
                            if (emittedRecord) streamedCount++
                            return@forEachInRangeBatch streamedCount < scanRequest.limit
                        }

                        val rec = Rec(sort, keyBytes, createdVersion)
                        val prev = selectedByKey[keyRef]
                        if (
                            prev == null ||
                            when (indexScan.direction) {
                                ASC -> rec.sort compareTo prev.sort < 0
                                DESC -> rec.sort compareTo prev.sort > 0
                            }
                        ) {
                            selectedByKey[keyRef] = rec
                        }
                        true
                    }
                }

                if (result.completed || result.stoppedByCallback) break
                nextBegin = result.lastKey?.let { it + byteArrayOf(0) } ?: break
            }
        }
        if (seenKeys != null) return responseFetchType

        val results = selectedByKey.values.toMutableList()
        results.sortWith { a, b -> a.sort compareTo b.sort }

        var emitted = 0u
        when (indexScan.direction) {
            ASC -> {
                var idx = 0
                startIndexKey?.let { si ->
                    while (idx < results.size && results[idx].sort.compareTo(si) < 0) idx++
                    if (!keyScanRange.includeStart && idx < results.size && results[idx].sort.contentEquals(si)) idx++
                }
                while (idx < results.size && emitted < scanRequest.limit) {
                    val rec = results[idx++]
                    if (continuation?.key?.bytes?.contentEquals(rec.keyBytes) == true) continue
                    val key = scanRequest.dataModel.key(rec.keyBytes)
                    val emittedRecord = transactionRunner.run { tr ->
                        processStoreValue(tr, key, rec.created, rec.sort)
                    }
                    if (emittedRecord) emitted++
                }
            }
            DESC -> {
                var idx = results.lastIndex
                startIndexKey?.let { si ->
                    while (idx >= 0 && results[idx].sort.compareTo(si) > 0) idx--
                    if (!keyScanRange.includeStart && idx >= 0 && results[idx].sort.contentEquals(si)) idx--
                }
                while (idx >= 0 && emitted < scanRequest.limit) {
                    val rec = results[idx--]
                    if (continuation?.key?.bytes?.contentEquals(rec.keyBytes) == true) continue
                    val key = scanRequest.dataModel.key(rec.keyBytes)
                    val emittedRecord = transactionRunner.run { tr ->
                        processStoreValue(tr, key, rec.created, rec.sort)
                    }
                    if (emittedRecord) emitted++
                }
            }
        }
    }

    return responseFetchType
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
                    indexScanRange.ranges.any { range ->
                        range.matchesIndexValue(indexScanRange, indexValue, valueSize)
                    }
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

private fun ScanRange.matchesIndexValue(
    indexScanRange: IndexableScanRanges,
    indexValue: ByteArray,
    valueSize: Int,
    offset: Int = 0
): Boolean {
    val rangeLength = indexRangeLength(indexScanRange, this, valueSize)
    return !keyBeforeStart(indexValue, offset, rangeLength) && !keyOutOfRange(indexValue, offset, rangeLength)
}

private fun indexRangeLength(indexScanRange: IndexableScanRanges, range: ScanRange, valueSize: Int): Int =
    indexScanRange.rangeLength(range, valueSize)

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
    process: (KeyValue, FdbFuture<ByteArray?>?, PreparedFilterRead?) -> Boolean,
): RangeBatchResult {
    val creations = mutableMapOf<ByteArrayKey, FdbFuture<ByteArray?>>()
    val filters = mutableMapOf<ByteArrayKey, PreparedFilterRead>()
    var batch: List<KeyValue> = emptyList()
    var position = 0
    try {
        return forEachInRangeBatch(range, reverse, batchSize, prepareBatch = { rows ->
            batch = rows
            for (row in rows) {
                if (findIndexValueSize(row.key, valueOffset, row.key.size, keySize, indexPartCount) < 0) continue
                val key = row.key.copyOfRange(row.key.size - keySize, row.key.size)
                creations[row.key.asByteArrayKey()] = get(packKey(directories.keysPrefix, key))
            }
        }) { row ->
            if (position % 8 == 0 && filterQualifiers.isNotEmpty()) {
                filters.values.forEach { it.cancel() }
                filters.clear()
                for (index in position until minOf(position + 8, batch.size)) {
                    val candidate = batch[index]
                    if (findIndexValueSize(candidate.key, valueOffset, candidate.key.size, keySize, indexPartCount) < 0) continue
                    val key = candidate.key.copyOfRange(candidate.key.size - keySize, candidate.key.size)
                    filters[candidate.key.asByteArrayKey()] = PreparedFilterRead(this, directories, key, filterQualifiers)
                }
            }
            position++
            process(row, creations[row.key.asByteArrayKey()], filters[row.key.asByteArrayKey()])
        }
    } finally {
        try { filters.values.forEach { it.cancel() } } finally { creations.values.forEach { it.cancel() } }
    }
}
