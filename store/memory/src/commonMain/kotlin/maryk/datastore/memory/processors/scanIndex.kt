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
import maryk.core.processors.datastore.scanRange.rangesForScan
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
import maryk.datastore.shared.IndexScanPositions
import maryk.datastore.shared.ReadPageBudget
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
    pageBudget: ReadPageBudget? = null,
    processStoreValue: (DataRecord<DM>, ByteArray?) -> Boolean
): DataFetchType {
    val indexReference = indexScan.index.referenceStorageByteArray.bytes
    val index = dataStore.getOrCreateIndex(indexReference)

    var currentSize = 0u
    val seenKeys = IndexScanPositions<Bytes>(indexScan.direction, continuation?.orderKey)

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
                        indexScanRange.containsIndexValue(candidate, valueSize)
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

    val reverse = indexScan.direction == DESC
    // Appending the minimum byte gives the first lexicographic boundary
    // above an exact entry, including for variable-width components.
    val ascendingBoundary = startKey?.takeUnless { reverse }?.let { if (keyScanRange.includeStart) it else it + 0.toByte() }
    val overallStartKey = if (reverse) indexScanRange.ranges.last().getDescendingStartKey(startKey)
        else indexScanRange.ranges.first().getAscendingStartKey(ascendingBoundary)
    val overallStopKey = if (reverse) indexScanRange.ranges.first().getAscendingStartKey()
        else indexScanRange.ranges.last().getDescendingStartKey()
    val startKeyExclusive = reverse && startKey != null && overallStartKey === startKey && !keyScanRange.includeStart

    val ranges = indexScanRange.rangesForScan(indexScan.direction, startKey)
    for (range in ranges) {
        // Seek to a descending cursor itself. A fixed-width predecessor could
        // skip longer entries immediately before the cursor.
        val boundary = if (reverse) range.getDescendingStartKey(startKey)
            else range.getAscendingStartKey(ascendingBoundary)
        val startIndex = if (boundary == null || reverse && boundary.isEmpty()) indexValues.lastIndex else {
            val found = indexValues.binarySearch { it.value compareTo boundary }
            when {
                found < 0 -> -found - (if (reverse) 2 else 1)
                // Only an exact continuation was already consumed. A range cap
                // or an inclusive start may still identify a row to return.
                reverse && continuation != null && boundary === startKey -> found - 1
                else -> found
            }
        }

        var reachedNextRange = false
        for (indexRecord in indexValues.iterateFrom(startIndex, reverse)) {
            scanCapture?.visitIndexEntry()
            val value = indexRecord.value
            val valueSize = resolveIndexValueSize(value, keyScanRange.keySize, indexScan.index.indexPartCount) ?: continue
            val length = indexRangeLength(indexScanRange, range, valueSize)
            val past = if (reverse) range.keyBeforeStart(value, length = length) else range.keyOutOfRange(value, length = length)
            if (past) {
                ranges.skipTo(value)
                reachedNextRange = true
                break
            }
            if (reverse && range.keyOutOfRange(value, length = length) ||
                !reverse && range.keyBeforeStart(value, length = length)
            ) continue
            if (!indexScanRange.matchesPartials(value, length = valueSize)) continue

            val record = resolveIndexRecord(dataStore, indexRecord, toVersion, includeSoftDeleted) ?: continue
            if (record.key in seenKeys) continue
            if (!hasAdditionalMatches(index, dataStore, record, indexScanRange.valueMatches, toVersion, includeSoftDeleted)) continue
            if (excludedStartRecordKey != null && record.key == excludedStartRecordKey &&
                (continuation != null || value.contentEquals(excludedStartIndexValue))
            ) continue
            if (scanRequest.shouldBeFiltered(record, toVersion, recordFetcher, indexScan.index)) continue
            if (continuation != null && !seenKeys.matches(
                    record.key, value, 0, canonicalIndexEntry(record, continuation.originalWindow)
                )
            ) continue
            seenKeys.add(record.key)
            if (processStoreValue(record, value) && (++currentSize == scanRequest.limit || pageBudget?.isFull == true)) break
        }
        if (!reachedNextRange) break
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
