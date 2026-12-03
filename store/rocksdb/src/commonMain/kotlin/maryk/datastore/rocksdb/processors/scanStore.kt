package maryk.datastore.rocksdb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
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
    processStoreValue: (Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType {
    var currentSize = 0u
    // A transaction's point read also tracks optimistic conflicts.
    val useCursorCreation = scanRequest.toVersion == null && dbAccessor === readAccessor
    fun readCreation(iterator: DBIterator, key: ByteArray) =
        if (useCursorCreation) iterator.value().readVersionBytesIfExact()
        else readCreationVersion(dbAccessor, columnFamilies, defaultReadOptions, key, scanRequest.toVersion)

    dbAccessor.getIterator(defaultReadOptions, columnFamilies.keys).use { iterator ->
        when (direction) {
            ASC -> {
                for (range in scanRange.ranges) {
                    val startKey = range.getAscendingStartKey(scanRange.startKey, scanRange.includeStart)

                    iterator.seek(startKey)

                    // Skip if value should not be included
                    if (iterator.isValid() && !range.startInclusive && range.start.contentEquals(iterator.key())) {
                        iterator.next()
                    }

                    while (iterator.isValid()) {
                        val keyBytes = iterator.key()
                        if (keyBytes.size != scanRange.keySize) {
                            iterator.next()
                            continue
                        }
                        if (range.keyOutOfRange(keyBytes)) {
                            break
                        }

                        if (scanRange.keyBeforeStart(keyBytes) || !scanRange.matchesPartials(keyBytes)) {
                            iterator.next()
                            continue
                        }

                        val creationVersion = readCreation(iterator, keyBytes) ?: run {
                            iterator.next()
                            continue
                        }

                        if (scanRequest.shouldBeFiltered(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, 0, keyBytes.size, creationVersion, scanRequest.toVersion, historicalReader = historicalReader)) {
                            iterator.next()
                            continue
                        }

                        if (processStoreValue(scanRequest.dataModel.key(keyBytes), creationVersion, null) && ++currentSize == scanRequest.limit) break

                        iterator.next()
                    }
                    if (currentSize == scanRequest.limit) break
                }
            }
            DESC -> {
                for (range in scanRange.ranges.reversed()) {
                    // Keep the cursor bound intact; the row check applies exclusivity even at the minimum key.
                    val lastKey = range.getDescendingStartKey(scanRange.startKey)

                    lastKey?.let { last ->
                        iterator.seekForPrev(last)
                    } ?: iterator.seekToLast()

                    // Skip if value should not be included
                    if (iterator.isValid() && !range.endInclusive && range.end?.contentEquals(iterator.key()) == true) {
                        iterator.prev()
                    }

                    while (iterator.isValid()) {
                        val keyBytes = iterator.key()
                        if (keyBytes.size != scanRange.keySize) {
                            iterator.prev()
                            continue
                        }
                        if (range.keyBeforeStart(keyBytes)) {
                            break
                        }

                        if (range.keyOutOfRange(keyBytes) || scanRange.keyAfterStart(keyBytes) || !scanRange.matchesPartials(keyBytes)) {
                            iterator.prev()
                            continue
                        }

                        val creationVersion = readCreation(iterator, keyBytes) ?: run {
                            iterator.prev()
                            continue
                        }

                        if (scanRequest.shouldBeFiltered(dbAccessor, columnFamilies, defaultReadOptions, keyBytes, 0, keyBytes.size, creationVersion, scanRequest.toVersion, historicalReader = historicalReader)) {
                            iterator.prev()
                            continue
                        }

                        if (processStoreValue(scanRequest.dataModel.key(keyBytes), creationVersion, null) && ++currentSize == scanRequest.limit) break

                        iterator.prev()
                    }
                    if (currentSize == scanRequest.limit) break
                }
            }
        }
    }

    return scanRange.tableScanFetchType(direction)
}
