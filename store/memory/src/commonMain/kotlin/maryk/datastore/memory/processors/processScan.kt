package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.resolveCursor
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataStore
import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.ScanType
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.ScanType.UpdateHistoryScan
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.matchesScanKey
import maryk.datastore.shared.planTableScan
import maryk.datastore.shared.orderToScanType

/** Walk with [scanRequest] on [dataStore] and do [processRecord] */
internal fun <DM : IsRootDataModel> processScan(
    scanRequest: IsScanRequest<DM, *>,
    dataStore: DataStore<DM>,
    recordFetcher: (IsRootDataModel, Key<*>) -> DataRecord<*>?,
    scanSetup: ((ScanType) -> Unit)? = null,
    allowTableScanOverride: Boolean = false,
    onIndexWindow: ((IndexScanWindow) -> Unit)? = null,
    scanCapture: ScanPageCapture? = null,
    pageBudget: ReadPageBudget? = null,
    processRecord: (DataRecord<DM>, ByteArray?) -> Boolean
): DataFetchType {
    val continuation = (scanRequest as? ScanRequest<*>)?.resolveCursor()
    val keyScanRange = scanRequest.dataModel.createScanRange(
        scanRequest.where,
        continuation?.key?.bytes ?: scanRequest.startKey?.bytes,
        continuation == null && scanRequest.includeStart,
    )

    scanRequest.checkToVersion(dataStore.keepAllVersions)

    if (keyScanRange.ranges.isEmpty()) {
        return FetchByTableScan(ASC, null, null)
    }
    val scanIndex = scanRequest.dataModel.orderToScanType(scanRequest.order, keyScanRange.equalPairs)
    if (!scanRequest.filterSoftDeleted && scanIndex is IndexScan) {
        throw RequestException("Scans including soft-deleted records require primary-key ordering; secondary-index ordering is not supported")
    }

    when {
        // If hard key match then quit with direct record
        scanIndex is TableScan && keyScanRange.isSingleKey() -> {
            val toVersion = scanRequest.toVersion?.let(::HLC)
            dataStore.getByKeyAtVersion(keyScanRange.ranges.first().start, toVersion)?.let {
                if (shouldProcessRecord(it, scanRequest, keyScanRange, recordFetcher, scanIndex.direction)) {
                    val _ = processRecord(it, null)
                }
            }
            return FetchByKey
        }
        else -> {
            // Process uniques as a fast path
            keyScanRange.uniques?.takeIf { scanIndex is TableScan && scanRequest.filterSoftDeleted && it.isNotEmpty() }?.let {
                // Only process the first unique since it has to match every found unique matcher
                // and if first is set it can go to direct key to match further
                val firstReference = it.first()

                val uniqueIndex = dataStore.getOrCreateUniqueIndex(firstReference.reference)
                @Suppress("UNCHECKED_CAST")
                val value = firstReference.value as Comparable<Any>

                val record = uniqueIndex.resolveRecordForValue(
                    value,
                    scanRequest.toVersion?.let(::HLC),
                    !scanRequest.filterSoftDeleted,
                    dataStore
                )

                record?.let {
                    if (shouldProcessRecord(record, scanRequest, keyScanRange, recordFetcher, scanIndex.direction)) {
                        val _ = processRecord(record, null)
                    }
                }
                return FetchByUniqueKey(firstReference.reference)
            }

            val processedScanIndex = if (scanIndex is TableScan) {
                scanRequest.planTableScan(scanIndex, keyScanRange, allowTableScanOverride || scanRequest.allowTableScan)
            } else scanIndex

            scanSetup?.invoke(processedScanIndex)

            return when (processedScanIndex) {
                is TableScan -> {
                    scanStore(
                        dataStore,
                        scanRequest,
                        recordFetcher,
                        processedScanIndex.direction,
                        keyScanRange,
                        scanCapture,
                        pageBudget,
                        processRecord
                    )
                }
                is IndexScan -> {
                    scanIndex(
                        dataStore,
                        scanRequest,
                        recordFetcher,
                        processedScanIndex,
                        keyScanRange,
                        continuation,
                        onIndexWindow,
                        scanCapture,
                        pageBudget,
                        processRecord
                    )
                }
                is UpdateHistoryScan -> throw IllegalStateException("UpdateHistoryScan is only supported by scanUpdates")
            }
        }
    }
}

internal fun <DM: IsRootDataModel> shouldProcessRecord(
    record: DataRecord<DM>,
    scanRequest: IsScanRequest<DM, *>,
    scanRange: KeyScanRanges,
    recordFetcher: (IsRootDataModel, Key<*>) -> DataRecord<*>?,
    direction: Direction = ASC,
): Boolean {
    val recordKey = record.key.bytes
    if (!scanRange.matchesScanKey(recordKey, direction)) {
        return false
    }

    return !scanRequest.shouldBeFiltered(record, scanRequest.toVersion?.let(::HLC), recordFetcher)
}
