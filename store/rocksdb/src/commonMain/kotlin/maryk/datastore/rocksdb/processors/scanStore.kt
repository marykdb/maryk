package maryk.datastore.rocksdb.processors

import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.rangesForScan
import maryk.core.properties.types.Key
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.responses.DataFetchType
import maryk.datastore.shared.tableScanFetchType
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.rocksdb.ReadOptions

internal fun <DM : IsRootDataModel> RocksDBDataStore.scanStore(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    scanRequest: IsScanRequest<DM, *>,
    direction: Direction,
    scanRange: KeyScanRanges,
    defaultReadOptions: ReadOptions,
    historicalReader: HistoricalTableReader? = null,
    scanCapture: ScanPageCapture?,
    pageBudget: ReadPageBudget? = null,
    processStoreValue: (Key<DM>, ULong, ByteArray?) -> Boolean,
    filterOnRead: Boolean = false,
): DataFetchType {
    var currentSize = 0u
    fun pageFull() = currentSize >= scanRequest.limit || pageBudget?.isFull == true
    // A transaction's point read also tracks optimistic conflicts.
    val useCursorCreation = scanRequest.toVersion == null && dbAccessor === readAccessor
    val keyBytes = ByteArray(scanRange.keySize)
    val versionBytes = if (useCursorCreation) ByteArray(VERSION_BYTE_SIZE) else null
    fun readCreation(iterator: DBIterator) =
        if (versionBytes != null) versionBytes.readVersionBytesIfExact(iterator.readValue(versionBytes))
        else readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, scanRequest.toVersion)

    dbAccessor.getIterator(defaultReadOptions, columnFamilies.keys).use { iterator ->
        val ranges = scanRange.rangesForScan(direction, scanRange.startKey)
        when (direction) {
            ASC -> {
                for (range in ranges) {
                    val startKey = range.getAscendingStartKey(scanRange.startKey, scanRange.includeStart)

                    iterator.seek(startKey)

                    // Skip if value should not be included
                    if (iterator.isValid() && !range.startInclusive && iterator.readKey(keyBytes) == keyBytes.size && range.start.contentEquals(keyBytes)) {
                        iterator.next()
                    }

                    while (iterator.isValid()) {
                        if (iterator.readKey(keyBytes) != keyBytes.size) {
                            iterator.next()
                            continue
                        }
                        if (range.keyOutOfRange(keyBytes)) {
                            ranges.skipTo(keyBytes)
                            break
                        }

                        scanCapture?.visitRangeEntry()
                        if (scanRange.keyBeforeStart(keyBytes) || !scanRange.matchesPartials(keyBytes)) {
                            iterator.next()
                            continue
                        }

                        val creationVersion = readCreation(iterator) ?: run {
                            iterator.next()
                            continue
                        }

                        if (scanRequest.shouldBeFiltered(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, 0, keyBytes.size, creationVersion, scanRequest.toVersion, checkSoftDelete = !filterOnRead, historicalReader = historicalReader)) {
                            iterator.next()
                            continue
                        }

                        if (processStoreValue(scanRequest.dataModel.key(keyBytes), creationVersion, null)) currentSize++
                        if (pageFull()) break

                        iterator.next()
                    }
                    if (pageFull() || !iterator.isValid()) break
                }
            }
            DESC -> {
                for (range in ranges) {
                    // Keep the cursor bound intact; the row check applies exclusivity even at the minimum key.
                    val lastKey = range.getDescendingStartKey(scanRange.startKey)

                    lastKey?.let { last ->
                        iterator.seekForPrev(last)
                    } ?: iterator.seekToLast()

                    // Skip if value should not be included
                    val end = range.end
                    if (end != null && !range.endInclusive && iterator.isValid() &&
                        iterator.readKey(keyBytes) == keyBytes.size && end.contentEquals(keyBytes)
                    ) {
                        iterator.prev()
                    }

                    while (iterator.isValid()) {
                        if (iterator.readKey(keyBytes) != keyBytes.size) {
                            iterator.prev()
                            continue
                        }
                        if (range.keyBeforeStart(keyBytes)) {
                            ranges.skipTo(keyBytes)
                            break
                        }

                        scanCapture?.visitRangeEntry()
                        if (range.keyOutOfRange(keyBytes) || scanRange.keyAfterStart(keyBytes) || !scanRange.matchesPartials(keyBytes)) {
                            iterator.prev()
                            continue
                        }

                        val creationVersion = readCreation(iterator) ?: run {
                            iterator.prev()
                            continue
                        }

                        if (scanRequest.shouldBeFiltered(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, 0, keyBytes.size, creationVersion, scanRequest.toVersion, checkSoftDelete = !filterOnRead, historicalReader = historicalReader)) {
                            iterator.prev()
                            continue
                        }

                        if (processStoreValue(scanRequest.dataModel.key(keyBytes), creationVersion, null)) currentSize++
                        if (pageFull()) break

                        iterator.prev()
                    }
                    if (pageFull() || !iterator.isValid()) break
                }
            }
        }
    }

    return scanRange.tableScanFetchType(direction)
}
