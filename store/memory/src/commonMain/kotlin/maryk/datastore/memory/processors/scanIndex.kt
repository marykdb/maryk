package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.findByteIndexAndSizeByPartIndex
import maryk.core.processors.datastore.scanRange.IndexValueMatch
import maryk.core.processors.datastore.scanRange.IndexableScanRanges
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByIndexScan
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataStore
import maryk.datastore.memory.records.PersistentRecordList
import maryk.datastore.memory.records.index.AbstractIndexValues
import maryk.datastore.memory.records.index.IsIndexItem
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.primaryStartInEqualityIndex
import maryk.datastore.shared.accepts
import maryk.datastore.shared.canSeekOrderedSingleton
import maryk.datastore.shared.indexScanWindow
import maryk.datastore.shared.frozenIndexStart
import maryk.datastore.shared.requiredIndexReadSelection
import maryk.datastore.shared.ScanType.IndexScan
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

internal fun <DM : IsRootDataModel> scanIndex(
    dataStore: DataStore<DM>,
    scanRequest: IsScanRequest<DM, *>,
    recordFetcher: (IsRootDataModel, Key<*>) -> DataRecord<*>?,
    indexScan: IndexScan,
    keyScanRange: KeyScanRanges,
    continuation: ScanContinuation?,
    onIndexWindow: ((IndexScanWindow) -> Unit)?,
    scanCapture: ScanPageCapture? = null,
    processStoreValue: (DataRecord<DM>, ByteArray?) -> Boolean
): DataFetchType {
    val indexReference = indexScan.index.referenceStorageByteArray.bytes
    val index = dataStore.getOrCreateIndex(indexReference)

    var overallStartKey: ByteArray?
    var overallStopKey: ByteArray?
    var startKeyExclusive = false
    var currentSize = 0u
    val seenKeys = mutableSetOf<Bytes>()

    val indexScanRange = indexScan.index.createScanRange(scanRequest.where, keyScanRange)
    if (indexScanRange.ranges.isEmpty()) {
        return FetchByIndexScan(indexReference, indexScan.direction, null, null)
    }
    val toVersion = scanRequest.toVersion?.let(::HLC)
    val indexSelection by lazy { scanRequest.dataModel.requiredIndexReadSelection(indexScan.index) }

    fun canonicalIndexEntry(record: DataRecord<DM>, window: IndexScanWindow? = null): ByteArray? {
        val values = if (toVersion == null) record else {
            scanRequest.dataModel.recordToValueWithMeta(indexSelection, toVersion, record)?.values ?: return null
        }
        val candidates = indexScan.index.toStorageByteArraysForIndex(values, record.key.bytes)
            .filter { candidate ->
                if (window != null && !window.accepts(candidate, indexScan.direction)) return@filter false
                resolveIndexValueSize(candidate, keyScanRange.keySize, indexScan.index.indexPartCount)?.let { valueSize ->
                    indexScanRange.matchesPartials(candidate, length = valueSize) &&
                        indexScanRange.ranges.any { range -> range.matchesIndexValue(indexScanRange, candidate, valueSize) }
                } == true
            }
        return when (indexScan.direction) {
            ASC -> candidates.minWithOrNull { first, second -> first compareTo second }
            DESC -> candidates.maxWithOrNull { first, second -> first compareTo second }
        }
    }

    val indexValues = if (scanRequest.canSeekOrderedSingleton(indexScan, keyScanRange, continuation)) {
        val candidate = if (keyScanRange.isSingleKey()) {
            dataStore.getByKeyAtVersion(keyScanRange.ranges.single().start, null)
        } else {
            val unique = checkNotNull(keyScanRange.uniques).first()
            @Suppress("UNCHECKED_CAST")
            val value = unique.value as Comparable<Any>
            dataStore.getOrCreateUniqueIndex(unique.reference).resolveRecordForValue(value, null, false, dataStore)
        }
        val sortKey = candidate?.let { canonicalIndexEntry(it) }
        val position = sortKey?.let { sort -> index.indexValues.binarySearch { it.value compareTo sort } } ?: -1
        PersistentRecordList<IsIndexItem<DM, ByteArray>>().apply {
            index.indexValues.getOrNull(position)?.let { add(it) }
        }
    } else index.indexValues

    val frozenStart = scanRequest.frozenIndexStart
    val startKey = if (frozenStart != null) frozenStart.window?.orderKey?.bytes else continuation?.let {
        it.orderKey?.bytes ?: throw RequestException("Scan cursor has no index ordering boundary")
    } ?: scanRequest.primaryStartInEqualityIndex(indexScan, indexScanRange) ?: scanRequest.startKey?.let { startKey ->
        dataStore.getByKeyAtVersion(startKey.bytes, toVersion)?.let { canonicalIndexEntry(it) }
    }
    val originalWindow = indexScanWindow(continuation, scanRequest, startKey)
    if (originalWindow != null) onIndexWindow?.invoke(originalWindow)
    val excludedStartIndexValue = startKey.takeIf { !keyScanRange.includeStart }
    val excludedStartRecordKey = continuation?.key ?: scanRequest.startKey
        ?.takeIf { excludedStartIndexValue != null }
        ?.let { Bytes((it as Key<*>).bytes) }

    val includeSoftDeleted = !scanRequest.filterSoftDeleted

    fun isCanonicalCursorEntry(dataRecord: DataRecord<DM>, indexValue: ByteArray): Boolean =
        continuation == null || canonicalIndexEntry(dataRecord, continuation.originalWindow)?.contentEquals(indexValue) == true

    when (indexScan.direction) {
        ASC -> {
            // Appending the minimum byte is the first lexicographic bound
            // strictly above the cursor, including for variable-width entries.
            val ascendingBoundary = startKey?.let { if (keyScanRange.includeStart) it else it + 0.toByte() }
            overallStartKey = ascendingBoundary?.let {
                indexScanRange.ranges.first().getAscendingStartKey(it)
            } ?: indexScanRange.ranges.first().start
            overallStopKey = indexScanRange.ranges.last().getDescendingStartKey()

            for (indexRange in indexScanRange.ranges) {
                val indexStartKey = ascendingBoundary?.let {
                    indexRange.getAscendingStartKey(it)
                } ?: indexRange.start

                val startIndex = indexValues.binarySearch { it.value compareTo indexStartKey }.let { valueIndex ->
                    when {
                        valueIndex < 0 -> valueIndex * -1 - 1
                        else -> valueIndex
                    }
                }

                for (indexRecord in indexValues.iterateFrom(startIndex)) {
                    scanCapture?.visitIndexEntry()
                    val dataRecord = resolveIndexRecord(dataStore, indexRecord, toVersion, includeSoftDeleted) ?: continue
                    val valueSize = resolveIndexValueSize(indexRecord.value, keyScanRange.keySize, indexScan.index.indexPartCount) ?: continue
                    val rangeLength = indexRangeLength(indexScanRange, indexRange, valueSize)

                    if (indexRange.keyOutOfRange(indexRecord.value, length = rangeLength)) {
                        break
                    }

                    if (indexRange.keyBeforeStart(indexRecord.value, length = rangeLength)) {
                        continue
                    }

                    if (!indexScanRange.matchesPartials(indexRecord.value, length = valueSize)) {
                        continue
                    }

                    if (!hasAdditionalMatches(index, dataStore, dataRecord, indexScanRange.valueMatches, toVersion, includeSoftDeleted)) {
                        continue
                    }

                    if (
                        excludedStartRecordKey != null &&
                        dataRecord.key == excludedStartRecordKey &&
                        (continuation != null || indexRecord.value.contentEquals(excludedStartIndexValue))
                    ) {
                        continue
                    }

                    if (scanRequest.shouldBeFiltered(dataRecord, toVersion, recordFetcher, indexScan.index)) {
                        continue
                    }

                    if (!isCanonicalCursorEntry(dataRecord, indexRecord.value)) {
                        continue
                    }

                    if (!seenKeys.add(dataRecord.key)) {
                        continue
                    }

                    if (processStoreValue(dataRecord, indexRecord.value) && ++currentSize == scanRequest.limit) break
                }
                if (currentSize == scanRequest.limit) break
            }
        }
        DESC -> {
            overallStartKey = indexScanRange.ranges.last().getDescendingStartKey(startKey)
            startKeyExclusive = startKey != null && overallStartKey === startKey && !keyScanRange.includeStart
            overallStopKey = indexScanRange.ranges.first().getAscendingStartKey()

            for (indexRange in indexScanRange.ranges.reversed()) {
                // Seek to the cursor itself. A same-width predecessor can skip
                // longer entries before the cursor; the loop excludes the cursor row.
                val lastKey = indexRange.getDescendingStartKey(startKey)?.let {
                    if (indexRange.endInclusive && indexRange.end === it) null else it
                }

                val startIndex = lastKey?.let { endRange ->
                    if (endRange.isEmpty()) {
                        indexValues.lastIndex
                    } else {
                        indexValues.binarySearch { it.value compareTo endRange }.let { valueIndex ->
                            when {
                                valueIndex < 0 -> valueIndex * -1 - 2 // Start before the insertion point.
                                continuation != null && endRange === startKey -> valueIndex - 1
                                else -> valueIndex
                            }
                        }
                    }
                } ?: indexValues.lastIndex

                for (indexRecord in indexValues.iterateFrom(startIndex, reverse = true)) {
                    scanCapture?.visitIndexEntry()
                    val dataRecord = resolveIndexRecord(dataStore, indexRecord, toVersion, includeSoftDeleted) ?: continue
                    val valueSize = resolveIndexValueSize(indexRecord.value, keyScanRange.keySize, indexScan.index.indexPartCount) ?: continue

                    if (indexRange.keyBeforeStart(indexRecord.value, length = indexRangeLength(indexScanRange, indexRange, valueSize))) {
                        break
                    }

                    if (!indexScanRange.matchesPartials(indexRecord.value, length = valueSize)) {
                        continue
                    }

                    if (!hasAdditionalMatches(index, dataStore, dataRecord, indexScanRange.valueMatches, toVersion, includeSoftDeleted)) {
                        continue
                    }

                    if (
                        excludedStartRecordKey != null &&
                        dataRecord.key == excludedStartRecordKey &&
                        (continuation != null || indexRecord.value.contentEquals(excludedStartIndexValue))
                    ) {
                        continue
                    }

                    if (scanRequest.shouldBeFiltered(dataRecord, toVersion, recordFetcher, indexScan.index)) {
                        continue
                    }

                    if (!isCanonicalCursorEntry(dataRecord, indexRecord.value)) {
                        continue
                    }

                    if (!seenKeys.add(dataRecord.key)) {
                        continue
                    }

                    if (processStoreValue(dataRecord, indexRecord.value) && ++currentSize == scanRequest.limit) break
                }
                if (currentSize == scanRequest.limit) break
            }
        }
    }

    return FetchByIndexScan(
        index = indexScan.index.referenceStorageByteArray.bytes,
        direction = indexScan.direction,
        startKey = overallStartKey,
        stopKey = overallStopKey,
        startKeyExclusive = startKeyExclusive,
    ).withOpeningIndexWindow(originalWindow)
}

private fun <DM : IsRootDataModel> hasAdditionalMatches(
    index: AbstractIndexValues<DM, ByteArray>,
    dataStore: DataStore<DM>,
    dataRecord: DataRecord<DM>,
    matches: List<IndexValueMatch>,
    toVersion: HLC?,
    includeSoftDeleted: Boolean
) = matches.all { match ->
    if (match.partialMatch) {
        hasMatchingPrefixValue(index, dataStore, dataRecord, match.toMatch, toVersion, includeSoftDeleted)
    } else {
        val fullIndexValue = createIndexValue(match.toMatch, dataRecord.key.bytes)
        index.resolveRecordForValue(fullIndexValue, toVersion, includeSoftDeleted, dataStore) != null
    }
}

private fun <DM : IsRootDataModel> hasMatchingPrefixValue(
    index: AbstractIndexValues<DM, ByteArray>,
    dataStore: DataStore<DM>,
    dataRecord: DataRecord<DM>,
    prefix: ByteArray,
    toVersion: HLC?,
    includeSoftDeleted: Boolean
): Boolean {
    val startIndex = index.indexValues.binarySearch { it.value compareTo prefix }.let { valueIndex ->
        if (valueIndex < 0) valueIndex * -1 - 1 else valueIndex
    }

    for (indexValue in index.indexValues.iterateFrom(startIndex)) {
        if (!indexValue.value.matchesRangePart(0, prefix, length = prefix.size)) {
            return false
        }

        val recordAtVersion = resolveIndexRecord(dataStore, indexValue, toVersion, includeSoftDeleted)
        if (recordAtVersion == dataRecord) {
            return true
        }
    }

    return false
}

private fun createIndexValue(value: ByteArray, key: ByteArray): ByteArray {
    val valueLength = value.size
    return combineToByteArray(
        value,
        ByteArray(valueLength.calculateVarByteLength()).also { lengthBytes ->
            var index = 0
            valueLength.writeVarBytes { lengthBytes[index++] = it }
        },
        key
    )
}

private fun ScanRange.matchesIndexValue(indexScanRange: IndexableScanRanges, indexValue: ByteArray, valueSize: Int): Boolean {
    val rangeLength = indexRangeLength(indexScanRange, this, valueSize)
    return !keyBeforeStart(indexValue, length = rangeLength) && !keyOutOfRange(indexValue, length = rangeLength)
}

private fun indexRangeLength(indexScanRange: IndexableScanRanges, range: ScanRange, valueSize: Int): Int =
    indexScanRange.rangeLength(range, valueSize)

private fun resolveIndexValueSize(indexValue: ByteArray, keySize: Int, indexPartCount: Int): Int? {
    if (indexPartCount <= 0 || indexValue.size < keySize) return null

    return try {
        val (offset, size) = findByteIndexAndSizeByPartIndex(
            partIndex = indexPartCount - 1,
            indexable = indexValue,
            keySize = keySize,
            indexPartCount = indexPartCount
        )
        offset + size
    } catch (_: Exception) {
        null
    }
}
