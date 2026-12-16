package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBReadContext
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.readTransactionRevision
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.AdaptiveRangeBatch
import maryk.datastore.foundationdb.processors.helpers.forEachInRangeBatch
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.Cache
import maryk.datastore.shared.UpdateHistoryErasureRevisionKey
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.datastore.shared.UpdateHistoryIndexRows
import maryk.datastore.shared.UpdateHistoryIndexEligibility
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Excluded
import maryk.datastore.shared.UpdateHistoryIndexEligibility.HardDelete as EligibleHardDelete
import maryk.datastore.shared.UpdateHistoryIndexEligibility.Record
import maryk.datastore.foundationdb.model.modelUpdateHistoryLifetimePrefix
import maryk.datastore.shared.usesReferencedHistoryFilter
import maryk.datastore.shared.UpdateHistoryPaging
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.shared.StoreAction
import maryk.foundationdb.Transaction
import maryk.lib.extensions.compare.nextByteInSameLength
import maryk.foundationdb.Range as FDBRange

internal typealias ScanUpdateHistoryStoreAction<DM> = StoreAction<DM, IsUpdateHistoryRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyScanUpdateHistoryStoreAction = ScanUpdateHistoryStoreAction<IsRootDataModel>
private val nextKeySuffix = byteArrayOf(0)

private class HistoryProofRow(
    val key: ByteArray,
    val hardDeleteMarker: Boolean,
    val eligibility: UpdateHistoryIndexEligibility,
    val lifetime: ByteArray?,
)

internal suspend fun <DM : IsRootDataModel> FoundationDBDataStore.processScanUpdateHistoryRequest(
    storeAction: ScanUpdateHistoryStoreAction<DM>,
    cache: Cache,
    readContext: FoundationDBReadContext,
) {
    val verification = storeAction.request as? VerifiedUpdateHistoryRequest<DM>
    val scanRequest = verification?.query ?: storeAction.request
    val paging = UpdateHistoryPaging(scanRequest, requiresIndexVerification = verification != null)
    val dbIndex = getDataModelId(scanRequest.dataModel)
    val tableDirs = getTableDirs(dbIndex) as? HistoricTableDirectories
        ?: throw updateHistoryNotAvailable()

    if (!canUseUpdateHistoryIndex(dbIndex) || tableDirs.updateHistoryPrefix == null) {
        throw updateHistoryNotAvailable()
    }

    val expectedSize = scanRequest.limit.coerceIn(4u, 256u).toInt()
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val historyMetadata = HistoryReadMetadataCache(tableDirs)
    val keySize = scanRequest.dataModel.Meta.keyByteSize
    val historyPrefix = tableDirs.updateHistoryPrefix
    fun <T> runScanTransaction(block: (Transaction) -> T): T =
        runReadTransaction(readContext, dbIndex) { tr ->
            block(tr)
        }

    // Audit with bounded fresh transactions before pinning a page read version.
    // FoundationDB cannot hold one read version for a long model-wide walk.
    var captureRevision: Bytes? = null
    fun requireCaptureRevision(tr: Transaction) {
        val revision = tr.readTransactionRevision(transactionRevisionKey, false)
        val expected = captureRevision
        if (expected != null && revision != expected) {
            throw StorageException("Datastore changed during update history verification; restart the scan")
        }
        captureRevision = revision
    }
    fun matchesHistoryFilter(tr: Transaction, key: ByteArray, version: ULong, creationVersion: ULong): Boolean =
        !scanRequest.shouldBeFiltered(
            transaction = tr,
            tableDirs = tableDirs,
            key = key,
            keyOffset = 0,
            keyLength = key.size,
            createdVersion = creationVersion,
            toVersion = version,
            decryptValue = valueDecryptor,
        )

    fun readIndex(capture: Boolean): UpdateHistoryIndexRows = { start, end, checkEligibility, visit ->
        var next = start?.let { packKey(historyPrefix, it) } ?: historyPrefix
        val limit = end?.let { packKey(historyPrefix, it) } ?: historyPrefix.nextByteInSameLength()
        val metadata = HistoryReadMetadataCache(tableDirs)
        val lifetimes = mutableMapOf<Key<DM>, ByteArray?>()
        val batchSize = if (checkEligibility == null) 256 else 32
        while (true) {
            val read: (Transaction) -> List<HistoryProofRow> = { tr ->
                if (capture) {
                    requireCaptureRevision(tr)
                    requireReferencedSchemas(tr, readContext, dbIndex)
                }
                tr.getRange(FDBRange(next, limit), batchSize).asList().awaitResult().map { row ->
                    val identity = row.key.copyOfRange(historyPrefix.size, row.key.size)
                    val hardDeleteMarker = row.value.singleOrNull() == 1.toByte()
                    var lifetime: ByteArray? = null
                    val eligibility = if (checkEligibility?.invoke(identity) == true) {
                        val version = identity.readReversedVersionBytes(0)
                        val key = scanRequest.dataModel.key(identity.copyOfRange(VERSION_BYTE_SIZE, identity.size))
                        val creation = metadata.creationVersion(tr, key, version)
                        when {
                            creation != null && matchesHistoryFilter(tr, key.bytes, version, creation) -> {
                                if (key !in lifetimes) {
                                    if (lifetimes.size == 8) lifetimes.clear()
                                    lifetimes[key] = tr.get(packKey(tableDirs.modelPrefix, modelUpdateHistoryLifetimePrefix, key.bytes)).awaitResult()
                                }
                                lifetime = lifetimes[key]
                                Record
                            }
                            creation != null -> Excluded
                            scanRequest.where == null && hardDeleteMarker -> EligibleHardDelete
                            else -> Excluded
                        }
                    } else Excluded
                    HistoryProofRow(identity, hardDeleteMarker, eligibility, lifetime)
                }
            }
            val rows = if (capture) runTransaction(dbIndex, read) else runScanTransaction(read)
            for (row in rows) visit(row.key, row.hardDeleteMarker, row.eligibility, row.lifetime)
            if (rows.size < batchSize) break
            next = packKey(historyPrefix, rows.last().key) + nextKeySuffix
        }
    }

    val erasureRevisionKey = packKey(tableDirs.modelPrefix, UpdateHistoryErasureRevisionKey.bytes)
    val replayRevisionKey = packKey(tableDirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes)
    val followsReferences = scanRequest.usesReferencedHistoryFilter()
    fun readPagingRevisions(tr: Transaction): HistoryPagingRevisions {
        val erasure = tr.get(erasureRevisionKey)
        val replay = tr.get(replayRevisionKey)
        val filter = if (followsReferences) tr.readTransactionRevision(transactionRevisionKey, false) else null
        return HistoryPagingRevisions(
            erasure = erasure.awaitResult()?.let(::Bytes),
            filter = filter,
            replay = replay.awaitResult()?.let(::Bytes),
        )
    }

    val needsVerification = paging.requiresIndexVerification && paging.continuation?.verificationId == null
    val capturedRevisions = when {
        needsVerification -> runTransaction(dbIndex) { tr ->
            requireCaptureRevision(tr)
            readPagingRevisions(tr)
        }
        paging.requiresIndexVerification -> runScanTransaction(::readPagingRevisions)
        else -> HistoryPagingRevisions(erasure = null, filter = null, replay = null)
    }
    val verified = if (paging.requiresIndexVerification) {
        updateHistoryScanIntegrity.prepare(
            dbIndex, scanRequest, paging,
            erasureRevision = capturedRevisions.erasure,
            filterRevision = capturedRevisions.filter,
            replayRevision = capturedRevisions.replay,
            readIndex = readIndex(capture = true),
        ) {
            val complete = checkUpdateHistoryIndex(dbIndex, repair = false, scope = it)
            runTransaction(dbIndex, ::requireCaptureRevision)
            complete
        }
    } else null
    var readFence: Bytes? = null
    val pageRevisions = if (needsVerification) {
        readContext.startDeferredSnapshotDeadline()
        runScanTransaction(::readPagingRevisions)
    } else capturedRevisions
    val historyStart = paging.continuation?.let {
        packKey(historyPrefix, it.version.toReversedVersionBytes(), it.key.bytes) + nextKeySuffix
    } ?: paging.toVersion?.let { packKey(historyPrefix, it.toReversedVersionBytes()) } ?: historyPrefix
    val historyEnd = if (scanRequest.fromVersion == 0uL) {
        historyPrefix.nextByteInSameLength()
    } else {
        packKey(historyPrefix, scanRequest.fromVersion.toReversedVersionBytes().nextByteInSameLength())
    }
    var nextStart = historyStart
    val batches = AdaptiveRangeBatch(paging.scanLimit)
    while (updates.size.toUInt() < paging.scanLimit) {
        val batchSize = batches.nextSize()
        val result = runScanTransaction { tr ->
            if (verified == null && readFence == null) {
                (val erasure, val filter, val replay) = readPagingRevisions(tr)
                readFence = paging.readFence(erasureRevision = erasure, filterRevision = filter, replayRevision = replay)
            }
            tr.forEachInRangeBatch(
                FDBRange(nextStart, historyEnd), false, batchSize, prepareBatch = { onHistoryBatch?.invoke(it.size) },
            ) { historyEntry ->
                if (updates.size.toUInt() >= paging.scanLimit) return@forEachInRangeBatch false
                if (historyEntry.key.size != historyPrefix.size + VERSION_BYTE_SIZE + keySize) return@forEachInRangeBatch true
                val version = historyEntry.key.readReversedVersionBytes(historyPrefix.size)
                if (version < scanRequest.fromVersion) return@forEachInRangeBatch false

                val keyOffset = historyPrefix.size + VERSION_BYTE_SIZE
                var keyReadIndex = keyOffset
                val key = scanRequest.dataModel.key {
                    historyEntry.key[keyReadIndex++]
                }
                if (!paging.accepts(version, key)) return@forEachInRangeBatch true
                val creationVersion = historyMetadata.creationVersion(tr, key, version)
                val isHardDelete = creationVersion == null && historyEntry.value.singleOrNull() == 1.toByte()
                // Deletion is an event of the old record even after this key is reused.
                if (isHardDelete) {
                    if (scanRequest.where == null) {
                        if (tr.readCreationVersion(tableDirs, key.bytes, ULong.MAX_VALUE) == null) {
                            requireAbsentRecord(tr, tableDirs, key.bytes)
                        }
                        updates += RemovalUpdate(key = key, version = version, reason = HardDelete)
                    }
                    return@forEachInRangeBatch updates.size.toUInt() < paging.scanLimit
                }
                if (creationVersion == null) return@forEachInRangeBatch true

                if (!matchesHistoryFilter(tr, key.bytes, version, creationVersion)) return@forEachInRangeBatch true

                val cacheReader = { reference: IsPropertyReferenceForCache<*, *>, readVersion: ULong, valueReader: () -> Any? ->
                    cache.readValue(dbIndex, key, reference, readVersion, valueReader)
                }

                fun addCreation(creationEventVersion: ULong) {
                    scanRequest.dataModel.readTransactionIntoValuesWithMetaData(
                        tr = tr,
                        creationVersion = creationVersion,
                        tableDirs = tableDirs,
                        key = key,
                        select = scanRequest.select,
                        toVersion = creationEventVersion,
                        cachedRead = cacheReader,
                        decryptValue = valueDecryptor,
                        readBudget = readContext.readBudget,
                    )?.let { valuesWithMeta ->
                        updates += AdditionUpdate(
                            key = key,
                            version = creationEventVersion,
                            firstVersion = valuesWithMeta.firstVersion,
                            insertionIndex = updates.size,
                            isDeleted = valuesWithMeta.isDeleted,
                            values = valuesWithMeta.values
                        )
                    }
                }
                if (creationVersion == version) {
                    addCreation(version)
                    return@forEachInRangeBatch updates.size.toUInt() < paging.scanLimit
                }

                var hasRetainedVersion = false
                val objectChange = scanRequest.dataModel.readTransactionIntoObjectChanges(
                    tr = tr,
                    creationVersion = creationVersion,
                    tableDirs = tableDirs,
                    key = key,
                    select = scanRequest.select,
                    fromVersion = version,
                    toVersion = version,
                    maxVersions = 1u,
                    sortingKey = null,
                    cachedRead = cacheReader,
                    decryptValue = valueDecryptor,
                    readBudget = readContext.readBudget,
                    onRetainedVersion = { if (it == version) hasRetainedVersion = true },
                )
                val updatedObjectChange = addSoftDeleteChangeIfMissing(
                    tr = tr,
                    tableDirs = tableDirs,
                    key = key,
                    fromVersion = version,
                    objectChange = objectChange,
                    toVersion = version,
                    maxVersions = 1u,
                    currentStateCache = historyMetadata,
                )
                if (updatedObjectChange == null && scanRequest.select == null && !hasRetainedVersion && historyEntry.value.isEmpty()) {
                    throw StorageException("Indexed update-history revision $version for $key is missing from primary history")
                }
                updatedObjectChange?.changes?.forEach { versionedChange ->
                    val changes = versionedChange.changes
                    if (changes.contains(ObjectCreate)) {
                        addCreation(versionedChange.version)
                    } else {
                        updates += ChangeUpdate(
                            key = key,
                            version = versionedChange.version,
                            index = updates.size,
                            changes = changes
                        )
                    }
                }
                updates.size.toUInt() < paging.scanLimit
            }
        }

        if (result.completed || result.stoppedByCallback || updates.size.toUInt() >= paging.scanLimit) break
        nextStart = result.lastKey?.let { it + nextKeySuffix } ?: break
    }

    storeAction.response.complete(
        if (verified == null) paging.fencedResponse(updates, checkNotNull(readFence))
        else updateHistoryScanIntegrity.completePage(
            scanRequest, paging, verified, updates,
            erasureRevision = pageRevisions.erasure,
            filterRevision = pageRevisions.filter,
            replayRevision = pageRevisions.replay,
            readIndex = readIndex(capture = false),
        )
    )
}

private class HistoryPagingRevisions(val erasure: Bytes?, val filter: Bytes?, val replay: Bytes?)

private fun updateHistoryNotAvailable() =
    RequestException("Update history queries require keepAllVersions and a ready update history index")
