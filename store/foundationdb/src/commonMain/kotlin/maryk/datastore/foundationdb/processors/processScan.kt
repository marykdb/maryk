package maryk.datastore.foundationdb.processors

import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.ScanPageCapture
import maryk.foundationdb.Transaction
import maryk.core.models.IsRootDataModel
import maryk.core.exceptions.RequestException
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.KeyScanRanges
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.types.Key
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.resolveCursor
import maryk.core.query.responses.DataFetchType
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBReadContext
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.getKeyByUniqueValue
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.TransactionRunner
import maryk.datastore.shared.OrderedIndexLookup
import maryk.datastore.shared.ScanType
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.canSeekOrderedSingleton
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.matchesScanKey
import maryk.datastore.shared.planTableScan
import maryk.datastore.shared.orderToScanType

internal fun <DM : IsRootDataModel> FoundationDBDataStore.processScan(
    scanRequest: IsScanRequest<DM, *>,
    tableDirs: IsTableDirectories,
    readContext: FoundationDBReadContext,
    scanSetup: ((ScanType) -> Unit)? = null,
    scanComplete: ((Transaction) -> Unit)? = null,
    onIndexWindow: ((IndexScanWindow?) -> Unit)? = null,
    scanCapture: ScanPageCapture? = null,
    pageBudget: ReadPageBudget? = null,
    processRecord: (Transaction, Key<DM>, ULong, ByteArray?) -> Boolean
): DataFetchType = runReadTransaction(readContext, getDataModelId(scanRequest.dataModel)) { transaction ->
    processScanInTransaction(scanRequest, tableDirs, readContext, transaction, scanSetup, onIndexWindow, scanCapture, pageBudget, processRecord).also {
        scanComplete?.invoke(transaction)
    }
}

private fun <DM : IsRootDataModel> FoundationDBDataStore.processScanInTransaction(
    scanRequest: IsScanRequest<DM, *>,
    tableDirs: IsTableDirectories,
    readContext: FoundationDBReadContext,
    transaction: Transaction,
    scanSetup: ((ScanType) -> Unit)?,
    onIndexWindow: ((IndexScanWindow?) -> Unit)?,
    scanCapture: ScanPageCapture? = null,
    pageBudget: ReadPageBudget? = null,
    processRecord: (Transaction, Key<DM>, ULong, ByteArray?) -> Boolean,
): DataFetchType {
    val dataModelId = getDataModelId(scanRequest.dataModel)
    val transactionRunner = object : TransactionRunner {
        override fun <T> run(block: (Transaction) -> T): T {
            // All ranges belong to one pinned snapshot. Reuse its transaction and
            // cached schema reads rather than repeating them for every geo cell.
            readContext.requireUsable()
            return block(transaction)
        }
    }
    val continuation = (scanRequest as? ScanRequest<*>)?.resolveCursor()
    val keyScanRange = scanRequest.dataModel.createScanRange(
        scanRequest.where,
        continuation?.key?.bytes ?: scanRequest.startKey?.bytes,
        continuation == null && scanRequest.includeStart,
    )

    scanRequest.checkToVersion(keepAllVersions)

    if (keyScanRange.ranges.isEmpty()) {
        return FetchByTableScan(ASC, null, null)
    }

    val scanIndex = scanRequest.dataModel.orderToScanType(scanRequest.order, keyScanRange.equalPairs)
    if (!scanRequest.filterSoftDeleted && scanIndex is ScanType.IndexScan) {
        throw RequestException("Secondary-index ordering cannot include soft-deleted records; use primary-key ordering")
    }

    // If hard key match then quit with direct record
    if (scanIndex is ScanType.TableScan && keyScanRange.isSingleKey()) {
        val key = scanRequest.dataModel.key(keyScanRange.ranges.first().start)
        transactionRunner.run { tr ->
            val createdVersion = tr.readCreationVersion(tableDirs, key.bytes, scanRequest.toVersion)
            if (createdVersion != null) {
                if (shouldProcessRecord(tr, tableDirs, key, createdVersion, scanRequest, keyScanRange, scanIndex.direction, valueDecryptor)) {
                    val _ = processRecord(tr, key, createdVersion, null)
                }
            }
        }
        return FetchByKey
    }

    var uniqueLookupMissed = false
    val exactKey = keyScanRange.isSingleKey()
    var orderedLookup = if (scanRequest.canSeekOrderedSingleton(scanIndex, keyScanRange, continuation)) {
        OrderedIndexLookup(keyScanRange.ranges.first().start.takeIf { exactKey }?.let { scanRequest.dataModel.key(it) })
    } else null
    val orderedUnique = orderedLookup != null && !exactKey
    // Fast path for unique lookups: resolve unique -> key directly (supports toVersion).
    keyScanRange.uniques?.takeIf { (scanIndex is ScanType.TableScan || orderedUnique) && scanRequest.filterSoftDeleted && it.isNotEmpty() }?.let { uniqueMatchers ->
        val firstMatcher = uniqueMatchers.first()
        @Suppress("UNCHECKED_CAST")
        val valueBytes = (firstMatcher.definition as IsComparableDefinition<Comparable<Any>, IsPropertyContext>)
            .toStorageBytes(firstMatcher.value as Comparable<Any>)
        val rawUniqueValue = ByteArray(1 + valueBytes.size).apply {
            this[0] = TypeIndicator.NoTypeIndicator.byte
            valueBytes.copyInto(this, 1)
        }
        val uniqueValues = mapUniqueValueByteCandidates(
            dataModelId,
            firstMatcher.reference,
            rawUniqueValue,
        )
        if (orderedUnique && uniqueValues.size != 1) {
            orderedLookup = null
            return@let
        }

        val foundOwner = transactionRunner.run { tr ->
            var found = false
            for (uniqueValue in uniqueValues) {
                val reference = ByteArray(firstMatcher.reference.size + uniqueValue.size).apply {
                    firstMatcher.reference.copyInto(this)
                    uniqueValue.copyInto(this, firstMatcher.reference.size)
                }

                var matched = false
                val hasOwner = tr.getKeyByUniqueValue(
                    tableDirs = tableDirs,
                    reference = reference,
                    keySize = scanRequest.dataModel.Meta.keyByteSize,
                    toVersion = scanRequest.toVersion
                ) { keyBytes, keyOffset, _, setAtVersion ->
                    var keyReadIndex = keyOffset
                    val key = scanRequest.dataModel.key {
                        keyBytes[keyReadIndex++]
                    }
                    if (orderedUnique) {
                        orderedLookup = OrderedIndexLookup(key)
                        return@getKeyByUniqueValue
                    }
                    if (shouldProcessRecord(tr, tableDirs, key, setAtVersion, scanRequest, keyScanRange, scanIndex.direction, valueDecryptor)) {
                        val createdVersion = tr.readCreationVersion(tableDirs, key.bytes, scanRequest.toVersion)
                        if (createdVersion != null) {
                            matched = true
                            val _ = processRecord(tr, key, createdVersion, null)
                        }
                    }
                }
                found = found || hasOwner
                if (matched) break
            }
            found
        }

        if (orderedUnique) return@let
        if (foundOwner || !scanRequest.allowTableScan) return FetchByUniqueKey(firstMatcher.reference)
        uniqueLookupMissed = true
    }

    // Keep the original primary-key order and range when checking a missing unique owner.
    val processedScanIndex = if (scanIndex is ScanType.TableScan && !uniqueLookupMissed) {
        scanRequest.planTableScan(scanIndex, keyScanRange)
    } else scanIndex

    scanSetup?.invoke(processedScanIndex)

    return when (processedScanIndex) {
        is ScanType.TableScan -> scanStore(
            transactionRunner = transactionRunner,
            tableDirs = tableDirs,
            scanRequest = scanRequest,
            direction = processedScanIndex.direction,
            scanRange = keyScanRange,
            decryptValue = valueDecryptor,
            scanCapture = scanCapture,
            pageBudget = pageBudget,
            processStoreValue = processRecord
        )
        is ScanType.IndexScan ->
            scanIndex(
                transactionRunner = transactionRunner,
                tableDirs = tableDirs,
                scanRequest = scanRequest,
                indexScan = processedScanIndex,
                keyScanRange = keyScanRange,
                continuation = continuation,
                decryptValue = valueDecryptor,
                onIndexWindow = onIndexWindow,
                orderedLookup = orderedLookup,
                scanCapture = scanCapture,
                pageBudget = pageBudget,
                processStoreValue = processRecord
            )
        is ScanType.UpdateHistoryScan -> throw IllegalStateException("UpdateHistoryScan is only supported by scanUpdates")
    }
}

internal fun <DM : IsRootDataModel> shouldProcessRecord(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<*>,
    createdVersion: ULong?,
    scanRequest: IsScanRequest<DM, *>,
    scanRange: KeyScanRanges,
    direction: Direction,
    decryptValue: DecryptValue? = null
): Boolean {
    if (createdVersion == null) return false
    val keyBytes = key.bytes
    if (!scanRange.matchesScanKey(keyBytes, direction)) {
        return false
    }
    return !scanRequest.shouldBeFiltered(
        transaction = tr,
        tableDirs = tableDirs,
        key = keyBytes,
        keyOffset = 0,
        keyLength = key.size,
        createdVersion = createdVersion,
        toVersion = scanRequest.toVersion,
        decryptValue = decryptValue
    )
}
