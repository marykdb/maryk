package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.findByteIndexAndSizeByPartIndex
import maryk.core.processors.datastore.scanRange.IndexableScanRanges
import maryk.core.processors.datastore.scanRange.IndexValueMatch
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanContinuation
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.values.IsValuesGetter
import maryk.datastore.rocksdb.bytewisePrefixLimit
import maryk.datastore.rocksdb.withBoundedIterator
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.createIndexRangeEnd
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyWithPrefix
import maryk.datastore.shared.OrderedIndexLookup
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.admitsOrderedSingleton
import maryk.datastore.rocksdb.processors.helpers.historicIndexPrefixBound
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.accepts
import maryk.datastore.shared.indexScanWindow
import maryk.datastore.shared.frozenIndexStart
import maryk.datastore.shared.primaryStartInEqualityIndex
import maryk.datastore.shared.requiredIndexReadSelection
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.rethrowIfFatal
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareDefinedRange
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.exceptions.ParseException
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions

internal fun <DM : IsRootDataModel> RocksDBDataStore.scanIndex(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    scanRequest: IsScanRequest<DM, *>,
    indexScan: IndexScan,
    keyScanRange: KeyScanRanges,
    continuation: ScanContinuation?,
    includeSortingKey: Boolean,
    defaultReadOptions: ReadOptions,
    softDeleteCache: RequestKeySoftDeleteCache? = null,
    historicalReader: HistoricalTableReader? = null,
    onIndexWindow: ((IndexScanWindow) -> Unit)? = null,
    orderedLookup: OrderedIndexLookup<DM>? = null,
    predicateValue: IndexPredicateValue? = null,
    scanCapture: ScanPageCapture? = null,
    processStoreValue: (Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
    val indexReference = indexScan.index.referenceStorageByteArray.bytes
    val indexKeyPrefix = createIndexKeyPrefix(indexReference)
    val indexScanRange = indexScan.index.createScanRange(scanRequest.where, keyScanRange)
    if (indexScanRange.ranges.isEmpty()) {
        return FetchByIndexScan(indexReference, indexScan.direction, null, null)
    }

    val frozenStart = scanRequest.frozenIndexStart
    val startKey = if (frozenStart != null) frozenStart.window?.orderKey?.bytes else continuation?.let {
        it.orderKey?.bytes ?: throw RequestException("Scan cursor has no index ordering boundary")
    } ?: scanRequest.primaryStartInEqualityIndex(indexScan, indexScanRange) ?: scanRequest.startKey?.let { startKey ->
        DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions).use { startValuesGetter ->
            try {
                val toVersion = scanRequest.toVersion
                val model = scanRequest.dataModel
                val getter = if (toVersion != null && model.requiredIndexReadSelection(indexScan.index) == null) {
                    val historic = columnFamilies as HistoricTableColumnFamilies
                    val creationVersion = readCreationVersion(dbAccessor, historic, defaultReadOptions, startKey.bytes, toVersion)
                        ?: return@use null
                    dbAccessor.getIterator(defaultReadOptions, historic.historic.table).use { iterator ->
                        model.readTransactionIntoValuesWithMetaData(
                            iterator, this, creationVersion, historic, startKey, select = null, toVersion = toVersion,
                            cachedRead = { _, _, read -> read() },
                        )?.values
                    } ?: return@use null
                } else {
                    startValuesGetter.also { it.moveToKey(startKey.bytes, dbAccessor, toVersion) }
                }
                selectIndexKeyForScan(
                    valuesGetter = getter,
                    index = indexScan.index,
                    direction = indexScan.direction,
                    keyBytes = startKey.bytes,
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
                        dbAccessor = dbAccessor,
                        columnFamilies = columnFamilies as HistoricTableColumnFamilies,
                        readOptions = defaultReadOptions,
                        indexReference = indexReference,
                        indexPartCount = indexScan.index.indexPartCount,
                        key = startKey.bytes,
                        toVersion = toVersion,
                        direction = indexScan.direction,
                        includeSoftDeleted = !scanRequest.filterSoftDeleted
                    ) ?: throw StorageException("Cannot recover the index scan boundary at version $toVersion", error)
                } else findCurrentIndexEntryForKey(
                    dbAccessor = dbAccessor,
                    columnFamily = columnFamilies.index,
                    readOptions = defaultReadOptions,
                    indexReference = indexReference,
                    key = startKey.bytes,
                    direction = indexScan.direction
                )
            }
        }
    }

    val originalWindow = indexScanWindow(continuation, scanRequest, startKey)
    if (originalWindow != null) onIndexWindow?.invoke(originalWindow)

    val includeStart = keyScanRange.includeStart
    // The next lexicographic bound after a complete variable-width key is that key followed by zero.
    val ascendingStart = startKey?.takeIf { indexScan.direction == ASC }?.let {
        if (includeStart) it else it + 0.toByte()
    }
    val overallStartKey = when (indexScan.direction) {
        ASC -> ascendingStart?.let {
            indexScanRange.ranges.first().getAscendingStartKey(it)
        } ?: indexScanRange.ranges.first().start
        DESC -> indexScanRange.ranges.last().getDescendingStartKey(startKey)
    }
    val startKeyExclusive =
        indexScan.direction == DESC && !includeStart && startKey != null && overallStartKey === startKey
    val overallStopKey = when (indexScan.direction) {
        ASC -> indexScanRange.ranges.last().getDescendingStartKey()
        DESC -> indexScanRange.ranges.first().getAscendingStartKey()
    }

    val indexColumnHandle = if(scanRequest.toVersion == null) {
        columnFamilies.index
    } else {
        (columnFamilies as? HistoricTableColumnFamilies)?.historic?.index
            ?: throw StorageException("No historic table stored so toVersion in query cannot be processed")
    }

    val keySize = scanRequest.dataModel.Meta.keyByteSize
    val indexPartCount = indexScan.index.indexPartCount
    val valueOffset = indexKeyPrefix.size
    val versionSize = if(scanRequest.toVersion != null) VERSION_BYTE_SIZE else 0
    val indexReferenceUpperBound = createIndexRangeEnd(indexReference)
    var currentSize = 0u
    val seenKeys = mutableSetOf<ByteArrayKey>()

    if (orderedLookup != null && indexScanRange.valueMatches.isNullOrEmpty()) {
        val key = orderedLookup.key
        if (key != null && continuation?.key != key && scanRequest.limit > 0u) {
            val bytes = key.bytes
            val sortKey = DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions).use { values ->
                values.moveToKey(bytes, dbAccessor)
                selectIndexKeyForScan(values, indexScan.index, indexScan.direction, bytes, indexScanRange)
            }
            if (sortKey != null && continuation.admitsOrderedSingleton(key, sortKey, indexScan.direction) &&
                dbAccessor.get(indexColumnHandle, defaultReadOptions, createIndexKeyWithPrefix(indexKeyPrefix, sortKey)) != null
            ) {
                scanCapture?.visitIndexEntry()
                val created = readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, bytes, null)
                if (created != null && !scanRequest.shouldBeFiltered(
                        dbAccessor, columnFamilies, defaultReadOptions, bytes, 0, bytes.size,
                        created, null, indexScan.index, softDeleteCache = softDeleteCache,
                    )
                ) {
                    val _ = processStoreValue(key, created, sortKey.takeIf { includeSortingKey })
                }
            }
        }
        return FetchByIndexScan(indexReference, indexScan.direction, overallStartKey, overallStopKey, startKeyExclusive)
            .withOpeningIndexWindow(originalWindow)
    }

    val toVersion = scanRequest.toVersion
    if (toVersion != null) {
        val direction = indexScan.direction
        val continuationStart = startKey.takeIf { continuation != null }
        val excludedKey = continuation?.key?.bytes

        // Equal inclusive endpoints require the encoded index value to start with these bytes.
        // The range and residual checks below still enforce the complete predicate.
        val valuePrefix = indexScanRange.ranges.singleOrNull()?.takeIf {
            it.start.isNotEmpty() && it.startInclusive && it.endInclusive && it.start.contentEquals(it.end)
        }?.start
        val historicPrefix = valuePrefix?.let { indexKeyPrefix + it } ?: indexKeyPrefix
        val historicEnd = if (valuePrefix == null) indexReferenceUpperBound else bytewisePrefixLimit(historicPrefix)

        dbAccessor.getIterator(defaultReadOptions, indexColumnHandle).use { iterator ->
            val windowBound = originalWindow?.let {
                val boundary = indexKeyPrefix + it.orderKey.bytes
                // Forward seeks to an inclusive lower bound. Reverse seeks below an exclusive upper bound.
                val afterBoundary = if (direction == ASC) !it.includeStart else it.includeStart
                if (afterBoundary) boundary + 0.toByte() else boundary
            }
            when (direction) {
                ASC -> {
                    val start = if (windowBound != null && windowBound > historicPrefix) windowBound else historicPrefix
                    iterator.seek(historicIndexPrefixBound(start))
                }
                DESC -> {
                    val end = if (windowBound != null && (historicEnd == null || windowBound < historicEnd)) windowBound else historicEnd
                    if (end == null) {
                        iterator.seekToLast()
                    } else {
                        val bound = historicIndexPrefixBound(end)
                        iterator.seekForPrev(bound)
                        if (iterator.isValid() && iterator.key().contentEquals(bound)) iterator.prev()
                    }
                }
            }

            while (currentSize < scanRequest.limit && iterator.isValid()) {
                val indexRecord = iterator.key()
                if (!isKeyInIndexRange(indexRecord, historicPrefix, historicEnd)) break
                scanCapture?.visitIndexEntry()

                val qualifierSize = indexRecord.size - VERSION_BYTE_SIZE
                val valueSize = findIndexValueSize(indexRecord, valueOffset, qualifierSize, keySize, indexPartCount)
                if (valueSize < 0) {
                    iterator.advanceHistoricIndex(direction)
                    continue
                }

                val sortSize = qualifierSize - valueOffset
                if (
                    originalWindow?.accepts(indexRecord, direction, valueOffset, sortSize) == false ||
                    indexScanRange.ranges.none { range ->
                        range.matchesIndexValue(indexScanRange, indexRecord, valueSize, valueOffset)
                    } ||
                    !indexScanRange.matchesPartials(indexRecord, valueOffset, valueSize, qualifierSize)
                ) {
                    skipCurrentHistoricIndexQualifier(iterator, indexRecord, direction)
                    continue
                }

                val state = readHistoricIndexState(iterator, indexRecord, toVersion, direction)
                if (state == null || !isHistoricIndexVisible(state, !scanRequest.filterSoftDeleted)) continue

                val keyOffset = qualifierSize - keySize
                val keyBytes = createKeyBytes(indexRecord, keyOffset, keySize)
                // The first visible matching qualifier is the record's canonical position.
                // Remember positions before the cursor so later entries of the same record stay excluded.
                if (!seenKeys.add(ByteArrayKey(keyBytes))) continue
                if (continuationStart != null) {
                    val comparison = continuationStart.compareToRange(indexRecord, valueOffset, sortSize)
                    if (if (direction == ASC) comparison >= 0 else comparison <= 0) continue
                }
                if (excludedKey?.contentEquals(keyBytes) == true) continue

                if (!hasAdditionalMatches(
                        dbAccessor,
                        indexColumnHandle,
                        defaultReadOptions,
                        keySize,
                        indexPartCount,
                        indexKeyPrefix,
                        indexScanRange.valueMatches,
                        keyBytes,
                        0,
                        keySize,
                        toVersion,
                        !scanRequest.filterSoftDeleted
                    )
                ) continue

                val createdVersion = softDeleteCache?.getCreationVersion(keyBytes)
                    ?: readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, toVersion)
                    ?: continue
                if (scanRequest.shouldBeFiltered(
                        dbAccessor,
                        columnFamilies,
                        defaultReadOptions,
                        keyBytes,
                        0,
                        keySize,
                        createdVersion,
                        toVersion,
                        indexScan.index,
                        historicalReader = historicalReader,
                        softDeleteCache = softDeleteCache
                    )
                ) continue

                val sortingKey = if (includeSortingKey) indexRecord.copyOfRange(valueOffset, qualifierSize) else null
                if (processStoreValue(Key<DM>(keyBytes), createdVersion, sortingKey)) currentSize++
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

    dbAccessor.getIterator(defaultReadOptions, indexColumnHandle).use { iterator ->
        when (indexScan.direction) {
            ASC -> {
                for (indexRange in indexScanRange.ranges) {
                    val indexStartKey = ascendingStart?.let {
                        indexRange.getAscendingStartKey(it)
                    } ?: indexRange.start

                    iterator.seek(indexKeyPrefix + indexStartKey)

                    currentSize = checkAndProcess(
                        scanCapture,
                        dbAccessor,
                        columnFamilies,
                        defaultReadOptions,
                        iterator,
                        indexScan,
                        indexColumnHandle,
                        keySize,
                        indexKeyPrefix,
                        indexPartCount,
                        scanRequest,
                        indexScanRange,
                        versionSize,
                        valueOffset,
                        includeSortingKey,
                        continuation?.key?.bytes,
                        continuation != null,
                        originalWindow,
                        currentSize,
                        processStoreValue,
                        { indexRecord, valueSize ->
                            val rangeLength = indexRangeLength(indexScanRange, indexRange, valueSize)
                            !isKeyInIndexRange(indexRecord, indexKeyPrefix, indexReferenceUpperBound) ||
                            indexRange.keyOutOfRange(indexRecord, valueOffset, rangeLength)
                        },
                        createVersionChecker(scanRequest.toVersion, !scanRequest.filterSoftDeleted, iterator, indexScan.direction),
                        seenKeys,
                        historicalReader,
                        softDeleteCache,
                        predicateValue,
                        createGotoNext(scanRequest, iterator, iterator::next)
                    )
                    if (currentSize == scanRequest.limit) break
                }
            }
            DESC -> {
                for (indexRange in indexScanRange.ranges.reversed()) {
                    val indexStartKey = indexRange.getDescendingStartKey(startKey)?.let {
                        // If was not highered it was not possible so scan to lastIndex
                        if (indexRange.endInclusive && indexRange.end === it) null else it
                    }

                    if (indexStartKey == null || indexStartKey.isEmpty()) {
                        iterator.seek(indexReferenceUpperBound)
                        if (iterator.isValid()) {
                            iterator.prev()
                        } else {
                            iterator.seekToLast()
                        }
                    } else {
                        val seekKey = indexKeyPrefix + indexStartKey
                        iterator.seekForPrev(seekKey)
                        // A same-width predecessor can skip longer keys before the cursor.
                        if (
                            !includeStart && indexStartKey === startKey &&
                            iterator.isValid() && iterator.key().contentEquals(seekKey)
                        ) {
                            iterator.prev()
                        }
                    }

                    currentSize = checkAndProcess(
                        scanCapture,
                        dbAccessor,
                        columnFamilies,
                        defaultReadOptions,
                        iterator,
                        indexScan,
                        indexColumnHandle,
                        keySize,
                        indexKeyPrefix,
                        indexPartCount,
                        scanRequest,
                        indexScanRange,
                        versionSize,
                        valueOffset,
                        includeSortingKey,
                        continuation?.key?.bytes,
                        continuation != null,
                        originalWindow,
                        currentSize,
                        processStoreValue,
                        { indexRecord, valueSize ->
                            val rangeLength = indexRangeLength(indexScanRange, indexRange, valueSize)
                            !isKeyInIndexRange(indexRecord, indexKeyPrefix, indexReferenceUpperBound) ||
                            indexRange.keyBeforeStart(indexRecord, valueOffset, rangeLength)
                        },
                        createVersionChecker(scanRequest.toVersion, !scanRequest.filterSoftDeleted, iterator, indexScan.direction),
                        seenKeys,
                        historicalReader,
                        softDeleteCache,
                        predicateValue,
                        createGotoNext(scanRequest, iterator, iterator::prev)
                    )
                    if (currentSize == scanRequest.limit) break
                }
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

private fun selectIndexKeyForScan(
    valuesGetter: IsValuesGetter,
    index: maryk.core.properties.definitions.index.IsIndexable,
    direction: Direction,
    keyBytes: ByteArray,
    indexScanRange: IndexableScanRanges,
    originalWindow: IndexScanWindow? = null,
): ByteArray? {
    val allIndexValues = index.toStorageByteArraysForIndex(valuesGetter, keyBytes)
    return allIndexValues
        .filter { indexValue ->
            if (originalWindow?.accepts(indexValue, direction) == false) return@filter false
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

// The historical comparator groups complete qualifiers before ordering their versions.
private fun ByteArray.hasSameHistoricQualifier(first: ByteArray) =
    size == first.size && size >= VERSION_BYTE_SIZE &&
        matchesRangePart(0, first, length = size - VERSION_BYTE_SIZE)

private fun DBIterator.advanceHistoricIndex(direction: Direction) {
    when (direction) {
        ASC -> next()
        DESC -> prev()
    }
}

// Walking short chains avoids extra seeks for the common case of one or two revisions.
private const val HISTORIC_INDEX_LINEAR_STEPS = 8

private fun skipCurrentHistoricIndexQualifier(iterator: DBIterator, first: ByteArray, direction: Direction = ASC) {
    repeat(HISTORIC_INDEX_LINEAR_STEPS) {
        iterator.advanceHistoricIndex(direction)
        if (!iterator.isValid() || !iterator.key().hasSameHistoricQualifier(first)) return
    }
    seekPastHistoricIndexQualifier(iterator, first, direction)
}

private fun seekPastHistoricIndexQualifier(iterator: DBIterator, key: ByteArray, direction: Direction) {
    val qualifierSize = key.size - VERSION_BYTE_SIZE
    when (direction) {
        ASC -> {
            // Appending zero to the qualifier moves past all of its revisions.
            val after = key.copyOf(key.size + 1)
            after.fill(0, qualifierSize)
            iterator.seek(after)
        }
        DESC -> {
            val first = key.copyOf()
            first.fill(0, qualifierSize)
            iterator.seekForPrev(first)
            // An all-zero reversed revision is valid for ULong.MAX_VALUE.
            if (iterator.isValid() && iterator.key().contentEquals(first)) iterator.prev()
        }
    }
}

/** Seek to the newest eligible marker. On a miss, the iterator is past the qualifier. */
private fun seekHistoricIndexMarker(iterator: DBIterator, first: ByteArray, toVersion: ULong): ByteArray? {
    val target = first.copyOf()
    toVersion.toReversedVersionBytes().copyInto(target, first.size - VERSION_BYTE_SIZE)
    iterator.seek(target)
    while (iterator.isValid() && iterator.key().hasSameHistoricQualifier(first)) {
        val marker = iterator.value()
        if (marker.isHistoricIndexMarker()) return marker
        iterator.next()
    }
    return null
}

/** Consume exactly one qualifier and return its newest state at or before the requested version. */
private fun readHistoricIndexState(
    iterator: DBIterator,
    first: ByteArray,
    toVersion: ULong,
    direction: Direction = ASC,
): ByteArray? {
    val versionOffset = first.size - VERSION_BYTE_SIZE
    var key = first
    var state: ByteArray? = null
    repeat(HISTORIC_INDEX_LINEAR_STEPS) {
        // Forward sees the newest eligible marker first. Reverse keeps it as the last eligible marker.
        if ((direction == DESC || state == null) && key.readReversedVersionBytes(versionOffset) <= toVersion) {
            val marker = iterator.value()
            if (marker.isHistoricIndexMarker()) state = marker
        }
        iterator.advanceHistoricIndex(direction)
        if (!iterator.isValid()) return state
        key = iterator.key()
        if (!key.hasSameHistoricQualifier(first)) return state
    }

    // On a long chain, a forward scan may already have the newest marker. Reverse
    // must seek for it, since the markers seen so far were the oldest.
    val resolved = if (direction == ASC && state != null) state else seekHistoricIndexMarker(iterator, first, toVersion)
    if (resolved != null || direction == DESC) seekPastHistoricIndexQualifier(iterator, first, direction)
    return resolved
}

private fun findCurrentIndexEntryForKey(
    dbAccessor: DBAccessor,
    columnFamily: ColumnFamilyHandle,
    readOptions: ReadOptions,
    indexReference: ByteArray,
    key: ByteArray,
    direction: Direction
): ByteArray? {
    val indexKeyPrefix = createIndexKeyPrefix(indexReference)
    var matchedValueAndKey: ByteArray? = null

    dbAccessor.getIterator(readOptions, columnFamily).use { iterator ->
        iterator.seek(indexKeyPrefix)

        while (iterator.isValid()) {
            val indexRecord = iterator.key()
            if (!indexRecord.matchesRangePart(0, indexKeyPrefix, length = indexKeyPrefix.size)) {
                break
            }

            val keyOffset = indexRecord.size - key.size
            if (keyOffset >= indexKeyPrefix.size && indexRecord.matchesRangePart(keyOffset, key, length = key.size)) {
                matchedValueAndKey = indexRecord.copyOfRange(indexKeyPrefix.size, indexRecord.size)
                if (direction == ASC) {
                    break
                }
            }

            iterator.next()
        }
    }

    return matchedValueAndKey
}

private fun findHistoricIndexEntryForKey(
    dbAccessor: DBAccessor,
    columnFamilies: HistoricTableColumnFamilies,
    readOptions: ReadOptions,
    indexReference: ByteArray,
    indexPartCount: Int,
    key: ByteArray,
    toVersion: ULong,
    direction: Direction,
    includeSoftDeleted: Boolean
): ByteArray? {
    val indexKeyPrefix = createIndexKeyPrefix(indexReference)
    val indexReferenceUpperBound = createIndexRangeEnd(indexReference)
    var matchedValueAndKey: ByteArray? = null

    dbAccessor.getIterator(readOptions, columnFamilies.historic.index).use { iterator ->
        iterator.seek(historicIndexPrefixBound(indexKeyPrefix))

        while (iterator.isValid()) {
            val indexRecord = iterator.key()
            if (!isKeyInIndexRange(indexRecord, indexKeyPrefix, indexReferenceUpperBound)) {
                break
            }

            val qualifierSize = indexRecord.size - VERSION_BYTE_SIZE
            if (findIndexValueSize(indexRecord, indexKeyPrefix.size, qualifierSize, key.size, indexPartCount) < 0) {
                iterator.next()
                continue
            }

            val keyOffset = qualifierSize - key.size
            val resolvedVisibleState = readHistoricIndexState(iterator, indexRecord, toVersion)

            if (
                resolvedVisibleState != null &&
                isHistoricIndexVisible(resolvedVisibleState, includeSoftDeleted) &&
                indexRecord.matchesRangePart(keyOffset, key, length = key.size)
            ) {
                matchedValueAndKey = indexRecord.copyOfRange(indexKeyPrefix.size, qualifierSize)
                if (direction == ASC) {
                    break
                }
            }
        }
    }

    return matchedValueAndKey
}

/**
 * Create a version checker to see if record has to be skipped or not.
 */
fun createVersionChecker(
    toVersion: ULong?,
    includeSoftDeleted: Boolean,
    iterator: DBIterator,
    direction: Direction
): (ByteArray) -> Boolean =
    if (toVersion == null) {
        { true } // Version is always latest and thus valid, because is scanning on normal table
    } else {
        // Since index stores versions in reverse order, reverse the version here too
        val versionBytesToMatch = toVersion.toReversedVersionBytes()

        when (direction) {
            ASC -> {
                asc@{ indexKey ->
                    val indexKeyVersionOffset = indexKey.size - VERSION_BYTE_SIZE
                    if (indexKeyVersionOffset < 0) return@asc false
                    var validResult = false
                    // Skip all
                    while (iterator.isValid()) {
                        val newKey = iterator.key()
                        val newKeyVersionOffset = newKey.size - VERSION_BYTE_SIZE
                        if (newKeyVersionOffset < 0) {
                            iterator.next()
                            continue
                        }

                        if (!newKey.hasSameHistoricQualifier(indexKey)) {
                            iterator.prev() // Go back to last key, so it can be processed next
                            break // Key does not match anymore so break out
                        }

                        if (versionBytesToMatch.compareToRange(newKey, newKeyVersionOffset) > 0) {
                            // Continue to older version since key was too new for request
                            iterator.next()
                        } else {
                            val marker = iterator.value()
                            if (marker.isHistoricIndexMarker()) {
                                validResult = isHistoricIndexVisible(marker, includeSoftDeleted)
                                break
                            }
                            iterator.next()
                        }
                    }
                    // Return if a valid non deleted result was found
                    validResult
                }
            }
            DESC -> {
                desc@{ indexKey ->
                    val indexKeyVersionOffset = indexKey.size - VERSION_BYTE_SIZE
                    if (indexKeyVersionOffset < 0) return@desc false
                    var validResult = false

                    // This iterator starts at the first version so has to walk past all valid versions
                    while (iterator.isValid()) {
                        val newKey = iterator.key()
                        val newKeyVersionOffset = newKey.size - VERSION_BYTE_SIZE
                        if (newKeyVersionOffset < 0) {
                            iterator.prev()
                            continue
                        }
                        // Check if new key matches expected key and otherwise skips out
                        if (!newKey.hasSameHistoricQualifier(indexKey)) {
                            iterator.next() // Move back iterator so next call will start at right key
                            break
                        }

                        // Continue to newer versions until key is not of a valid version
                        if (versionBytesToMatch.compareToRange(newKey, newKeyVersionOffset) <= 0) {
                            val marker = iterator.value()
                            if (marker.isHistoricIndexMarker()) validResult = isHistoricIndexVisible(marker, includeSoftDeleted)
                            iterator.prev()
                        } else {
                            break
                        }
                    }
                    // Return if a valid non deleted result was found
                    validResult
                }
            }
        }
    }

/**
 * Create a handler to go to the next index record to read.
 * If it is a versioned read, skip all index records but with older versions
 * The order depends on what is defined in the [next] function
 */
private fun <DM : IsRootDataModel> createGotoNext(
    scanRequest: IsScanRequest<DM, *>,
    iterator: DBIterator,
    next: () -> Unit
): (ByteArray, Int, Int) -> Unit =
    if (scanRequest.toVersion == null) {
        { _, _, _ -> next() }
    } else {
        { key, _, _ ->
            if (iterator.isValid()) {
                next()
            }
            // Skip all same index/value/key since they are different versions of the same
            while (iterator.isValid() && iterator.key().hasSameHistoricQualifier(key)) {
                next()
            }
        }
    }

/** Walk through index and processes any valid keys and versions */
private fun <DM : IsRootDataModel> checkAndProcess(
    scanCapture: ScanPageCapture?,
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    iterator: DBIterator,
    indexScan: IndexScan,
    indexColumnHandle: ColumnFamilyHandle,
    keySize: Int,
    indexKeyPrefix: ByteArray,
    indexPartCount: Int,
    scanRequest: IsScanRequest<DM, *>,
    indexScanRange: IndexableScanRanges,
    versionSize: Int,
    valueOffset: Int,
    includeSortingKey: Boolean,
    excludedKey: ByteArray?,
    canonicalizeCursorEntries: Boolean,
    originalWindow: IndexScanWindow?,
    emitted: UInt,
    processStoreValue: (Key<DM>, ULong, ByteArray?) -> Boolean,
    isPastRange: (ByteArray, Int) -> Boolean,
    checkVersion: (ByteArray) -> Boolean,
    seenKeys: MutableSet<ByteArrayKey>,
    historicalReader: HistoricalTableReader?,
    softDeleteCache: RequestKeySoftDeleteCache?,
    predicateValue: IndexPredicateValue?,
    next: (ByteArray, Int, Int) -> Unit
): UInt {
    fun advance() {
        when (indexScan.direction) {
            ASC -> iterator.next()
            DESC -> iterator.prev()
        }
    }
    var currentSize = emitted
    while (iterator.isValid()) {
        val indexRecord = iterator.key()
        // Check the index namespace before decoding its layout. Adjacent indexes
        // can have different part counts and cannot be parsed with this index.
        if (!indexRecord.matchesRangePart(0, indexKeyPrefix, length = indexKeyPrefix.size)) break
        scanCapture?.visitIndexEntry()
        if (versionSize == 0) {
            val valueSize = findIndexValueSize(indexRecord, valueOffset, indexRecord.size, keySize, indexPartCount)
            if (valueSize < 0) {
                advance()
                continue
            }
            val keyOffset = indexRecord.size - keySize
            if (isPastRange(indexRecord, valueSize)) {
                break
            }

            if (
                indexScanRange.matchesPartials(indexRecord, valueOffset, valueSize, indexRecord.size) &&
                hasAdditionalMatches(
                    dbAccessor,
                    indexColumnHandle,
                    readOptions,
                    keySize,
                    indexPartCount,
                    indexKeyPrefix,
                    indexScanRange.valueMatches,
                    indexRecord,
                    keyOffset,
                    keySize,
                    null,
                    true
                ) &&
                checkVersion(indexRecord)
            ) {
                if (
                    !scanRequest.shouldBeFiltered(
                        dbAccessor,
                        columnFamilies,
                        readOptions,
                        indexRecord,
                        keyOffset,
                        keySize,
                        null,
                        null,
                        indexScan.index,
                        predicateValue = predicateValue,
                    )
                ) {
                    val keyBytes = createKeyBytes(indexRecord, keyOffset, keySize)
                    if (excludedKey?.contentEquals(keyBytes) == true) {
                        next(indexRecord, keyOffset, keySize)
                        continue
                    }
                    if (canonicalizeCursorEntries) {
                        val canonicalIndexValue = DBAccessorStoreValuesGetter(columnFamilies, readOptions).use { valuesGetter ->
                            valuesGetter.moveToKey(keyBytes, dbAccessor)
                            selectIndexKeyForScan(
                                valuesGetter = valuesGetter,
                                index = indexScan.index,
                                direction = indexScan.direction,
                                keyBytes = keyBytes,
                                indexScanRange = indexScanRange,
                                originalWindow = originalWindow,
                            )
                        }
                        val currentIndexValue = indexRecord.copyOfRange(valueOffset, indexRecord.size)
                        if (canonicalIndexValue?.contentEquals(currentIndexValue) != true) {
                            next(indexRecord, keyOffset, keySize)
                            continue
                        }
                    }
                    if (!seenKeys.add(ByteArrayKey(keyBytes))) {
                        next(indexRecord, keyOffset, keySize)
                        continue
                    }

                    val createdVersion = readCreationVersion(
                        dbAccessor,
                        columnFamilies,
                        readOptions,
                        keyBytes,
                        scanRequest.toVersion
                    ) ?: run {
                        next(indexRecord, keyOffset, keySize)
                        continue
                    }

                    val emittedRecord = processStoreValue(
                        Key<DM>(keyBytes),
                        createdVersion,
                        if (includeSortingKey) indexRecord.copyOfRange(valueOffset, indexRecord.size) else null
                    )
                    if (emittedRecord && ++currentSize == scanRequest.limit) break
                }
            }

            next(indexRecord, keyOffset, keySize)
            continue
        }

        val qualifierEnd = indexRecord.size - versionSize
        if (qualifierEnd <= valueOffset + keySize || indexRecord.size < versionSize) {
            advance()
            continue
        }
        val valueSize = findIndexValueSize(indexRecord, valueOffset, qualifierEnd, keySize, indexPartCount)
        if (valueSize < 0) {
            advance()
            continue
        }
        val keyOffset = qualifierEnd - keySize
        if (isPastRange(indexRecord, valueSize)) {
            break
        }

        if (
            indexScanRange.matchesPartials(indexRecord, valueOffset, valueSize, qualifierEnd) &&
            hasAdditionalMatches(
                dbAccessor,
                indexColumnHandle,
                readOptions,
                keySize,
                indexPartCount,
                indexKeyPrefix,
                indexScanRange.valueMatches,
                indexRecord,
                keyOffset,
                keySize,
                scanRequest.toVersion,
                !scanRequest.filterSoftDeleted
            ) &&
            checkVersion(indexRecord)
        ) {
            val keyBytes = createKeyBytes(indexRecord, keyOffset, keySize)
            if (excludedKey?.contentEquals(keyBytes) == true) {
                next(indexRecord, keyOffset, keySize)
                continue
            }
            if (!seenKeys.add(ByteArrayKey(keyBytes))) {
                next(indexRecord, keyOffset, keySize)
                continue
            }

            if (
                !scanRequest.shouldBeFiltered(
                    dbAccessor,
                    columnFamilies,
                    readOptions,
                    indexRecord,
                    keyOffset,
                    keySize,
                    null, // Since version is checked in checkVersion, created version does not need to be checked
                    null,
                    indexScan.index,
                    checkSoftDelete = false,
                    historicalReader = historicalReader,
                    softDeleteCache = softDeleteCache
                )
            ) {
                val emittedRecord = (softDeleteCache?.getCreationVersion(keyBytes)
                    ?: readCreationVersion(
                        dbAccessor,
                        columnFamilies,
                        readOptions,
                        keyBytes,
                        scanRequest.toVersion
                    ))?.let { createdVersion ->
                    processStoreValue(
                        Key<DM>(keyBytes),
                        createdVersion,
                        if (includeSortingKey) indexRecord.copyOfRange(valueOffset, qualifierEnd) else null
                    )
                }

                if (emittedRecord == true && ++currentSize == scanRequest.limit) break
            }
        }

        next(indexRecord, keyOffset, keySize)
    }
    return currentSize
}

private fun hasAdditionalMatches(
    dbAccessor: DBAccessor,
    indexColumnHandle: ColumnFamilyHandle,
    readOptions: ReadOptions,
    keySize: Int,
    indexPartCount: Int,
    indexKeyPrefix: ByteArray,
    matches: List<IndexValueMatch>,
    recordKeySource: ByteArray,
    recordKeyOffset: Int,
    recordKeyLength: Int,
    toVersion: ULong?,
    includeSoftDeleted: Boolean
) = matches.all { match ->
    if (match.partialMatch) {
        hasMatchingPrefixValue(
            dbAccessor,
            indexColumnHandle,
            readOptions,
            keySize,
            indexPartCount,
            indexKeyPrefix,
            match.toMatch,
            recordKeySource,
            recordKeyOffset,
            recordKeyLength,
            toVersion,
            includeSoftDeleted
        )
    } else {
        hasMatchingExactValue(
            dbAccessor,
            indexColumnHandle,
            readOptions,
            indexKeyPrefix,
            match.toMatch,
            recordKeySource,
            recordKeyOffset,
            recordKeyLength,
            toVersion,
            includeSoftDeleted
        )
    }
}

private fun hasMatchingExactValue(
    dbAccessor: DBAccessor,
    indexColumnHandle: ColumnFamilyHandle,
    readOptions: ReadOptions,
    indexKeyPrefix: ByteArray,
    value: ByteArray,
    recordKeySource: ByteArray,
    recordKeyOffset: Int,
    recordKeyLength: Int,
    toVersion: ULong?,
    includeSoftDeleted: Boolean
): Boolean {
    val fullIndexValue = createIndexKeyWithPrefix(indexKeyPrefix, createIndexValue(value, recordKeySource, recordKeyOffset, recordKeyLength))
    return if (toVersion == null) {
        dbAccessor.keyExists(indexColumnHandle, readOptions, fullIndexValue)
    } else {
        val versionBytes = toVersion.toReversedVersionBytes()
        dbAccessor.getIterator(readOptions, indexColumnHandle).use { iterator ->
            iterator.seek(fullIndexValue + versionBytes)
            while (iterator.isValid()) {
                val key = iterator.key()
                if (key.size < fullIndexValue.size) {
                    iterator.next()
                    continue
                }
                if (!key.matchesRangePart(0, fullIndexValue, length = fullIndexValue.size)) {
                    return false
                }

                val versionOffset = key.size - VERSION_BYTE_SIZE
                if (versionOffset != fullIndexValue.size) {
                    iterator.next()
                    continue
                }
                if (versionBytes.compareToRange(key, versionOffset) <= 0) {
                    val marker = iterator.value()
                    if (marker.isHistoricIndexMarker()) return isHistoricIndexVisible(marker, includeSoftDeleted)
                }
                iterator.next()
            }
        }
        false
    }
}

private fun hasMatchingPrefixValue(
    dbAccessor: DBAccessor,
    indexColumnHandle: ColumnFamilyHandle,
    readOptions: ReadOptions,
    keySize: Int,
    indexPartCount: Int,
    indexKeyPrefix: ByteArray,
    prefix: ByteArray,
    recordKeySource: ByteArray,
    recordKeyOffset: Int,
    recordKeyLength: Int,
    toVersion: ULong?,
    includeSoftDeleted: Boolean
): Boolean {
    val prefixWithReference = combineToByteArray(indexKeyPrefix, prefix)
    val prefixLimit = bytewisePrefixLimit(prefixWithReference)
    val lower = if (toVersion == null) prefixWithReference else historicIndexPrefixBound(prefixWithReference)
    val upper = if (toVersion == null) prefixLimit else prefixLimit?.let(::historicIndexPrefixBound)

    dbAccessor.withBoundedIterator(readOptions, indexColumnHandle, lower, upper) { iterator ->
        iterator.seek(lower)

        while (iterator.isValid()) {
            val indexRecord = iterator.key()
            if (indexRecord.size < prefixWithReference.size) {
                iterator.next()
                continue
            }
            if (prefixWithReference.compareDefinedRange(indexRecord, 0, prefixWithReference.size) > 0) {
                iterator.next()
                continue
            }
            if (!indexRecord.matchesRangePart(0, prefixWithReference, length = prefixWithReference.size)) {
                return false
            }

            val qualifierEnd = if (toVersion == null) indexRecord.size else indexRecord.size - VERSION_BYTE_SIZE
            if (findIndexValueSize(indexRecord, indexKeyPrefix.size, qualifierEnd, keySize, indexPartCount) < 0) {
                iterator.next()
                continue
            }
            val matchesKey = indexRecord.matchesRangePart(
                qualifierEnd - keySize, recordKeySource, recordKeyLength, recordKeyOffset, recordKeyLength
            )
            if (toVersion == null) {
                if (matchesKey) return true
                iterator.next()
            } else if (matchesKey) {
                val state = readHistoricIndexState(iterator, indexRecord, toVersion)
                if (state != null && isHistoricIndexVisible(state, includeSoftDeleted)) return true
            } else {
                skipCurrentHistoricIndexQualifier(iterator, indexRecord)
            }
        }

        return false
    }
}

private fun ByteArray.isHistoricIndexMarker() = isEmpty() || contentEquals(FALSE_ARRAY) || contentEquals(TRUE_ARRAY)

private fun isHistoricIndexVisible(value: ByteArray, includeSoftDeleted: Boolean) = when {
    value.isEmpty() -> true
    value.contentEquals(TRUE_ARRAY) -> includeSoftDeleted
    else -> false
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

private fun isKeyInIndexRange(
    key: ByteArray,
    indexKeyPrefix: ByteArray,
    indexReferenceUpperBound: ByteArray?
): Boolean {
    if (indexKeyPrefix.compareDefinedRange(key) > 0) {
        return false
    }

    return indexReferenceUpperBound?.compareDefinedRange(key)?.let { it > 0 } != false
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
        // Skip malformed index rows.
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

private fun createIndexValue(value: ByteArray, key: ByteArray): ByteArray {
    return createIndexValue(value, key, 0, key.size)
}

private fun createIndexValue(value: ByteArray, keySource: ByteArray, keyOffset: Int, keyLength: Int): ByteArray {
    val valueLength = value.size
    val valueLengthBytes = valueLength.calculateVarByteLength()
    return ByteArray(valueLength + valueLengthBytes + keyLength).also { output ->
        value.copyInto(output, 0)
        var index = valueLength
        valueLength.writeVarBytes { output[index++] = it }
        keySource.copyInto(output, index, keyOffset, keyOffset + keyLength)
    }
}

private class ByteArrayKey(
    private val bytes: ByteArray
) {
    override fun hashCode() = bytes.contentHashCode()

    override fun equals(other: Any?) = other is ByteArrayKey && bytes.contentEquals(other.bytes)
}

private fun createKeyBytes(
    source: ByteArray,
    keyOffset: Int,
    keyLength: Int
) = source.copyOfRange(keyOffset, keyOffset + keyLength)

/** Creates a Key out of a [indexRecord] by reading from [keyOffset] */
