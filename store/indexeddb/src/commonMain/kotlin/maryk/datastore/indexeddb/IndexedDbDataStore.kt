package maryk.datastore.indexeddb

import maryk.core.extensions.bytes.toVarBytes
import maryk.datastore.indexeddb.processors.readInvertedVersion
import maryk.datastore.indexeddb.processors.checkSnapshotRevision
import maryk.datastore.indexeddb.processors.createHistoricSnapshotRowKey
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.unserializableChangeLogMarker
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.decodeStoredVersionedChange
import maryk.datastore.shared.ReadPageBudget
import maryk.datastore.shared.asTransactionRequest
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.hasSameHistoryBackupValues
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.ValuesWithMetaData
import maryk.datastore.indexeddb.processors.createHistoricCleanupRowKey
import maryk.datastore.indexeddb.processors.isHistoricIndexMarker
import maryk.datastore.indexeddb.processors.matchesIndexEntry
import maryk.datastore.indexeddb.processors.readHistoricRecordDecrypted
import maryk.datastore.indexeddb.processors.requiredIndexReadSelection
import maryk.datastore.indexeddb.processors.resolveIndexValueSize
import maryk.datastore.indexeddb.processors.isUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.isUnserializableChangeLogMarker
import maryk.datastore.indexeddb.processors.isHardDeleteTombstone
import maryk.datastore.indexeddb.processors.createHardDeleteHistoryRowKey
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.indexeddb.processors.prepareIncrementingMapWatermarks
import maryk.datastore.shared.IncrementingMapMaximum
import maryk.datastore.shared.decodeIncrementingMapMaximum
import maryk.datastore.shared.forEachHistoryAllocation
import maryk.core.properties.types.Key
import maryk.datastore.shared.HistoryAllocationCollector
import maryk.datastore.shared.HistoryAllocationsRequest
import maryk.datastore.shared.HistoryAllocationsResponse
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.HistoryBackupSnapshotSource
import maryk.datastore.shared.HistoryBackupSnapshots
import maryk.datastore.shared.HistoryBackupCoverageRequest
import maryk.datastore.shared.HistoryBackupCoverageResponse
import maryk.datastore.shared.HistoryBackupAllocations
import maryk.datastore.shared.ALLOCATION_COVERAGE_VERSION
import maryk.datastore.shared.allocationVersionBytes
import maryk.datastore.shared.allocationHistoryUpperBound
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.shared.requireAllocationHistoryCoverage
import maryk.datastore.shared.StateBackupAllocationCollector
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.datastore.indexeddb.processors.keyPrefixUpperBound

import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreCreationContext
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
import maryk.datastore.shared.checkRestoreCreationVersion
import maryk.datastore.shared.VerifyRestoreTargetAbsenceRequest
import maryk.datastore.shared.VerifyRestoreTargetAbsenceResponse
import maryk.datastore.shared.applyRestoreVersion
import maryk.datastore.indexeddb.processors.createUniqueRowKey
import maryk.datastore.indexeddb.processors.addHistoricUniqueRows
import maryk.datastore.indexeddb.processors.IndexedDbUniqueRow
import maryk.datastore.indexeddb.processors.put
import maryk.core.query.responses.updates.ProcessResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.TypeException
import maryk.core.exceptions.StorageException
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.VersionUpdateHandler
import maryk.core.models.migration.requireCurrentIndexFormats
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.requests.ScanChangesRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.GetUpdateHistoryRequest
import maryk.core.query.requests.ScanUpdateHistoryRequest
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.add
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.indexeddb.processors.AddStoreAction
import maryk.datastore.indexeddb.processors.ChangeStoreAction
import maryk.datastore.indexeddb.processors.CurrentStateStoragePlan
import maryk.datastore.indexeddb.processors.DeleteStoreAction
import maryk.datastore.indexeddb.processors.GetChangesStoreAction
import maryk.datastore.indexeddb.processors.GetStoreAction
import maryk.datastore.indexeddb.processors.GetUpdatesStoreAction
import maryk.datastore.indexeddb.processors.IndexedDbHistoryReadRevisions
import maryk.datastore.indexeddb.processors.ProcessUpdateResponseStoreAction
import maryk.datastore.indexeddb.processors.ScanChangesStoreAction
import maryk.datastore.indexeddb.processors.ScanStoreAction
import maryk.datastore.indexeddb.processors.ScanUpdateHistoryStoreAction
import maryk.datastore.indexeddb.processors.ScanUpdatesStoreAction
import maryk.datastore.indexeddb.processors.addHistoricIndexRows
import maryk.datastore.indexeddb.processors.createIndexKeyPrefix
import maryk.datastore.indexeddb.processors.createStoragePlan
import maryk.datastore.indexeddb.processors.decodeCurrentSnapshotRecord
import maryk.datastore.indexeddb.processors.readRecordDecrypted
import maryk.datastore.indexeddb.processors.decodeHistoricSnapshot
import maryk.datastore.indexeddb.processors.decodeHistoricRecord
import maryk.datastore.indexeddb.processors.processAddRequest
import maryk.datastore.indexeddb.processors.processChangeRequest
import maryk.datastore.indexeddb.processors.processDeleteRequest
import maryk.datastore.indexeddb.processors.processGetChangesRequest
import maryk.datastore.indexeddb.processors.DecodedIndexedDbSnapshot
import maryk.datastore.indexeddb.processors.PREPARED_SNAPSHOT_MIN_BYTES
import maryk.datastore.indexeddb.processors.prepareNarrowSnapshot
import maryk.datastore.indexeddb.processors.isNarrowSnapshotSelection
import maryk.datastore.indexeddb.processors.requiredReadSelection
import maryk.datastore.indexeddb.processors.processGetRequest
import maryk.datastore.indexeddb.processors.processGetUpdatesRequest
import maryk.datastore.indexeddb.processors.processScanChangesRequest
import maryk.datastore.indexeddb.processors.processScanRequest
import maryk.datastore.indexeddb.processors.processScanUpdateHistoryRequest
import maryk.datastore.indexeddb.processors.processScanUpdatesRequest
import maryk.datastore.indexeddb.processors.processUpdateResponse
import maryk.datastore.indexeddb.processors.readTombstoneVersion
import maryk.datastore.indexeddb.processors.readHistoricSnapshotBytes
import maryk.datastore.indexeddb.processors.readTrailingVersion
import maryk.datastore.indexeddb.processors.readTrailingInvertedVersion
import maryk.datastore.indexeddb.processors.toBigEndianBytes
import kotlinx.coroutines.CompletableDeferred
import kotlin.uuid.Uuid
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.applyTransactionMembers
import maryk.datastore.shared.asAtomicResponse
import maryk.datastore.shared.asTransactionResponse
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse
import maryk.datastore.shared.TransactionAbort
import maryk.datastore.shared.AtomicAbort
import maryk.datastore.shared.MAX_ATOMIC_WORK_BYTES
import maryk.datastore.shared.MAX_ATOMIC_SCAN_ROWS
import kotlinx.coroutines.yield
import maryk.datastore.shared.ReceiptStorageStatistics
import maryk.datastore.shared.ReceiptStorageStatisticsSource
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.shared.AtomicMutationContext
import maryk.datastore.shared.currentAtomicContext
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.DISPATCHER
import maryk.datastore.shared.RequestExecutionKind
import maryk.datastore.shared.SecondaryIndexCheck
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryScanIntegrity
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.indexeddb.processors.updateHistoryErasureRevisionKey
import maryk.datastore.indexeddb.processors.updateHistoryReplayRevisionKey
import maryk.datastore.shared.UpdateHistoryVerificationScope
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.encryption.FieldEncryptionProvider
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requestExecutionKind
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.TRANSACTION_RECEIPT_STORE_ID_KEY
import maryk.datastore.shared.transactionReceiptOriginKey
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.updates.Update
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.extensions.compare.nextByteInSameLength

internal var hardDeleteTombstoneMigrationBeforeWrite: (suspend (UInt, ByteArray, ULong) -> Unit)? = null
internal var replicationTombstoneCompactionAfterScan: (suspend (UInt) -> Unit)? = null
private val restoreMetadataKeys = listOf(SchemaRevisionMetadataKey, CommitJournalFloorMetadataKey, CommitClockMetadataKey)

class IndexedDbDataStore private constructor(
    byteStore: IndexedDbByteStore,
    override val keepAllVersions: Boolean = false,
    override val keepUpdateHistoryIndex: Boolean = false,
    dataModelsById: Map<UInt, IsRootDataModel>,
    internal val sensitiveFields: IndexedDbSensitiveFieldSupport,
) : AbstractDataStore(dataModelsById, DISPATCHER), SnapshotVersionProvider, ReplicationTombstoneCompactor, HistoryBackupAllocationSource, HistoryBackupCoverage, HistoryBackupSnapshotSource, SecondaryIndexMaintenance, UpdateHistoryIndexMaintenance, RestoreTargetCreationVerifier, ReceiptStorageStatisticsSource {

    private val nativeByteStore = byteStore
    internal val supportsBatchedIndexReads: Boolean get() = nativeByteStore is IndexedDbBatchReadStore
    internal val byteStore: IndexedDbByteStore = AtomicAwareIndexedDbByteStore(byteStore, this)

    internal suspend fun retainedHistoryBatchReader(): IndexedDbBatchReadStore? =
        (nativeByteStore as? IndexedDbBatchReadStore)?.takeIf { currentAtomicContext(this) == null }

    internal suspend fun historyLogEvidenceReader(): IndexedDbHistoryLogEvidenceStore? =
        (nativeByteStore as? IndexedDbHistoryLogEvidenceStore)?.takeIf { currentAtomicContext(this) == null }

    internal suspend fun historyKeyReader(): IndexedDbKeyReadStore? =
        if (nativeByteStore is IndexedDbKeyReadStore && currentAtomicContext(this) == null) byteStore as IndexedDbKeyReadStore else null
    // Startup callbacks run under the startup fence before this successful-open baseline is captured.
    private var schemaSnapshot: IndexedDbSchemaSnapshot? = null
    internal val pendingStartupSchemaMigrations = mutableSetOf<UInt>()

    override suspend fun assertRequestModelReady(dataModelId: UInt) {
        if (dataModelId in pendingStartupSchemaMigrations) {
            throw RequestException("IndexedDB schema migration must prepare model $dataModelId before it can be used")
        }
        super.assertRequestModelReady(dataModelId)
    }

    override var transactionReceiptStoreId: String? = null
        private set

    private suspend fun isSchemaCurrent(): Boolean = schemaSnapshot?.matches(nativeByteStore) != false

    private suspend fun <DM : IsRootDataModel> readHistoricPointInNativeSnapshot(request: GetRequest<DM>): ValuesResponse<DM>? {
        val store = nativeByteStore as? IndexedDbSchemaRangeReadStore ?: return null
        val version = request.toVersion ?: return null
        if (!keepAllVersions || request.where != null || request.aggregations != null) return null
        val key = request.keys.singleOrNull()?.bytes ?: return null
        val id = getDataModelId(request.dataModel)
        val start = createHistoricSnapshotRowKey(key, version)
        val read = store.getFirstRowWithSchemaRevision("ht:$id", start, keyPrefixUpperBound(createObjectRowKeyPrefix(key)))
        if (schemaSnapshot?.matches(nativeByteStore, read.revision) == false) throw RequestException(StaleSchemaMessage)
        val record = read.row?.let { (rowKey, bytes) ->
            // Legacy or malformed neighbor keys may precede the canonical row.
            if (rowKey.size != start.size) return null
            checkSnapshotRevision(rowKey, bytes)
            decodeHistoricRecord(request.dataModel, key, bytes, request.select) { qualifier, value ->
                sensitiveFields.decryptValueIfNeeded(id, key, qualifier, value)
            }.takeUnless { request.filterSoftDeleted && it.isDeleted }
        }
        return ValuesResponse(request.dataModel, listOfNotNull(record), dataFetchType = FetchByKey)
    }

    private suspend fun <T> readAtStableRevision(
        startingSchemaRevision: ByteArray?,
        fenceFinalAttempt: Boolean = false,
        historyModelId: UInt? = null,
        openingHistoryPage: IndexedDbPreparedHistoryPage? = null,
        read: suspend (underWriterFence: Boolean, historyRevisions: IndexedDbHistoryReadRevisions?, historyPage: IndexedDbPreparedHistoryPage?) -> T,
    ): T {
        val coReadSchema = nativeByteStore is IndexedDbSchemaReadStore
        val revisionKeys = listOf(SchemaRevisionMetadataKey, TransactionRevisionKey)
        val openingKeys = if (historyModelId == null) revisionKeys else revisionKeys + listOf(
            updateHistoryErasureRevisionKey(historyModelId),
            updateHistoryReplayRevisionKey(historyModelId),
        )
        var schemaRevision = startingSchemaRevision
        if (!coReadSchema) {
            if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
            if (schemaRevision == null) schemaRevision = schemaSnapshot?.validatedReadRevision
        }
        var firstPage = openingHistoryPage
        // Browser reads can span several native transactions even in one Kotlin request.
        // Pin the schema across retries and retry data changes before materialization.
        suspend fun attempt(underWriterFence: Boolean): Result<T>? {
            // A retry needs fresh rows as well as a fresh opening revision.
            val page = firstPage
            firstPage = null
            val initial = if (page != null) listOf(page.schemaRevision, page.dataRevision)
            else if (coReadSchema) nativeByteStore.getBatch("meta", openingKeys) else null
            if (initial != null) {
                val observed = initial[0]
                if (schemaRevision == null) {
                    if (schemaSnapshot?.matches(nativeByteStore, observed) == false) throw RequestException(StaleSchemaMessage)
                    schemaRevision = schemaSnapshot?.validatedReadRevision
                } else if (!schemaRevision.contentEquals(observed)) throw RequestException(StaleSchemaMessage)
            }
            val before = if (initial == null) nativeByteStore.get("meta", TransactionRevisionKey) else initial[1]
            // Capture the cursor markers in the same native transaction as the opening revision.
            val historyRevisions = if (initial != null && historyModelId != null) {
                IndexedDbHistoryReadRevisions(initial[2], initial[3], before)
            } else null
            val result = runCatching {
                read(underWriterFence, historyRevisions, page).also {
                    if (!coReadSchema && schemaSnapshot?.matchesReadRevision(nativeByteStore, schemaRevision) == false) {
                        throw RequestException(StaleSchemaMessage)
                    }
                }
            }
            result.exceptionOrNull()?.rethrowIfFatal()
            val final = if (coReadSchema) nativeByteStore.getBatch("meta", revisionKeys) else null
            if (final != null && schemaRevision != null && !schemaRevision.contentEquals(final[0])) {
                throw RequestException(StaleSchemaMessage)
            }
            val after = if (final == null) nativeByteStore.get("meta", TransactionRevisionKey) else final[1]
            return result.takeIf { before.contentEquals(after) }
        }
        repeat(3) { retry ->
            val result = if (retry == 2 && fenceFinalAttempt && nativeByteStore is AtomicIndexedDbByteStore) {
                // The atomic adapter's logical READWRITE scope fences peer writers.
                withCommitJournalWriterFence { attempt(underWriterFence = true) }
            } else {
                attempt(underWriterFence = false)
            }
            if (result != null) return result.getOrThrow()
        }
        throw RequestException("IndexedDB changed during the read; retry the request")
    }

    private suspend fun prepareHistoryPage(request: GetChangesRequest<*>): IndexedDbPreparedHistoryPage? {
        val store = nativeByteStore as? IndexedDbHistoryPageReadStore ?: return null
        val toVersion = request.toVersion ?: return null
        if (!keepAllVersions || request.where != null || request.select != null ||
            request.maxVersions !in 1u..16u || request.fromVersion > toVersion) return null
        val key = request.keys.singleOrNull()?.bytes ?: return null
        return store.prepareHistoryPage(IndexedDbHistoryPageQuery(
            getDataModelId(request.dataModel), createHistoricSnapshotRowKey(key, toVersion),
            keyPrefixUpperBound(createObjectRowKeyPrefix(key)),
            createChangeLogRowKey(key, request.fromVersion), createChangeLogRowKey(key, toVersion),
            request.maxVersions.toInt() + 1,
            key.takeIf { keepUpdateHistoryIndex },
        ))
    }

    override suspend fun receiptStorageStatistics(): ReceiptStorageStatistics {
        val prefix = "maryk.transaction/".encodeToByteArray()
        val end = keyPrefixUpperBound(prefix)
        var totals = ReceiptStorageStatistics()
        var cursor = prefix
        while (true) {
            val rows = nativeByteStore.scan("meta", startKey = cursor, includeStart = false,
                endKey = end, includeEnd = false, limit = 8u)
            if (rows.isEmpty()) return totals
            for ((key, bytes) in rows) totals = totals.withEntry(key.size, bytes)
            cursor = rows.last().first
            yield()
        }
    }

    override val atomicCapabilities: AtomicCapabilities? = if (nativeByteStore is AtomicIndexedDbByteStore)
        AtomicCapabilities(maxWorkBytes = MAX_ATOMIC_WORK_BYTES.toUInt(), maxScanRows = MAX_ATOMIC_SCAN_ROWS.toUInt()) else null
    override val supportsAtomicRequests: Boolean get() = nativeByteStore is AtomicIndexedDbByteStore

    override val transactionCapabilities = atomicCapabilities?.let(::TransactionCapabilities)

    override val supportsStateBackup get() = supportsAtomicRequests

    internal val retainsRestoreDeletions get() = keepAllVersions || keepUpdateHistoryIndex

    override suspend fun withStateBackupReadLock(block: suspend () -> Unit) =
        nativeByteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { store ->
            if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
            for ((modelId, model) in dataModelsById) {
                verifyPrimaryDirectoryOwners(store, modelId, model.Meta.keyByteSize)
            }
            block()
        }

    private suspend fun verifyPrimaryDirectoryOwners(
        store: IndexedDbByteStore, modelId: UInt, keySize: Int, historyCutoff: ULong? = null,
        verifyOwnersFromRows: Boolean = true,
    ) {
        val lengthPrefix = keySize.toVarBytes()
        val ownerEnd = lengthPrefix.size + keySize
        val owners = ArrayList<ByteArray>(32)
        val context = currentCoroutineContext()

        suspend fun verifyOwners() {
            store.verifyBatchValues("k:$modelId", owners) { index, snapshot ->
                val metadata = snapshot?.takeIf { it.size >= 2 * ULong.SIZE_BYTES + 1 }?.let(::decodeRecordMeta)
                if (metadata == null || metadata.firstVersion > metadata.lastVersion) {
                    throw StorageException("Primary table has missing or inconsistent creation metadata for ${Bytes(owners[index])}")
                }
            }
            owners.clear()
        }

        suspend fun verifyRows(
            storeName: String,
            isScopedRow: (ByteArray) -> Boolean,
            verifyRow: suspend (ByteArray) -> Unit,
        ) {
            var previousOwner: ByteArray? = null
            val end = keyPrefixUpperBound(lengthPrefix)
            suspend fun verifyOwner(row: ByteArray): Boolean {
                context.ensureActive()
                if (!row.matchesRangePart(0, lengthPrefix)) return false
                if (!isScopedRow(row)) return true
                verifyRow(row)
                if (!verifyOwnersFromRows) return true
                val previous = previousOwner
                if (previous == null || !row.matchesRangePart(lengthPrefix.size, previous)) {
                    val owner = row.copyOfRange(lengthPrefix.size, ownerEnd)
                    previousOwner = owner
                    owners += owner
                    if (owners.size == 32) verifyOwners()
                }
                return true
            }
            store.scanKeyRange(storeName, lengthPrefix, end, ::verifyOwner)
            verifyOwners()
        }

        val snapshotKeys = ArrayList<ByteArray>(32)
        if (verifyOwnersFromRows) verifyRows("t:$modelId", { it.size > ownerEnd }) {}
        // A fieldless record has a creation event but no qualifier rows.
        verifyRows("c:$modelId", { it.size == ownerEnd + ULong.SIZE_BYTES }) { row ->
            if (historyCutoff != null) {
                val version = row.readBigEndianULong(ownerEnd)
                if (version <= historyCutoff) {
                    snapshotKeys += createHistoricSnapshotRowKey(row.copyOfRange(lengthPrefix.size, ownerEnd), version)
                    if (snapshotKeys.size == 32) verifyRetainedChangeSnapshotBatch(store, modelId, keySize, snapshotKeys)
                }
            }
        }
        verifyRetainedChangeSnapshotBatch(store, modelId, keySize, snapshotKeys)
    }

    private suspend fun verifyRetainedChangeSnapshotBatch(
        store: IndexedDbByteStore, modelId: UInt, keySize: Int, snapshotKeys: MutableList<ByteArray>,
    ) {
        if (snapshotKeys.isEmpty()) return
        val snapshots = store.probeKeys(listOf("ht:$modelId"), snapshotKeys.map { IndexedDbKeyProbe(it, exact = true) })
        for ((index, present) in snapshots.withIndex()) {
            if (!present) {
                val row = snapshotKeys[index]
                val key = Bytes(requireNotNull(recordKeyFromVersionedRow(row, keySize)))
                throw StorageException("Retained IndexedDB change for $key has no snapshot at revision ${row.readTrailingInvertedVersion()}")
            }
        }
        snapshotKeys.clear()
    }

    private suspend fun verifyScopedChangeSnapshots(
        store: IndexedDbByteStore, modelId: UInt, keySize: Int, scope: UpdateHistoryVerificationScope,
    ) {
        val prefix = scope.key?.let(::createObjectRowKeyPrefix) ?: keySize.toVarBytes()
        val snapshotKeys = ArrayList<ByteArray>(32)
        val context = currentCoroutineContext()
        store.scanKeyRange("c:$modelId", prefix, keyPrefixUpperBound(prefix)) { row ->
            context.ensureActive()
            val key = recordKeyFromVersionedRow(row, keySize) ?: return@scanKeyRange true
            val version = row.readTrailingVersion()
            if (scope.includes(key, version)) {
                snapshotKeys += createHistoricSnapshotRowKey(key, version)
                if (snapshotKeys.size == 32) verifyRetainedChangeSnapshotBatch(store, modelId, keySize, snapshotKeys)
            }
            true
        }
        verifyRetainedChangeSnapshotBatch(store, modelId, keySize, snapshotKeys)
    }

    private suspend fun verifyRetainedCreationSnapshots(
        store: IndexedDbByteStore, modelId: UInt, keySize: Int, toVersion: ULong,
        scope: UpdateHistoryVerificationScope? = null,
    ) {
        val expected = ArrayList<Pair<ByteArray, ULong>>(32)
        val historicStore = "ht:$modelId"
        val context = currentCoroutineContext()
        suspend fun verifyCreationBatch() {
            val rowKeys = expected.map { (key, version) -> createHistoricSnapshotRowKey(key, version) }
            store.verifyBatchValues(historicStore, rowKeys) { index, snapshot ->
                val (key, creation) = expected[index]
                if (snapshot == null) throw StorageException("Primary table is missing its retained creation snapshot for ${Bytes(key)}")
                checkSnapshotRevision(rowKeys[index], snapshot)
                if (decodeRecordMeta(snapshot).firstVersion != creation) {
                    throw StorageException("Primary table has inconsistent retained creation metadata for ${Bytes(key)}")
                }
            }
            expected.clear()
        }
        store.scanInBatches("k:$modelId", startKey = scope?.key, endKey = scope?.key, targetLimit = UInt.MAX_VALUE) { key, snapshot ->
            context.ensureActive()
            if (key.size != keySize) return@scanInBatches true
            if (scope != null && snapshot.size < 2 * ULong.SIZE_BYTES + 1) return@scanInBatches true
            val creation = decodeRecordMeta(snapshot).firstVersion
            if (creation <= toVersion && scope?.includes(key, creation) != false) {
                expected += key to creation
                if (expected.size == 32) verifyCreationBatch()
            }
            true
        }
        verifyCreationBatch()
    }

    private fun backupDecryptor(modelId: UInt, key: ByteArray): (suspend (ByteArray, ByteArray) -> ByteArray)? {
        if (!sensitiveFields.hasSensitiveFields(modelId)) return null
        return { qualifier, value -> sensitiveFields.decryptValueIfNeeded(modelId, key, qualifier, value) }
    }

    private suspend fun verifyRetainedBackupTransitions(
        store: IndexedDbByteStore, modelId: UInt, model: IsRootDataModel, toVersion: ULong,
        directoryCheck: PrimaryDirectoryCheck?,
    ) {
        data class RetainedSnapshot(val key: ByteArray, val version: ULong, val bytes: ByteArray, val meta: IndexedDbRecordMeta)

        val context = currentCoroutineContext()
        val batch = ArrayList<RetainedSnapshot>(16)
        var snapshotBudget = ReadPageBudget()
        var previous: ValuesWithMetaData<IsRootDataModel>? = null
        val changeStore = "c:$modelId"
        val keyStore = "k:$modelId"
        // Native readers enforce the byte budget independently of the 16-row validation group.
        val byteLimited = when (store) {
            is AtomicAwareIndexedDbByteStore -> store.supportsByteLimitedReads()
            else -> store is IndexedDbPageReader
        }
        val pageSize = if (byteLimited) 128u else 16u
        var directoryRows = emptyList<Pair<ByteArray, ULong>>().iterator()
        var directoryEnd: ByteArray? = null
        var directoryExhausted = false
        suspend fun nextCreation(): Pair<ByteArray, ULong>? {
            while (true) {
                context.ensureActive()
                if (!directoryRows.hasNext()) {
                    if (directoryExhausted) return null
                    val rows = store.readPage(keyStore, null, true, directoryEnd, false, reverse = true, limit = pageSize)
                    if (rows.isEmpty()) return null
                    directoryEnd = rows.last().first
                    directoryExhausted = rows.endsRange(pageSize)
                    // The merge needs only identity and version between snapshot batches.
                    directoryRows = rows.mapNotNull { (key, snapshot) ->
                        if (key.size == model.Meta.keyByteSize) key to decodeRecordMeta(snapshot).firstVersion else null
                    }.iterator()
                    continue
                }
                val (key, version) = directoryRows.next()
                directoryCheck?.includeDirectoryKey(key)
                if (version <= toVersion) return key to version
            }
        }
        fun missingCreation(key: ByteArray): Nothing =
            throw StorageException("Primary table is missing its retained creation snapshot for ${Bytes(key)}")

        // The two tables share descending owner order. Each required creation
        // must be present in the snapshot walk, and every creation must match its directory.
        var expectedCreation = nextCreation()
        suspend fun verifyBatch() {
            val transitions = batch.filter { it.meta.firstVersion != it.version }
            val payloads = store.getBatch(changeStore, transitions.map { createChangeLogRowKey(it.key, it.version) })
            var payloadIndex = 0
            for ((key, version, snapshot, meta) in batch) {
                context.ensureActive()
                val current = decodeCurrentSnapshotRecord(
                    model, key, snapshot, select = null, allowEmptyDeletedSnapshot = true,
                    decryptValue = backupDecryptor(modelId, key),
                ) ?: throw StorageException("Invalid retained IndexedDB snapshot for ${Bytes(key)}")
                val last = previous?.takeIf { it.key == current.key }
                val expected = expectedCreation
                if (last == null && expected != null) {
                    val order = expected.first.compareTo(key)
                    if (order > 0 || order == 0 && version != expected.second) missingCreation(expected.first)
                }
                if (meta.firstVersion == version) {
                    if (last != null || expected == null || !expected.first.contentEquals(key) || expected.second != version) {
                        throw StorageException("Retained creation snapshot does not match the directory for ${current.key}")
                    }
                    expectedCreation = nextCreation()
                } else {
                    val stored = payloads[payloadIndex++]
                        ?: throw RequestException("Backup is missing the IndexedDB change for ${current.key} at revision $version")
                    val changes = normalizeReplicationChanges(decodeStoredVersionedChange(
                        model, sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, key, version, stored), key, version,
                    ).changes.single().changes)
                    if (last == null || last.firstVersion != meta.firstVersion || ObjectCreate in changes) {
                        throw RequestException("Backup history has an incomplete record lifetime for ${current.key}")
                    }
                    if (!changeReproducesSnapshot(model, last, current, changes)) {
                        throw RequestException("Backup change does not reproduce the IndexedDB snapshot for ${current.key} at revision $version")
                    }
                }
                previous = current
            }
            batch.clear()
        }

        // Snapshot rows sort by key and inverted revision. Reversing keeps each
        // record's snapshots together and visits its revisions from oldest to newest.
        store.scanInBatches("ht:$modelId", reverse = true, targetLimit = UInt.MAX_VALUE, batchSize = pageSize) { row, snapshot ->
            context.ensureActive()
            val key = recordKeyFromVersionedRow(row, model.Meta.keyByteSize) ?: return@scanInBatches true
            val version = row.readTrailingInvertedVersion()
            if (version <= toVersion) {
                checkSnapshotRevision(row, snapshot)
                batch += RetainedSnapshot(key, version, snapshot, decodeRecordMeta(snapshot))
                if (batch.size == 16 || !snapshotBudget.record(row.size.toLong() + snapshot.size)) {
                    verifyBatch()
                    snapshotBudget = ReadPageBudget()
                }
            }
            true
        }
        verifyBatch()
        expectedCreation?.let { missingCreation(it.first) }
        directoryCheck?.finish()
    }

    override suspend fun readBackupSnapshots(
        model: IsRootDataModel, key: Key<IsRootDataModel>, creation: ULong, last: ULong, deleted: Boolean,
    ): HistoryBackupSnapshots? {
        val reader = nativeByteStore as? IndexedDbBackupSnapshotReadStore ?: return null
        if (currentAtomicContext(this) != null) return null
        val id = getDataModelId(model)
        val creationKey = createHistoricSnapshotRowKey(key.bytes, creation)
        val (schema, archived, current) = reader.readBackupSnapshotPair(id, creationKey, key.bytes)
        if (schemaSnapshot?.matches(nativeByteStore, schema) == false) throw RequestException(StaleSchemaMessage)
        if (archived == null || current == null) return null
        val decrypt = backupDecryptor(id, key.bytes)
        val head = decodeCurrentSnapshotRecord(model, key.bytes, current, select = null, decryptValue = decrypt)
            ?: return null
        if (head.firstVersion != creation || head.lastVersion != last || head.isDeleted != deleted) return null
        checkSnapshotRevision(creationKey, archived)
        val original = decodeHistoricRecord(model, key.bytes, archived, null, decrypt)
        if (original.firstVersion != creation) return null
        return HistoryBackupSnapshots(original, head)
    }

    override suspend fun readHistoryAllocations(
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        creationVersion: ULong,
        toVersion: ULong,
        maxVersions: UInt,
    ): HistoryBackupAllocations = execute(HistoryAllocationsRequest(model, key, creationVersion, toVersion, maxVersions)).allocations

    override val supportsVersionedRestore get() = supportsAtomicRequests

    internal fun primaryRecordStoreNames(modelId: UInt): List<String> =
        if (keepAllVersions) listOf("t:$modelId", "ht:$modelId", "c:$modelId") else listOf("t:$modelId", "c:$modelId")

    internal suspend fun hasPrimaryRecordRows(store: IndexedDbByteStore, modelId: UInt, key: ByteArray): Boolean {
        val start = createObjectRowKeyPrefix(key)
        return store.hasAnyKeyInRange(primaryRecordStoreNames(modelId), start, keyPrefixUpperBound(start))
    }

    internal suspend fun requireAbsentRecord(store: IndexedDbByteStore, modelId: UInt, key: ByteArray) {
        checkRecordDirectory(key, directoryPresent = false, { hasPrimaryRecordRows(store, modelId, key) })
    }

    private suspend fun verifyAbsentRestoreKeys(modelId: UInt, keys: List<Key<*>>, creations: Map<out Key<*>, ULong> = emptyMap()) {
        if (keys.size == 1) {
            val key = keys.single()
            val bytes = key.bytes
            creations[key]?.let { creation ->
                checkRestoreCreationVersion(key, creation, byteStore.readRestoreDeletion(
                    modelId, bytes, retainsRestoreDeletions, keepUpdateHistoryIndex,
                ))
            }
            requireAbsentRecord(byteStore, modelId, bytes)
            return
        }
        val primaryStores = primaryRecordStoreNames(modelId)
        for (batch in keys.asSequence().chunked(RestoreTargetKeysTransportCodec.MAX_KEYS)) {
            val keyBytes = batch.map { it.bytes }
            val primary = byteStore.probeKeys(primaryStores, keyBytes.map {
                val start = createObjectRowKeyPrefix(it)
                IndexedDbKeyProbe(start, keyPrefixUpperBound(start))
            })
            val creationKeys = if (creations.isEmpty()) emptyList() else batch.filter { it in creations }
            val deletionFloors = if (creationKeys.isEmpty()) emptyMap() else
                byteStore.readRestoreDeletions(modelId, creationKeys, retainsRestoreDeletions, keepUpdateHistoryIndex)
            for ((index, key) in batch.withIndex()) {
                creations[key]?.let { creation ->
                    checkRestoreCreationVersion(key, creation, deletionFloors[key])
                }
                checkRecordDirectory(keyBytes[index], directoryPresent = false, { primary[index] })
            }
        }
    }

    override suspend fun processRestoreVersionRequest(request: RestoreVersionRequest) {
        nativeByteStore.transaction(setOf("meta", CommitJournalStoreName), IndexedDbTransactionMode.READWRITE) {
            journalCursorMutex.withLock {
                // This restore group already holds the writer fence. Read the
                // schema, journal floor and commit clock in one native snapshot.
                val metadata = if (nativeByteStore is SchemaRevisionAwareIndexedDbStore) {
                    nativeByteStore.getBatch("meta", restoreMetadataKeys)
                } else null
                val currentSchema = if (metadata == null) isSchemaCurrent()
                else schemaSnapshot?.matches(nativeByteStore, metadata[0]) != false
                if (!currentSchema) throw RequestException(StaleSchemaMessage)
                val floor = if (metadata == null) byteStore.get("meta", CommitJournalFloorMetadataKey) else metadata[1]
                drainJournalLocked(floor)
                validateJournalConsumersLocked()
                val clock = if (metadata == null) nativeByteStore.get("meta", CommitClockMetadataKey) else metadata[2]
                val persisted = clock?.readBigEndianULong() ?: 0uL
                mutationClock = nextMutationClock(HLC(), maxOf(persisted, request.version))
                journalSequence = 0u
                val staged = StagedIndexedDbByteStore(nativeByteStore)
                val atomic = AtomicMutationContext(this@IndexedDbDataStore, staged)
                withContext(atomic + RestoreCreationContext(request)) {
                    applyRestoreVersion(request,
                        read = { model, key ->
                            val id = getDataModelId(model)
                            val keyBytes = key.bytes
                            val directory = "k:$id"
                            val snapshot = staged.get(directory, keyBytes)
                            if (snapshot == null) {
                                val creation = request.creationVersion(model, key)
                                verifyAbsentRestoreKeys(id, listOf(key), creation?.let { mapOf(key to it) }.orEmpty())
                                null
                            } else {
                                decodeCurrentSnapshotRecord(model, keyBytes, snapshot, select = null) { qualifier, value ->
                                    sensitiveFields.decryptValueIfNeeded(id, keyBytes, qualifier, value)
                                } ?: readRecordDecrypted(staged, model, directory, "t:$id", keyBytes, select = null)
                            }
                        },
                        clearUnique = { claims -> claims.forEach { claim ->
                            val id = getDataModelId(claim.model)
                            val candidates = sensitiveFields.mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)
                                .map { createUniqueRowKey(claim.qualifier, it) }
                            val cleared = candidates.filter { key ->
                                if (byteStore.get("u:$id", key)?.contentEquals(claim.key.bytes) != true) {
                                    false
                                } else {
                                    byteStore.delete("u:$id", key)
                                    true
                                }
                            }
                            // The normal writers can no longer see these tokens. Close their
                            // historical intervals before the final same-revision claims are installed.
                            if (keepAllVersions && cleared.isNotEmpty()) {
                                val operations = mutableListOf<IndexedDbWriteOperation>()
                                val row = IndexedDbUniqueRow(candidates.first(), claim.key.bytes, claim.qualifier, candidates, cleared)
                                operations.addHistoricUniqueRows("hu:$id", "huk:$id", listOf(row), request.version, active = false)
                                byteStore.writeBatch(operations)
                            }
                        } },
                        apply = { update ->
                            val response = CompletableDeferred<ProcessResponse<IsRootDataModel>>()
                            processUpdateResponse(StoreAction(update, response))
                            response.await()
                        },
                        installUnique = { claims -> claims.forEach { claim ->
                            val id = getDataModelId(claim.model)
                            val candidates = sensitiveFields.mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)
                                .map { createUniqueRowKey(claim.qualifier, it) }
                            for (key in candidates) {
                                val existing = byteStore.get("u:$id", key)
                                if (existing != null && !existing.contentEquals(claim.key.bytes)) throw RequestException("Restore conflicts with existing unique ownership")
                            }
                            byteStore.put("u:$id", candidates.first(), claim.key.bytes)
                            if (keepAllVersions) {
                                val operations = mutableListOf<IndexedDbWriteOperation>()
                                operations.addHistoricUniqueRows("hu:$id", "huk:$id", listOf(IndexedDbUniqueRow(candidates.first(), claim.key.bytes, claim.qualifier, candidates)), request.version, active = true)
                                byteStore.writeBatch(operations)
                            }
                        } },
                        installHistoryAllocations = { allocations ->
                            allocations.forEachHistoryAllocation { model, key, reference, maximum ->
                                val id = getDataModelId(model)
                                val decoded = IncrementingMapMaximum(reference, decodeIncrementingMapMaximum(reference, maximum.bytes))
                                val writes = prepareIncrementingMapWatermarks(staged, id, key.bytes, listOf(decoded), request.version, fromArchive = true)
                                staged.writeBatch(writes.operations)
                            }
                        },
                    )
                }
                for ((key, firstVersion) in request.stateCreationVersions) {
                    val store = "k:${getDataModelId(request.dataModel)}"
                    val snapshot = requireNotNull(staged.get(store, key.bytes)).copyOf()
                    val meta = decodeRecordMeta(snapshot)
                    encodeRecordMeta(meta.copy(firstVersion = firstVersion)).copyInto(snapshot)
                    staged.put(store, key.bytes, snapshot)
                    val id = getDataModelId(request.dataModel)
                    val collector = StateBackupAllocationCollector(request.dataModel)
                    for ((reference, maximum) in request.stateAllocations[key].orEmpty()) {
                        val metadataKey = incrementingMapWatermarkPrefix(id, key.bytes) + reference.bytes
                        staged.get("meta", metadataKey)?.let { collector.add(reference.bytes, it) }
                        collector.add(reference.bytes, maximum.bytes)
                    }
                    for ((reference, maximum) in collector.snapshot()) staged.put("meta",
                        incrementingMapWatermarkPrefix(id, key.bytes) + reference.bytes, maximum.bytes)
                    staged.put("meta", legacyIncrementingMapProofKey(id, key.bytes), byteArrayOf(1))
                }
                staged.put("meta", TransactionRevisionKey, Uuid.random().toByteArray())
                nativeByteStore.writeBatch(staged.operations)
                staged.journalKey?.let { lastJournalKey = it }
                observeCommittedVersion(mutationClock.timestamp)
                publishCommittedTransactionUpdates { atomic.updates.forEach { emitFlowUpdate(it) } }
                nativeByteStore.signalCommittedUpdate()
            }
        }
    }

    override suspend fun processAtomicRequest(request: AtomicRequest, version: HLC): AtomicResponse =
        processTransactionRequest(request.asTransactionRequest(), version).asAtomicResponse()

    override suspend fun processTransactionRequest(request: TransactionRequest, version: HLC): TransactionResponse =
        processTransaction(request, version)

    override suspend fun processTransactionRequestWithReceiptOrigin(
        request: TransactionRequest, version: HLC, origin: Uuid,
    ): TransactionResponse = processTransaction(request, version, origin)

    override suspend fun processTransactionReceiptRequest(request: TransactionRequest, origin: Uuid?): TransactionResponse =
        processTransaction(request, version = null, origin = origin)

    private suspend fun processTransaction(request: TransactionRequest, version: HLC?, origin: Uuid? = null): TransactionResponse = nativeByteStore.transaction(
        if (version == null) setOf("meta") else setOf("meta", CommitJournalStoreName),
        if (version == null) IndexedDbTransactionMode.READONLY else IndexedDbTransactionMode.READWRITE,
    ) {
            journalCursorMutex.withLock {
                val codec = AtomicReceiptCodec(dataModelsById)
                val receiptKey = "maryk.transaction/".encodeToByteArray() + request.transactionId.encodeToByteArray()
                val originKey = origin?.let { transactionReceiptOriginKey(request.transactionId) }
                if (version == null && originKey != null &&
                    nativeByteStore.get("meta", originKey)?.contentEquals(requireNotNull(origin).toByteArray()) != true
                ) return@withLock transactionReceiptUnavailable()
                nativeByteStore.get("meta", receiptKey)?.let {
                    val fingerprints = codec.transactionFingerprints(request, it)
                    return@withLock codec.replayTransaction(
                        sensitiveFields.openReceipt(it, request.transactionId, fingerprints.current), fingerprints, request)
                }
                if (version == null) return@withLock transactionReceiptUnavailable()
                val fingerprint = if (request.commit) codec.transactionFingerprint(request) else null
                if (!isSchemaCurrent()) {
                    return@withLock TransactionResponse(
                        TransactionStatus.Aborted,
                        message = StaleSchemaMessage,
                        failure = AtomicFailure(AtomicFailureCode.InvalidState),
                    )
                }
                drainExternalCommitsLocked()
                validateJournalConsumersLocked()
                val persistedClock = nativeByteStore.get("meta", CommitClockMetadataKey)?.readBigEndianULong() ?: 0uL
                val revision = Bytes(nativeByteStore.get("meta", TransactionRevisionKey) ?: byteArrayOf(0))
                val atomicVersion = if (request.commit) nextTransactionClock(version, persistedClock) else HLC(request.stagingVersion ?: nextTransactionClock(version, persistedClock).timestamp)
                mutationClock = atomicVersion
                journalSequence = 0u
                val staged = StagedIndexedDbByteStore(nativeByteStore)
                val atomic = AtomicMutationContext(this@IndexedDbDataStore, staged)
                var committed = false
                try {
                    val result = withContext(atomic) {
                        applyTransactionMembers(request, revision, atomicVersion) { member, memberVersion ->
                            val response = CompletableDeferred<IsResponse>()
                            val action = StoreAction(member, response)
                            @Suppress("UNCHECKED_CAST")
                            when (member) {
                                is AddRequest<*> -> processAddRequest(memberVersion, action as AddStoreAction<IsRootDataModel>)
                                is ChangeRequest<*> -> processChangeRequest(memberVersion, action as ChangeStoreAction<IsRootDataModel>)
                                is DeleteRequest<*> -> processDeleteRequest(memberVersion, action as DeleteStoreAction<IsRootDataModel>)
                                is GetRequest<*> -> processGetRequest(action as GetStoreAction<IsRootDataModel>)
                                is ScanRequest<*> -> processScanRequest(action as ScanStoreAction<IsRootDataModel>)
                                else -> error("Invalid transaction member")
                            }
                            response.await() as IsDataModelResponse<*>
                        }
                    }
                    if (fingerprint == null) return@withLock result
                    val committedVersion = requireNotNull(result.version)
                    val receipt = sensitiveFields.protectReceipt(
                        codec.transactionReceipt(fingerprint, result, request), request.transactionId, committedVersion,
                    )
                    val clockFloor = maxOf(persistedClock, mutationClock.timestamp, committedVersion)
                    staged.put("meta", receiptKey, receipt)
                    if (originKey != null) staged.put("meta", originKey, requireNotNull(origin).toByteArray())
                    staged.put("meta", CommitClockMetadataKey, clockFloor.toBigEndianBytes())
                    if (request.hasMutations) staged.put("meta", TransactionRevisionKey, Uuid.random().toByteArray())
                    nativeByteStore.writeBatch(staged.operations)
                    committed = true
                    staged.journalKey?.let { lastJournalKey = it }
                    observeCommittedVersion(clockFloor)
                    publishCommittedTransactionUpdates { atomic.updates.forEach { emitFlowUpdate(it) } }
                    nativeByteStore.signalCommittedUpdate()
                    result
                } catch (abort: TransactionAbort) {
                    if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response
                } catch (abort: AtomicAbort) {
                    if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response.asTransactionResponse()
                }
            }
        }

    init {
        (nativeByteStore as? IndexedDbLifecycleAware)?.setCloseListener {
            CoroutineScope(DISPATCHER + SupervisorJob()).launch { closeInvalidatedByteStore() }
        }
    }
    private val indexedDbModelsById = dataModelsById
    override val supportsFuzzyQualifierFiltering: Boolean = true
    override val hasAuthoritativeLiveNotices: Boolean get() = nativeByteStore is AtomicIndexedDbByteStore
    override val supportsSubReferenceFiltering: Boolean = true

    // Only the connection which reserved this range may issue its remaining ticks.
    // The local mutation barrier serializes consumers, but cannot fence other tabs.
    private var snapshotCeiling = 0uL

    override suspend fun captureSnapshotVersion(): ULong = reserveSnapshotVersion { localVersion ->
        // A peer writer or reservation must advance the durable clock beyond our ceiling.
        // Check the database itself, even when notifications and journal polling are off.
        if (localVersion < snapshotCeiling &&
            nativeByteStore.get("meta", CommitClockMetadataKey)?.readBigEndianULong() == snapshotCeiling
        ) return@reserveSnapshotVersion localVersion + 1uL

        byteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { store ->
            // Re-read under the writer fence. A peer may have committed since the check.
            val persistedVersion = store.get("meta", CommitClockMetadataKey)?.readBigEndianULong() ?: 0uL
            val latestVersion = maxOf(localVersion, persistedVersion)
            val boundary = if (latestVersion == ULong.MAX_VALUE) latestVersion else latestVersion + 1uL
            val ceiling = snapshotReservationEnd(boundary)
            store.put("meta", CommitClockMetadataKey, ceiling.toBigEndianBytes())
            snapshotCeiling = ceiling
            boundary
        }
    }

    private var activeUpdateListeners = 0
    internal var beforeFlowSnapshotRead: (suspend (underWriterFence: Boolean) -> Unit)? = null
    internal var beforeJournalUpdateEmission: (suspend () -> Unit)? = null
    internal var afterSecondaryIndexRepairFence: (() -> Unit)? = null
    override val capturesFlowBoundaryDuringRead = true

    override fun onActiveUpdateListenerRegistrationChanged(modelIds: Set<UInt>, added: Boolean) {
        if (added) activeUpdateListeners++ else activeUpdateListeners--
    }

    override suspend fun onBeforeReadBoundary(isFlowSnapshot: Boolean) {
        if (isFlowSnapshot) {
            pollExternalCommits()
        } else if (activeUpdateListeners > 0) {
            val previous = lastDrainedJournalClock
            val now = byteStore.currentEpochMillis()
            if (previous == null || now < previous.acknowledgedAtMillis ||
                now - previous.acknowledgedAtMillis >= JournalConsumerTimeoutMillis / 2uL) {
                pollExternalCommits()
                return
            }
            // Every logical journal commit advances the persisted clock. A read
            // with no new commits needs neither a writer fence nor another ack.
            val current = nativeByteStore.getBatch("meta", listOf(CommitClockMetadataKey, SchemaRevisionMetadataKey))
            if (schemaSnapshot?.matches(nativeByteStore, current[1]) == false) {
                val failure = StaleIndexedDbSchemaException()
                failAllListeners(failure)
                throw failure
            }
            if (externalCommitPending || !previous.bytes.contentEquals(current[0])) pollExternalCommits()
        }
    }

    private class JournalClockSnapshot(
        val bytes: ByteArray?,
        val journalEmpty: Boolean,
        val acknowledgedAtMillis: ULong,
    )
    private class MutationJournalScope(
        val caughtUp: Boolean,
        val journalWasEmpty: Boolean,
        val singleRecord: Boolean,
        var prepared: Boolean = false,
        var soleConsumer: Boolean = false,
        var canPruneWithCommit: Boolean = false,
    ) {
        // The same writer fence protects this exact ordered window until the request ends.
        var retainedJournalKeys: List<ByteArray>? = null

        fun recordCommittedJournalKey(key: ByteArray) {
            val keys = retainedJournalKeys ?: return
            val previous = keys.lastOrNull()
            retainedJournalKeys = if (previous != null && previous.compareTo(key) >= 0) {
                // An overwrite or out-of-order key needs a fresh native read.
                null
            } else {
                (keys as? ArrayDeque ?: ArrayDeque(keys)).also { it.addLast(key) }
            }
        }

        fun retainJournalSuffix(keys: List<ByteArray>, deleted: Int) {
            retainedJournalKeys = if (keys is ArrayDeque) {
                repeat(deleted) { keys.removeFirst() }
                keys
            } else {
                keys.subList(deleted, keys.size)
            }
        }
    }
    private var lastDrainedJournalClock: JournalClockSnapshot? = null
    private var mutationJournalScope: MutationJournalScope? = null

    private var mutationClock = HLC()
    private var journalSequence = 0u
    private var lastJournalKey: ByteArray? = CommitJournalStartCursor
    private val journalCursorMutex = Mutex()
    private var externalCommitListenerReady = false
    private var externalCommitPending = false
    private var journalPollingJob: Job? = null
    private var externalCommitDrainJob: Job? = null
    private val journalConsumerKey = byteStore.contextId().encodeToByteArray()

    internal suspend fun commitIndexedDbUpdate(
        operations: MutableList<IndexedDbWriteOperation>,
        update: Update<out IsRootDataModel>,
        journalPayload: ByteArray? = null,
    ) {
        currentAtomicContext(this)?.let { atomic ->
            val staged = atomic.transaction as StagedIndexedDbByteStore
            val persistedVersion = maxOf(mutationClock.timestamp, update.version)
            val journalKey = createCommitJournalKey(persistedVersion, journalSequence++)
            operations += IndexedDbWriteOperation.Put("meta", CommitClockMetadataKey, persistedVersion.toBigEndianBytes())
            operations += IndexedDbWriteOperation.Put(CommitJournalStoreName, journalKey,
                encodeCommitJournalEntry(getDataModelId(update.dataModel), update, journalPayload))
            operations += journalConsumerOperation(journalKey)
            staged.writeBatch(operations)
            staged.journalKey = journalKey
            atomic.updates += update
            return
        }
        journalCursorMutex.withLock {
            try {
                val preparation = mutationJournalScope
                if (preparation?.prepared != true) {
                    if (preparation?.caughtUp != true) drainExternalCommitsLocked()
                    val soleConsumer = validateJournalConsumersLocked()
                    preparation?.let {
                        it.soleConsumer = soleConsumer
                        it.canPruneWithCommit = soleConsumer && it.caughtUp && it.journalWasEmpty
                    }
                    // The request retains its fenced writer lease: no peer can
                    // add commits or consumers between records in this scope.
                    preparation?.prepared = true
                }
                val persistedVersion = maxOf(mutationClock.timestamp, update.version)
                val journalKey = createCommitJournalKey(persistedVersion, journalSequence++)
                val clockBytes = persistedVersion.toBigEndianBytes()
                operations += IndexedDbWriteOperation.Put("meta", CommitClockMetadataKey, clockBytes)
                val acknowledgedAt = byteStore.currentEpochMillis()
                operations += journalConsumerOperation(journalKey, acknowledgedAt)
                val pruneWithCommit = preparation?.canPruneWithCommit == true
                if (pruneWithCommit) {
                    // Preparation proved a sole consumer and an empty journal.
                    // The request fence prevents a peer registering mid-batch,
                    // so only the floor needs to be persisted for this entry.
                    operations += IndexedDbWriteOperation.Put("meta", CommitJournalFloorMetadataKey, journalKey)
                } else {
                    operations += IndexedDbWriteOperation.Put(
                        CommitJournalStoreName,
                        journalKey,
                        encodeCommitJournalEntry(getDataModelId(update.dataModel), update, journalPayload),
                    )
                }
                byteStore.writeBatch(operations)
                lastJournalKey = journalKey
                observeCommittedVersion(persistedVersion)
                emitJournalUpdate(update)
                if (!pruneWithCommit) preparation?.recordCommittedJournalKey(journalKey)
                val journalEmpty = pruneWithCommit || collectCommittedJournalEntriesLocked(preparation)
                lastDrainedJournalClock = JournalClockSnapshot(clockBytes, journalEmpty, acknowledgedAt)
                byteStore.signalCommittedUpdate()
            } catch (error: Throwable) {
                mutationJournalScope?.retainedJournalKeys = null
                lastDrainedJournalClock = null
                throw error
            }
        }
    }

    private suspend fun drainExternalCommits() = journalCursorMutex.withLock {
        lastDrainedJournalClock = null
        // Anchor before catch-up. If a fence is lost mid-drain, caching a later
        // clock could otherwise hide commits which this scan never observed.
        val clockBefore = byteStore.get("meta", CommitClockMetadataKey)
        drainExternalCommitsLocked()
        val acknowledgedAt = byteStore.currentEpochMillis()
        byteStore.writeBatch(listOf(journalConsumerOperation(lastJournalKey, acknowledgedAt)))
        val journalEmpty = collectCommittedJournalEntriesLocked()
        lastDrainedJournalClock = JournalClockSnapshot(clockBefore, journalEmpty, acknowledgedAt)
    }

    private suspend fun <T> withCommitJournalWriterFence(block: suspend () -> T): T = byteStore.transaction(
        setOf("meta", CommitJournalStoreName, CommitConsumerStoreName),
        IndexedDbTransactionMode.READWRITE,
    ) { block() }

    private suspend fun pollExternalCommits() = withCommitJournalWriterFence { drainExternalCommits() }

    private suspend fun pollExternalCommitsInBackground(): Boolean = try {
        pollExternalCommits()
        true
    } catch (_: StaleIndexedDbSchemaException) {
        // Listeners were failed. The store must be reopened.
        false
    } catch (_: StorageException) {
        // A fresh subscription can establish a new boundary after a journal gap.
        true
    } catch (_: IndexedDbWriteLeaseLostException) {
        // The in-memory cursor already covers delivered events. A later poll
        // can acknowledge that prefix or report a gap if retention overtakes it.
        true
    }

    private suspend fun drainExternalCommitsLocked() {
        if (!isSchemaCurrent()) {
            val failure = StaleIndexedDbSchemaException()
            failAllListeners(failure)
            throw failure
        }
        drainJournalLocked(byteStore.get("meta", CommitJournalFloorMetadataKey))
    }

    private suspend fun drainJournalLocked(floor: ByteArray?) {
        val cursor = lastJournalKey
        if (floor != null && cursor != null && floor.compareTo(cursor) > 0) {
            val latest = byteStore.scan(CommitJournalStoreName, reverse = true, limit = 1u).firstOrNull()?.first
            lastJournalKey = latest ?: floor
            val gap = UpdateStreamGapException(
                "IndexedDB update journal retention was exceeded; resubscribe to obtain a fresh snapshot"
            )
            failAllListeners(gap)
            throw gap
        }
        byteStore.scanInBatches(
            storeName = CommitJournalStoreName,
            startKey = cursor,
            includeStart = false,
            targetLimit = UInt.MAX_VALUE,
        ) { key, value ->
            val update = try {
                decodeCommitJournalEntry(indexedDbModelsById, sensitiveFields, key, value)
            } catch (exception: Throwable) {
                exception.rethrowIfFatal()
                lastJournalKey = key
                val error = UpdateStreamGapException(
                    "IndexedDB update journal contains an invalid entry; resubscribe to obtain a fresh snapshot",
                    exception,
                )
                failAllListeners(error)
                throw error
            }
            lastJournalKey = key
            if (update == null) {
                observeCommittedVersion(value.readBigEndianULong(1 + UInt.SIZE_BYTES))
                return@scanInBatches true
            }
            observeCommittedVersion(update.version)
            emitJournalUpdate(update)
            true
        }
    }

    // Callers have already advanced the journal cursor. Invalidate the stream
    // on failure so a fresh opening comes from primary records.
    private suspend fun emitJournalUpdate(update: Update<*>) = publishCommittedTransactionUpdates {
        beforeJournalUpdateEmission?.invoke()
        emitFlowUpdate(update)
    }

    private fun journalConsumerOperation(
        cursor: ByteArray?,
        heartbeatMillis: ULong = byteStore.currentEpochMillis(),
    ) = IndexedDbWriteOperation.Put(
        CommitConsumerStoreName,
        journalConsumerKey,
        encodeJournalConsumer(heartbeatMillis, cursor),
    )

    private suspend fun validateJournalConsumersLocked(): Boolean {
        var local = false
        var peer = false
        byteStore.scanInBatches(CommitConsumerStoreName, targetLimit = UInt.MAX_VALUE) { key, encoded ->
            decodeJournalConsumerOrThrow(key, encoded)
            if (key.contentEquals(journalConsumerKey)) local = true else peer = true
            true
        }
        return local && !peer
    }

    private fun decodeJournalConsumerOrThrow(consumerKey: ByteArray, encoded: ByteArray): JournalConsumer =
        try {
            decodeJournalConsumer(encoded)
        } catch (exception: Throwable) {
            exception.rethrowIfFatal()
            throw StorageException(
                "IndexedDB update journal contains invalid consumer metadata for ${consumerKey.size} byte key",
                exception,
            )
        }

    private suspend fun collectCommittedJournalEntriesLocked(scope: MutationJournalScope? = null): Boolean {
        val now = byteStore.currentEpochMillis()
        val operations = mutableListOf<IndexedDbWriteOperation>()
        val cleanupLimit = 256
        var resumeCleanup: ByteArray? = null
        var minimumCursor: ByteArray? = null
        fun expired(consumer: JournalConsumer) =
            now >= consumer.heartbeatMillis && now - consumer.heartbeatMillis > JournalConsumerTimeoutMillis
        byteStore.scanInBatches(CommitConsumerStoreName, targetLimit = UInt.MAX_VALUE) { consumerKey, encoded ->
            val consumer = decodeJournalConsumerOrThrow(consumerKey, encoded)
            if (expired(consumer)) {
                if (operations.size < cleanupLimit) {
                    operations += IndexedDbWriteOperation.Delete(CommitConsumerStoreName, consumerKey)
                } else if (resumeCleanup == null) resumeCleanup = consumerKey
            } else {
                val cursor = consumer.cursor ?: CommitJournalStartCursor
                val previous = minimumCursor
                if (previous == null || cursor < previous) minimumCursor = cursor
            }
            true
        }

        // Validate every consumer before deleting any. Only an overflow needs a
        // second pass, under the same writer fence and with the same expiry time.
        if (resumeCleanup != null) {
            byteStore.scanInBatches(CommitConsumerStoreName, startKey = resumeCleanup, targetLimit = UInt.MAX_VALUE) { key, encoded ->
                if (expired(decodeJournalConsumerOrThrow(key, encoded))) {
                    if (operations.size == cleanupLimit) {
                        byteStore.writeBatch(operations)
                        operations.clear()
                    }
                    operations += IndexedDbWriteOperation.Delete(CommitConsumerStoreName, key)
                }
                true
            }
        }
        val acknowledgedThrough = minimumCursor
        val native = (nativeByteStore as? IndexedDbJournalPruneReadStore)
            ?.takeIf { scope?.singleRecord == true && !scope.soleConsumer }
        val journalKeys = if (native == null) {
            scope?.retainedJournalKeys ?: byteStore.getAllKeys(CommitJournalStoreName)
        } else null
        val prefix = if (native != null) {
            native.readJournalPrunePrefix(acknowledgedThrough, indexedDbMaxRetainedJournalEntries)
        } else {
            val keys = checkNotNull(journalKeys)
            var floor = acknowledgedThrough
            if (keys.size > indexedDbMaxRetainedJournalEntries) {
                val cappedFloor = keys[keys.size - indexedDbMaxRetainedJournalEntries - 1]
                if (floor == null || cappedFloor.compareTo(floor) > 0) floor = cappedFloor
            }
            val deletions = if (floor == null) emptyList() else keys.takeWhile { it.compareTo(floor) <= 0 }
            JournalPrunePrefix(deletions, keys.size - deletions.size)
        }
        for (key in prefix.keys) operations += IndexedDbWriteOperation.Delete(CommitJournalStoreName, key)
        if (prefix.keys.isNotEmpty()) {
            operations += IndexedDbWriteOperation.Put("meta", CommitJournalFloorMetadataKey, prefix.keys.last())
        }
        if (operations.isNotEmpty()) byteStore.writeBatch(operations)
        val journalEmpty = prefix.remaining == 0
        if (scope != null) {
            scope.canPruneWithCommit = scope.soleConsumer && journalEmpty
            if (journalKeys != null && !scope.soleConsumer && nativeByteStore is AtomicIndexedDbByteStore) {
                scope.retainJournalSuffix(journalKeys, prefix.keys.size)
            }
        }
        return journalEmpty
    }

    /** Called under the writer fence before callbacks or listener registration can process updates. */
    private suspend fun initializeJournalCursor() {
        lastJournalKey = byteStore.scan(CommitJournalStoreName, reverse = true, limit = 1u).firstOrNull()?.first
            ?: byteStore.get("meta", CommitJournalFloorMetadataKey)
            ?: CommitJournalStartCursor
    }

    private suspend fun startExternalCommitListener() {
        byteStore.transaction(
            setOf("meta", CommitJournalStoreName, CommitConsumerStoreName),
            IndexedDbTransactionMode.READWRITE,
        ) {
            journalCursorMutex.withLock {
                byteStore.setExternalCommitListener {
                    if (externalCommitListenerReady) {
                        externalCommitPending = true
                        if (externalCommitDrainJob?.isActive != true) {
                            externalCommitDrainJob = launch {
                                while (externalCommitPending) {
                                    externalCommitPending = false
                                    if (!pollExternalCommitsInBackground()) return@launch
                                }
                            }
                        }
                    } else {
                        externalCommitPending = true
                    }
                }
                initializeJournalCursor()
                byteStore.writeBatch(listOf(journalConsumerOperation(lastJournalKey)))
                externalCommitListenerReady = true
            }
        }
        if (externalCommitPending) {
            externalCommitPending = false
            pollExternalCommits()
        }
        journalPollingJob = launch {
            while (true) {
                delay(JournalPollIntervalMillis)
                if (!indexedDbJournalPollingPausedForTests && !pollExternalCommitsInBackground()) return@launch
            }
        }
    }

    private suspend fun migrateHardDeleteTombstones(sourceModels: Map<UInt, IsRootDataModel>) {
        if (!keepUpdateHistoryIndex) return
        for ((modelId, sourceModel) in sourceModels) {
            val markerKey = "hard-delete-history:$modelId".encodeToByteArray()
            if (byteStore.get("meta", markerKey) != null) continue

            val keySize = sourceModel.Meta.keyByteSize
            byteStore.scanInBatches("uh:$modelId", targetLimit = UInt.MAX_VALUE) { rowKey, rowValue ->
                if (!rowKey.isUpdateHistoryRowKey(keySize) || !rowValue.isHardDeleteTombstone()) return@scanInBatches true
                val version = rowKey.readInvertedVersion()
                val keyBytes = rowKey.copyOfRange(rowKey.size - keySize, rowKey.size)
                hardDeleteTombstoneMigrationBeforeWrite?.invoke(modelId, keyBytes, version)
                byteStore.transaction(
                    setOf("k:$modelId", "t:$modelId", "c:$modelId", "hd:$modelId", "hdk:$modelId") +
                        if (keepAllVersions) setOf("ht:$modelId") else emptySet(),
                    IndexedDbTransactionMode.READWRITE,
                ) { store ->
                    val creation = store.get("k:$modelId", keyBytes)?.let(::decodeRecordMeta)?.firstVersion
                    if (creation != null && version >= creation) return@transaction
                    if (creation == null) requireAbsentRecord(store, modelId, keyBytes)
                    val operations = mutableListOf<IndexedDbWriteOperation>()
                    operations += IndexedDbWriteOperation.Put("hdk:$modelId", createHardDeleteHistoryRowKey(keyBytes, version), byteArrayOf(1))
                    if (creation == null) {
                        val current = store.get("hd:$modelId", keyBytes)?.readTombstoneVersion()
                        if (current == null || version > current) {
                            operations += IndexedDbWriteOperation.Put("hd:$modelId", keyBytes, version.toBigEndianBytes())
                        }
                    }
                    store.writeBatch(operations)
                }
                true
            }
            byteStore.put("meta", markerKey, byteArrayOf(1))
        }
    }

    private suspend fun migrateSensitiveChangeLogs(
        sourceModels: Map<UInt, IsRootDataModel>,
        sourceEncryptionProvider: FieldEncryptionProvider?,
    ) {
        val sourceSensitiveFields = IndexedDbSensitiveFieldSupport(sourceModels, sourceEncryptionProvider)
        for ((modelId, dataModel) in sourceModels) {
            if (!sourceSensitiveFields.hasSensitiveFields(modelId)) continue

            suspend fun migrateRows(
                storeName: String,
                identity: (ByteArray) -> Pair<ByteArray, ULong>?,
                isMarker: (ByteArray) -> Boolean,
            ) {
                val operations = mutableListOf<IndexedDbWriteOperation>()
                byteStore.scanInBatches(storeName, targetLimit = UInt.MAX_VALUE) { rowKey, rowValue ->
                    if (!isMarker(rowValue) && !sourceSensitiveFields.isEncryptedChangeLogPayload(rowValue)) {
                        val (recordKey, version) = identity(rowKey) ?: return@scanInBatches true
                        operations += IndexedDbWriteOperation.Put(
                            storeName,
                            rowKey,
                            sourceSensitiveFields.encryptChangeLogPayload(modelId, recordKey, version, rowValue),
                        )
                    }
                    if (operations.size >= SensitiveChangeLogMigrationBatchSize) {
                        byteStore.writeBatch(operations.toList())
                        operations.clear()
                    }
                    true
                }
                if (operations.isNotEmpty()) byteStore.writeBatch(operations)
            }

            val baseMarkerKey = sensitiveChangeLogMigrationMarker(modelId, "base")
            if (byteStore.get("meta", baseMarkerKey) == null) {
                migrateRows(
                    storeName = "c:$modelId",
                    identity = { rowKey -> recordKeyFromVersionedRow(rowKey, dataModel.Meta.keyByteSize)?.let { it to rowKey.readTrailingVersion() } },
                    isMarker = { it.isUnserializableChangeLogMarker() },
                )

                val journalOperations = mutableListOf<IndexedDbWriteOperation>()
                byteStore.scanInBatches(CommitJournalStoreName, targetLimit = UInt.MAX_VALUE) { rowKey, rowValue ->
                    migrateLegacyCommitJournalEntry(
                        sourceModels,
                        sourceSensitiveFields,
                        modelId,
                        rowValue,
                    )?.let { migrated ->
                        journalOperations += IndexedDbWriteOperation.Put(CommitJournalStoreName, rowKey, migrated)
                    }
                    if (journalOperations.size >= SensitiveChangeLogMigrationBatchSize) {
                        byteStore.writeBatch(journalOperations.toList())
                        journalOperations.clear()
                    }
                    true
                }
                if (journalOperations.isNotEmpty()) byteStore.writeBatch(journalOperations)
                byteStore.put("meta", baseMarkerKey, byteArrayOf(1))
            }

            if (keepUpdateHistoryIndex) {
                val historyMarkerKey = sensitiveChangeLogMigrationMarker(modelId, "history")
                if (byteStore.get("meta", historyMarkerKey) == null) {
                    migrateRows(
                        storeName = "uh:$modelId",
                        identity = { rowKey ->
                            if (!rowKey.isUpdateHistoryRowKey(dataModel.Meta.keyByteSize)) null else {
                                rowKey.copyOfRange(rowKey.size - dataModel.Meta.keyByteSize, rowKey.size) to
                                    rowKey.readInvertedVersion()
                            }
                        },
                        isMarker = { it.isUnserializableChangeLogMarker() || it.isHardDeleteTombstone() },
                    )
                    byteStore.put("meta", historyMarkerKey, byteArrayOf(1))
                }
            }
        }
    }

    init {
        startFlows()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startFlows() {
        super.startFlows()

        launch {
            var clock = HLC()

            storeActorHasStarted.complete(Unit)
            try {
                processStoreActions(readStateAllocations = { model, key ->
                    val prefix = incrementingMapWatermarkPrefix(getDataModelId(model), key.bytes)
                    val collector = StateBackupAllocationCollector(model)
                    var cursor = prefix
                    var includeStart = true
                    while (true) {
                        val row = byteStore.scan("meta", startKey = cursor, includeStart = includeStart,
                            endKey = keyPrefixUpperBound(prefix), includeEnd = false, limit = 1u).singleOrNull() ?: break
                        collector.add(row.first.copyOfRange(prefix.size, row.first.size), row.second)
                        cursor = row.first
                        includeStart = false
                    }
                    collector.snapshot()
                }) { storeAction ->
                    try {
                        var needsFinalSchemaCheck = true
                        var publishHistoryCursorProof: (suspend () -> Unit)? = null
                        suspend fun process(
                            action: StoreAction<*, *, *> = storeAction,
                            prefetchedSnapshots: List<ByteArray?>? = null,
                            preparedSnapshots: MutableMap<Int, DecodedIndexedDbSnapshot>? = null,
                            historyRevisions: IndexedDbHistoryReadRevisions? = null,
                            historyPage: IndexedDbPreparedHistoryPage? = null,
                        ) {
                            @Suppress("UNCHECKED_CAST")
                            when (action.request) {
                                is AddRequest<*> -> processAddRequest(clock, action as AddStoreAction<IsRootDataModel>)
                                is ChangeRequest<*> -> processChangeRequest(clock, action as ChangeStoreAction<IsRootDataModel>)
                                is DeleteRequest<*> -> processDeleteRequest(clock, action as DeleteStoreAction<IsRootDataModel>)
                                is HistoryAllocationsRequest -> {
                                    val request = action.request as HistoryAllocationsRequest
                                    val id = getDataModelId(request.dataModel)
                                    val keyStore = "k:$id"
                                    val key = request.key.bytes
                                    val result = nativeByteStore.transaction(setOf("meta", keyStore), IndexedDbTransactionMode.READONLY) {
                                        val meta = byteStore.get(keyStore, key)?.let(::decodeRecordMeta)
                                        if (meta == null || meta.firstVersion != request.creationVersion) {
                                            throw RequestException("Record lifetime changed during history backup")
                                        }
                                        val currentMaxima = if (meta.lastVersion <= request.toVersion) {
                                            StateBackupAllocationCollector(request.dataModel)
                                        } else null
                                        val current = incrementingMapWatermarkPrefix(id, key)
                                        val history = incrementingMapHistoryPrefix(id, key)
                                        val coverage = history + allocationVersionBytes(ALLOCATION_COVERAGE_VERSION)
                                        suspend fun scanHistoryRange(prefix: ByteArray, limit: ByteArray, process: suspend (ByteArray, ByteArray) -> Unit) {
                                            var cursor = prefix
                                            var inclusive = true
                                            while (true) {
                                                val rows = byteStore.scan("meta", startKey = cursor, includeStart = inclusive,
                                                    endKey = limit, includeEnd = false, limit = 128u)
                                                if (rows.isEmpty()) break
                                                for ((row, value) in rows) process(row, value)
                                                cursor = rows.last().first
                                                inclusive = false
                                            }
                                        }
                                        scanHistoryRange(current, requireNotNull(keyPrefixUpperBound(current))) { row, value ->
                                            val reference = row.copyOfRange(current.size, row.size)
                                            requireAllocationHistoryCoverage(byteStore.get("meta", coverage + reference) != null)
                                            currentMaxima?.add(reference, value)
                                        }
                                        val collector = HistoryAllocationCollector(request.dataModel, meta.firstVersion, request.toVersion, request.maxVersions)
                                        scanHistoryRange(history, allocationHistoryUpperBound(history, request.toVersion)) { row, value ->
                                            collector.addRow(row, history.size, value)
                                        }
                                        // The browser may commit a later revision between these separate native reads.
                                        val stableMaxima = currentMaxima?.takeIf {
                                            byteStore.get(keyStore, key)?.let(::decodeRecordMeta) == meta
                                        }
                                        collector.snapshot(stableMaxima?.snapshot())
                                    }
                                    (action.response as CompletableDeferred<HistoryAllocationsResponse>).complete(HistoryAllocationsResponse(result))
                                }
                                is HistoryBackupCoverageRequest -> {
                                    val request = action.request as HistoryBackupCoverageRequest
                                    val id = getDataModelId(request.dataModel)
                                    val keySize = request.dataModel.Meta.keyByteSize
                                    request.checkCoverage {
                                        nativeByteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { store ->
                                            if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
                                            val cutoff = request.historyCutoff
                                            val directoryCheck = if (cutoff != null && store is IndexedDbBatchKeyProbe) {
                                                PrimaryDirectoryCheck(store, id, keySize)
                                            } else null
                                            verifyPrimaryDirectoryOwners(store, id, keySize, cutoff,
                                                verifyOwnersFromRows = directoryCheck == null)
                                            if (cutoff != null) {
                                                verifyRetainedBackupTransitions(store, id, request.dataModel, cutoff, directoryCheck)
                                                if (keepUpdateHistoryIndex) {
                                                    checkUpdateHistoryIndexEvidence(store, id, keySize, cutoff) { key, version ->
                                                        throw missingIndexedHistorySnapshot(key, version)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    (action.response as CompletableDeferred<HistoryBackupCoverageResponse>).complete(HistoryBackupCoverageResponse)
                                }
                                is VerifyRestoreTargetAbsenceRequest -> {
                                    val request = action.request as VerifyRestoreTargetAbsenceRequest
                                    verifyAbsentRestoreKeys(getDataModelId(request.dataModel), request.keys, request.creations)
                                    (action.response as CompletableDeferred<VerifyRestoreTargetAbsenceResponse>).complete(VerifyRestoreTargetAbsenceResponse)
                                }
                                is GetRequest<*> -> {
                                    needsFinalSchemaCheck = !processGetRequest(action as GetStoreAction<IsRootDataModel>, prefetchedSnapshots, preparedSnapshots)
                                }
                                is GetChangesRequest<*> -> processGetChangesRequest(action as GetChangesStoreAction<IsRootDataModel>, historyPage)
                                is GetUpdatesRequest<*> -> processGetUpdatesRequest(action as GetUpdatesStoreAction<IsRootDataModel>)
                                is ScanRequest<*> -> processScanRequest(action as ScanStoreAction<IsRootDataModel>)
                                is ScanChangesRequest<*> -> processScanChangesRequest(action as ScanChangesStoreAction<IsRootDataModel>)
                                is ScanUpdateHistoryRequest<*>, is GetUpdateHistoryRequest<*>, is VerifiedUpdateHistoryRequest<*> -> {
                                    processScanUpdateHistoryRequest(action as ScanUpdateHistoryStoreAction<IsRootDataModel>, historyRevisions) {
                                        publishHistoryCursorProof = it
                                    }
                                }
                                is ScanUpdatesRequest<*> -> processScanUpdatesRequest(action as ScanUpdatesStoreAction<IsRootDataModel>)
                                is UpdateResponse<*> -> processUpdateResponse(action as ProcessUpdateResponseStoreAction<IsRootDataModel>)
                                else -> throw TypeException("Unknown request type ${action.request}")
                            }
                        }

                        if (storeAction.request.requestExecutionKind == RequestExecutionKind.Mutation) {
                            byteStore.transaction(
                                setOf("meta", CommitJournalStoreName),
                                IndexedDbTransactionMode.READWRITE,
                            ) {
                                if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
                                val persistedClockBytes = byteStore.get("meta", CommitClockMetadataKey)
                                val persistedClock = persistedClockBytes?.readBigEndianULong()
                                val sourceVersion = (storeAction.request as? UpdateResponse<*>)?.update?.version
                                val next = nextMutationClock(clock, maxOf(persistedClock ?: 0uL, sourceVersion ?: 0uL))
                                if (sourceVersion == null) requireSafeUpdateVersion(next.timestamp)
                                clock = next
                                mutationClock = clock
                                journalSequence = 0u
                                val knownJournal = lastDrainedJournalClock?.takeIf { it.bytes.contentEquals(persistedClockBytes) }
                                mutationJournalScope = MutationJournalScope(
                                    caughtUp = knownJournal != null,
                                    journalWasEmpty = knownJournal?.journalEmpty == true,
                                    singleRecord = when (val request = storeAction.request) {
                                        is AddRequest<*> -> request.objects.size == 1
                                        is ChangeRequest<*> -> request.objects.size == 1
                                        is DeleteRequest<*> -> request.keys.size == 1
                                        else -> false
                                    },
                                )
                                try {
                                    process()
                                } finally {
                                    mutationJournalScope = null
                                }
                            }
                        } else {
                            // Schema transitions can run in another browser context while this
                            // multi-read request suspends. Do not publish values decoded across it.
                            val getRequest = storeAction.request as? GetRequest<*>
                            // Read the revision and bounded current heads together. Validate
                            // before decoding; the final check still guards publication.
                            val projection = getRequest?.let { it.dataModel.requiredReadSelection(it.select, it.where, it.aggregations) }
                            val prepareProjection = getRequest != null && getRequest.keys.size in 2..256 && isNarrowSnapshotSelection(getRequest.dataModel, projection)
                            var preparedRows: MutableMap<Int, DecodedIndexedDbSnapshot>? = null
                            val guardedHeads = if (nativeByteStore is IndexedDbSchemaReadStore && getRequest != null &&
                                getRequest.toVersion == null && getRequest.keys.size in 1..256 && storeAction.onFlowSnapshotBoundary == null
                            ) {
                                val keys = getRequest.keys.map { it.bytes }
                                if (prepareProjection) {
                                    var knownSchema = false
                                    nativeByteStore.mapRecordsWithSchemaRevision("k:${getDataModelId(getRequest.dataModel)}", keys) { index, bytes ->
                                        if (index == 0) {
                                            knownSchema = bytes != null && bytes.contentEquals(schemaSnapshot?.validatedReadRevision)
                                            bytes
                                        } else if (knownSchema && bytes != null && bytes.size >= PREPARED_SNAPSHOT_MIN_BYTES) {
                                            val selected = prepareNarrowSnapshot(getRequest.dataModel, bytes, checkNotNull(projection))
                                            if (selected == null) bytes else {
                                                val rows = preparedRows ?: HashMap<Int, DecodedIndexedDbSnapshot>().also { preparedRows = it }
                                                rows[index - 1] = selected
                                                null
                                            }
                                        } else bytes
                                    }
                                } else nativeByteStore.getRecordsWithSchemaRevision("k:${getDataModelId(getRequest.dataModel)}", keys)
                            } else null
                            val startingSchemaRevision = guardedHeads?.let { rows ->
                                if (schemaSnapshot?.matches(nativeByteStore, rows[0]) == false) {
                                    throw RequestException(StaleSchemaMessage)
                                }
                                schemaSnapshot?.validatedReadRevision
                            }
                            suspend fun readAttempt(
                                prefetched: List<ByteArray?>? = null,
                                prepared: MutableMap<Int, DecodedIndexedDbSnapshot>? = null,
                                historyRevisions: IndexedDbHistoryReadRevisions? = null,
                                historyPage: IndexedDbPreparedHistoryPage? = null,
                            ): IsResponse {
                                publishHistoryCursorProof = null
                                val response = CompletableDeferred<IsResponse>()
                                @Suppress("UNCHECKED_CAST")
                                val readAction = StoreAction(
                                    storeAction.request as IsStoreRequest<IsRootDataModel, IsResponse>, response,
                                    storeAction.onBeforeReadContext, storeAction.onFlowSnapshotBoundary.takeIf { storeAction.isFlowSnapshotRead },
                                    storeAction.executionContext,
                                ).withScanCapture(storeAction.scanCapture)
                                process(readAction, prefetched, prepared, historyRevisions, historyPage)
                                val result = response.await()
                                // Complete heads and their schema came from one native snapshot.
                                // Legacy table fallbacks and other multi-read paths still need a final schema guard.
                                if (prefetched != null && needsFinalSchemaCheck &&
                                    schemaSnapshot?.matchesReadRevision(nativeByteStore, startingSchemaRevision) == false
                                ) throw RequestException(StaleSchemaMessage)
                                return result
                            }
                            val fromNativeSnapshot = guardedHeads?.let { rows ->
                                val result = readAttempt(rows.subList(1, rows.size), preparedRows)
                                result.takeUnless { needsFinalSchemaCheck }
                            } ?: getRequest?.takeIf { storeAction.onFlowSnapshotBoundary == null }
                                ?.let { readHistoricPointInNativeSnapshot(it) }
                            val historyModelId = (storeAction.request as? IsUpdateHistoryRequest<*>)?.let {
                                getDataModelId(it.dataModel)
                            }
                            val result = if (storeAction.onFlowSnapshotBoundary != null) {
                                // The journal and response must describe the same accepted
                                // revision; a peer can commit between their native reads.
                                val (boundary, snapshot) = readAtStableRevision(
                                    startingSchemaRevision, fenceFinalAttempt = !storeAction.isFlowSnapshotRead,
                                    historyModelId = historyModelId,
                                ) { underWriterFence, historyRevisions, _ ->
                                    if (underWriterFence) drainExternalCommits() else pollExternalCommits()
                                    val boundary = createFlowSnapshotBoundary()
                                    beforeFlowSnapshotRead?.invoke(underWriterFence)
                                    boundary to readAttempt(historyRevisions = historyRevisions)
                                }
                                checkNotNull(storeAction.onFlowSnapshotBoundary)(boundary)
                                snapshot
                            } else fromNativeSnapshot ?: readAtStableRevision(
                                startingSchemaRevision, historyModelId = historyModelId,
                                openingHistoryPage = (storeAction.request as? GetChangesRequest<*>)?.let { prepareHistoryPage(it) },
                            ) { _, historyRevisions, historyPage ->
                                // Acquire all records again when a legacy fallback or referenced
                                // filter needed reads outside the co-read snapshot.
                                readAttempt(historyRevisions = historyRevisions, historyPage = historyPage)
                            }
                            // A discarded read must not replace evidence for a previously issued cursor.
                            publishHistoryCursorProof?.invoke()
                            @Suppress("UNCHECKED_CAST")
                            (storeAction.response as CompletableDeferred<IsResponse>).complete(result)
                        }
                    } catch (e: CancellationException) {
                        if (currentCoroutineContext().isActive) {
                            storeAction.response.completeExceptionally(e)
                        } else {
                            storeAction.response.cancel(e)
                            throw e
                        }
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        storeAction.response.completeExceptionally(e)
                    }
                }
            } finally {
                while (!storeChannel.isEmpty) {
                    val pending = storeChannel.tryReceive().getOrNull() ?: break
                    pending.response.completeExceptionally(CancellationException("Datastore closing"))
                }
            }
        }
    }

    internal val updateHistoryScanIntegrity = UpdateHistoryScanIntegrity()
    internal var beforeUpdateHistoryPageVerification: (suspend () -> Unit)? = null

    override suspend fun verifyUpdateHistoryIndex(dataModelId: UInt): Boolean =
        executeIndexMaintenance(dataModelId) { checkUpdateHistoryIndex(it, repair = false) }

    override suspend fun repairUpdateHistoryIndex(dataModelId: UInt) {
        executeIndexMaintenance(dataModelId) { checkUpdateHistoryIndex(it, repair = true) }
    }

    private suspend fun hasRetainedLifetimeAt(
        store: IndexedDbByteStore, modelId: UInt, key: ByteArray, version: ULong,
    ): Boolean {
        val creation = store.get("k:$modelId", key)?.let(::decodeRecordMeta)?.firstVersion
        return hasRetainedLifetimeAt(store, modelId, key, version, creation)
    }

    private suspend fun hasRetainedLifetimeAt(
        store: IndexedDbByteStore, modelId: UInt, key: ByteArray, version: ULong, creation: ULong?,
    ): Boolean {
        return creation?.let { it <= version } == true || keepAllVersions &&
            store.readHistoricSnapshotBytes("ht:$modelId", key, version) != null
    }

    internal suspend fun sameHistoryPayload(
        modelId: UInt, key: ByteArray, version: ULong, indexed: ByteArray, retained: ByteArray,
    ): Boolean {
        if (indexed.contentEquals(retained)) return true
        // Legacy sensitive-field migrations encrypted the two copies independently.
        if (!sensitiveFields.isEncryptedChangeLogPayload(indexed) && !sensitiveFields.isEncryptedChangeLogPayload(retained)) {
            return false
        }
        return try {
            val first = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, key, version, indexed)
            val second = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, key, version, retained)
            first.contentEquals(second)
        } catch (failure: Throwable) {
            failure.rethrowIfFatal()
            false
        }
    }

    private fun changeReproducesSnapshot(
        model: IsRootDataModel,
        previous: ValuesWithMetaData<IsRootDataModel>?,
        current: ValuesWithMetaData<IsRootDataModel>,
        changes: List<IsChange>,
    ): Boolean {
        val isDeleted = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: (previous?.isDeleted == true)
        val values = model.fromReplicationChanges(null, previous?.values?.toChanges().orEmpty().toList() + changes)
        return isDeleted == current.isDeleted && values.hasSameHistoryBackupValues(current.values)
    }

    internal suspend fun validateHistoryPayloadAgainstSnapshots(
        store: IndexedDbByteStore, modelId: UInt, key: ByteArray, version: ULong, payload: ByteArray,
        requireSnapshot: Boolean = true,
    ) {
        val model = dataModelsById.getValue(modelId)
        val snapshotStore = "ht:$modelId"
        val message = "IndexedDB change payload does not reproduce the retained snapshot for ${Bytes(key)} at version $version"
        try {
            val current = readHistoricRecordDecrypted(store, model, snapshotStore, key, version, null, requireExactVersion = true)
            if (current == null) {
                if (requireSnapshot) throw StorageException(message)
                return
            }
            val previous = if (current.firstVersion == version) null else {
                readHistoricRecordDecrypted(store, model, snapshotStore, key, version - 1uL, null)
            }
            validateHistoryPayload(modelId, model, key, current, previous, payload)
        } catch (failure: Throwable) {
            failure.rethrowIfFatal()
            if (failure is StorageException) throw failure
            throw StorageException(message, failure)
        }
    }

    private suspend fun validateHistoryPayload(
        modelId: UInt, model: IsRootDataModel, key: ByteArray,
        current: ValuesWithMetaData<IsRootDataModel>, previous: ValuesWithMetaData<IsRootDataModel>?, payload: ByteArray,
    ) {
        val version = current.lastVersion
        val creating = current.firstVersion == version
        if (creating && payload.isUnserializableChangeLogMarker()) return
        val message = "IndexedDB change payload does not reproduce the retained snapshot for ${Bytes(key)} at version $version"
        try {
            val plain = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, key, version, payload)
            val changes = normalizeReplicationChanges(decodeStoredVersionedChange(model, plain, key, version).changes.single().changes)
            if ((ObjectCreate in changes) != creating || !creating && previous?.firstVersion != current.firstVersion ||
                !changeReproducesSnapshot(model, previous, current, changes)
            ) {
                throw StorageException(message)
            }
        } catch (failure: Throwable) {
            failure.rethrowIfFatal()
            if (failure is StorageException) throw failure
            throw StorageException(message, failure)
        }
    }

    internal suspend fun hardDeleteIndexRepairs(
        store: IndexedDbByteStore, modelId: UInt, key: ByteArray, version: ULong, includeKeyIndex: Boolean = true,
    ): List<IndexedDbWriteOperation> = buildList {
        val versionRow = createUpdateHistoryRowKey(version, key)
        if (store.get("uh:$modelId", versionRow)?.isHardDeleteTombstone() != true) {
            add(IndexedDbWriteOperation.Put("uh:$modelId", versionRow, byteArrayOf(1)))
            add(IndexedDbWriteOperation.Put("meta", updateHistoryReplayRevisionKey(modelId), Uuid.random().toByteArray()))
        }
        if (includeKeyIndex) {
            val keyRow = createHardDeleteHistoryRowKey(key, version)
            if (store.get("hdk:$modelId", keyRow)?.isHardDeleteTombstone() != true) {
                add(IndexedDbWriteOperation.Put("hdk:$modelId", keyRow, byteArrayOf(1)))
            }
        }
    }

    private fun missingIndexedHistorySnapshot(key: ByteArray, version: ULong) =
        StorageException("IndexedDB update-history revision $version for ${Bytes(key)} has no retained snapshot")

    private suspend fun checkUpdateHistoryIndexEvidence(
        store: IndexedDbByteStore,
        modelId: UInt,
        keySize: Int,
        toVersion: ULong = ULong.MAX_VALUE,
        checkHardDelete: (suspend (ByteArray, ULong, ByteArray) -> Unit)? = null,
        missingSnapshot: (ByteArray, ULong) -> Unit,
    ) {
        val context = currentCoroutineContext()
        val history = "uh:$modelId"
        val start = (ULong.MAX_VALUE - toVersion).toBigEndianBytes()
        // Backup only needs a payload to distinguish a hard deletion from a missing snapshot.
        // The writer fence holds across the key walk, snapshot probes and these rare point reads.
        val keysOnly = checkHardDelete == null && store is IndexedDbKeyReadStore
        val revisions = ArrayList<Pair<ByteArray, ULong>>(32)
        suspend fun checkSnapshots() {
            if (revisions.isEmpty()) return
            val rows = revisions.map { (key, version) -> createHistoricSnapshotRowKey(key, version) }
            val present = store.probeKeys(listOf("ht:$modelId"), rows.map { IndexedDbKeyProbe(it, exact = true) })
            for ((index, exists) in present.withIndex()) {
                if (exists) continue
                val (key, version) = revisions[index]
                if (keysOnly && store.get(history, createUpdateHistoryRowKey(version, key))?.isHardDeleteTombstone() == true) continue
                if (hasRetainedLifetimeAt(store, modelId, key, version)) missingSnapshot(key, version)
            }
            revisions.clear()
        }
        suspend fun checkRow(row: ByteArray, marker: ByteArray?): Boolean {
            context.ensureActive()
            if (!row.isUpdateHistoryRowKey(keySize)) return true
            val version = row.readInvertedVersion()
            val key = row.copyOfRange(ULong.SIZE_BYTES, row.size)
            if (marker != null && marker.isHardDeleteTombstone()) {
                checkHardDelete?.invoke(key, version, marker)
            } else if (keepAllVersions) {
                revisions.add(key to version)
                if (revisions.size == 32) checkSnapshots()
            }
            return true
        }
        if (keysOnly) {
            store.scanKeyRange(history, start) { row -> checkRow(row, null) }
        } else {
            store.scanInBatches(history, startKey = start, targetLimit = UInt.MAX_VALUE, process = ::checkRow)
        }
        checkSnapshots()
    }

    internal suspend fun checkUpdateHistoryIndex(
        modelId: UInt, repair: Boolean, scope: UpdateHistoryVerificationScope? = null,
    ): Boolean =
        nativeByteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { store ->
            if (schemaSnapshot == null || !keepUpdateHistoryIndex) {
                throw RequestException("Index maintenance requires a ready update-history index")
            }
            if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
            val model = dataModelsById.getValue(modelId)
            val keySize = model.Meta.keyByteSize
            val context = currentCoroutineContext()
            val historyStore = "uh:$modelId"
            val hardDeleteStore = "hdk:$modelId"
            var complete = true
            suspend fun writeRepairs(operations: List<IndexedDbWriteOperation>) {
                store.writeBatch(operations + listOf(
                    IndexedDbWriteOperation.Put("meta", TransactionRevisionKey, Uuid.random().toByteArray()),
                    IndexedDbWriteOperation.Put("meta", updateHistoryReplayRevisionKey(modelId), Uuid.random().toByteArray()),
                ))
            }
            data class ExpectedEvent(val key: ByteArray, val version: ULong, val fallbackPayload: ByteArray?, val snapshot: ByteArray? = null) {
                val row = createUpdateHistoryRowKey(version, key)
            }
            val entries = ArrayList<ExpectedEvent>(32)
            var previousSnapshot: ValuesWithMetaData<IsRootDataModel>? = null
            suspend fun checkBatch() {
                if (entries.isEmpty()) return
                val existing = store.getBatch(historyStore, entries.map { it.row })
                val retainedChanges = if (scope == null || repair) {
                    store.getBatch("c:$modelId", entries.map { createChangeLogRowKey(it.key, it.version) })
                } else emptyList()
                val inserts = mutableListOf<IndexedDbWriteOperation>()
                for ((index, event) in entries.withIndex()) {
                    val actual = existing[index]
                    val retained = retainedChanges.getOrNull(index)
                    val isDeletion = event.fallbackPayload?.isHardDeleteTombstone() == true
                    val creationFallback = event.fallbackPayload?.isUnserializableChangeLogMarker() == true &&
                        (actual?.isUnserializableChangeLogMarker() == true || retained?.isUnserializableChangeLogMarker() == true)
                    val differs = !isDeletion && !creationFallback && actual != null && retained != null &&
                        !sameHistoryPayload(modelId, event.key, event.version, actual, retained)
                    val needsRepair = actual == null || isDeletion && !actual.isHardDeleteTombstone() || differs
                    val payload = if (needsRepair) retained ?: event.fallbackPayload else actual
                    if (event.snapshot != null) {
                        val current = decodeCurrentSnapshotRecord(model, event.key, event.snapshot, select = null, allowEmptyDeletedSnapshot = true) { qualifier, value ->
                            sensitiveFields.decryptValueIfNeeded(modelId, event.key, qualifier, value)
                        } ?: throw StorageException("Invalid retained IndexedDB snapshot for ${Bytes(event.key)}")
                        val previous = previousSnapshot?.takeIf { it.key == current.key }
                        previousSnapshot = current
                        if (payload != null && (!needsRepair || repair)) {
                            try {
                                validateHistoryPayload(modelId, model, event.key, current, previous, payload)
                            } catch (failure: StorageException) {
                                complete = false
                                if (repair) throw failure
                                continue
                            }
                        }
                    }
                    if (!needsRepair) continue
                    complete = false
                    if (!repair) continue
                    if (retained != null && isDeletion) {
                        throw StorageException("IndexedDB change conflicts with a hard delete at version ${event.version}")
                    }
                    if (payload == null) throw StorageException("Missing IndexedDB change for ${Bytes(event.key)} at version ${event.version}")
                    inserts += IndexedDbWriteOperation.Put(historyStore, event.row, payload)
                }
                entries.clear()
                if (inserts.isNotEmpty()) {
                    writeRepairs(inserts)
                }
            }

            if (scope == null) {
                verifyPrimaryDirectoryOwners(store, modelId, keySize, ULong.MAX_VALUE.takeIf { keepAllVersions })
            }
            // Only finite history queries rely on the version index for ordinary live records.
            if (keepAllVersions) {
                if (scope != null) {
                    verifyScopedChangeSnapshots(store, modelId, keySize, scope)
                }
                verifyRetainedCreationSnapshots(store, modelId, keySize, scope?.toVersion ?: ULong.MAX_VALUE, scope)
                var previousKey: ByteArray? = null
                var creation: ULong? = null
                val recordPrefix = scope?.key?.let(::createObjectRowKeyPrefix)
                store.scanInBatches(
                    "ht:$modelId", startKey = recordPrefix, endKey = recordPrefix?.let(::keyPrefixUpperBound),
                    includeEnd = false, reverse = scope == null, targetLimit = UInt.MAX_VALUE,
                ) { row, snapshot ->
                    context.ensureActive()
                    val key = recordKeyFromVersionedRow(row, keySize) ?: return@scanInBatches true
                    val version = row.readTrailingInvertedVersion()
                    if (scope?.includes(key, version) == false) return@scanInBatches true
                    checkSnapshotRevision(row, snapshot)
                    if (scope == null && !previousKey.contentEquals(key)) {
                        creation = store.get("k:$modelId", key)?.let(::decodeRecordMeta)?.firstVersion
                        previousKey = key
                    }
                    val storedCreation = decodeRecordMeta(snapshot).firstVersion
                    if (scope == null && storedCreation != creation) {
                        throw StorageException("Retained IndexedDB snapshot does not match the directory for ${Bytes(key)}")
                    }
                    val fallback = unserializableChangeLogMarker.takeIf { storedCreation == version }
                    entries += ExpectedEvent(key, version, fallback, snapshot.takeIf { scope == null })
                    if (entries.size == 32) checkBatch()
                    true
                }
            }
            val scopedKey = scope?.key
            store.scanInBatches(
                hardDeleteStore, startKey = scopedKey, endKey = scopedKey?.let(::keyPrefixUpperBound),
                includeEnd = false, targetLimit = UInt.MAX_VALUE, fixedRowBytes = keySize + ULong.SIZE_BYTES + 1,
            ) { row, marker ->
                context.ensureActive()
                if (row.size != keySize + ULong.SIZE_BYTES || !marker.isHardDeleteTombstone()) return@scanInBatches true
                val key = row.copyOf(keySize)
                val version = row.readTrailingInvertedVersion()
                if (scope?.includes(key, version) != false && !hasRetainedLifetimeAt(store, modelId, key, version)) {
                    entries += ExpectedEvent(key, version, marker)
                    if (entries.size == 32) checkBatch()
                }
                true
            }
            checkBatch()

            // Catch-up scans depend on the per-key deletion index. The replication
            // tombstone independently identifies the latest retained deletion.
            store.scanInBatches(
                "hd:$modelId", startKey = scopedKey, endKey = scopedKey, targetLimit = UInt.MAX_VALUE,
                fixedRowBytes = keySize + ULong.SIZE_BYTES,
            ) { key, value ->
                context.ensureActive()
                if (key.size != keySize) return@scanInBatches true
                if (value.size != ULong.SIZE_BYTES) {
                    if (scope == null) {
                        if (repair) throw StorageException("Invalid IndexedDB replication tombstone version for ${Bytes(key)}")
                        complete = false
                    }
                    return@scanInBatches true
                }
                val version = value.readTombstoneVersion()
                if (scope?.includes(key, version) == false || hasRetainedLifetimeAt(store, modelId, key, version)) return@scanInBatches true
                val repairs = hardDeleteIndexRepairs(store, modelId, key, version, includeKeyIndex = scope == null)
                if (repairs.isNotEmpty()) {
                    complete = false
                    if (repair) {
                        if (store.get("c:$modelId", createChangeLogRowKey(key, version)) != null) {
                            throw StorageException("IndexedDB change conflicts with a hard delete at version $version")
                        }
                        writeRepairs(repairs)
                    }
                }
                true
            }
            if (scope == null) {
                // After tombstone compaction the two indexes are the remaining evidence.
                // Audit both directions so key-ordered catch-up can recover too.
                checkUpdateHistoryIndexEvidence(store, modelId, keySize, checkHardDelete = { key, version, marker ->
                    val keyRow = createHardDeleteHistoryRowKey(key, version)
                    if (store.get(hardDeleteStore, keyRow)?.isHardDeleteTombstone() != true &&
                        !hasRetainedLifetimeAt(store, modelId, key, version)
                    ) {
                        complete = false
                        if (repair) {
                            if (store.get("c:$modelId", createChangeLogRowKey(key, version)) != null) {
                                throw StorageException("IndexedDB change conflicts with a hard delete at version $version")
                            }
                            writeRepairs(listOf(IndexedDbWriteOperation.Put(hardDeleteStore, keyRow, marker)))
                        }
                    }
                }) { key, version ->
                    complete = false
                    if (repair) throw missingIndexedHistorySnapshot(key, version)
                }
            }
            complete
        }

    override suspend fun verifySecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = false)

    override suspend fun repairSecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = true)

    override suspend fun processSecondaryIndexMaintenance(dataModelId: UInt, repair: Boolean): SecondaryIndexCheck =
        nativeByteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) {
            val schema = schemaSnapshot ?: throw RequestException("Index maintenance requires an open IndexedDB datastore")
            if (!schema.matches(nativeByteStore)) throw RequestException(StaleSchemaMessage)
            val model = dataModelsById.getValue(dataModelId)
            val indexes = model.Meta.indexes.orEmpty()
            val currentIndex = "i:$dataModelId"
            var missingCurrent = 0L
            var missingHistoric = 0L
            var expectedEntriesPresent = 0L
            backfillIndexRows(model, indexes, emptyList(), replaceAll = false, verifyBatch = { batch ->
                val current = batch.filterIsInstance<IndexedDbWriteOperation.Put>().filter { it.storeName == currentIndex }
                val owners = byteStore.getBatch(currentIndex, current.map { it.key })
                current.forEachIndexed { index, entry ->
                    val owner = owners[index]
                    if (owner != null) expectedEntriesPresent++
                    if (!owner.contentEquals(entry.value)) missingCurrent++
                }
                for (entry in batch.filterIsInstance<IndexedDbWriteOperation.Put>()) {
                    if (entry.storeName != "hi:$dataModelId") continue
                    val base = entry.key.copyOf(entry.key.size - ULong.SIZE_BYTES)
                    val existing = byteStore.firstRowOfSize(entry.storeName, entry.key.size, entry.key, keyPrefixUpperBound(base),
                        acceptValue = ByteArray::isHistoricIndexMarker)
                    if ((existing?.second?.singleOrNull() == 1.toByte()) != (entry.value.single() == 1.toByte())) missingHistoric++
                }
            })
            val unexpectedHistoric = if (keepAllVersions) {
                val (missingCleanup, unexpected) = verifyStoredHistoricalIndexRows(dataModelId, model)
                missingHistoric += missingCleanup
                unexpected
            } else 0L
            var currentEntries = 0L
            byteStore.scanKeyRange(currentIndex) {
                currentEntries++
                true
            }
            val result = SecondaryIndexCheck(missingCurrent, missingHistoric, currentEntries - expectedEntriesPresent, unexpectedHistoric)
            if (repair && !result.isComplete) {
                // Invalidate coverage and fence readers together, before clearing any index rows.
                byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Put("meta", indexRebuildMetadataKey(dataModelId), migrationTargetIdentity(model)),
                    IndexedDbWriteOperation.Delete("meta", secondaryIndexCoverageKey(dataModelId)),
                ))
                afterSecondaryIndexRepairFence?.invoke()
                backfillIndexRows(model, indexes, emptyList(), replaceAll = true)
                byteStore.writeBatch(indexPublicationOperations(dataModelId))
                schemaSnapshot = nativeByteStore.captureSchemaSnapshot(dataModelsById.keys)
            }
            result
        }

    private suspend fun verifyStoredHistoricalIndexRows(modelId: UInt, model: IsRootDataModel): Pair<Long, Long> {
        val keySize = model.Meta.keyByteSize
        val indexes = model.Meta.indexes.orEmpty().map { index ->
            Triple(createIndexKeyPrefix(index.referenceStorageByteArray.bytes), index, model.requiredIndexReadSelection(index))
        }
        val cleanupKeys = ArrayList<ByteArray>(128)
        var missing = 0L
        var unexpected = 0L
        suspend fun countBatch() {
            missing += byteStore.getBatch("hik:$modelId", cleanupKeys).count { it == null }
            cleanupKeys.clear()
        }
        byteStore.scanInBatches("hi:$modelId", targetLimit = UInt.MAX_VALUE) { row, marker ->
            val ownerOffset = row.size - ULong.SIZE_BYTES - keySize
            val scope = indexes.firstOrNull { (prefix, _, _) ->
                ownerOffset > prefix.size && row.matchesRangePart(0, prefix)
            }
            if (scope == null || !marker.isHistoricIndexMarker()) {
                unexpected++
                return@scanInBatches true
            }
            val (prefix, index, select) = scope
            val indexedValue = row.copyOfRange(prefix.size, ownerOffset + keySize)
            if (resolveIndexValueSize(indexedValue, keySize, index.indexPartCount) == null) {
                unexpected++
                return@scanInBatches true
            }
            val owner = row.copyOfRange(ownerOffset, ownerOffset + keySize)
            cleanupKeys += createHistoricCleanupRowKey(owner, row)
            if (cleanupKeys.size == 128) countBatch()
            val snapshot = readHistoricRecordDecrypted(byteStore, model, "ht:$modelId", owner, row.readTrailingInvertedVersion(), select)
            val active = marker[0] == 1.toByte()
            if (snapshot == null || ((active || !snapshot.isDeleted) &&
                index.matchesIndexEntry(snapshot.values, owner, indexedValue) != active)) {
                unexpected++
            }
            true
        }
        countBatch()
        return missing to unexpected
    }

    internal suspend fun backfillIndexRows(
        dataModel: IsRootDataModel,
        indexesToIndex: List<IsIndexable>,
        retiredIndexes: List<IsIndexable>,
        replaceAll: Boolean,
        verifyBatch: (suspend (List<IndexedDbWriteOperation>) -> Unit)? = null,
    ) {
        val modelId = getDataModelId(dataModel)
        val keyStoreName = "k:$modelId"
        val indexStoreName = "i:$modelId"
        val historicIndexStoreName = "hi:$modelId"
        val historicIndexCleanupStoreName = "hik:$modelId"
        val indexReferences = indexesToIndex.map { it.referenceStorageByteArray.bytes }
        val indexPrefixes = indexReferences.map(::createIndexKeyPrefix)
        val operations = mutableListOf<IndexedDbWriteOperation>()

        suspend fun flush() {
            if (operations.isEmpty()) return
            val batch = operations.toList()
            if (verifyBatch == null) byteStore.writeBatch(batch) else verifyBatch(batch)
            operations.clear()
        }

        suspend fun deleteRows(store: String, start: ByteArray? = null, end: ByteArray? = null, matches: (ByteArray) -> Boolean) {
            byteStore.scanKeyRange(store, start, end) { key ->
                if (matches(key)) operations += IndexedDbWriteOperation.Delete(store, key)
                if (operations.size >= 500) flush()
                true
            }
            flush()
        }

        if (verifyBatch != null) {
            check(!replaceAll && retiredIndexes.isEmpty())
        } else if (replaceAll) {
            deleteRows(indexStoreName) { true }
            if (keepAllVersions) {
                deleteRows(historicIndexStoreName) { true }
                deleteRows(historicIndexCleanupStoreName) { true }
            }
        } else {
            val affectedPrefixes = indexPrefixes + retiredIndexes.map { createIndexKeyPrefix(it.referenceStorageByteArray.bytes) }
            for (prefix in affectedPrefixes) {
                val end = prefix.nextByteInSameLength()
                deleteRows(indexStoreName, prefix, end) { true }
                if (keepAllVersions) deleteRows(historicIndexStoreName, prefix, end) { true }
            }
            if (keepAllVersions) {
                val keyLength = dataModel.Meta.keyByteSize
                val lengthPrefix = keyLength.toVarBytes()
                val scopeSize = lengthPrefix.size + keyLength
                deleteRows(historicIndexCleanupStoreName) { cleanupKey ->
                    // The scoped key identifies the target. The duplicated value may be stale.
                    cleanupKey.matchesRangePart(0, lengthPrefix) && affectedPrefixes.any { prefix ->
                        cleanupKey.size >= scopeSize + prefix.size + keyLength + ULong.SIZE_BYTES &&
                            cleanupKey.matchesRangePart(scopeSize, prefix)
                    }
                }
            }
        }
        if (indexesToIndex.isEmpty()) return

        fun CurrentStateStoragePlan.filteredIndexRows(): List<ByteArray> =
            indexRows.filter { rowKey ->
                indexPrefixes.any { prefix ->
                    rowKey.matchesRangePart(0, prefix, sourceLength = rowKey.size, length = prefix.size)
                }
            }

        byteStore.scanInBatches(storeName = keyStoreName, targetLimit = UInt.MAX_VALUE) { keyBytes, snapshot ->
            if (keyBytes.size != dataModel.Meta.keyByteSize) return@scanInBatches true
            val current = decodeCurrentSnapshotRecord(
                dataModel = dataModel,
                keyBytes = keyBytes,
                snapshot = snapshot,
                select = null,
                decryptValue = { qualifier, value -> sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value) },
            ) ?: readRecordDecrypted(byteStore, dataModel, keyStoreName, "t:$modelId", keyBytes, null)
                ?: return@scanInBatches true
            if (current.isDeleted) return@scanInBatches true

            val plan = createStoragePlan(dataModel, modelId, keyBytes, current.values, sensitiveFields)
            val rows = plan.filteredIndexRows()
            for (indexRow in if (verifyBatch == null) rows else rows.distinctBy(::Bytes)) {
                operations.put(indexStoreName, indexRow, keyBytes)
            }
            if (operations.size >= 500) flush()
            true
        }

        if (keepAllVersions) {
            // The inverted version suffix puts each record's oldest snapshot first in reverse order.
            var currentHistoricKey: ByteArray? = null
            var previousRowsByKey = emptyMap<Bytes, ByteArray>()
            byteStore.scanInBatches(storeName = "ht:$modelId", reverse = true, targetLimit = UInt.MAX_VALUE) { rowKey, snapshot ->
                val keyBytes = recordKeyFromVersionedRow(rowKey, dataModel.Meta.keyByteSize) ?: return@scanInBatches true
                checkSnapshotRevision(rowKey, snapshot)
                if (!keyBytes.contentEquals(currentHistoricKey)) {
                    currentHistoricKey = keyBytes
                    previousRowsByKey = emptyMap()
                }
                val version = rowKey.readTrailingInvertedVersion()
                val currentRowsByKey = mutableMapOf<Bytes, ByteArray>()
                val (meta, storageRows) = decodeHistoricSnapshot(snapshot)
                if (!meta.isDeleted) {
                    val values = decodeStorageRowsToValues(
                        dataModel = dataModel,
                        rows = storageRows.map { (qualifier, value) ->
                            qualifier to sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
                        },
                        select = null,
                    )
                    if (values != null) {
                        val plan = createStoragePlan(dataModel, modelId, keyBytes, values, sensitiveFields)
                        for (indexRow in plan.filteredIndexRows()) {
                            currentRowsByKey[Bytes(indexRow)] = indexRow
                        }
                    }
                }

                val removedRows = previousRowsByKey
                    .filterKeys { it !in currentRowsByKey }
                    .values
                    .toList()
                if (removedRows.isNotEmpty() && (verifyBatch == null || !meta.isDeleted)) {
                    operations.addHistoricIndexRows(
                        historicIndexStoreName,
                        historicIndexCleanupStoreName,
                        keyBytes,
                        removedRows,
                        version,
                        active = false,
                    )
                }
                if (currentRowsByKey.isNotEmpty()) {
                    operations.addHistoricIndexRows(
                        historicIndexStoreName,
                        historicIndexCleanupStoreName,
                        keyBytes,
                        currentRowsByKey.values.toList(),
                        version,
                        active = true,
                    )
                }
                previousRowsByKey = currentRowsByKey

                if (operations.size >= 500) flush()
                true
            }
        }

        flush()
    }

    override suspend fun compactReplicationTombstones(upToVersionInclusive: ULong) {
        check(currentTransaction(this) == null) { "Tombstone compaction cannot run inside a transaction" }
        byteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) {
            if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
        }
        for ((modelId, model) in dataModelsById) {
            val storeName = "hd:$modelId"
            var nextStart: ByteArray? = null
            while (true) {
                val rows = byteStore.scan(
                    storeName = storeName,
                    startKey = nextStart,
                    includeStart = false,
                    limit = 256u,
                )
                if (rows.isEmpty()) break
                replicationTombstoneCompactionAfterScan?.invoke(modelId)
                byteStore.transaction(setOf("meta", storeName), IndexedDbTransactionMode.READWRITE) { store ->
                    if (!isSchemaCurrent()) throw RequestException(StaleSchemaMessage)
                    val operations = mutableListOf<IndexedDbWriteOperation>()
                    for ((key, _) in rows) {
                        if (key.size != model.Meta.keyByteSize) continue
                        val currentValue = store.get(storeName, key) ?: continue
                        val version = currentValue.readTombstoneVersion()
                        if (version > upToVersionInclusive) continue
                        val creation = store.get("k:$modelId", key)?.let(::decodeRecordMeta)?.firstVersion
                        if (creation == null) requireAbsentRecord(store, modelId, key)
                        if (retainsRestoreDeletions && !hasRetainedLifetimeAt(store, modelId, key, version, creation)) {
                            if (keepUpdateHistoryIndex) {
                                val repairs = hardDeleteIndexRepairs(store, modelId, key, version)
                                if (repairs.isNotEmpty() && store.get("c:$modelId", createChangeLogRowKey(key, version)) != null) {
                                    throw StorageException("IndexedDB change conflicts with a hard delete at version $version")
                                }
                                operations += repairs
                            }
                            store.retainRestoreDeletion(operations, modelId, key, version)
                        }
                        operations += IndexedDbWriteOperation.Delete(storeName, key)
                    }
                    if (operations.isNotEmpty()) {
                        operations += IndexedDbWriteOperation.Put("meta", TransactionRevisionKey, Uuid.random().toByteArray())
                        store.writeBatch(operations)
                    }
                }
                nextStart = rows.last().first
            }
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            if (!startClosingDataStore()) return@withContext
            try {
                byteStore.setExternalCommitListener(null)
                journalPollingJob?.cancelAndJoin()
                externalCommitDrainJob?.cancelAndJoin()
            } finally {
                try {
                    cancelAndJoinDataStoreScope()
                } finally {
                    try {
                        byteStore.transaction(setOf(CommitConsumerStoreName), IndexedDbTransactionMode.READWRITE) {
                            byteStore.delete(CommitConsumerStoreName, journalConsumerKey)
                        }
                    } finally {
                        byteStore.close()
                    }
                }
            }
        }
    }

    private suspend fun closeInvalidatedByteStore() {
        withContext(NonCancellable) {
            if (!startClosingDataStore()) return@withContext
            byteStore.setExternalCommitListener(null)
            journalPollingJob?.cancelAndJoin()
            externalCommitDrainJob?.cancelAndJoin()
            cancelAndJoinDataStoreScope()
        }
    }

    private suspend fun stopFailedStartupWork() {
        if (!startClosingDataStore()) return
        cancelAndJoinDataStoreScope()
    }

    companion object {
        suspend fun open(
            databaseName: String,
            dataModelsById: Map<UInt, IsRootDataModel>,
            keepAllVersions: Boolean = false,
            keepUpdateHistoryIndex: Boolean = false,
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            migrationConfiguration: MigrationConfiguration<IndexedDbDataStore> = MigrationConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<IndexedDbDataStore>? = null,
        ): IndexedDbDataStore {
            // A native open can already create object stores, so reject legacy targets first.
            dataModelsById.values.forEach { it.requireCurrentIndexFormats() }
            val sensitiveFields = IndexedDbSensitiveFieldSupport(dataModelsById, fieldEncryptionProvider)
            val objectStoreNames = buildSet {
                add("meta")
                add(CommitJournalStoreName)
                add(CommitConsumerStoreName)
                for (modelId in dataModelsById.keys) {
                    add("k:$modelId")
                    add("t:$modelId")
                    add("i:$modelId")
                    add("u:$modelId")
                    add("c:$modelId")
                    add("hd:$modelId")
                    if (keepAllVersions) {
                        add("ht:$modelId")
                        add("hi:$modelId")
                        add("hu:$modelId")
                        add("hik:$modelId")
                        add("huk:$modelId")
                    }
                    if (keepUpdateHistoryIndex) {
                        add("uh:$modelId")
                        add("hdk:$modelId")
                    }
                }
            }

            val byteStore = openIndexedDbByteStore(
                databaseName = databaseName,
                objectStoreNames = objectStoreNames,
            )

            val dataStore = try {
                IndexedDbDataStore(
                    byteStore = byteStore,
                    keepAllVersions = keepAllVersions,
                    keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                    dataModelsById = dataModelsById,
                    sensitiveFields = sensitiveFields,
                )
            } catch (error: Throwable) {
                byteStore.close()
                throw error
            }

            return try {
                byteStore.withStartupWriteLock {
                    try {
                        val prepareLegacyPublication: suspend (Map<UInt, IsRootDataModel>) -> Unit = { sourceModels ->
                            dataStore.migrateHardDeleteTombstones(sourceModels)
                            dataStore.migrateSensitiveChangeLogs(sourceModels, fieldEncryptionProvider)
                        }
                        // The next phase can only write model stores with a source schema.
                        // Reuse the empty-store checks until this startup writer fence ends.
                        val legacySignatures = byteStore.readLegacyModelSignatures()
                        val verifiedEmptyModelIds = byteStore.checkLegacyModelInventory()
                        byteStore.upgradeIndexedDbStorageFormat(
                            keepAllVersions,
                            keepUpdateHistoryIndex,
                            fieldEncryptionProvider,
                            configuredModels = dataModelsById,
                            preparePublication = { storedModels ->
                                prepareLegacyPublication(storedModels.filterKeys(dataModelsById::containsKey))
                                val omitted = storedModels.keys - dataModelsById.keys
                                if (omitted.isNotEmpty()) {
                                    byteStore.writeBatch(omitted.map {
                                        IndexedDbWriteOperation.Put("meta", deferredLegacyPublicationKey(it), byteArrayOf(1))
                                    })
                                }
                            },
                        )
                        dataStore.initializeJournalCursor()
                        byteStore.migrateStoreMetadata(
                            legacySignatures = legacySignatures,
                            dataStore = dataStore,
                            keepAllVersions = keepAllVersions,
                            keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                            dataModelsById = dataModelsById,
                            migrationConfiguration = migrationConfiguration,
                            versionUpdateHandler = versionUpdateHandler,
                            verifiedEmptyModelIds = verifiedEmptyModelIds,
                            resumeLegacyPublication = prepareLegacyPublication,
                        )
                        dataStore.schemaSnapshot = byteStore.captureSchemaSnapshot(dataModelsById.keys)
                        val identityKey = TRANSACTION_RECEIPT_STORE_ID_KEY.encodeToByteArray()
                        val identity = byteStore.transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { store ->
                            store.get("meta", identityKey)
                                ?: Uuid.random().toByteArray().also { store.put("meta", identityKey, it) }
                        }
                        dataStore.transactionReceiptStoreId = Uuid.fromByteArray(identity).toString()
                    } catch (error: Throwable) {
                        withContext(NonCancellable) {
                            dataStore.stopFailedStartupWork()
                        }
                        throw error
                    }
                }
                dataStore.startExternalCommitListener()
                dataStore
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    dataStore.stopFailedStartupWork()
                    byteStore.close()
                }
                throw error
            }
        }
    }
}

private const val StaleSchemaMessage = "IndexedDB schema changed or a migration is pending; reopen this datastore with the current models before writing"

private class StaleIndexedDbSchemaException : RequestException(StaleSchemaMessage)

private const val SensitiveChangeLogMigrationBatchSize = 256

private val SensitiveChangeLogMigrationMetadataPrefix = "sensitive-change-log-v1:".encodeToByteArray()

private fun sensitiveChangeLogMigrationMarker(modelId: UInt, storeGroup: String): ByteArray =
    SensitiveChangeLogMigrationMetadataPrefix + "$modelId:$storeGroup".encodeToByteArray()
