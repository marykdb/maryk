package maryk.datastore.foundationdb

import maryk.datastore.shared.asTransactionRequest
import maryk.datastore.shared.encodedRequestSize
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.hasSecondaryIndexCoverage
import maryk.datastore.shared.secondaryIndexCoverageStamp
import maryk.datastore.shared.HistoryAllocationCollector
import maryk.datastore.shared.HistoryAllocationsRequest
import maryk.datastore.shared.HistoryRevisionWindow
import maryk.datastore.shared.HistoryAllocationsResponse
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.HistoryBackupCoverageRequest
import maryk.datastore.shared.HistoryBackupCoverageResponse
import maryk.datastore.shared.HistoryBackupAllocations
import maryk.datastore.shared.ALLOCATION_COVERAGE_VERSION
import maryk.datastore.shared.allocationVersionBytes
import maryk.datastore.shared.allocationHistoryUpperBound
import maryk.datastore.shared.incrementingMapHistoryPrefix
import maryk.datastore.shared.requireAllocationHistoryCoverage
import maryk.datastore.shared.StateBackupAllocationCollector
import maryk.datastore.foundationdb.processors.helpers.writeIncrementingMapMaximum
import maryk.datastore.shared.forEachHistoryAllocation
import maryk.datastore.shared.incrementingMapWatermarkPrefix
import maryk.foundationdb.Range
import maryk.foundationdb.directory.asDirectory

import maryk.datastore.shared.collectSensitiveReferences
import maryk.datastore.shared.collectUniqueReferences
import maryk.datastore.shared.mergeUniqueReferences
import maryk.datastore.shared.SensitiveModelReferences

import maryk.datastore.foundationdb.processors.helpers.setCreationMetadata
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreCreationContext
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.checkRestoreCreationVersion
import maryk.datastore.shared.VerifyRestoreTargetAbsenceRequest
import maryk.datastore.shared.VerifyRestoreTargetAbsenceResponse
import maryk.datastore.shared.applyRestoreVersion
import maryk.datastore.foundationdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.foundationdb.processors.helpers.writeHistoricUniqueRelease
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.foundationdb.metadata.transactionRevisionMetadataSuffix
import maryk.core.models.migration.StorageFormat
import maryk.datastore.shared.migration.validatePendingModelMigration
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.datastore.shared.SecondaryIndexCheck
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryScanIntegrity
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.datastore.shared.referencedFilterModels
import maryk.datastore.shared.UpdateHistoryVerificationScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.uuid.Uuid
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.TransactionAbort
import maryk.datastore.shared.applyTransactionMembers
import maryk.datastore.shared.asAtomicResponse
import maryk.datastore.shared.asTransactionResponse
import maryk.datastore.shared.mutationKeys
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.foundationdb.FDBException
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.IsResponse
import maryk.datastore.shared.StoreAction
import maryk.core.query.responses.IsDataModelResponse
import maryk.datastore.shared.AtomicAbort
import kotlinx.coroutines.yield
import maryk.datastore.shared.ReceiptStorageStatistics
import maryk.datastore.shared.ReceiptStorageStatisticsSource
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.shared.openTransactionReceipt
import maryk.datastore.shared.protectTransactionReceipt
import maryk.datastore.shared.AtomicMutationContext
import maryk.datastore.shared.currentAtomicContext
import maryk.datastore.shared.currentTransaction
import maryk.core.clock.HLC
import maryk.core.definitions.MarykPrimitive
import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.exceptions.StorageException
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationAuditEvent
import maryk.core.models.migration.MigrationAuditEventType
import maryk.core.models.migration.MigrationAuditLogStore
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.MigrationLease
import maryk.core.models.migration.MigrationMetrics
import maryk.core.models.migration.MigrationPhase
import maryk.core.models.migration.MigrationRuntimeStatus
import maryk.core.models.migration.MigrationState
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.MigrationStatus.NeedsMigration
import maryk.core.models.migration.MigrationStatus.NewIndicesOnExistingProperties
import maryk.core.models.migration.MigrationStatus.NewModel
import maryk.core.models.migration.MigrationStatus.OnlySafeAdds
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.models.migration.StoredRootDataModelDefinition
import maryk.core.models.migration.VersionUpdateHandler
import maryk.core.models.migration.orderMigrationModelIds
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.types.Key
import maryk.datastore.shared.StoredModelDefinitionsContext
import maryk.datastore.shared.loadStoredModelDefinitions
import maryk.datastore.shared.retiredSecondaryIndexesFrom
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.requests.ScanChangesRequest
import maryk.core.query.requests.GetUpdateHistoryRequest
import maryk.core.query.requests.ScanUpdateHistoryRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.foundationdb.clusterlog.ClusterLogIntegrityException
import maryk.datastore.foundationdb.clusterlog.ClusterLogRetentionGapException
import maryk.datastore.foundationdb.clusterlog.ClusterUpdateLog
import maryk.datastore.foundationdb.metadata.readStoredModelNames
import maryk.datastore.foundationdb.metadata.ensureModelNameMapping
import maryk.datastore.foundationdb.metadata.missingModelNameMappings
import maryk.datastore.foundationdb.model.modelMigrationStateKey
import maryk.datastore.foundationdb.model.modelDefinitionKey
import maryk.datastore.foundationdb.model.modelDependentsDefinitionKey
import maryk.datastore.foundationdb.model.modelInitializationSchemaKey
import maryk.datastore.foundationdb.model.modelVersionKey
import maryk.datastore.foundationdb.model.modelSchemaStateKey
import maryk.datastore.foundationdb.model.FoundationDBMigrationAuditLogStore
import maryk.datastore.foundationdb.model.FoundationDBMigrationLease
import maryk.datastore.foundationdb.model.FoundationDBMigrationStateStore
import maryk.datastore.foundationdb.model.FoundationDBSchemaState
import maryk.datastore.foundationdb.model.FoundationDBSchemaFence
import maryk.datastore.foundationdb.model.checkModelIfMigrationIsNeeded
import maryk.datastore.foundationdb.model.isCompatibleRebuildTarget
import maryk.datastore.foundationdb.model.modelSchemaTarget
import maryk.datastore.foundationdb.model.readModelSchemaState
import maryk.datastore.foundationdb.model.readStoredModelDefinition
import maryk.datastore.foundationdb.model.readStoredModelDefinitionBatch
import maryk.datastore.foundationdb.model.requireUnchangedModelDefinition
import maryk.datastore.foundationdb.model.StoredModelDefinitionRecord
import maryk.datastore.foundationdb.model.beginModelSchemaRebuild
import maryk.datastore.foundationdb.model.encodeModelDefinition
import maryk.datastore.foundationdb.model.publishModelSchemaReady
import maryk.datastore.foundationdb.model.decodeSchemaState
import maryk.datastore.foundationdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.foundationdb.processors.recordHardDelete
import maryk.datastore.foundationdb.processors.retainRestoreDeletionVersion
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.model.validateModelSchemaReady
import maryk.datastore.foundationdb.model.requireModelSchemaRebuildOwner
import maryk.datastore.foundationdb.model.modelUpdateHistoryCoverageKey
import maryk.datastore.foundationdb.model.UPDATE_HISTORY_COVERAGE_READY
import maryk.datastore.foundationdb.model.inspectStoredHistoryLayout
import maryk.datastore.foundationdb.model.modelReplicationTombstoneBackfillCompleteKey
import maryk.datastore.foundationdb.model.modelIndexRebuildScratchKey
import maryk.datastore.foundationdb.model.modelHistoryGapKey
import maryk.datastore.foundationdb.model.storeModelDefinition
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.foundationdb.processors.AnyAddStoreAction
import maryk.datastore.foundationdb.processors.AnyChangeStoreAction
import maryk.datastore.foundationdb.processors.AnyDeleteStoreAction
import maryk.datastore.foundationdb.processors.AnyGetChangesStoreAction
import maryk.datastore.foundationdb.processors.AnyGetStoreAction
import maryk.datastore.foundationdb.processors.AnyGetUpdatesStoreAction
import maryk.datastore.foundationdb.processors.AnyProcessUpdateResponseStoreAction
import maryk.datastore.foundationdb.processors.AnyScanChangesStoreAction
import maryk.datastore.foundationdb.processors.AnyScanStoreAction
import maryk.datastore.foundationdb.processors.AnyScanUpdateHistoryStoreAction
import maryk.datastore.foundationdb.processors.AnyScanUpdatesStoreAction
import maryk.datastore.foundationdb.processors.EMPTY_BYTEARRAY
import maryk.datastore.foundationdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.foundationdb.processors.deleteCompleteIndexContents
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfPresent
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.unwrapFdb
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.processAddRequest
import maryk.datastore.foundationdb.processors.processAdditionUpdate
import maryk.datastore.foundationdb.processors.processChangeRequest
import maryk.datastore.foundationdb.processors.processChangeUpdate
import maryk.datastore.foundationdb.processors.processDeleteRequest
import maryk.datastore.foundationdb.processors.processDeleteUpdate
import maryk.datastore.foundationdb.processors.processGetChangesRequest
import maryk.datastore.foundationdb.processors.processGetRequest
import maryk.datastore.foundationdb.processors.processGetUpdatesRequest
import maryk.datastore.foundationdb.processors.processInitialChangesUpdate
import maryk.datastore.foundationdb.processors.processScanChangesRequest
import maryk.datastore.foundationdb.processors.processScanRequest
import maryk.datastore.foundationdb.processors.processScanUpdateHistoryRequest
import maryk.datastore.foundationdb.processors.processScanUpdatesRequest
import maryk.datastore.foundationdb.processors.walkDataRecordsAndFillIndex
import maryk.datastore.foundationdb.processors.countCurrentIndexEntries
import maryk.datastore.foundationdb.processors.countUnexpectedHistoricalIndexEntries
import maryk.datastore.foundationdb.processors.verifyPrimaryCreationMetadata
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.Cache
import maryk.datastore.shared.RequestExecutionKind
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.encryption.FieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionContext
import maryk.datastore.shared.encryption.ContextualFieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionEnvelope
import maryk.datastore.shared.encryption.SensitiveIndexTokenProvider
import maryk.datastore.shared.migration.MigrationRuntimeDetails
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requestExecutionKind
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.shared.runCatchingNonFatal
import maryk.datastore.shared.updates.FlowSnapshotBoundary
import maryk.datastore.shared.TRANSACTION_RECEIPT_STORE_ID_KEY
import maryk.datastore.shared.transactionReceiptOriginKey
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.updates.Update
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.foundationdb.Database
import maryk.foundationdb.DatabaseOptions
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Transaction
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.DirectorySubspace
import maryk.foundationdb.directory.NoSuchDirectoryException
import maryk.foundationdb.tuple.Tuple
import maryk.lib.bytes.combineToByteArray
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.nextByteInSameLength
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlin.time.TimeMark
import kotlin.coroutines.EmptyCoroutineContext

internal val StorageFormatDirectoryPath = listOf("__meta__", "storage_format")
private val storeMetadataModelsByIdDirectoryPath = listOf("__meta__", "models_by_id")
private val CONTEXTUAL_ENCRYPTED_VALUE_MAGIC = FieldEncryptionEnvelope.Contextual.magic
private const val RETENTION_CURSOR_BATCH_SIZE = 16
private const val UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE = 256
private const val STARTUP_DIRECTORY_BATCH_SIZE = 8
private const val STARTUP_SCHEMA_BATCH_SIZE = 8
private const val STARTUP_METADATA_BATCH_SIZE = 64

private val CurrentModelDirectoryNames = listOf("meta", "keys", "table", "unique", "index", "replication_tombstones")
private val HistoricalModelDirectoryNames = listOf("table_versioned", "index_versioned", "unique_versioned")
private val nextKeySuffix = byteArrayOf(0)
private val indexVerificationScratchKey = "maryk.index/verification/".encodeToByteArray()
private val clusterLogShardCountKeySuffix = byteArrayOf(0)
internal val RestoreDeletionBackfillKey = "maryk.history/restore-deletion-backfill-v1".encodeToByteArray()

/**
 * FoundationDB DataStore (JVM-only).
 */
class FoundationDBDataStore private constructor(
    private val db: Database,
    override val keepAllVersions: Boolean = true,
    override val keepUpdateHistoryIndex: Boolean = false,
    val fdbClusterFilePath: String? = null,
    val directoryRootPath: List<String> = listOf("maryk"),
    dataModelsById: Map<UInt, IsRootDataModel>,
    private val onlyCheckModelVersion: Boolean = false,
    val databaseOptionsSetter: DatabaseOptions.() -> Unit = {},
    val migrationConfiguration: MigrationConfiguration<FoundationDBDataStore> = MigrationConfiguration(),
    val migrationLeaseConfiguration: FoundationDBMigrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(),
    val versionUpdateHandler: VersionUpdateHandler<FoundationDBDataStore>? = null,
    private val clusterUpdateLogConfiguration: FoundationDBClusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(),
    internal val fieldEncryptionProvider: FieldEncryptionProvider? = null,
    maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
    private val transactionConfiguration: FoundationDBTransactionConfiguration,
    internal val executionConfiguration: FoundationDBExecutionConfiguration,
    private val directoryLayer: DirectoryLayer,
    private val preserveExistingHistoryLayout: Boolean = false,
) : AbstractDataStore(
    dataModelsById = dataModelsById,
    coroutineContext = Dispatchers.IO,
    maxConcurrentReads = maxConcurrentReads,
    readWorkerCoroutineContext = Dispatchers.IO,
), MigrationAdmin, ReplicationTombstoneCompactor, HistoryBackupAllocationSource, HistoryBackupCoverage, SecondaryIndexMaintenance, UpdateHistoryIndexMaintenance, RestoreTargetCreationVerifier, ReceiptStorageStatisticsSource {
    override val supportsFuzzyQualifierFiltering: Boolean = true
    override val hasAuthoritativeLiveNotices: Boolean get() = clusterUpdateLog != null
    override val supportsSubReferenceFiltering: Boolean = true

    internal val tc = TrackingTransactionContext(db) { transaction, context ->
        if (context.kind == FoundationDBTransactionKind.Maintenance) {
            transactionConfiguration.maintenancePolicy.applyTo(transaction.options())
        }
        transactionConfiguration.optionsSetter(transaction.options(), context)
    }

    init {
        db.options().apply {
            transactionConfiguration.requestPolicy.applyTo(this)
            databaseOptionsSetter()
        }
    }

    // Keep the actor single-threaded for transactional safety while dispatching updates on IO.
    internal val updateDispatcher = Dispatchers.IO

    private val scheduledVersionUpdateHandlers = mutableListOf<suspend () -> Unit>()
    private val updateHistoryReadyModelIds = atomic(setOf<UInt>())
    internal val pendingMigrationModelIds = atomic(setOf<UInt>())
    internal val dependencyWaitingMigrationModelIds = atomic(setOf<UInt>())
    private val storeInitializationReady = CompletableDeferred<Unit>()
    internal val pendingMigrationReasons = atomic(mapOf<UInt, String>())
    internal val pausedMigrationModelIds = atomic(setOf<UInt>())
    internal val canceledMigrationReasons = atomic(mapOf<UInt, String>())
    internal val pendingMigrationWaiters = atomic(mapOf<UInt, CompletableDeferred<Unit>>())
    internal val migrationRuntimeDetailsByModelId = atomic(mapOf<UInt, MigrationRuntimeDetails>())
    internal val migrationMetricsByModelId = atomic(mapOf<UInt, MigrationMetrics>())
    internal var migrationAuditLogStore: MigrationAuditLogStore? = null

    internal lateinit var rootDirectory: DirectorySubspace
    internal lateinit var storageFormatPrefix: ByteArray
    override var transactionReceiptStoreId: String? = null
        private set
    internal lateinit var clockWatermarks: FoundationDBClockWatermarks
        private set
    internal var onHistoryBatch: ((Int) -> Unit)? = null
    internal var storageFormatTransactionGuard: ((Transaction) -> Unit)? = null
    private lateinit var metadataDirectory: DirectorySubspace
    private val atomicTransactions = atomic<Set<Transaction>>(emptySet())
    private lateinit var atomicReceiptsPrefix: ByteArray
    private lateinit var ordinaryReceiptsPrefix: ByteArray
    private lateinit var metadataPrefix: ByteArray
    private lateinit var transactionRevisionKeyBytes: ByteArray
    internal val directoriesByDataModelIndex = mutableMapOf<UInt, IsTableDirectories>()
    private var dormantPrimaryTablePrefixes = emptyMap<UInt, ByteArray>()
    private val expectedSchemaEpochs = atomic<Map<UInt, ByteArray?>>(emptyMap())
    private var reservedStartupIdentities = emptyMap<UInt, ByteArray>()
    internal val migrationTransactionGuards = atomic<Map<UInt, (Transaction) -> Unit>>(emptyMap())
    private val schemaRebuildTransactionGuards = atomic<Map<UInt, (Transaction) -> Unit>>(emptyMap())
    private val schemaFenceReady = atomic(false)

    // Cluster HLC sync: store actor uses max(observedClusterHlc, local wall clock) when generating new versions.
    private val observedClusterHlc = atomic(0uL)
    internal val observedStoreClock get() = observedClusterHlc.value
    private val durableVersionFloor = atomic(0uL)
    private val uniqueIndicesByDataModelIndex = atomic(mapOf<UInt, List<ByteArray>>())
    private var clusterUpdateLogHeadGroupCount: Int = 0
    private val activeUpdateListenersByModelId = dataModelsById.keys.associateWith { atomic(0) }
    private val clusterLogTailTransactions = atomic(0L)
    private val clusterLogDecodedUpdates = atomic(0L)
    private val clusterLogTailErrors = atomic(0L)
    private val clusterLogGcRuns = atomic(0L)
    private val clusterLogGcErrors = atomic(0L)
    private val clusterLogCurrentBackoffMs = atomic(0L)
    private val clusterLogHlcSyncTransactions = atomic(0L)
    private val clusterLogHlcSyncErrors = atomic(0L)
    private val clusterLogHlcCurrentBackoffMs = atomic(0L)
    private val clusterLogLastTailAtMs = atomic(0L)
    private val clusterLogLastDecodedAtMs = atomic(0L)
    private val clusterLogLastHlcSyncAtMs = atomic(0L)
    private val isClosing = atomic(false)
    private val sensitiveReferencesByModelId: Map<UInt, SensitiveModelReferences> =
        dataModelsById.mapValues { (modelId, model) ->
            collectSensitiveReferences(modelId, model)
        }
    private val sensitiveReferencePrefixesByModelId: Map<UInt, List<ByteArray>> =
        sensitiveReferencesByModelId.mapValues { it.value.sensitiveReferences }
    // Without sensitive fields, decode the existing payload slice directly instead of
    // allocating a copy through an identity decryption callback for every value.
    internal val valueDecryptor: DecryptValue? =
        if (sensitiveReferencePrefixesByModelId.values.all { it.isEmpty() }) null
        else { modelId, value, offset, length, recordKey, reference ->
            decryptValueIfNeeded(modelId, recordKey, reference, value, offset, length)
        }

    private val sensitiveUniqueReferencesByModelId: Map<UInt, List<ByteArray>> =
        sensitiveReferencesByModelId.mapValues { it.value.sensitiveUniqueReferences }
    private val declaredUniqueReferencesByModelId: Map<UInt, List<ByteArray>> =
        dataModelsById.mapValues { (_, model) -> collectUniqueReferences(model) }

    internal val afterOrdinaryMutationPrepared = atomic<((Transaction) -> Unit)?>(null)
    internal val afterTransactionPrepared = atomic<((Transaction) -> Unit)?>(null)
    internal val beforeSecondaryIndexRepairFence = atomic<(() -> Unit)?>(null)
    internal val afterSecondaryIndexRepairFence = atomic<(() -> Unit)?>(null)
    internal val afterClusterTailBatch = atomic<((Int, Boolean) -> Unit)?>(null)
    internal val ordinaryReceiptReplays = atomic(0L)
    /** Opt-in estimates and chunk traffic for this store. */
    val workMetrics = FoundationDBWorkMetrics()
    internal val largestOrdinaryTransactionBytes = atomic(0L)
    internal val completedOrdinaryReceipts = PendingReceiptQueue()

    private val ordinaryReceiptSession = OrdinaryReceiptSession(::allocateOrdinaryReceiptSession)

    internal fun ordinaryReceiptRange(): Range = checkNotNull(ordinaryReceiptSession.range(ordinaryReceiptsPrefix))

    internal suspend fun ordinaryReceiptKey(): ByteArray = ordinaryReceiptSession.nextKey(ordinaryReceiptsPrefix)

    private suspend fun allocateOrdinaryReceiptSession(): Long {
        if (isClosing.value) throw CancellationException("Datastore closing")
        return tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Maintenance)) { transaction ->
            val (owner, bytes) = advanceOrdinaryReceiptSessionCounter(transaction.get(ordinaryReceiptsPrefix).await())
            transaction.set(ordinaryReceiptsPrefix, bytes)
            // Preserve owner uniqueness even when a hook suppresses automatic write conflicts.
            transaction.addWriteConflictKey(ordinaryReceiptsPrefix)
            owner
        }
    }

    internal val transactionRevisionKey get() = transactionRevisionKeyBytes

    internal fun advanceTransactionRevision(transaction: Transaction) {
        transaction.set(transactionRevisionKey, Uuid.random().toByteArray())
        tc.markMutation(transaction)
    }

    val coordinatedHistory: Boolean get() = executionConfiguration.coordinatedHistory

    private lateinit var historyFenceKey: ByteArray

    private fun historyFence(transaction: Transaction): ULong =
        transaction.get(historyFenceKey).awaitResult()?.readHLCTimestampIfExact()
            ?: throw StorageException("Missing or invalid FoundationDB history fence")

    /**
     * Exclusive historical cutoff across cooperating writers. The range read conflicts with
     * earlier writes, and every later commit must read the new fence or retry. Hard deletion
     * still erases history. This does not pin an FDB read version.
     */
    suspend fun captureCoordinatedSnapshotVersion(): ULong {
        check(executionConfiguration.coordinatedHistory) { "Coordinated history is disabled" }
        return reserveSnapshotVersion { current ->
            val boundary = runTransaction { transaction ->
                val latest = maxOf(maxOf(current, durableVersionFloor.value), clockWatermarks.readMaximum(transaction), historyFence(transaction))
                check(latest < ULong.MAX_VALUE) { "Maryk clock exhausted" }
                val reserved = latest + 1uL
                transaction.set(historyFenceKey, HLC.toStorageBytes(HLC(reserved)))
                transaction.addWriteConflictKey(historyFenceKey)
                reserved
            }
            durableVersionFloor.update { maxOf(it, boundary) }
            boundary
        }
    }

    /**
     * Reserve an exclusive Maryk history boundary for a directory with one writer.
     * The caller must guarantee that this instance owns all writes, including across hosts,
     * and must not replay historical versions. This is deliberately not a cluster-wide
     * SnapshotVersionProvider. A native FDB read version is not a Maryk timestamp.
     */
    suspend fun captureSingleWriterSnapshotVersion(): ULong {
        check(!executionConfiguration.coordinatedHistory) { "Use captureCoordinatedSnapshotVersion" }
        check(keepAllVersions) { "A history boundary requires keepAllVersions" }
        return reserveSnapshotVersion { current ->
            val boundary = runTransaction { transaction ->
                val latest = maxOf(current, durableVersionFloor.value, clockWatermarks.readMaximum(transaction))
                check(latest < ULong.MAX_VALUE) { "Maryk clock exhausted" }
                // Use the existing clock layout so a reopen observes the reservation too.
                val reserved = latest + 1uL
                clockWatermarks.recordReceipt(transaction, "single-writer-history", reserved)
                reserved
            }
            durableVersionFloor.update { maxOf(it, boundary) }
            boundary
        }
    }

    internal inline fun <T> runTransaction(
        dataModelId: UInt? = null,
        crossinline block: (Transaction) -> T
    ): T {
        if (isClosing.value) throw CancellationException("Datastore closing")
        return tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Maintenance, dataModelId)) { tr ->
            storageFormatTransactionGuard?.invoke(tr)
            dataModelId?.let { requireModelSchemaReady(tr, it) }
            block(tr)
        }
    }

    internal suspend inline fun <T> runRequestTransaction(
        dataModelId: UInt? = null,
        crossinline block: suspend (Transaction) -> T,
    ): T {
        if (isClosing.value) throw CancellationException("Datastore closing")
        val migrationRequest = currentCoroutineContext()[FoundationDBMigrationRequestContext]?.takeIf { it.owner === this }
        currentAtomicContext(this)?.let { atomic ->
            val tr = atomic.transaction as Transaction
            val bulkMutation = currentCoroutineContext()[FoundationDBBulkMutationContext]?.takeIf { it.owner === this }
            dataModelId?.let {
                requireModelSchemaReadySuspending(tr, it, migrationRequest?.transactionGuard,
                    schemaReadyChecked = bulkMutation?.schemaCheckedModels?.contains(it) == true)
            }
            return block(tr)
        }
        // This id and retained outcome live outside FoundationDB's retry callback.
        // A retry after commit_unknown_result must never allocate/map/change twice.
        var receiptKey: ByteArray? = null
        var retained: OrdinaryMutationResult<T>? = null
        var receiptPrepared = false
        val result = tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Request, dataModelId)) { tr ->
            storageFormatTransactionGuard?.invoke(tr)
            val priorReceiptKey = receiptKey
            if (priorReceiptKey != null && tr.get(priorReceiptKey).await() != null) {
                ordinaryReceiptReplays.incrementAndGet()
                requireNotNull(retained) { "Ordinary mutation receipt has no retained result" }.value
            } else {
                dataModelId?.let {
                    requireModelSchemaReadySuspending(tr, it, migrationRequest?.transactionGuard, false)
                    requireCrossModelMutationTarget(tr, it, migrationRequest)
                }
                val mutationsBefore = tc.mutationCount(tr)
                block(tr).also { value ->
                    retained = OrdinaryMutationResult(value)
                    if (tc.mutationCount(tr) != mutationsBefore) {
                        val key = receiptKey ?: ordinaryReceiptKey().also {
                            receiptKey = it
                            // Fresh keys need no first read, but retain its conflict protection.
                            tr.addReadConflictKey(it)
                        }
                        tr.set(key, ordinaryMutationReceiptValue)
                        receiptPrepared = true
                        val workLimit = executionConfiguration.maxTransactionWorkBytes
                        val preparedHook = afterOrdinaryMutationPrepared.value
                        // The native client always enforces final commit admission. Query its
                        // conservative staged-work estimate only for an explicit limit or instrumentation.
                        if (workLimit != null || preparedHook != null) {
                            val bytes = tr.getApproximateSize().await()
                            largestOrdinaryTransactionBytes.update { maxOf(it, bytes) }
                            workMetrics.measure { FoundationDBWriteSample(FoundationDBTransactionKind.Request, bytes, null) }
                            if (workLimit != null && bytes > workLimit) {
                                throw FoundationDBTransactionWorkLimitExceededException(bytes, workLimit)
                            }
                        } else workMetrics.measure {
                            FoundationDBWriteSample(FoundationDBTransactionKind.Request, tr.getApproximateSize().await(), null)
                        }
                        preparedHook?.invoke(tr)
                    }
                }
            }
        }
        if (receiptPrepared) completedOrdinaryReceipts.offer(requireNotNull(receiptKey))
        return result
    }

    private fun requireCrossModelMutationTarget(
        transaction: Transaction,
        modelId: UInt,
        migrationRequest: FoundationDBMigrationRequestContext?,
    ) {
        if (migrationRequest?.modelId == null || migrationRequest.modelId == modelId) return
        val directories = getTableDirs(modelId)
        val model = dataModelsById.getValue(modelId)
        if (transaction.get(packKey(directories.modelPrefix, modelMigrationStateKey)).awaitResult() != null) {
            throw RequestException("Cross-model migration write cannot enter pending migration for ${model.Meta.name}")
        }
        val active = transaction.get(packKey(directories.modelPrefix, modelDefinitionKey)).awaitResult()
        val matches = if (active == null) {
            val reserved = reservedStartupIdentities[modelId]
            reserved != null && transaction.get(packKey(directories.modelPrefix, modelInitializationSchemaKey))
                .awaitResult().contentEquals(reserved)
        } else {
            val expected = encodeModelDefinition(model)
            active.contentEquals(expected.model) && transaction.get(packKey(directories.modelPrefix, modelDependentsDefinitionKey))
                .awaitResult().contentEquals(expected.dependents)
        }
        if (!matches) throw RequestException("Cross-model migration write requires a published or reserved schema for ${model.Meta.name}")
    }

    private data class SensitiveTokenGeneration(
        val reference: ByteArray,
        val prefix: ByteArray,
        val active: ByteArray,
        val candidates: List<ByteArray>,
    )

    private val sensitiveTokenGenerationProbe = "maryk.sensitive-unique/token-generation/v1".encodeToByteArray()
    private var sensitiveTokenGenerations = emptyMap<UInt, List<SensitiveTokenGeneration>>()

    private suspend fun registerSensitiveTokenGenerations() {
        val provider = fieldEncryptionProvider as? SensitiveIndexTokenProvider ?: return
        sensitiveTokenGenerations = sensitiveUniqueReferencesByModelId.filterValues { it.isNotEmpty() }.mapValues { (id, references) ->
            val modelPrefix = getTableDirs(id).modelPrefix
            references.map { reference ->
                val active = provider.deriveDeterministicToken(id, reference, sensitiveTokenGenerationProbe)
                val candidates = provider.deriveDeterministicTokenCandidates(id, reference, sensitiveTokenGenerationProbe)
                if (active.size !in 1..512 || candidates.size !in 1..32 || candidates.any { it.size !in 1..512 } ||
                    candidates.none(active::contentEquals)
                ) throw RequestException("Invalid sensitive unique token generation configuration")
                val prefix = packKey(modelPrefix, sensitiveTokenGenerationProbe, reference.size.toVarBytes(), reference)
                SensitiveTokenGeneration(reference, prefix, active.copyOf(), candidates.map { it.copyOf() })
            }
        }
        if (sensitiveTokenGenerations.isEmpty()) return
        runTransaction { transaction ->
            for ((id, generations) in sensitiveTokenGenerations) {
                val directories = getTableDirs(id)
                val modelName = dataModelsById.getValue(id).Meta.name
                fun existingHistoricPrefix(name: String): ByteArray? {
                    val path = listOf(modelName, name)
                    return if (rootDirectory.asDirectory().exists(transaction, path).awaitResult()) {
                        rootDirectory.open(transaction, path).awaitResult().pack()
                    } else null
                }
                for (generation in generations) {
                    val registered = requireSensitiveTokenGeneration(transaction, id, generation)
                    val hasLegacyClaims = !registered && verifyLegacySensitiveTokenClaims(
                        transaction, directories, generation.reference,
                        (directories as? HistoricTableDirectories)?.historicUniquePrefix ?: existingHistoricPrefix("unique_versioned"),
                        (directories as? HistoricTableDirectories)?.historicTablePrefix ?: existingHistoricPrefix("table_versioned"),
                    )
                    val required = if (hasLegacyClaims) generation.candidates else listOf(generation.active)
                    for (fingerprint in required) {
                        val key = packKey(generation.prefix, fingerprint)
                        if (transaction.get(key).awaitResult() == null) transaction.set(key, byteArrayOf(1))
                    }
                }
            }
        }
    }

    /** A serializable read fences a writer whose token keyset no longer covers durable ownership. */
    private fun requireSensitiveTokenGenerations(transaction: Transaction, modelId: UInt) {
        for (generation in sensitiveTokenGenerations[modelId].orEmpty()) {
            requireSensitiveTokenGeneration(transaction, modelId, generation)
        }
    }

    private fun requireSensitiveTokenGeneration(transaction: Transaction, modelId: UInt, generation: SensitiveTokenGeneration): Boolean {
        val iterator = transaction.getRange(Range.startsWith(generation.prefix)).iterator()
        var registered = false
        try {
            while (iterator.hasNext()) {
                registered = true
                val key = iterator.nextBlocking().key
                val fingerprint = key.copyOfRange(generation.prefix.size, key.size)
                if (generation.candidates.none(fingerprint::contentEquals)) {
                    throw StorageException("Sensitive unique token configuration is stale for model $modelId. Reopen with all retained token keys.")
                }
            }
        } finally {
            iterator.cancel()
        }
        return registered
    }

    private fun requireModelSchemaReady(transaction: Transaction, dataModelId: UInt) =
        requireModelSchemaReady(transaction, dataModelId, null)

    private fun requireModelSchemaReady(
        transaction: Transaction,
        dataModelId: UInt,
        migrationTransactionGuard: ((Transaction) -> Unit)?,
    ) = requireModelSchemaReady(transaction, dataModelId, migrationTransactionGuard, false)

    private inline fun withSchemaReadinessCheck(
        transaction: Transaction,
        dataModelId: UInt,
        noinline migrationTransactionGuard: ((Transaction) -> Unit)?,
        schemaReadyChecked: Boolean,
        check: (IsTableDirectories, Boolean) -> Unit,
    ) {
        if (!schemaReadyChecked) requireSensitiveTokenGenerations(transaction, dataModelId)
        val activeMigrationGuard = migrationTransactionGuards.value[dataModelId]
        activeMigrationGuard?.invoke(transaction)
        migrationTransactionGuard?.invoke(transaction)
        schemaRebuildTransactionGuards.value[dataModelId]?.let { rebuildOwnerGuard ->
            rebuildOwnerGuard(transaction)
            return
        }
        if (schemaReadyChecked || !schemaFenceReady.value) return
        val tableDirectories = directoriesByDataModelIndex[dataModelId]
            ?: throw StorageException("Unknown data model id $dataModelId")
        check(tableDirectories, activeMigrationGuard == null && migrationTransactionGuard == null)
    }

    private fun requireModelSchemaReady(
        transaction: Transaction,
        dataModelId: UInt,
        migrationTransactionGuard: ((Transaction) -> Unit)?,
        schemaReadyChecked: Boolean,
    ) = withSchemaReadinessCheck(transaction, dataModelId, migrationTransactionGuard, schemaReadyChecked) { tableDirectories, checkMigration ->
        val schemaState = transaction.get(packKey(tableDirectories.modelPrefix, modelSchemaStateKey))
        val historyCoverage = transaction.get(packKey(tableDirectories.modelPrefix, modelUpdateHistoryCoverageKey))
        val historyGap = if (keepAllVersions) transaction.get(packKey(tableDirectories.modelPrefix, modelHistoryGapKey)) else null
        try {
            runBlocking {
                if (checkMigration && transaction.get(packKey(tableDirectories.modelPrefix, modelMigrationStateKey)).await() != null) {
                    throw StorageException("Model has a pending migration; reopen with its target schema to resume")
                }
                val expectedEpoch = expectedSchemaEpochs.value[dataModelId]
                validateModelSchemaReady(schemaState.await(), expectedEpoch)
                requireUpdateHistoryMode(historyCoverage.await())
                if (historyGap?.await() != null) throw StorageException(HISTORY_GAP_MESSAGE)
            }
        } finally {
            schemaState.cancel()
            historyCoverage.cancel()
            historyGap?.cancel()
        }
    }

    private suspend fun requireModelSchemaReadySuspending(
        transaction: Transaction,
        dataModelId: UInt,
        migrationTransactionGuard: ((Transaction) -> Unit)?,
        schemaReadyChecked: Boolean,
    ) = withSchemaReadinessCheck(transaction, dataModelId, migrationTransactionGuard, schemaReadyChecked) { tableDirectories, checkMigration ->
        val schemaState = transaction.get(packKey(tableDirectories.modelPrefix, modelSchemaStateKey))
        val historyCoverage = transaction.get(packKey(tableDirectories.modelPrefix, modelUpdateHistoryCoverageKey))
        val historyGap = if (keepAllVersions) transaction.get(packKey(tableDirectories.modelPrefix, modelHistoryGapKey)) else null
        try {
            if (checkMigration && transaction.get(packKey(tableDirectories.modelPrefix, modelMigrationStateKey)).await() != null) {
                throw StorageException("Model has a pending migration; reopen with its target schema to resume")
            }
            val expectedEpoch = expectedSchemaEpochs.value[dataModelId]
            validateModelSchemaReady(schemaState.await(), expectedEpoch)
            requireUpdateHistoryMode(historyCoverage.await())
            if (historyGap?.await() != null) throw StorageException(HISTORY_GAP_MESSAGE)
        } finally {
            schemaState.cancel()
            historyCoverage.cancel()
            historyGap?.cancel()
        }
    }

    private fun requireUpdateHistoryMode(coverage: ByteArray?) {
        if (keepUpdateHistoryIndex && !coverage.contentEquals(UPDATE_HISTORY_COVERAGE_READY) ||
            !keepUpdateHistoryIndex && coverage != null
        ) {
            throw StorageException("Model update-history index mode changed or is rebuilding; reopen the datastore")
        }
    }

    private fun IsFetchRequest<*, *>.referencedModelIds(): Set<UInt> {
        val models = referencedFilterModels()
        return if (models.isEmpty()) emptySet() else
            models.mapNotNullTo(mutableSetOf()) { dataModelIdsByString[it.Meta.name] }
    }

    internal fun requireReferencedSchemas(transaction: Transaction, readContext: FoundationDBReadContext, primary: UInt?) {
        for (modelId in readContext.referencedModelIds) {
            if (modelId != primary) requireModelSchemaReady(transaction, modelId)
        }
    }

    private suspend fun requireReadSchemasSuspending(transaction: Transaction, readContext: FoundationDBReadContext, primary: UInt) {
        requireModelSchemaReadySuspending(transaction, primary, null, false)
        for (modelId in readContext.referencedModelIds) {
            if (modelId != primary) requireModelSchemaReadySuspending(transaction, modelId, null, false)
        }
    }

    internal inline fun <T> runReadTransaction(
        readContext: FoundationDBReadContext,
        dataModelId: UInt? = null,
        crossinline block: (Transaction) -> T,
    ): T {
        if (isClosing.value) throw CancellationException("Datastore closing")
        readContext.requireUsable()
        readContext.transaction?.let { tr ->
            dataModelId?.let { requireModelSchemaReady(tr, it) }
            requireReferencedSchemas(tr, readContext, dataModelId)
            return block(tr)
        }
        // Check the current schema state before pinning an older read version. A
        // pinned context from before a rebuild may still safely see the complete
        // old index, but a context created during/after the transition must not
        // read cleared or newly incompatible index rows.
        val pinnedVersion = readContext.pinnedReadVersion
        if (pinnedVersion != null) dataModelId?.let { dataModelId ->
            tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Read, dataModelId)) { transaction ->
                requireModelSchemaReady(transaction, dataModelId)
                requireReferencedSchemas(transaction, readContext, dataModelId)
            }
        }
        return tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Read, dataModelId)) { tr ->
            tr.options().setRetryLimit(0)
            if (pinnedVersion != null) tr.setReadVersion(pinnedVersion)
            requireStateBackupRevision(tr, readContext.expectedStateBackupRevision)
            dataModelId?.let { requireModelSchemaReady(tr, it) }
            requireReferencedSchemas(tr, readContext, dataModelId)
            if (pinnedVersion == null) readContext.pinReadVersion(tr.getReadVersion().awaitResult())
            readContext.requireUsable()
            block(tr)
        }
    }

    internal suspend fun <T> runReadTransactionSuspending(
        readContext: FoundationDBReadContext,
        dataModelId: UInt,
        prepare: (Transaction) -> Unit = {},
        block: suspend (Transaction) -> T,
    ): T {
        if (isClosing.value) throw CancellationException("Datastore closing")
        readContext.requireUsable()
        readContext.transaction?.let { transaction ->
            prepare(transaction)
            requireReadSchemasSuspending(transaction, readContext, dataModelId)
            return block(transaction)
        }
        val pinnedVersion = readContext.pinnedReadVersion
        if (pinnedVersion != null) tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Read, dataModelId)) {
            requireReadSchemasSuspending(it, readContext, dataModelId)
        }
        return tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Read, dataModelId)) { transaction ->
            transaction.options().setRetryLimit(0)
            if (pinnedVersion != null) transaction.setReadVersion(pinnedVersion)
            requireStateBackupRevision(transaction, readContext.expectedStateBackupRevision)
            prepare(transaction)
            requireReadSchemasSuspending(transaction, readContext, dataModelId)
            // An ordinary actor get completes inside this one native transaction.
            // Explicit flow/backup snapshots and reusable helper contexts still pin.
            if (pinnedVersion == null && readContext.retainImplicitSnapshot) {
                readContext.pinReadVersion(transaction.getReadVersion().await())
            }
            readContext.requireUsable()
            block(transaction)
        }
    }

    internal suspend fun <DM : IsRootDataModel> executeNativeRead(
        request: IsFetchRequest<DM, ValuesResponse<DM>>,
        context: FoundationDBReadContext,
    ) = executeSnapshotRead(request, context)

    internal fun createReadContext(
        deferSnapshot: Boolean = false,
        retainImplicitSnapshot: Boolean = true,
        expectedStateBackupRevision: Bytes? = null,
    ) = FoundationDBReadContext(
        retainImplicitSnapshot = retainImplicitSnapshot,
        expectedStateBackupRevision = expectedStateBackupRevision,
        readBudget = FoundationDBReadBudget(executionConfiguration.maxRequestReadBytes),
        readVersionSource = {
            tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Read)) { tr ->
                tr.getReadVersion().awaitResult()
            }
        },
    ).also { if (!deferSnapshot) it.captureSnapshot() }

    internal fun requireStateBackupRevision(transaction: Transaction, expected: Bytes?) {
        if (expected != null && transaction.readTransactionRevision(transactionRevisionKey, false) != expected) {
            throw FoundationDBStateBackupChangedException()
        }
    }

    override suspend fun withStateBackupReadLock(block: suspend () -> Unit) {
        val revision = tc.run { transaction ->
            for (modelId in dataModelsById.keys) requireModelSchemaReady(transaction, modelId)
            transaction.readTransactionRevision(transactionRevisionKey, false)
        }
        withContext(FoundationDBStateBackupContext(revision)) {
            val context = currentCoroutineContext()
            for ((modelId, model) in dataModelsById) {
                verifyPrimaryCreationMetadata(
                    tc, getTableDirs(modelId), model.Meta.keyByteSize, context::ensureActive, useRetainedHistory = false,
                )
            }
            validateStateBackupSnapshot()
            block()
        }
    }

    override suspend fun validateStateBackupSnapshot() {
        val capture = requireNotNull(currentCoroutineContext()[FoundationDBStateBackupContext])
        tc.run { transaction ->
            requireStateBackupRevision(transaction, capture.revision)
            for (modelId in dataModelsById.keys) requireModelSchemaReady(transaction, modelId)
        }
    }

    internal inline fun <T> runTransactionAsync(
        crossinline block: (Transaction) -> FdbFuture<T>
    ): FdbFuture<T> {
        if (isClosing.value) throw CancellationException("Datastore closing")
        return tc.runAsync { tr ->
            block(tr)
        }
    }

    suspend fun initAsync() {
        rootDirectory = runTransactionAsync { tr ->
            directoryLayer.createOrOpen(tr, directoryRootPath)
        }.await()

        metadataDirectory = runTransaction { tr ->
            rootDirectory.createOrOpen(tr, storeMetadataModelsByIdDirectoryPath).awaitResult()
        }
        metadataPrefix = metadataDirectory.pack()
        transactionRevisionKeyBytes = packKey(metadataPrefix, transactionRevisionMetadataSuffix)
        atomicReceiptsPrefix = runTransaction { tr ->
            rootDirectory.createOrOpen(tr, listOf("__meta__", "atomic_receipts")).awaitResult().pack()
        }
        ordinaryReceiptsPrefix = runTransaction { tr ->
            rootDirectory.createOrOpen(tr, listOf("__meta__", "ordinary_receipts")).awaitResult().pack()
        }
        storageFormatPrefix = runTransaction { tr ->
            rootDirectory.createOrOpen(tr, StorageFormatDirectoryPath).awaitResult().pack()
        }

        historyFenceKey = storageFormatPrefix + "maryk.clock/history-fence-v1".encodeToByteArray()
        if (onlyCheckModelVersion) {
            check(!executionConfiguration.coordinatedHistory && runTransaction { it.get(historyFenceKey).awaitResult() == null }) {
                "Coordinated history requires a full schema check"
            }
        } else {
            val identityKey = packKey(storageFormatPrefix, TRANSACTION_RECEIPT_STORE_ID_KEY.encodeToByteArray())
            transactionReceiptStoreId = runTransaction { transaction ->
                val previous = transaction.get(identityKey).awaitResult()
                val fence = transaction.get(historyFenceKey).awaitResult()
                if (executionConfiguration.coordinatedHistory) {
                    require(keepAllVersions) { "Coordinated history requires keepAllVersions" }
                    if (fence == null) {
                        check(previous == null && transaction.readStoredModelNames(metadataPrefix).isEmpty()) {
                            "Coordinated history requires a new directory"
                        }
                        transaction.set(historyFenceKey, HLC.toStorageBytes(HLC(0uL)))
                        transaction.addWriteConflictKey(historyFenceKey)
                    } else check(fence.readHLCTimestampIfExact() != null) { "Invalid history fence" }
                } else check(fence == null) { "This directory requires coordinated history" }
                val identity = previous
                    ?: Uuid.random().toByteArray().also {
                        transaction.set(identityKey, it)
                        transaction.addWriteConflictKey(identityKey)
                    }
                Uuid.fromByteArray(identity).toString()
            }
        }

        val configuredNames = dataModelsById.mapValues { (_, model) -> model.Meta.name }
        val clockPrefix = runTransaction { transaction ->
            rootDirectory.createOrOpen(transaction, listOf("__updates__", "v1", "hlc_max")).awaitResult().pack()
        }
        clockWatermarks = FoundationDBClockWatermarks(storageFormatPrefix, clockPrefix)
        val storedNames = clockWatermarks.openLayout(tc, metadataPrefix) { transaction, name ->
            rootDirectory.open(transaction, listOf(name, "meta")).awaitResult().pack()
        }
        val missingNames = missingModelNameMappings(storedNames, configuredNames)
        openStartupTableDirectories(configuredNames, storedNames)
        if (!keepAllVersions) {
            dormantPrimaryTablePrefixes = runTransaction { tr ->
                dataModelsById.mapNotNull { (id, model) ->
                    val path = listOf(model.Meta.name, "table_versioned")
                    if (rootDirectory.asDirectory().exists(tr, path).awaitResult()) {
                        id to rootDirectory.open(tr, path).awaitResult().pack()
                    } else null
                }.toMap()
            }
        }
        if (keepAllVersions) runTransaction { transaction ->
            transaction.readStartupModelMetadata(modelHistoryGapKey) { bytes ->
                if (bytes != null) throw StorageException(HISTORY_GAP_MESSAGE)
            }
        }
        upgradeFoundationDBStorageFormat {
            initializeUpdateHistoryCoverage(storageFormatTransactionGuard)
        }
        registerSensitiveTokenGenerations()
        initializeUpdateHistoryCoverage()
        expectedSchemaEpochs.value = tc.run { transaction ->
            transaction.readStartupModelMetadata(modelSchemaStateKey) { bytes ->
                (bytes?.let(::decodeSchemaState) as? FoundationDBSchemaState.Ready)?.epoch
            }
        }
        schemaFenceReady.value = true

        val startupStarted = TimeSource.Monotonic.markNow()
        val effectiveMigrationLease = migrationConfiguration.migrationLease ?: FoundationDBMigrationLease(
            tc = tc,
            modelPrefixesById = directoriesByDataModelIndex.mapValues { (_, tableDirectories) -> tableDirectories.modelPrefix },
            scope = this,
            leaseTimeoutMs = migrationLeaseConfiguration.migrationLeaseTimeoutMs,
            heartbeatIntervalMs = migrationLeaseConfiguration.migrationLeaseHeartbeatMs,
            isStoreClosing = { isClosing.value },
        )
        val migrationStateStore = FoundationDBMigrationStateStore(
            tc = tc,
            modelPrefixesById = directoriesByDataModelIndex.mapValues { (_, tableDirectories) -> tableDirectories.modelPrefix },
            dataModelsById = dataModelsById,
        )
        if (migrationConfiguration.persistMigrationAuditEvents) {
            migrationAuditLogStore = FoundationDBMigrationAuditLogStore(
                tc = tc,
                modelPrefixesById = directoriesByDataModelIndex.mapValues { (_, tableDirectories) -> tableDirectories.modelPrefix },
                maxEntries = migrationConfiguration.migrationAuditLogMaxEntries
            )
        }

        val orderedMigrationModelIds = orderMigrationModelIds(dataModelsById)
        val storedDefinitionsContext = StoredModelDefinitionsContext()
        val preloadedSchemas = preloadStoredModelDefinitions(configuredNames, storedDefinitionsContext)
        // Check every persisted target before a different model's opening hook can write.
        suspend fun validatePendingTarget(index: UInt) {
            val (state, identity) = migrationStateStore.readProgress(index) ?: return
            val dataModel = dataModelsById.getValue(index)
            val tableDirectories = directoriesByDataModelIndex.getValue(index)
            val storedModel = readStoredModelDefinition(tc, tableDirectories.modelPrefix, storedDefinitionsContext, storeFormat = StorageFormat.CURRENT)
            if (validatePendingModelMigration(state, storedModel, dataModel, identity)) {
                migrationStateStore.clearFinalizedForPublishedVersion(index, dataModel.Meta.version, state, identity)
            }
        }
        // Only the presence check is batched. Validate each actual target with the original path.
        val pendingTargets = dataModelsById.keys.chunked(STARTUP_METADATA_BATCH_SIZE).flatMap { batch ->
            tc.run { transaction ->
                val reads = batch.map { id ->
                    val prefix = directoriesByDataModelIndex.getValue(id).modelPrefix
                    id to transaction.get(packKey(prefix, modelMigrationStateKey))
                }
                reads.mapNotNull { (id, result) -> id.takeIf { result.awaitResult() != null } }
            }
        }
        pendingTargets.forEach { validatePendingTarget(it) }
        if (versionUpdateHandler != null) {
            if (missingNames.isNotEmpty()) {
                for (id in orderedMigrationModelIds.filter { it in storedNames }) {
                    val dirs = directoriesByDataModelIndex.getValue(id)
                    val status = checkModelIfMigrationIsNeeded(
                        tc, metadataPrefix, id, dirs.modelPrefix, dataModelsById.getValue(id),
                        onlyCheckModelVersion, storedDefinitionsContext, preloadedSchemas[id],
                    ) {}.first
                    if (status is NeedsMigration) requireFoundationDBMigrationHandler(status)
                }
            }
            reservedStartupIdentities = reserveNewModelInitializations()
        }
        for ((id, dirs) in directoriesByDataModelIndex) {
            backfillRetainedRestoreDeletions(dirs, dataModelsById.getValue(id).Meta.keyByteSize)
        }
        val deferredMigrationReleaseCleanups = mutableListOf<suspend () -> Unit>()
        val modelIdsByName = dataModelsById.entries.associate { (modelId, model) -> model.Meta.name to modelId }
        val migrationDependenciesByModelId = dataModelsById.mapValues { (modelId, model) ->
            mutableListOf<MarykPrimitive>().also { model.getAllDependencies(it) }
                .mapNotNullTo(linkedSetOf()) { dependency ->
                    modelIdsByName[dependency.Meta.name]?.takeIf { it != modelId }
                }
        }

        suspend fun processModelMigration(
            index: UInt,
            preloadedDefinition: StoredModelDefinitionRecord?,
            deferFinalization: (suspend () -> Unit) -> Unit,
        ) {
            val dataModel = dataModelsById.getValue(index)
            directoriesByDataModelIndex[index]?.let { tableDirectories ->
                val indexes = dataModel.Meta.indexes.orEmpty()
                val coverageKey = packKey(tableDirectories.modelPrefix, SecondaryIndexCoverageKey)
                val targetCoverage = secondaryIndexCoverageStamp(keepAllVersions)
                val (migrationStatus, repairCoverage, sourceDefinition) = checkModelIfMigrationIsNeeded(
                    tc,
                    metadataPrefix,
                    index,
                    tableDirectories.modelPrefix,
                    dataModel,
                    onlyCheckModelVersion,
                    storedDefinitionsContext,
                    preloadedDefinition = preloadedDefinition,
                ) { transaction ->
                    val stored = transaction.get(coverageKey).awaitResult()
                    targetCoverage.takeUnless { hasSecondaryIndexCoverage(stored, keepAllVersions) }
                }
                fun indexesToBuild(added: List<IsIndexable>?) = if (repairCoverage != null) indexes else added.orEmpty()
                fun coverageAfterBuild() = repairCoverage ?: if (!keepAllVersions) targetCoverage else null
                val requireSource: (Transaction) -> Unit = { transaction ->
                    transaction.requireUnchangedModelDefinition(tableDirectories.modelPrefix, requireNotNull(sourceDefinition))
                }
                suspend fun publishCompatibleChanges(storedModel: StoredRootDataModelDefinition, added: List<IsIndexable>?) {
                    val leaseId = "schema:${dataModel.Meta.name}"
                    val published = { schemaWasPublished(index, tableDirectories, dataModel) }
                    if (!awaitStartupSchemaLease(effectiveMigrationLease, index, leaseId, startupStarted, published)) return
                    try {
                        if (published()) return
                        rebuildIndexesAndPublish(
                            index, dataModel, indexesToBuild(added), tableDirectories,
                            transactionGuard = { transaction ->
                                (effectiveMigrationLease as? FoundationDBMigrationLease)?.requireOwnership(transaction, index, leaseId)
                            },
                            secondaryIndexCoverage = coverageAfterBuild(),
                            retiredIndexes = dataModel.retiredSecondaryIndexesFrom(storedModel),
                            replaceAll = repairCoverage != null,
                            beforeFence = requireSource,
                            beforeDefinitionPublication = versionUpdateHandler?.let { handler ->
                                { handler(this, storedModel, dataModel) }
                            },
                        )
                    } finally {
                        withContext(NonCancellable) { effectiveMigrationLease.release(index, leaseId) }
                    }
                }
                when (migrationStatus) {
                    UpToDate, MigrationStatus.AlreadyProcessed -> if (repairCoverage != null) {
                        deferFinalization {
                            rebuildIndexesAndPublish(index, dataModel, indexes, tableDirectories,
                                persistModelDefinition = false, secondaryIndexCoverage = repairCoverage, replaceAll = true,
                                beforeFence = requireSource)
                        }
                    }
                    NewModel -> {
                        deferFinalization {
                            initializeModelDefinition(index, tableDirectories, dataModel, effectiveMigrationLease, repairCoverage, startupStarted)
                        }
                    }
                    is OnlySafeAdds -> {
                        deferFinalization {
                            publishCompatibleChanges(migrationStatus.storedDataModel as StoredRootDataModelDefinition, null)
                        }
                    }
                    is NewIndicesOnExistingProperties -> {
                        deferFinalization {
                            publishCompatibleChanges(migrationStatus.storedDataModel as StoredRootDataModelDefinition, migrationStatus.indexesToIndex)
                        }
                    }
                    is NeedsMigration -> handleRequiredMigration(
                        index = index,
                        dataModel = dataModel,
                        migrationStatus = migrationStatus,
                        startupStarted = startupStarted,
                        effectiveMigrationLease = effectiveMigrationLease,
                        migrationStateStore = migrationStateStore,
                        recheckMigrationStatus = {
                            validatePendingTarget(index)
                            checkModelIfMigrationIsNeeded(
                                tc = tc,
                                metadataPrefix = metadataPrefix,
                                modelId = index,
                                model = tableDirectories.modelPrefix,
                                dataModel = dataModel,
                                onlyCheckModelVersion = onlyCheckModelVersion,
                                conversionContext = storedDefinitionsContext,
                            )
                        },
                        finalizeMigration = { storedModel, transactionGuard, clearMigrationState ->
                            val indexesToBuild = indexesToBuild(migrationStatus.indexesToIndex)
                            val retired = dataModel.retiredSecondaryIndexesFrom(storedModel)
                            if (indexesToBuild.isNotEmpty() || retired.isNotEmpty() || repairCoverage != null) {
                                rebuildIndexesAndPublish(
                                    index, dataModel, indexesToBuild, tableDirectories, transactionGuard,
                                    persistModelDefinition = false, retiredIndexes = retired, replaceAll = repairCoverage != null,
                                )
                            } else publishSchemaTransition(
                                index, dataModel, tableDirectories,
                                transactionGuard = transactionGuard,
                                persistModelDefinition = false,
                            )
                            if (transactionGuard == null) {
                                versionUpdateHandler?.invoke(this, storedModel, dataModel)
                            } else {
                                migrationTransactionGuards.update { it + (index to transactionGuard) }
                                try {
                                    withContext(FoundationDBMigrationRequestContext(this@FoundationDBDataStore, transactionGuard, index)) {
                                        versionUpdateHandler?.invoke(this@FoundationDBDataStore, storedModel, dataModel)
                                    }
                                } finally {
                                    migrationTransactionGuards.update { it - index }
                                }
                            }
                            val definition = encodeModelDefinition(dataModel)
                            tc.run { transaction ->
                                transactionGuard?.invoke(transaction)
                                storeModelDefinition(
                                    transaction,
                                    metadataPrefix,
                                    index,
                                    tableDirectories.modelPrefix,
                                    dataModel.Meta.name,
                                    definition,
                                )
                                val coverage = if (indexesToBuild.isNotEmpty()) coverageAfterBuild() else repairCoverage
                                coverage?.let { transaction.set(coverageKey, it) }
                                clearMigrationState(transaction)
                            }
                        },
                        deferStartupFinalization = { finalizer, releaseCleanup ->
                            val duringStartup = !storeInitializationReady.isCompleted
                            if (duringStartup) deferredMigrationReleaseCleanups += releaseCleanup
                            deferFinalization {
                                try {
                                    finalizer()
                                } finally {
                                    if (duringStartup) deferredMigrationReleaseCleanups.remove(releaseCleanup)
                                }
                            }
                        },
                    )
                }
            }
        }

        suspend fun initializeDependentModel(index: UInt, preloadedDefinition: StoredModelDefinitionRecord? = null) {
            withContext(FoundationDBMigrationRequestContext(this@FoundationDBDataStore, modelId = index)) {
                val immediateFinalizers = mutableListOf<suspend () -> Unit>()
                processModelMigration(index, preloadedDefinition, immediateFinalizers::add)
                immediateFinalizers.forEach { it() }
            }
            if (index !in pendingMigrationModelIds.value) {
                dependencyWaitingMigrationModelIds.update { it - index }
                pendingMigrationReasons.update { it - index }
                completePendingMigration(index)
            } else {
                // The coordinator has taken ownership of readiness and its waiter.
                dependencyWaitingMigrationModelIds.update { it - index }
            }
        }

        // Phase callbacks can issue normal requests. Initialize every write prerequisite
        // and start the actor before invoking them, including during synchronous startup.
        if (sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() } && fieldEncryptionProvider == null) {
            throw RequestException(
                "Sensitive properties configured but no fieldEncryptionProvider set on FoundationDBDataStore.open"
            )
        }
        if (sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() } && fieldEncryptionProvider !is ContextualFieldEncryptionProvider) {
            throw RequestException(
                "Sensitive properties configured but fieldEncryptionProvider does not implement ContextualFieldEncryptionProvider"
            )
        }
        if (sensitiveUniqueReferencesByModelId.values.any { it.isNotEmpty() } && fieldEncryptionProvider !is SensitiveIndexTokenProvider) {
            throw RequestException(
                "Sensitive unique properties configured but fieldEncryptionProvider does not implement SensitiveIndexTokenProvider"
            )
        }
        if (
            clusterUpdateLogConfiguration.enableClusterUpdateLog &&
            sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() }
        ) {
            throw RequestException(
                "Cluster update log cannot be enabled for models with sensitive properties because update payloads are persisted unencrypted"
            )
        }

        if (clusterUpdateLogConfiguration.enableClusterUpdateLog) {
            val consumerId = clusterUpdateLogConfiguration.clusterUpdateLogConsumerId
                ?: throw RequestException("Cluster update log enabled but clusterUpdateLogConsumerId is missing")
            val originId = clusterUpdateLogConfiguration.clusterUpdateLogOriginId ?: consumerId

            val headGroupCount = 8
            clusterUpdateLogHeadGroupCount = headGroupCount
            val logDir = runTransaction { tr ->
                rootDirectory.createOrOpen(tr, listOf("__updates__", "v1", "log")).awaitResult()
            }
            val configDir = runTransaction { tr ->
                rootDirectory.createOrOpen(tr, listOf("__updates__", "v1", "config")).awaitResult()
            }
            val shardCount = clusterUpdateLogConfiguration.clusterUpdateLogShardCount
            val shardCountKey = packKey(configDir.pack(), clusterLogShardCountKeySuffix)
            runTransaction { transaction ->
                val persistedShardCountBytes = transaction.get(shardCountKey).awaitResult()
                if (persistedShardCountBytes == null) {
                    val legacyHighShardRange = Range(
                        combineToByteArray(logDir.pack(), Tuple.from(shardCount.toLong()).pack()),
                        combineToByteArray(logDir.pack(), Tuple.from(Int.MAX_VALUE.toLong() + 1L).pack()),
                    )
                    if (transaction.getRange(legacyHighShardRange, 1, false).iterator().hasNext()) {
                        throw StorageException(
                            "Legacy cluster update log contains backlog outside configured shard count $shardCount; " +
                                "reopen with the previous shard count before changing configuration"
                        )
                    }
                    transaction.set(shardCountKey, shardCount.toString().encodeToByteArray())
                } else {
                    val persistedShardCount = persistedShardCountBytes.decodeToString().toIntOrNull()
                        ?: throw StorageException("Invalid persisted cluster update log shard count")
                    if (persistedShardCount != shardCount) {
                        throw StorageException(
                            "Cluster update log shard count changed from $persistedShardCount to $shardCount; " +
                                "changing shard count requires an explicit offline log migration"
                        )
                    }
                }
            }
            val headDir = runTransaction { tr ->
                rootDirectory.createOrOpen(tr, listOf("__updates__", "v1", "heads")).awaitResult()
            }
            val consumerDir = runTransaction { tr ->
                rootDirectory.createOrOpen(tr, listOf("__updates__", "v1", "consumers", consumerId)).awaitResult()
            }

            clusterUpdateLog = ClusterUpdateLog(
                logPrefix = logDir.pack(),
                consumerPrefix = consumerDir.pack(),
                headPrefix = headDir.pack(),
                headGroupCount = headGroupCount,
                shardCount = shardCount,
                originId = originId,
                dataModelsById = dataModelsById,
                consumerId = consumerId,
                retention = clusterUpdateLogConfiguration.clusterUpdateLogRetention,
                allowDeletedAdditions = clusterUpdateLogConfiguration.clusterUpdateLogAllowDeletedAdditions,
            )
        }

        val storeWatermark = runTransaction { clockWatermarks.readMaximum(it) }
        durableVersionFloor.value = storeWatermark
        observedClusterHlc.update { maxOf(it, storeWatermark) }
        observeCommittedVersion(storeWatermark)
        clusterLogLastHlcSyncAtMs.value = HLC().toPhysicalUnixTime().toLong()

        startFlows()

        try {
            for (index in orderedMigrationModelIds) {
                val dependencyIds = migrationDependenciesByModelId[index].orEmpty()
                if (dependencyIds.isEmpty()) {
                    processModelMigration(index, preloadedSchemas.remove(index)) { finalizer ->
                        scheduledVersionUpdateHandlers.add(finalizer)
                    }
                } else {
                    dependencyWaitingMigrationModelIds.update { it + index }
                    ensurePendingMigrationWaiter(index)
                    scheduledVersionUpdateHandlers.add {
                        // Earlier synchronous finalizers have now finished. A remaining
                        // dependency is one that actually continued in the background,
                        // rather than merely another deferred startup finalizer.
                        val pendingDependencies = dependencyIds.filter {
                            it in pendingMigrationModelIds.value || it in dependencyWaitingMigrationModelIds.value
                        }
                        if (pendingDependencies.isEmpty()) {
                            initializeDependentModel(index, preloadedSchemas.remove(index))
                        } else {
                            pendingMigrationReasons.update {
                                it + (index to "Migration is waiting for dependencies ${pendingDependencies.joinToString()}")
                            }
                            launch {
                                try {
                                    storeInitializationReady.await()
                                    pendingDependencies.forEach { awaitMigrationInternal(it) }
                                    while (index in pausedMigrationModelIds.value && index !in canceledMigrationReasons.value) {
                                        delay(250.milliseconds)
                                    }
                                    canceledMigrationReasons.value[index]?.let { throw MigrationException(it) }
                                    initializeDependentModel(index)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Throwable) {
                                    error.rethrowIfFatal()
                                    val reason = "Migration dependency failed for ${dataModelsById.getValue(index).Meta.name}: ${error.message}"
                                    pendingMigrationModelIds.update { it + index }
                                    pendingMigrationReasons.update { it + (index to reason) }
                                    failPendingMigration(index, reason)
                                } finally {
                                    dependencyWaitingMigrationModelIds.update { it - index }
                                }
                            }
                        }
                    }
                }
            }

        startStoreClockSync()
        clusterUpdateLog?.also { log ->
            // Tail cluster log into this node's in-memory update flow.
            this.launch(updateDispatcher) {
                val shardCount = clusterUpdateLogConfiguration.clusterUpdateLogShardCount
                val headGroupCount = clusterUpdateLogHeadGroupCount
                val modelIds = dataModelsById.keys.sorted()
                val modelCount = modelIds.size
                if (modelCount == 0) return@launch
                val pairCount = shardCount * modelCount
                val cursors = arrayOfNulls<ByteArray>(pairCount)
                var shard = 0
                var modelIndex = 0
                var idle = 0
                var backoffMs = 100L

                fun idx(modelIndex: Int, shard: Int) = (modelIndex * shardCount) + shard
                fun advancePair() {
                    shard++
                    if (shard >= shardCount) {
                        shard = 0
                        modelIndex = (modelIndex + 1) % modelCount
                    }
                }

                fun recoverPrunedCursors(index: Int, id: UInt) {
                    for (first in 0 until shardCount step RETENTION_CURSOR_BATCH_SIZE) {
                        val repaired = runTransaction { tr ->
                            buildList {
                                for (part in first until minOf(first + RETENTION_CURSOR_BATCH_SIZE, shardCount)) {
                                    val position = idx(index, part)
                                    val current = cursors[position] ?: log.readCursorKey(tr, part, id)
                                    val resume = log.resumeAfterPruning(tr, part, id, current) ?: continue
                                    log.writeCursorKey(tr, part, id, resume)
                                    add(position to resume)
                                }
                            }
                        }
                        // A failed or retried native transaction must not advance the in-memory cursor.
                        for ((position, resume) in repaired) cursors[position] = resume
                    }
                }

                while (isActive) {
                    val modelId = modelIds[modelIndex]
                    try {
                        if ((activeUpdateListenersByModelId[modelId]?.value ?: 0) <= 0) {
                            advancePair()
                            idle++
                            if (idle >= pairCount) {
                                idle = 0
                                try {
                                    waitForAnyClusterLogHeadChange(
                                        headGroupCount = headGroupCount,
                                        timeoutMs = clusterUpdateLogConfiguration.clusterUpdateLogPollInterval.inWholeMilliseconds
                                    )
                                } catch (error: Throwable) {
                                    error.rethrowIfFatal()
                                    delay(clusterUpdateLogConfiguration.clusterUpdateLogPollInterval)
                                }
                            }
                            continue
                        }

                        val i = idx(modelIndex, shard)
                        if (cursors[i] == null) {
                            cursors[i] = runTransaction { tr ->
                                log.readCursorKey(tr, shard, modelId)
                            }
                        }
                        clusterLogTailTransactions.incrementAndGet()
                        val tail = try {
                            runTransaction(modelId) { tr ->
                                log.tailOnce(
                                    tr = tr,
                                    shard = shard,
                                    modelId = modelId,
                                    cursorKey = cursors[i],
                                    limit = clusterUpdateLogConfiguration.clusterUpdateLogBatchSize,
                                    useNativeSnapshotBoundary = true,
                                )
                            }
                        } catch (error: Throwable) {
                            val gap = error.unwrapFdb() as? ClusterLogRetentionGapException ?: throw error
                            try {
                                // One snapshot replaces the whole stream, even if several shards were pruned.
                                recoverPrunedCursors(modelIndex, modelId)
                            } finally {
                                failModelListeners(modelId, gap)
                            }
                            clusterLogTailErrors.incrementAndGet()
                            advancePair()
                            continue
                        }

                        afterClusterTailBatch.value?.invoke(shard, tail.decoded.isNotEmpty())
                        publishCommittedTransactionUpdates {
                            for (decoded in tail.decoded) {
                                val model = dataModelsById.getValue(decoded.header.modelId)
                                observedClusterHlc.update { maxOf(it, decoded.update.version) }
                                clusterLogDecodedUpdates.incrementAndGet()
                                emitFlowUpdate(
                                    decoded.toInternalUpdate(model),
                                    foundationDbCommitVersion = decoded.commitVersion,
                                )
                            }
                        }
                        if (tail.decoded.isNotEmpty()) {
                            clusterLogLastDecodedAtMs.value = HLC().toPhysicalUnixTime().toLong()
                        }

                        tail.lastKey?.also { lastKey ->
                            cursors[i] = lastKey
                            runTransaction { tr ->
                                log.writeCursorKey(tr, shard, modelId, lastKey)
                            }
                        }

                        // Visit every shard/model even when one shard remains busy.
                        // Own-origin entries also count as progress.
                        advancePair()
                        if (tail.lastKey == null) {
                            idle++
                            if (idle >= pairCount) {
                                idle = 0
                                try {
                                    waitForAnyClusterLogHeadChange(
                                        headGroupCount = headGroupCount,
                                        timeoutMs = clusterUpdateLogConfiguration.clusterUpdateLogPollInterval.inWholeMilliseconds
                                    )
                                } catch (error: Throwable) {
                                    error.rethrowIfFatal()
                                    delay(clusterUpdateLogConfiguration.clusterUpdateLogPollInterval)
                                }
                            }
                        } else {
                            idle = 0
                        }

                        clusterLogLastTailAtMs.value = HLC().toPhysicalUnixTime().toLong()
                        backoffMs = 100L
                        clusterLogCurrentBackoffMs.value = backoffMs
                    } catch (e: CancellationException) {
                        throw e
                    } catch (error: Throwable) {
                        error.rethrowIfFatal()
                        clusterLogTailErrors.incrementAndGet()
                        val cause = error.unwrapFdb()
                        if (cause is ClusterLogIntegrityException) {
                            // Keep the cursor at the last complete batch and tell listeners their view has a gap.
                            failModelListeners(modelId, cause)
                            advancePair()
                        }
                        clusterLogCurrentBackoffMs.value = backoffMs
                        delay(backoffMs.milliseconds)
                        backoffMs = minOf(backoffMs * 2, 5_000L)
                    }
                }
            }

            // Retention GC. Clears by HLC timestamp from key.
            this.launch(updateDispatcher) {
                val shardCount = clusterUpdateLogConfiguration.clusterUpdateLogShardCount
                val batchSize = minOf(clusterUpdateLogConfiguration.clusterUpdateLogBatchSize, 128)
                val modelIds = dataModelsById.keys.sorted()
                while (isActive) {
                    try {
                        val cutoff = ClusterUpdateLog.cutoffTimestamp(clusterUpdateLogConfiguration.clusterUpdateLogRetention)
                        retentionScan@ for (shard in 0 until shardCount) {
                            for (modelId in modelIds) {
                                if (!isActive) break@retentionScan
                                var hasMore: Boolean
                                do {
                                    hasMore = runTransaction { tr ->
                                        log.clearBefore(tr, shard, modelId, cutoff, batchSize)
                                    }
                                } while (hasMore && isActive)
                            }
                        }
                        clusterLogGcRuns.incrementAndGet()
                        delay(5.minutes)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (error: Throwable) {
                        error.rethrowIfFatal()
                        clusterLogGcErrors.incrementAndGet()
                        delay(5_000L.milliseconds)
                    }
                }
            }
        }

            scheduledVersionUpdateHandlers.forEach { it() }
            preloadedSchemas.clear()
            storeInitializationReady.complete(Unit)
        } catch (failure: Throwable) {
            deferredMigrationReleaseCleanups.asReversed().forEach { releaseCleanup ->
                try {
                    releaseCleanup()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            throw failure
        }
    }

    private fun preloadStoredModelDefinitions(
        configuredNames: Map<UInt, String>,
        context: StoredModelDefinitionsContext,
    ): MutableMap<UInt, StoredModelDefinitionRecord> {
        val reusable = mutableMapOf<UInt, StoredModelDefinitionRecord>()
        var remainingCacheBytes = 8 * 1024 * 1024
        val storedNames = readStoredModelNamesById()
        val knownPrefixes = buildMap {
            for ((id, name) in storedNames) {
                if (configuredNames[id] == name) put(id, directoriesByDataModelIndex.getValue(id).modelPrefix)
            }
        }
        val batches = knownPrefixes.keys.chunked(STARTUP_SCHEMA_BATCH_SIZE)
        val batchById = buildMap {
            for ((batchIndex, batch) in batches.withIndex()) {
                for (id in batch) put(id, batchIndex)
            }
        }
        val attempted = mutableSetOf<UInt>()
        var activeBatch = -1
        var prefetched = emptyMap<UInt, StoredModelDefinitionRecord?>()
        // Decode in catalogue order. Startup reuses bytes only after verifying the schema generation.
        loadStoredModelDefinitions(storedNames.entries) { (id, name) ->
            val batchIndex = batchById[id]
            val source = if (batchIndex != null && attempted.add(id)) {
                if (activeBatch != batchIndex) {
                    prefetched = readStoredModelDefinitionBatch(tc, batches[batchIndex].associateWith { knownPrefixes.getValue(it) })
                    activeBatch = batchIndex
                }
                prefetched[id]?.let { record ->
                    val decoded = record.decode(context, StorageFormat.CURRENT)
                    val size = record.definition.model.size + (record.definition.dependents?.size ?: 0)
                    if (record.generation?.size == 16 && size <= remainingCacheBytes) {
                        reusable[id] = record
                        remainingCacheBytes -= size
                    }
                    decoded
                }
            } else {
                // Unconfigured roots can still be dependencies. Deferred definitions are reread
                // using the original loader path after their dependencies have been registered.
                val prefix = knownPrefixes[id] ?: tc.run { transaction ->
                    rootDirectory.open(transaction, listOf(name, "meta")).awaitResult().pack()
                }
                readStoredModelDefinition(tc, prefix, context, storeFormat = StorageFormat.CURRENT)
            }
            if (source != null && source.Meta.name != name) throw StorageException("Stored definition does not match directory $name")
            source
        }
        return reusable
    }

    private fun openStartupTableDirectories(configuredNames: Map<UInt, String>, storedNames: Map<UInt, String>) {
        val directoryNames = tableDirectoryNames(keepAllVersions)
        for (batch in configuredNames.entries.chunked(STARTUP_DIRECTORY_BATCH_SIZE)) {
            val known = batch.filter { (id, name) -> storedNames[id] == name }
            // Existing paths can share a read version. Creation still uses one model per transaction.
            val opened = if (known.isEmpty()) emptyMap() else runTransaction { transaction ->
                val pending = known.associate { (id, name) ->
                    id to directoryNames.associateWith { directory ->
                        rootDirectory.open(transaction, listOf(name, directory))
                    }
                }
                val resolved = try {
                    pending.mapValues { (_, directories) ->
                        buildMap {
                            for ((directory, future) in directories) {
                                try {
                                    put(directory, future.awaitResult())
                                } catch (_: NoSuchDirectoryException) {
                                    // Resolve the remaining lookups before the transaction ends.
                                }
                            }
                        }.takeIf { it.size == directoryNames.size }
                    }
                } catch (failure: Throwable) {
                    pending.values.forEach { directories ->
                        directories.values.filterNot { it.isDone }.forEach { it.cancel() }
                    }
                    throw failure
                }
                if (requiresWritableStartupDirectoryCheck) {
                    for ((id, name) in known) {
                        if (resolved[id] != null) {
                            // These direct siblings share a directory layer. Check writability once
                            // per model, after proving its directories exist in this transaction.
                            rootDirectory.createOrOpen(transaction, listOf(name, "meta")).awaitResult()
                        }
                    }
                }
                resolved
            }
            for ((id, name) in batch) {
                directoriesByDataModelIndex[id] = opened[id]?.let { tableDirectories(id, keepAllVersions, it) }
                    ?: openTableDirs(id, name, historic = keepAllVersions)
            }
        }
    }

    private fun <T> Transaction.readStartupModelMetadata(
        suffix: ByteArray,
        decode: (ByteArray?) -> T,
    ): Map<UInt, T> = buildMap {
        for (batch in directoriesByDataModelIndex.entries.chunked(STARTUP_METADATA_BATCH_SIZE)) {
            val pending = batch.map { (id, directories) ->
                id to this@readStartupModelMetadata.get(packKey(directories.modelPrefix, suffix))
            }
            for ((id, future) in pending) put(id, decode(future.awaitResult()))
        }
    }

    internal fun openTableDirs(
        modelId: UInt,
        modelName: String,
        historic: Boolean = false
    ): IsTableDirectories = runTransaction { tr -> openTableDirs(tr, modelId, modelName, historic) }

    internal fun retainedHistoryDirectories(tr: Transaction, directories: IsTableDirectories): HistoricTableDirectories? {
        if (directories is HistoricTableDirectories) return directories
        val modelId = directories.modelId
        val name = dataModelsById.getValue(modelId).Meta.name
        if (!rootDirectory.asDirectory().exists(tr, listOf(name, "table_versioned")).awaitResult()) return null
        return openTableDirs(tr, modelId, name, historic = true) as HistoricTableDirectories
    }

    internal fun retainedUpdateHistoryPrefix(tr: Transaction, modelId: UInt): ByteArray? {
        val path = listOf(dataModelsById.getValue(modelId).Meta.name, "update_history")
        if (!rootDirectory.asDirectory().exists(tr, path).awaitResult()) return null
        return rootDirectory.open(tr, path).awaitResult().pack()
    }

    private fun tableDirectoryNames(historic: Boolean): List<String> = buildList {
        addAll(CurrentModelDirectoryNames)
        if (keepUpdateHistoryIndex) add("update_history")
        if (historic) addAll(HistoricalModelDirectoryNames)
    }

    private fun openTableDirs(tr: Transaction, modelId: UInt, modelName: String, historic: Boolean): IsTableDirectories =
        tableDirectories(modelId, historic, tableDirectoryNames(historic).associateWith { directory ->
            val path = listOf(modelName, directory)
            if (preserveExistingHistoryLayout && (directory == "update_history" || directory in HistoricalModelDirectoryNames)) {
                rootDirectory.open(tr, path).awaitResult()
            } else {
                rootDirectory.createOrOpen(tr, path).awaitResult()
            }
        })

    private fun tableDirectories(modelId: UInt, historic: Boolean, dirs: Map<String, DirectorySubspace>): IsTableDirectories {
        val modelDir = dirs.getValue("meta")
        val keysDir = dirs.getValue("keys")
        val tableDir = dirs.getValue("table")
        val uniqueDir = dirs.getValue("unique")
        val indexDir = dirs.getValue("index")
        val replicationTombstoneDir = dirs.getValue("replication_tombstones")
        val updateHistoryDir = dirs["update_history"]

        return if (!historic) {
            TableDirectories(
                dataStore = this,
                modelId = modelId,
                model  = modelDir,
                keys   = keysDir,
                table  = tableDir,
                unique = uniqueDir,
                index  = indexDir,
                replicationTombstones = replicationTombstoneDir,
                updateHistory = updateHistoryDir
            )
        } else {
            HistoricTableDirectories(
                dataStore     = this,
                modelId       = modelId,
                model         = modelDir,
                keys          = keysDir,
                table         = tableDir,
                unique        = uniqueDir,
                index         = indexDir,
                replicationTombstones = replicationTombstoneDir,
                updateHistory = updateHistoryDir,
                historicTable = dirs.getValue("table_versioned"),
                historicIndex = dirs.getValue("index_versioned"),
                historicUnique = dirs.getValue("unique_versioned")
            )
        }
    }

    private fun startStoreClockSync() {
        launch(updateDispatcher) {
            val pollMillis = maxOf(1_000L, clusterUpdateLogConfiguration.clusterUpdateLogPollInterval.inWholeMilliseconds)
            var backoffMs = 100L
            while (isActive) {
                try {
                    val maximum = runTransaction { clockWatermarks.readMaximum(it) }
                    observedClusterHlc.update { maxOf(it, maximum) }
                    observeCommittedVersion(maximum)
                    clusterLogHlcSyncTransactions.incrementAndGet()
                    clusterLogLastHlcSyncAtMs.value = HLC().toPhysicalUnixTime().toLong()
                    backoffMs = 100L
                    clusterLogHlcCurrentBackoffMs.value = 0L

                    if (clusterUpdateLog == null) {
                        delay(pollMillis.milliseconds)
                    } else {
                        // A writer with logging off updates the clock without changing a journal head.
                        withTimeoutOrNull(pollMillis) {
                            waitForAnyClusterLogHeadChange(clusterUpdateLogHeadGroupCount, pollMillis, reader = 1)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    clusterLogHlcSyncErrors.incrementAndGet()
                    clusterLogHlcCurrentBackoffMs.value = backoffMs
                    delay(backoffMs.milliseconds)
                    backoffMs = minOf(backoffMs * 2, 5_000L)
                }
            }
        }
    }

    override val streamsScanBatches: Boolean get() = true
    override val independentReadSnapshotsReady: Boolean
        get() = storeInitializationReady.isCompleted && pendingMigrationModelIds.value.isEmpty() &&
            dependencyWaitingMigrationModelIds.value.isEmpty()

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startFlows() {
        super.startFlows()

        this.launch {
            while (isActive) {
                delay(1_000.milliseconds)
                val completed = completedOrdinaryReceipts.drain()
                if (completed.isNotEmpty()) {
                    try {
                        completed.chunked(256).forEach { keys ->
                            tc.run { transaction -> keys.forEach { transaction.clear(it.bytes) } }
                        }
                    } catch (error: Throwable) {
                        error.rethrowIfFatal()
                        completedOrdinaryReceipts.restore(completed)
                        if (error is CancellationException) throw error
                    }
                }
            }
        }

        this.launch {
            var clock = HLC(durableVersionFloor.value)
            storeActorHasStarted.complete(Unit)
            try {
                processStoreActions(
                    createReadContext = { createReadContext(deferSnapshot = true, retainImplicitSnapshot = false) },
                    closeReadContext = {},
                    readStateAllocations = { model, key, context ->
                        val id = getDataModelId(model)
                        val dirs = getTableDirs(id)
                        val prefix = packKey(dirs.modelPrefix, incrementingMapWatermarkPrefix(id, key.bytes))
                        val capture = currentCoroutineContext()[FoundationDBStateBackupContext]
                        val allocationContext = if (capture == null) requireNotNull(context)
                            else createReadContext(deferSnapshot = true, expectedStateBackupRevision = capture.revision)
                        runReadTransaction(allocationContext, id) { transaction ->
                            val collector = StateBackupAllocationCollector(model)
                            val iterator = transaction.getRange(Range.startsWith(prefix)).iterator()
                            while (iterator.hasNext()) {
                                val row = iterator.nextBlocking()
                                collector.add(row.key.copyOfRange(prefix.size, row.key.size), row.value)
                            }
                            collector.snapshot()
                        }
                    },
                    createFlowSnapshotBoundary = { readContext ->
                        this@FoundationDBDataStore.createFlowSnapshotBoundary(readContext?.readVersion)
                    },
                ) { storeAction, initialReadContext ->
                    val capture = currentCoroutineContext()[FoundationDBStateBackupContext]
                    val nativeRead = storeAction.executionContext as? FoundationDBReadContext
                    val readContext = nativeRead ?: if (capture == null) initialReadContext
                        else createReadContext(deferSnapshot = true, expectedStateBackupRevision = capture.revision)
                    val fetch = storeAction.request as? IsFetchRequest<*, *>
                    if (readContext != null && fetch != null) {
                        readContext.referencedModelIds = fetch.referencedModelIds()
                    }
                    val requestContext = (storeAction.executionContext as? FoundationDBMigrationRequestContext)
                        ?.takeIf { it.owner === this@FoundationDBDataStore }
                    withContext(requestContext ?: EmptyCoroutineContext) {
                        val cache = when (storeAction.request) {
                            is AddRequest<*>, is ChangeRequest<*>, is FoundationDBBulkAddRequest<*> -> null
                            else -> Cache.forRequest(storeAction.request)
                        }
                        try {
                        if (storeAction.request.requestExecutionKind == RequestExecutionKind.Mutation) {
                            val observed = observedClusterHlc.value
                            val sourceVersion = (storeAction.request as? UpdateResponse<*>)?.update?.version
                            val fence = if (executionConfiguration.coordinatedHistory) {
                                check(sourceVersion == null) { "Historical replay is disabled with coordinated history" }
                                runTransaction { historyFence(it) }
                            } else 0uL
                            val maxObserved = maxOf(observed, sourceVersion ?: fence, durableVersionFloor.value)
                            val next = if (maxObserved != 0uL) {
                                clock.calculateMaxTimeStamp(HLC(maxObserved))
                            } else clock.calculateMaxTimeStamp()
                            if (sourceVersion == null) requireSafeUpdateVersion(next.timestamp)
                            clock = next
                            observeCommittedVersion(clock.timestamp)
                        }
                        @Suppress("UNCHECKED_CAST")
                        when (val request = storeAction.request) {
                            is FoundationDBBulkAddRequest<*> -> {
                                val firstVersion = clock
                                // A failed window can still have committed a subset of its rows.
                                clock = request.lastVersion(firstVersion)
                                observeCommittedVersion(clock.timestamp)
                                publishCommittedTransactionUpdates {
                                    val response = processBulkAdd(request as FoundationDBBulkAddRequest<IsRootDataModel>, firstVersion)
                                    (storeAction.response as CompletableDeferred<AddResponse<IsRootDataModel>>).complete(response)
                                }
                            }
                            is AddRequest<*> ->
                                processAddRequest(clock, storeAction as AnyAddStoreAction)
                            is ChangeRequest<*> ->
                                processChangeRequest(clock, storeAction as AnyChangeStoreAction)
                            is DeleteRequest<*> ->
                                processDeleteRequest(clock, storeAction as AnyDeleteStoreAction, requireNotNull(cache))
                            is HistoryAllocationsRequest -> {
                                val id = getDataModelId(request.dataModel)
                                val dirs = getTableDirs(id)
                                val result = runReadTransaction(requireNotNull(readContext), id) { transaction ->
                                    val key = request.key.bytes
                                    val creationBytes = transaction.get(packKey(dirs.keysPrefix, key)).awaitResult()
                                    if (creationBytes == null || !creationBytes.contentEquals(allocationVersionBytes(request.creationVersion))) {
                                        throw RequestException("Record lifetime changed during history backup")
                                    }
                                    val headVersion = transaction.get(packKey(dirs.tablePrefix, key)).awaitResult()?.readHLCTimestampIfExact()
                                    val currentMaxima = if (headVersion != null && headVersion <= request.toVersion) {
                                        StateBackupAllocationCollector(request.dataModel)
                                    } else null
                                    val current = packKey(dirs.modelPrefix, incrementingMapWatermarkPrefix(id, key))
                                    val history = packKey(dirs.modelPrefix, incrementingMapHistoryPrefix(id, key))
                                    val coverage = packKey(history, allocationVersionBytes(ALLOCATION_COVERAGE_VERSION))
                                    val counters = transaction.getRange(Range.startsWith(current)).iterator()
                                    while (counters.hasNext()) {
                                        val row = counters.nextBlocking()
                                        val reference = row.key.copyOfRange(current.size, row.key.size)
                                        requireAllocationHistoryCoverage(transaction.get(packKey(coverage, reference)).awaitResult() != null)
                                        currentMaxima?.add(reference, row.value)
                                    }
                                    val collector = HistoryAllocationCollector(request.dataModel, request.creationVersion, request.toVersion, request.maxVersions)
                                    val events = transaction.getRange(Range(history, allocationHistoryUpperBound(history, request.toVersion))).iterator()
                                    while (events.hasNext()) {
                                        val row = events.nextBlocking()
                                        collector.addRow(row.key, history.size, row.value)
                                    }
                                    collector.snapshot(currentMaxima?.snapshot())
                                }
                                (storeAction.response as CompletableDeferred<HistoryAllocationsResponse>).complete(HistoryAllocationsResponse(result))
                            }
                            is HistoryBackupCoverageRequest -> {
                                val id = getDataModelId(request.dataModel)
                                request.checkCoverage {
                                    val context = currentCoroutineContext()
                                    verifyPrimaryCreationMetadata(
                                        tc, getTableDirs(id), request.dataModel.Meta.keyByteSize,
                                        context::ensureActive, useRetainedHistory = request.historyCutoff != null,
                                        historyCutoff = request.historyCutoff,
                                    )
                                    val cutoff = request.historyCutoff
                                    if (cutoff != null && canUseUpdateHistoryIndex(id) &&
                                        !checkUpdateHistoryIndex(id, repair = false, backupCutoff = cutoff)
                                    ) {
                                        throw StorageException("Backup update-history index for ${request.dataModel.Meta.name} refers to revisions missing from primary history")
                                    }
                                }
                                (storeAction.response as CompletableDeferred<HistoryBackupCoverageResponse>).complete(HistoryBackupCoverageResponse)
                            }
                            is VerifyRestoreTargetAbsenceRequest -> {
                                val id = getDataModelId(request.dataModel)
                                runReadTransaction(requireNotNull(readContext), id) { transaction ->
                                    verifyAbsentRestoreKeys(transaction, getTableDirs(id), request.keys, request.creations)
                                }
                                (storeAction.response as CompletableDeferred<VerifyRestoreTargetAbsenceResponse>).complete(VerifyRestoreTargetAbsenceResponse)
                            }
                            is GetRequest<*> ->
                                processGetRequest(storeAction as AnyGetStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is ScanRequest<*> ->
                                processScanRequest(storeAction as AnyScanStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is GetChangesRequest<*> ->
                                processGetChangesRequest(storeAction as AnyGetChangesStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is ScanChangesRequest<*> ->
                                processScanChangesRequest(storeAction as AnyScanChangesStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is ScanUpdateHistoryRequest<*>, is GetUpdateHistoryRequest<*>, is VerifiedUpdateHistoryRequest<*> ->
                                processScanUpdateHistoryRequest(storeAction as AnyScanUpdateHistoryStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is GetUpdatesRequest<*> ->
                                processGetUpdatesRequest(storeAction as AnyGetUpdatesStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is ScanUpdatesRequest<*> ->
                                processScanUpdatesRequest(storeAction as AnyScanUpdatesStoreAction, requireNotNull(cache), requireNotNull(readContext))
                            is UpdateResponse<*> -> when (val update = (storeAction.request as UpdateResponse<*>).update) {
                                is AdditionUpdate<*> ->
                                    processAdditionUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is ChangeUpdate<*> ->
                                    processChangeUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is RemovalUpdate<*> ->
                                    processDeleteUpdate(storeAction as AnyProcessUpdateResponseStoreAction, requireNotNull(cache))
                                is InitialChangesUpdate<*> ->
                                    processInitialChangesUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is InitialValuesUpdate<*> ->
                                    throw RequestException("Cannot process Values requests into data store since they do not contain all version information, do a changes request")
                                is OrderedKeysUpdate<*> ->
                                    throw RequestException("Cannot process Update requests into data store since they do not contain all change information, do a changes request")
                                else -> throw TypeException("Unknown update type $update for datastore processing")
                            }
                            else -> throw TypeException("Unsupported request type ${request::class.simpleName}")
                        }
                        } catch (e: CancellationException) {
                            storeAction.response.cancel(e)
                            if (!isActive) {
                                throw e
                            }
                        } catch (e: Throwable) {
                            e.rethrowIfFatal()
                            storeAction.response.completeExceptionally(e.unwrapFdb())
                        }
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

    /**
     * Fence cleanup, every rebuild write and publication behind one model-local
     * epoch. A failed/cancelled rebuild deliberately leaves Rebuilding persisted
     * so a later opener with the same target can take it over safely.
     */
    private val maintenanceProgressByModel = atomic<Map<UInt, FoundationDBMaintenanceProgress>>(emptyMap())

    fun maintenanceProgress(dataModelId: UInt): FoundationDBMaintenanceProgress? = maintenanceProgressByModel.value[dataModelId]

    private suspend fun indexRebuildPartitions(directories: IsTableDirectories): Pair<Long, List<Range>> {
        val sourcePrefixes = listOf(directories.tablePrefix) +
            if (directories is HistoricTableDirectories) listOf(directories.historicTablePrefix) else emptyList()
        val sourceRanges = sourcePrefixes.map { Range.startsWith(it) }
        val context = FoundationDBTransactionContext(FoundationDBTransactionKind.Maintenance)
        val estimated = tc.runSuspending(context) { transaction ->
            val estimates = sourceRanges.map { transaction.getEstimatedRangeSizeBytes(it) }
            try {
                estimates.sumOf { it.await() }
            } finally {
                estimates.forEach { if (!it.isDone) it.cancel() }
            }
        }
        if (executionConfiguration.maintenanceConcurrency == 1) {
            return estimated to listOf(Range.startsWith(directories.keysPrefix))
        }
        val target = maxOf(executionConfiguration.maintenancePartitionBytes,
            (estimated - 1) / MAX_INDEX_REBUILD_PARTITIONS + 1)
        val firstPages = tc.runSuspending(context) { transaction ->
            val reads = sourceRanges.map { transaction.getRangeSplitPoints(it, target, INDEX_REBUILD_SPLIT_POINT_LIMIT) }
            try {
                reads.map { it.await() }
            } finally {
                reads.forEach { if (!it.isDone) it.cancel() }
            }
        }
        val partitions = partitionIndexRebuild(
            directories.keysPrefix, dataModelsById.getValue(directories.modelId).Meta.keyByteSize,
            sourcePrefixes, firstPages,
        ) { range ->
            // These are estimates. Each page can retry independently and has its own transaction lifetime.
            tc.runSuspending(context) { transaction ->
                transaction.getRangeSplitPoints(range, target, INDEX_REBUILD_SPLIT_POINT_LIMIT).await()
            }
        }
        return estimated to partitions
    }

    private suspend fun initializeModelDefinition(
        id: UInt,
        directories: IsTableDirectories,
        dataModel: IsRootDataModel,
        lease: MigrationLease,
        secondaryIndexCoverage: ByteArray?,
        startupStarted: TimeMark,
    ) {
        val name = dataModel.Meta.name
        val handler = versionUpdateHandler
        val definition = encodeModelDefinition(dataModel)
        val pendingKey = packKey(directories.modelPrefix, modelInitializationSchemaKey)
        val activeKey = packKey(directories.modelPrefix, modelDefinitionKey)
        val identity = if (handler != null) migrationTargetIdentity(dataModel) else null
        val leaseId = "initialize:$name"
        if (handler != null && !awaitStartupSchemaLease(lease, id, leaseId, startupStarted, {
                schemaWasPublished(id, directories, dataModel)
            })) {
            return
        }
        try {
            val requireInitializationOwnership: (Transaction) -> Unit = { transaction ->
                (lease as? FoundationDBMigrationLease)?.requireOwnership(transaction, id, leaseId)
                if (!transaction.get(pendingKey).awaitResult().contentEquals(identity)) {
                    throw MigrationException("Pending initialization identity changed for $name")
                }
            }
            val needsHook = tc.run { transaction ->
                (lease as? FoundationDBMigrationLease)?.takeIf { handler != null }
                    ?.requireOwnership(transaction, id, leaseId)
                val active = transaction.get(activeKey).awaitResult()
                if (active != null) {
                    val dependents = transaction.get(packKey(directories.modelPrefix, modelDependentsDefinitionKey)).awaitResult()
                    if (!active.contentEquals(definition.model) || !dependents.contentEquals(definition.dependents)) {
                        throw MigrationException("Model $name was concurrently initialized with a different schema")
                    }
                    return@run false
                }
                reserveModelInitialization(transaction, directories, name, identity)
                if (identity == null) {
                    storeModelDefinition(transaction, metadataPrefix, id, directories.modelPrefix, name, definition)
                    secondaryIndexCoverage?.let { transaction.set(packKey(directories.modelPrefix, SecondaryIndexCoverageKey), it) }
                }
                identity != null
            }
            if (needsHook) {
                withContext(FoundationDBMigrationRequestContext(this, requireInitializationOwnership, id)) {
                    requireNotNull(handler).invoke(this@FoundationDBDataStore, null, dataModel)
                }
                tc.run { transaction ->
                    requireInitializationOwnership(transaction)
                    storeModelDefinition(transaction, metadataPrefix, id, directories.modelPrefix, name, definition)
                    secondaryIndexCoverage?.let { transaction.set(packKey(directories.modelPrefix, SecondaryIndexCoverageKey), it) }
                }
            }
        } finally {
            if (handler != null) withContext(NonCancellable) { lease.release(id, leaseId) }
        }
    }

    private suspend fun awaitStartupSchemaLease(
        lease: MigrationLease,
        id: UInt,
        leaseId: String,
        startupStarted: TimeMark,
        published: () -> Boolean,
    ): Boolean {
        val waiting = TimeSource.Monotonic.markNow()
        val poll = 250.milliseconds
        val expiryWait = migrationLeaseConfiguration.migrationLeaseTimeoutMs.milliseconds + poll
        val startupBudget = migrationConfiguration.migrationStartupBudgetMs?.milliseconds
            ?.takeUnless { storeInitializationReady.isCompleted }
        while (!lease.tryAcquire(id, leaseId)) {
            if (published()) return false
            val remaining = minOf(expiryWait - waiting.elapsedNow(), startupBudget?.let { it - startupStarted.elapsedNow() }
                ?: expiryWait)
            if (lease !is FoundationDBMigrationLease || remaining <= 0.milliseconds) {
                throw MigrationException("Migration lease could not be acquired within the startup budget for $leaseId")
            }
            delay(minOf(poll, remaining))
        }
        return true
    }

    private fun schemaWasPublished(id: UInt, directories: IsTableDirectories, model: IsRootDataModel): Boolean {
        val prefix = directories.modelPrefix
        val definition = encodeModelDefinition(model)
        val (published, epoch) = tc.run { transaction ->
            val state = readModelSchemaState(transaction, prefix)
            if (state is FoundationDBSchemaState.Rebuilding) {
                val target = modelSchemaTarget(model)
                if (!isCompatibleRebuildTarget(state.target, target)) {
                    throw StorageException("Model ${model.Meta.name} is rebuilding for ${state.target}; cannot open $target")
                }
                return@run false to null
            }
            val actual = transaction.get(packKey(prefix, modelDefinitionKey)).awaitResult()
            val matches = actual.contentEquals(definition.model) &&
                transaction.get(packKey(prefix, modelDependentsDefinitionKey)).awaitResult().contentEquals(definition.dependents)
            matches to (state as? FoundationDBSchemaState.Ready)?.epoch
        }
        if (published) expectedSchemaEpochs.update { it + (id to epoch) }
        return published
    }

    private suspend fun reserveNewModelInitializations(): Map<UInt, ByteArray> {
        val unversionedModels = tc.run { transaction ->
            transaction.readStartupModelMetadata(modelVersionKey) { it == null }
        }
        val reserved = mutableMapOf<UInt, ByteArray>()
        for ((id, absent) in unversionedModels) {
            if (!absent) continue
            val directories = directoriesByDataModelIndex.getValue(id)
            val model = dataModelsById.getValue(id)
            val identity = migrationTargetIdentity(model)
            tc.run { transaction ->
                if (transaction.get(packKey(directories.modelPrefix, modelDefinitionKey)).awaitResult() == null) {
                    reserveModelInitialization(transaction, directories, model.Meta.name, identity)
                    ensureModelNameMapping(transaction, metadataPrefix, id, model.Meta.name)
                }
            }
            reserved[id] = identity
        }
        return reserved
    }

    private fun reserveModelInitialization(transaction: Transaction, directories: IsTableDirectories, name: String, identity: ByteArray?) {
        val pendingKey = packKey(directories.modelPrefix, modelInitializationSchemaKey)
        val pending = transaction.get(pendingKey).awaitResult()
        if (pending != null) {
            if (identity == null) throw MigrationException("Resume initialization of $name with its original version update handler")
            if (!pending.contentEquals(identity)) throw MigrationException("Pending initialization schema changed for $name")
            return
        }
        val recordPrefixes = listOfNotNull(
            directories.keysPrefix, directories.tablePrefix, primaryHistoryPrefix(directories),
            directories.replicationTombstonePrefix,
        )
        val reads = recordPrefixes.map { prefix -> transaction.getRange(Range.startsWith(prefix), 1).asList() }
        val hasRetainedData = try {
            reads.any { it.awaitResult().isNotEmpty() }
        } finally {
            reads.forEach { it.cancel() }
        }
        if (hasRetainedData) {
            throw MigrationException(
                "Model $name has retained data without a published schema or initialization identity. Recover its writing schema before opening.",
            )
        }
        if (identity != null) transaction.set(pendingKey, identity)
    }

    internal val updateHistoryScanIntegrity = UpdateHistoryScanIntegrity()

    override suspend fun verifyUpdateHistoryIndex(dataModelId: UInt): Boolean =
        executeIndexMaintenance(dataModelId, repair = false) { checkUpdateHistoryIndex(it, repair = false) }

    override suspend fun repairUpdateHistoryIndex(dataModelId: UInt) {
        executeIndexMaintenance(dataModelId) { checkUpdateHistoryIndex(it, repair = true) }
    }

    override suspend fun verifySecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = false)

    override suspend fun repairSecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = true)

    override suspend fun processSecondaryIndexMaintenance(dataModelId: UInt, repair: Boolean): SecondaryIndexCheck {
        if (!storeInitializationReady.isCompleted) throw RequestException("Index maintenance requires an open FoundationDB datastore")
        val model = dataModelsById.getValue(dataModelId)
        val dirs = getTableDirs(dataModelId)
        val indexes = model.Meta.indexes.orEmpty().distinctBy { it.referenceStorageByteArray }
        val context = currentCoroutineContext()
        val revision = runTransaction(dataModelId) { it.readTransactionRevision(transactionRevisionKey, true) }
        verifyPrimaryCreationMetadata(tc, dirs, model.Meta.keyByteSize, context::ensureActive)
        val validate: (Transaction) -> Unit = { transaction ->
            context.ensureActive()
            transaction.addReadConflictKey(transactionRevisionKey)
            if (transaction.readTransactionRevision(transactionRevisionKey, true) != revision) {
                throw StorageException("Datastore changed during secondary index verification; retry the check")
            }
            requireModelSchemaReady(transaction, dataModelId)
        }
        val scratch = if (dirs is HistoricTableDirectories)
            packKey(dirs.modelPrefix, indexVerificationScratchKey, Uuid.random().toByteArray()) else null
        var missingCurrent = 0L
        var missingHistoric = 0L
        var expectedEntriesPresent = 0L
        val decryptValue: DecryptValue = { modelId, value, offset, length, key, reference ->
            decryptValueIfNeeded(modelId, key, reference, value, offset, length)
        }
        val (currentEntries, unexpectedHistoric) = try {
            walkDataRecordsAndFillIndex(
                tc, dirs, indexes, model,
                decryptValue = decryptValue,
                verifyRebuildOwner = validate,
                historicScratchPrefix = scratch,
                verify = true,
                onVerificationBatch = { present, current, historic ->
                    expectedEntriesPresent += present
                    missingCurrent += current
                    missingHistoric += historic
                },
                checkActive = context::ensureActive,
            )
            val count = countCurrentIndexEntries(tc, dirs, context::ensureActive)
            val unexpected = if (dirs is HistoricTableDirectories) {
                countUnexpectedHistoricalIndexEntries(tc, dirs, indexes, model.Meta.keyByteSize, decryptValue, context::ensureActive)
            } else 0L
            runTransaction(dataModelId, validate)
            count to unexpected
        } finally {
            if (scratch != null) {
                withContext(NonCancellable) {
                    runCatchingNonFatal { runTransaction { it.clear(Range.startsWith(scratch)) } }
                }
            }
        }
        val report = SecondaryIndexCheck(missingCurrent, missingHistoric, currentEntries - expectedEntriesPresent, unexpectedHistoric)
        if (repair && !report.isComplete) {
            beforeSecondaryIndexRepairFence.value?.invoke()
            rebuildIndexesAndPublish(
                dataModelId, model, indexes, dirs,
                persistModelDefinition = false,
                secondaryIndexCoverage = secondaryIndexCoverageStamp(keepAllVersions),
                replaceAll = true,
                afterFence = afterSecondaryIndexRepairFence.value,
                beforeFence = { transaction ->
                    validate(transaction)
                    // Publish incomplete coverage with the fence so a restart resumes an interrupted repair.
                    transaction.clear(packKey(dirs.modelPrefix, SecondaryIndexCoverageKey))
                    transaction.clear(Range.startsWith(packKey(dirs.modelPrefix, indexVerificationScratchKey)))
                },
            )
        }
        return report
    }

    private suspend fun rebuildIndexesAndPublish(
        dataModelId: UInt,
        dataModel: IsRootDataModel,
        indexesToIndex: List<IsIndexable>,
        tableDirectories: IsTableDirectories,
        transactionGuard: ((Transaction) -> Unit)? = null,
        persistModelDefinition: Boolean = true,
        secondaryIndexCoverage: ByteArray? = null,
        retiredIndexes: List<IsIndexable> = emptyList(),
        replaceAll: Boolean = false,
        beforeFence: ((Transaction) -> Unit)? = null,
        afterFence: (() -> Unit)? = null,
        beforeDefinitionPublication: (suspend () -> Unit)? = null,
    ) {
        if (replaceAll || indexesToIndex.isNotEmpty()) {
            val context = currentCoroutineContext()
            verifyPrimaryCreationMetadata(tc, tableDirectories, dataModel.Meta.keyByteSize, context::ensureActive)
        }
        val fence = beginModelSchemaRebuild(tc, tableDirectories.modelPrefix, dataModel) { transaction ->
            transactionGuard?.invoke(transaction)
            beforeFence?.invoke(transaction)
        }
        afterFence?.invoke()
        val guard: (Transaction) -> Unit = { transaction ->
            transactionGuard?.invoke(transaction)
            transaction.requireModelSchemaRebuildOwner(tableDirectories.modelPrefix, fence)
        }
        if (replaceAll || retiredIndexes.isNotEmpty()) {
            tc.run { transaction ->
                guard(transaction)
                if (replaceAll) {
                    transaction.clear(Range.startsWith(tableDirectories.indexPrefix))
                    if (tableDirectories is HistoricTableDirectories) {
                        transaction.clear(Range.startsWith(tableDirectories.historicIndexPrefix))
                    }
                }
                if (retiredIndexes.isNotEmpty()) {
                    val directories = retainedHistoryDirectories(transaction, tableDirectories) ?: tableDirectories
                    for (index in retiredIndexes) {
                        deleteCompleteIndexContents(transaction, directories, index.referenceStorageByteArray.bytes)
                    }
                }
            }
        }
        val scratchPrefix = if (indexesToIndex.isEmpty()) null else {
            rebuildSecondaryIndexes(dataModelId, dataModel, indexesToIndex, tableDirectories, guard, replaceAll)
        }
        if (beforeDefinitionPublication != null) {
            schemaRebuildTransactionGuards.update { it + (dataModelId to guard) }
            try {
                withContext(FoundationDBMigrationRequestContext(this, guard, dataModelId)) {
                    beforeDefinitionPublication()
                }
            } finally {
                schemaRebuildTransactionGuards.update { it - dataModelId }
            }
        }
        publishSchemaTransition(
            dataModelId, dataModel, tableDirectories, fence, scratchPrefix,
            transactionGuard, persistModelDefinition, secondaryIndexCoverage,
        )
    }

    private suspend fun rebuildSecondaryIndexes(
        dataModelId: UInt,
        dataModel: IsRootDataModel,
        indexesToIndex: List<IsIndexable>,
        tableDirectories: IsTableDirectories,
        guard: (Transaction) -> Unit,
        replaceAll: Boolean,
    ): ByteArray {
        val scratchPrefix = packKey(tableDirectories.modelPrefix, modelIndexRebuildScratchKey)
        tc.run { transaction ->
            guard(transaction)
            transaction.clear(Range.startsWith(scratchPrefix))
        }
        if (!replaceAll) indexesToIndex.forEach { deleteCompleteIndexContents(tc, tableDirectories, it, guard) }
        val (estimatedBytes, partitions) = indexRebuildPartitions(tableDirectories)
        maintenanceProgressByModel.update { it + (dataModelId to FoundationDBMaintenanceProgress(estimatedBytes, partitions.size, 0)) }
        coroutineScope {
            val nextPartition = atomic(0)
            repeat(minOf(executionConfiguration.maintenanceConcurrency, partitions.size)) {
                launch(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    while (true) {
                        context.ensureActive()
                        val partition = partitions.getOrNull(nextPartition.getAndIncrement()) ?: break
                        walkDataRecordsAndFillIndex(
                            tc = tc,
                            tableDirectories = tableDirectories,
                            indexesToIndex = indexesToIndex,
                            dataModel = dataModel,
                            decryptValue = { modelId, value, offset, length, key, reference ->
                                decryptValueIfNeeded(modelId, key, reference, value, offset, length)
                            },
                            historicScratchPrefix = scratchPrefix,
                            keyRange = partition,
                            verifyRebuildOwner = guard,
                            checkActive = context::ensureActive,
                        )
                        maintenanceProgressByModel.update { progress ->
                            val current = progress.getValue(dataModelId)
                            progress + (dataModelId to current.copy(completedPartitions = current.completedPartitions + 1))
                        }
                    }
                }
            }
        }
        return scratchPrefix
    }

    private fun publishSchemaTransition(
        dataModelId: UInt,
        dataModel: IsRootDataModel,
        tableDirectories: IsTableDirectories,
        existingFence: FoundationDBSchemaFence? = null,
        scratchPrefix: ByteArray? = null,
        transactionGuard: ((Transaction) -> Unit)? = null,
        persistModelDefinition: Boolean = true,
        secondaryIndexCoverage: ByteArray? = null,
    ) {
        val fence = existingFence ?: beginModelSchemaRebuild(tc, tableDirectories.modelPrefix, dataModel, transactionGuard)
        val definition = encodeModelDefinition(dataModel)
        tc.run { transaction ->
            transactionGuard?.invoke(transaction)
            transaction.requireModelSchemaRebuildOwner(tableDirectories.modelPrefix, fence)
            if (persistModelDefinition) {
                storeModelDefinition(
                    transaction,
                    metadataPrefix,
                    dataModelId,
                    tableDirectories.modelPrefix,
                    dataModel.Meta.name,
                    definition,
                )
            }
            secondaryIndexCoverage?.let { transaction.set(packKey(tableDirectories.modelPrefix, SecondaryIndexCoverageKey), it) }
            transaction.publishModelSchemaReady(tableDirectories.modelPrefix, fence)
            scratchPrefix?.let { transaction.clear(Range.startsWith(it)) }
        }
        expectedSchemaEpochs.update { it + (dataModelId to fence.epoch) }
    }

    internal fun canUseUpdateHistoryIndex(dbIndex: UInt) =
        keepUpdateHistoryIndex && dbIndex in updateHistoryReadyModelIds.value

    private fun initializeUpdateHistoryCoverage(transactionGuard: ((Transaction) -> Unit)? = null) {
        for (batch in directoriesByDataModelIndex.entries.chunked(STARTUP_METADATA_BATCH_SIZE)) {
            val pending = batch.filter { (id, dirs) -> dirs.updateHistoryPrefix == null || !canUseUpdateHistoryIndex(id) }
            if (pending.isEmpty()) continue

            val covered = runTransaction { transaction ->
                transactionGuard?.invoke(transaction)
                val reads = pending.map { (id, dirs) ->
                    val key = packKey(dirs.modelPrefix, modelUpdateHistoryCoverageKey)
                    Triple(id, key, transaction.get(key))
                }
                buildSet {
                    for ((id, key, result) in reads) {
                        val coverage = result.awaitResult()
                        val indexed = directoriesByDataModelIndex.getValue(id).updateHistoryPrefix != null
                        val coverageReady = coverage.contentEquals(UPDATE_HISTORY_COVERAGE_READY)
                        val layoutMatches = if (indexed) coverageReady else coverage == null
                        if (preserveExistingHistoryLayout && !layoutMatches) {
                            throw StorageException("FoundationDB update-history mode changed while opening the store. Retry once it is ready.")
                        }
                        if (!indexed) {
                            if (coverage != null) transaction.clear(key)
                        } else if (coverageReady) {
                            add(id)
                        }
                    }
                }
            }
            if (covered.isNotEmpty()) updateHistoryReadyModelIds.update { it + covered }
            for ((id, dirs) in pending) {
                val history = dirs.updateHistoryPrefix ?: continue
                if (id !in covered) initializeModelUpdateHistoryCoverage(id, dirs, history, transactionGuard)
            }
        }
    }

    private fun initializeModelUpdateHistoryCoverage(
        modelId: UInt,
        dirs: IsTableDirectories,
        historyPrefix: ByteArray,
        transactionGuard: ((Transaction) -> Unit)?,
    ) {
        val coverageKey = packKey(dirs.modelPrefix, modelUpdateHistoryCoverageKey)
        // Replacing a build token fences a previous opener. Each rewrite and the
        // final publication must observe their token in the same transaction.
        val buildToken = Uuid.random().toByteArray()
        val needsBackfill = runTransaction { transaction ->
            transactionGuard?.invoke(transaction)
            if (transaction.get(coverageKey).awaitResult().contentEquals(UPDATE_HISTORY_COVERAGE_READY)) false
            else {
                transaction.set(coverageKey, buildToken)
                true
            }
        }
        if (needsBackfill) {
            val verifyBuild: (Transaction) -> Unit = { transaction ->
                transactionGuard?.invoke(transaction)
                if (!transaction.get(coverageKey).awaitResult().contentEquals(buildToken)) {
                    throw StorageException("Update-history rebuild ownership changed; reopen the datastore")
                }
            }
            backfillUpdateHistoryIndex(dirs, historyPrefix, verifyBuild)
            val maintenanceKey = packKey(dirs.modelPrefix, StorageMaintenanceMetadataKey)
            val needsTombstoneBackfill = runTransaction { transaction ->
                verifyBuild(transaction)
                transaction.get(maintenanceKey).awaitResult()?.takeIf { it.firstOrNull() == StorageFormat.CURRENT.toByte() }
                    ?.getOrNull(1)?.toInt()
                    ?.and(REPLICATION_TOMBSTONES_BACKFILLED) != REPLICATION_TOMBSTONES_BACKFILLED
            }
            if (needsTombstoneBackfill) backfillReplicationTombstones(modelId, dirs, verifyBuild)
            backfillHardDeletesIntoUpdateHistory(modelId, dirs, historyPrefix, verifyBuild)
            publishPendingHardDeletes(modelId, dirs, historyPrefix, verifyBuild)
            runTransaction { transaction ->
                verifyBuild(transaction)
                val flags = transaction.get(maintenanceKey).awaitResult()
                    ?.takeIf { it.firstOrNull() == StorageFormat.CURRENT.toByte() }?.getOrNull(1)?.toInt() ?: 0
                transaction.set(maintenanceKey, byteArrayOf(
                    StorageFormat.CURRENT.toByte(), (flags or REPLICATION_TOMBSTONES_BACKFILLED).toByte(),
                ))
                transaction.set(coverageKey, UPDATE_HISTORY_COVERAGE_READY)
            }
        }
        updateHistoryReadyModelIds.update { it + modelId }
    }

    private fun backfillHardDeletesIntoUpdateHistory(
        modelId: UInt,
        directories: IsTableDirectories,
        updateHistoryPrefix: ByteArray,
        transactionGuard: (Transaction) -> Unit,
    ) {
        val prefix = directories.replicationTombstonePrefix
        val end = prefix.nextByteInSameLength()
        val keySize = dataModelsById.getValue(modelId).Meta.keyByteSize
        var start = prefix
        while (true) {
            start = runTransaction { transaction ->
                transactionGuard(transaction)
                val iterator = transaction.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).iterator()
                try {
                    var lastKey: ByteArray? = null
                    while (iterator.hasNext()) {
                        val row = iterator.nextBlocking()
                        lastKey = row.key
                        val version = row.value.readHLCTimestampIfExact() ?: continue
                        if (row.key.size != prefix.size + keySize) continue
                        val key = row.key.copyOfRange(prefix.size, row.key.size)
                        val creation = creationForDeletionEvidence(transaction, directories, key)
                        if (creation == null || creation > version) {
                            transaction.set(packKey(updateHistoryPrefix, version.toReversedVersionBytes(), key), byteArrayOf(1))
                        }
                    }
                    lastKey?.let { it + nextKeySuffix }
                } finally {
                    iterator.cancel()
                }
            } ?: break
        }
    }

    private fun publishPendingHardDeletes(
        modelId: UInt,
        directories: IsTableDirectories,
        updateHistoryPrefix: ByteArray,
        transactionGuard: (Transaction) -> Unit,
    ) {
        val prefix = packKey(directories.modelPrefix, modelPendingHistoryDeletePrefix)
        val end = prefix.nextByteInSameLength()
        val expectedKeySize = prefix.size + ULong.SIZE_BYTES + dataModelsById.getValue(modelId).Meta.keyByteSize
        var start = prefix
        while (true) {
            start = runTransaction { transaction ->
                transactionGuard(transaction)
                val iterator = transaction.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).iterator()
                try {
                    var lastKey: ByteArray? = null
                    while (iterator.hasNext()) {
                        val row = iterator.nextBlocking()
                        if (row.key.size != expectedKeySize || row.value.singleOrNull() != 1.toByte()) {
                            throw StorageException("Invalid pending hard delete in model $modelId")
                        }
                        val historyKey = row.key.copyOfRange(prefix.size, row.key.size)
                        transaction.set(packKey(updateHistoryPrefix, historyKey), row.value)
                        transaction.clear(row.key)
                        lastKey = row.key
                    }
                    lastKey?.let { it + nextKeySuffix }
                } finally {
                    iterator.cancel()
                }
            } ?: break
        }
    }

    private suspend fun backfillRetainedRestoreDeletions(dirs: IsTableDirectories, keySize: Int) {
        val backfilled = packKey(dirs.modelPrefix, RestoreDeletionBackfillKey)
        val history = runTransaction { transaction ->
            if (transaction.get(backfilled).awaitResult() != null) return@runTransaction null
            listOfNotNull(
                dirs.updateHistoryPrefix ?: retainedUpdateHistoryPrefix(transaction, dirs.modelId),
                packKey(dirs.modelPrefix, modelPendingHistoryDeletePrefix),
            )
        } ?: return
        val context = currentCoroutineContext()
        for (prefix in history) {
            val end = Range.startsWith(prefix).end
            val keyOffset = prefix.size + ULong.SIZE_BYTES
            var start = prefix
            while (true) {
                context.ensureActive()
                start = runTransaction { transaction ->
                    val rows = transaction.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).iterator()
                    try {
                        var last: ByteArray? = null
                        while (rows.hasNext()) {
                            val row = rows.nextBlocking()
                            last = row.key
                            if (row.key.size == keyOffset + keySize && row.value.singleOrNull() == 1.toByte()) {
                                val key = row.key.copyOfRange(keyOffset, row.key.size)
                                val version = row.key.readReversedVersionBytes(prefix.size)
                                val creation = creationForDeletionEvidence(transaction, dirs, key)
                                if (creation == null || creation > version) {
                                    transaction.retainRestoreDeletionVersion(dirs.modelPrefix, key, version)
                                }
                            }
                        }
                        last?.let { it + nextKeySuffix }
                    } finally {
                        rows.cancel()
                    }
                } ?: break
            }
        }
        runTransaction { it.set(backfilled, byteArrayOf(1)) }
    }

    internal suspend fun checkUpdateHistoryIndex(
        modelId: UInt, repair: Boolean, scope: UpdateHistoryVerificationScope? = null,
        backupCutoff: ULong? = null,
        revisionPageSize: Int = HistoryRevisionWindow.DEFAULT_PAGE_SIZE,
    ): Boolean {
        val dirs = getTableDirs(modelId)
        val history = dirs.updateHistoryPrefix
        if (!storeInitializationReady.isCompleted || history == null || !canUseUpdateHistoryIndex(modelId)) {
            throw RequestException("Index maintenance requires a ready update-history index")
        }
        val model = dataModelsById.getValue(modelId)
        val context = currentCoroutineContext()
        val revision = runTransaction(modelId) { it.readTransactionRevision(transactionRevisionKey, true) }
        val guard: (Transaction) -> Unit = { transaction ->
            context.ensureActive()
            transaction.addReadConflictKey(transactionRevisionKey)
            if (transaction.readTransactionRevision(transactionRevisionKey, true) != revision) {
                throw StorageException("Datastore changed during update-history index maintenance; retry the operation")
            }
            requireModelSchemaReady(transaction, modelId)
        }
        if (scope == null && backupCutoff == null) {
            verifyPrimaryCreationMetadata(tc, dirs, model.Meta.keyByteSize, context::ensureActive, historyCutoff = ULong.MAX_VALUE)
        }

        var complete = true
        val verifyRetainedRevisions = scope == null && dirs is HistoricTableDirectories
        var matchedRevisions = 0L
        fun checkRows(transaction: Transaction, rows: List<Pair<ByteArray, ByteArray>>): Int {
            val existing = rows.map { (key, _) -> transaction.get(key) }
            var matched = 0
            var repaired = false
            for ((index, row) in rows.withIndex()) {
                val actual = existing[index].awaitResult()
                if (actual != null && (scope != null && row.second.isEmpty() || actual.contentEquals(row.second))) {
                    matched++
                } else if (repair) {
                    transaction.set(row.first, row.second)
                    repaired = true
                }
            }
            if (repaired) {
                transaction.set(packKey(dirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
            }
            return matched
        }
        val pendingRows = ArrayList<Pair<ByteArray, ByteArray>>(UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE)
        fun flushRows() {
            if (pendingRows.isEmpty()) return
            val matched = runTransaction { transaction ->
                guard(transaction)
                checkRows(transaction, pendingRows)
            }
            if (backupCutoff == null && matched != pendingRows.size) complete = false
            if (verifyRetainedRevisions) matchedRevisions += if (repair) pendingRows.size else matched
            pendingRows.clear()
        }
        fun verify(key: Key<IsRootDataModel>, version: ULong) {
            pendingRows += packKey(history, version.toReversedVersionBytes(), key.bytes) to EMPTY_BYTEARRAY
            if (pendingRows.size == UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE) flushRows()
        }
        val revisions = if (verifyRetainedRevisions) HistoryRevisionWindow<Key<IsRootDataModel>>(
            replay = { key, offer ->
                backfillUpdateHistoryIndex(dirs, history, guard, scope, backupCutoff, key.bytes) { _, versions ->
                    for (version in versions) if (backupCutoff == null || version <= backupCutoff) offer(version)
                }
            },
            visit = ::verify,
            pageSize = revisionPageSize,
        ) else null
        backfillUpdateHistoryIndex(dirs, history, guard, scope, backupCutoff) { key, versions ->
            for (version in if (revisions == null) versions.distinct() else versions) {
                if (backupCutoff != null && version > backupCutoff || scope?.includes(key.bytes, version) == false) continue
                if (revisions == null) verify(key, version) else revisions.add(key, version)
            }
        }
        revisions?.finish()
        flushRows()
        if (verifyRetainedRevisions) {
            // Count only ordinary events from surviving record lifetimes. Native
            // hard-delete markers and rows from erased lifetimes aren't primary revisions.
            var remaining = matchedRevisions
            var start = if (backupCutoff == null) history else packKey(history, backupCutoff.toReversedVersionBytes())
            val end = history.nextByteInSameLength()
            while (true) {
                val (next, count) = runTransaction { transaction ->
                    guard(transaction)
                    val rows = transaction.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).asList().awaitResult()
                    val candidates = rows.filter { it.key.size == history.size + ULong.SIZE_BYTES + model.Meta.keyByteSize && it.value.isEmpty() }
                    val creations = candidates.map { row ->
                        val key = row.key.copyOfRange(history.size + ULong.SIZE_BYTES, row.key.size)
                        transaction.get(packKey(dirs.keysPrefix, key))
                    }
                    val count = candidates.indices.count { index ->
                        val creation = creations[index].awaitResult()?.readHLCTimestampIfExact()
                        creation != null && creation <= candidates[index].key.readReversedVersionBytes(history.size)
                    }
                    rows.lastOrNull()?.let { it.key + nextKeySuffix } to count
                }
                remaining -= count
                if (remaining < 0L) {
                    if (repair) throw StorageException("Update-history index for ${model.Meta.name} refers to revisions missing from primary history")
                    complete = false
                    break
                }
                start = next ?: break
            }
        }
        if (backupCutoff != null) return complete
        fun checkMetadata(
            prefix: ByteArray, isTombstone: Boolean = false, marker: (Transaction, ByteArray, ULong) -> ByteArray?,
        ) {
            val scopedKey = scope?.key?.let { packKey(prefix, it) }
            var start = scopedKey ?: prefix
            val end = scopedKey?.let { it + nextKeySuffix } ?: prefix.nextByteInSameLength()
            while (true) {
                val (next, present) = runTransaction { transaction ->
                    guard(transaction)
                    val rows = transaction.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).asList().awaitResult()
                    var validMetadata = true
                    val expected = rows.mapNotNull { row ->
                        if (row.key.size != prefix.size + model.Meta.keyByteSize) return@mapNotNull null
                        val key = row.key.copyOfRange(prefix.size, row.key.size)
                        val version = row.value.readHLCTimestampIfExact()
                        if (version == null) {
                            if (isTombstone && scope == null) {
                                if (repair) throw StorageException("Invalid FoundationDB replication tombstone version for ${Bytes(key)}")
                                validMetadata = false
                            }
                            return@mapNotNull null
                        }
                        if (scope?.includes(key, version) == false) return@mapNotNull null
                        val payload = marker(transaction, key, version) ?: return@mapNotNull null
                        packKey(history, version.toReversedVersionBytes(), key) to payload
                    }
                    rows.lastOrNull()?.let { it.key + nextKeySuffix } to
                        (validMetadata && checkRows(transaction, expected) == expected.size)
                }
                complete = complete && present
                start = next ?: break
            }
        }
        // A current creation timestamp also attests to a revision if the historic owner rows are gone.
        if (scope != null) checkMetadata(dirs.keysPrefix) { _, _, _ -> EMPTY_BYTEARRAY }
        checkMetadata(dirs.replicationTombstonePrefix, isTombstone = true) { transaction, key, version ->
            val anchor = if (scope != null && dirs is HistoricTableDirectories) dirs.historicTablePrefix else dirs.keysPrefix
            val creation = transaction.get(packKey(anchor, key)).awaitResult()?.readHLCTimestampIfExact()
            if (creation == null || creation > version) byteArrayOf(1) else null
        }
        return complete
    }

    private fun backfillUpdateHistoryIndex(
        tableDirectories: IsTableDirectories,
        updateHistoryPrefix: ByteArray,
        transactionGuard: ((Transaction) -> Unit)? = null,
        scope: UpdateHistoryVerificationScope? = null,
        backupCutoff: ULong? = null,
        onlyKey: ByteArray? = null,
        visit: (Key<IsRootDataModel>, List<ULong>) -> Unit = { key, versions ->
            writeUpdateHistoryVersions(updateHistoryPrefix, key, versions, transactionGuard)
        },
    ) {
        val anchorPrefix = if (scope != null && tableDirectories is HistoricTableDirectories) {
            tableDirectories.historicTablePrefix
        } else tableDirectories.keysPrefix
        val scopedKey = (onlyKey ?: scope?.key)?.let { packKey(anchorPrefix, it) }
        var nextStart = scopedKey ?: anchorPrefix
        val end = (scopedKey ?: anchorPrefix).nextByteInSameLength()
        val keySize = dataModelsById.getValue(tableDirectories.modelId).Meta.keyByteSize
        val anchorSize = anchorPrefix.size + keySize
        var previousScopedOwner: ByteArray? = null
        val batchSize = 128
        while (true) {
            val batch = runTransaction { tr ->
                transactionGuard?.invoke(tr)
                val iterator = tr.getRange(Range(nextStart, end), batchSize, false).iterator()
                ArrayList<Pair<ByteArray, ByteArray>>(batchSize).apply {
                    while (iterator.hasNext()) {
                        val entry = iterator.nextBlocking()
                        add(entry.key.copyOf() to entry.value.copyOf())
                    }
                }
            }
            if (batch.isEmpty()) break

            nextStart = batch.last().first + nextKeySuffix
            val owners = batch.mapNotNull { (packedKey, storedValue) ->
                val isAnchor = packedKey.size == anchorSize
                if (packedKey.size < anchorSize || scope == null && !isAnchor) return@mapNotNull null
                val creation = if (isAnchor) storedValue.readHLCTimestampIfExact() else null
                if (backupCutoff != null && creation != null && creation > backupCutoff) return@mapNotNull null
                val key = packedKey.copyOfRange(anchorPrefix.size, anchorSize)
                if (scope != null) {
                    if (previousScopedOwner.contentEquals(key)) return@mapNotNull null
                    previousScopedOwner = key
                }
                Key<IsRootDataModel>(key) to creation
            }
            if (keepAllVersions && tableDirectories is HistoricTableDirectories) {
                visitRetainedHistory(tableDirectories, transactionGuard, scope, owners, visit)
            } else if (owners.isNotEmpty()) {
                val versions = runTransaction { tr ->
                    transactionGuard?.invoke(tr)
                    owners.map { (key, _) -> tr.get(packKey(tableDirectories.tablePrefix, key.bytes)) }
                        .map { it.awaitResult()?.readHLCTimestampIfExact() }
                }
                for ((index, owner) in owners.withIndex()) {
                    if (owner.second == null) continue
                    versions[index]?.let { visit(owner.first, listOf(it)) }
                }
            }
            if (scopedKey != null && owners.isNotEmpty()) return
            if (scope != null) previousScopedOwner?.let { owner ->
                val nextOwner = packKey(anchorPrefix, owner).nextByteInSameLength()
                if (nextOwner > nextStart) nextStart = nextOwner
            }
        }
    }

    private fun visitRetainedHistory(
        dirs: HistoricTableDirectories,
        guard: ((Transaction) -> Unit)?,
        scope: UpdateHistoryVerificationScope?,
        owners: List<Pair<Key<IsRootDataModel>, ULong?>>,
        visit: (Key<IsRootDataModel>, List<ULong>) -> Unit,
    ) {
        // Bound fan-out and the rows fetched per range before awaiting any of the reads.
        val openingPageSize = 16
        for (batch in owners.chunked(16)) {
            val prefixes = batch.map { (key, _) -> packKey(dirs.historicTablePrefix, key.bytes) }
            val firstPages = runTransaction { tr ->
                guard?.invoke(tr)
                val ranges = prefixes.map { prefix ->
                    tr.getRange(Range(prefix, prefix.nextByteInSameLength()), openingPageSize).asList()
                }
                val softDeletes = batch.map { (key, _) ->
                    tr.get(packKey(dirs.tablePrefix, key.bytes + SOFT_DELETE_INDICATOR))
                }
                ranges.indices.map { i -> ranges[i].awaitResult() to softDeletes[i].awaitResult() }
            }
            for ((i, owner) in batch.withIndex()) {
                val (key, currentCreation) = owner
                val (firstRows, softDelete) = firstPages[i]
                val prefix = prefixes[i]
                val creation = currentCreation ?: if (scope == null) {
                    firstRows.firstOrNull()?.takeIf { it.key.contentEquals(prefix) }?.value?.readHLCTimestampIfExact()
                } else null
                if (creation == null && scope == null) continue
                if (creation != null) visit(key, listOf(creation))
                fun includes(version: ULong) = scope?.includesRetainedVersion(key.bytes, version, creation)
                    ?: (creation != null && version >= creation)
                fun visitRows(rows: List<KeyValue>) {
                    val versions = rows.mapNotNull { row ->
                        val offset = row.key.size - VERSION_BYTE_SIZE
                        if (offset <= prefix.size || row.key[offset - 1] != 0.toByte()) null
                        else row.key.readReversedVersionBytes(offset).takeIf(::includes)
                    }
                    if (versions.isNotEmpty()) visit(key, versions)
                }
                visitRows(firstRows)
                var last = firstRows.lastOrNull()?.key?.takeIf { firstRows.size == openingPageSize }
                val end = prefix.nextByteInSameLength()
                while (last != null) {
                    val start = last + nextKeySuffix
                    val rows = runTransaction { tr ->
                        guard?.invoke(tr)
                        tr.getRange(Range(start, end), UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE).asList().awaitResult()
                    }
                    visitRows(rows)
                    last = rows.lastOrNull()?.key?.takeIf { rows.size == UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE }
                }
                softDelete?.takeIf { it.size == ULong.SIZE_BYTES + 1 }?.readHLCTimestampIfPresent()
                    ?.takeIf(::includes)?.let { visit(key, listOf(it)) }
            }
        }
    }

    private fun writeUpdateHistoryVersions(
        updateHistoryPrefix: ByteArray,
        key: Key<IsRootDataModel>,
        versions: List<ULong>,
        transactionGuard: ((Transaction) -> Unit)? = null,
    ) {
        runTransaction { tr ->
            transactionGuard?.invoke(tr)
            versions.forEach { version ->
                tr.set(
                    packKey(updateHistoryPrefix, version.toReversedVersionBytes(), key.bytes),
                    EMPTY_BYTEARRAY
                )
            }
        }
    }

    private fun backfillReplicationTombstones(
        modelId: UInt,
        tableDirectories: IsTableDirectories,
        transactionGuard: (Transaction) -> Unit,
    ) {
        val updateHistoryPrefix = tableDirectories.updateHistoryPrefix ?: return
        val markerKey = packKey(tableDirectories.modelPrefix, modelReplicationTombstoneBackfillCompleteKey)
        val alreadyBackfilled = runTransaction { tr ->
            transactionGuard(tr)
            tr.get(markerKey).awaitResult() != null
        }
        if (alreadyBackfilled) return

        var nextStart = updateHistoryPrefix
        val end = updateHistoryPrefix.nextByteInSameLength()
        val expectedHistoryKeySize = updateHistoryPrefix.size + ULong.SIZE_BYTES +
            dataModelsById.getValue(modelId).Meta.keyByteSize
        while (true) {
            val next = runTransaction { tr ->
                transactionGuard(tr)
                val iterator = tr.getRange(
                    Range(nextStart, end),
                    UPDATE_HISTORY_BACKFILL_WRITE_BATCH_SIZE,
                    false,
                ).iterator()
                var lastKey: ByteArray? = null
                while (iterator.hasNext()) {
                    val entry = iterator.nextBlocking()
                    lastKey = entry.key
                    if (
                        entry.key.size != expectedHistoryKeySize ||
                        entry.value.size != 1 ||
                        entry.value[0] != 1.toByte()
                    ) continue
                    val version = entry.key.readReversedVersionBytes(updateHistoryPrefix.size)
                    val key = entry.key.copyOfRange(updateHistoryPrefix.size + ULong.SIZE_BYTES, entry.key.size)
                    // A retained deletion from an earlier lifetime belongs in history, not in
                    // the replication guard of a record that exists in this snapshot.
                    if (tr.get(packKey(tableDirectories.keysPrefix, key)).awaitResult() != null) continue
                    requireAbsentRecord(tr, tableDirectories, key)
                    val tombstoneKey = packKey(tableDirectories.replicationTombstonePrefix, key)
                    val current = tr.get(tombstoneKey).awaitResult()?.readHLCTimestampIfExact()
                    if (current == null || version > current) {
                        tr.set(tombstoneKey, HLC.toStorageBytes(HLC(version)))
                    }
                }
                lastKey?.let { it + nextKeySuffix }
            } ?: break
            nextStart = next
        }
        runTransaction { tr ->
            transactionGuard(tr)
            tr.set(markerKey, byteArrayOf(1))
        }
    }

    internal fun getTableDirs(dataModel: IsRootDataModel) =
        getTableDirs(getDataModelId(dataModel))

    internal fun getTableDirs(dbIndex: UInt) =
        directoriesByDataModelIndex[dbIndex]
            ?: throw DefNotFoundException("DataModel definition not found for $dbIndex")

    internal fun readStoredModelNamesById(): Map<UInt, String> =
        readStoredModelNames(tc, metadataPrefix)

    override suspend fun receiptStorageStatistics(): ReceiptStorageStatistics = withContext(Dispatchers.IO) {
        val range = Range.startsWith(atomicReceiptsPrefix)
        var begin = range.begin
        var totals = ReceiptStorageStatistics()
        while (true) {
            // Apply each page only after the retryable read completes. A retried native
            // transaction must not add its first attempt to the reported totals.
            val rows = runTransaction { tr ->
                tr.getRange(Range(begin, range.end), 64, false).asList().awaitResult()
            }
            if (rows.isEmpty()) break
            for (row in rows) {
                val key = row.key
                val tuple = Tuple.fromBytes(key, atomicReceiptsPrefix.size, key.size - atomicReceiptsPrefix.size)
                val first = tuple.size == 2 && tuple.getLong(1) == 0L
                totals = totals.withEntry(key.size, row.value, startsReceipt = first)
            }
            begin = rows.last().key + byteArrayOf(0)
            yield()
        }
        totals
    }

    override val atomicCapabilities: AtomicCapabilities = AtomicCapabilities(maxTransactionBytes = 4_194_304u, commitTimeoutMillis = FOUNDATION_DB_TRANSACTION_TIMEOUT_MS.toUInt(), maxRetries = 10u,
        maxStorageKeyBytes = 10_000u, maxStorageValueBytes = 100_000u)
    override val supportsAtomicRequests: Boolean = true

    override val transactionCapabilities = TransactionCapabilities(atomicCapabilities)

    override val supportsStateBackup = true

    override suspend fun readHistoryAllocations(
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        creationVersion: ULong,
        toVersion: ULong,
        maxVersions: UInt,
    ): HistoryBackupAllocations = execute(HistoryAllocationsRequest(model, key, creationVersion, toVersion, maxVersions)).allocations

    override val supportsVersionedRestore = true

    private fun primaryHistoryPrefix(dirs: IsTableDirectories): ByteArray? =
        (dirs as? HistoricTableDirectories)?.historicTablePrefix ?: dormantPrimaryTablePrefixes[dirs.modelId]

    private fun Transaction.readPrimaryRows(table: ByteArray, key: ByteArray) =
        getRange(Range.startsWith(packKey(table, key)), 1).asList()

    internal fun readPrimaryRecordRows(
        transaction: Transaction,
        dirs: IsTableDirectories,
        key: ByteArray,
    ) = listOfNotNull(dirs.tablePrefix, primaryHistoryPrefix(dirs)).map { transaction.readPrimaryRows(it, key) }

    private fun creationForDeletionEvidence(transaction: Transaction, dirs: IsTableDirectories, key: ByteArray): ULong? {
        val creation = transaction.readCreationVersion(dirs, key, ULong.MAX_VALUE)
        if (creation == null) requireAbsentRecord(transaction, dirs, key)
        return creation
    }

    internal fun requireAbsentRecord(transaction: Transaction, dirs: IsTableDirectories, key: ByteArray) {
        val reads = readPrimaryRecordRows(transaction, dirs, key)
        try {
            checkRecordDirectory(key, directoryPresent = false, { reads.any { it.awaitResult().isNotEmpty() } })
        } finally {
            reads.forEach { it.cancel() }
        }
    }

    internal suspend fun hasPrimaryRecordRows(
        transaction: Transaction,
        dirs: IsTableDirectories,
        key: ByteArray,
    ): Boolean {
        val reads = readPrimaryRecordRows(transaction, dirs, key)
        return try {
            reads.any { it.await().isNotEmpty() }
        } finally {
            reads.forEach { it.cancel() }
        }
    }

    private fun verifyAbsentRestoreKeys(transaction: Transaction, dirs: IsTableDirectories, keys: List<Key<*>>, creations: Map<out Key<*>, ULong> = emptyMap()) {
        class DeletionReads(
            val key: Key<*>,
            val tombstone: FdbFuture<ByteArray?>,
            val retainedDeletion: FdbFuture<ByteArray?>,
        )

        // Pipeline bounded requests. Include the exact head as well as its qualifier rows.
        for (batch in keys.chunked(32)) {
            val deletionReads = batch.filter { it in creations }.map { key ->
                DeletionReads(
                    key = key,
                    tombstone = transaction.get(packKey(dirs.replicationTombstonePrefix, key.bytes)),
                    retainedDeletion = transaction.get(packKey(dirs.modelPrefix, retainedRestoreDeletionKey(key.bytes))),
                )
            }
            val reads = batch.map { key -> key to readPrimaryRecordRows(transaction, dirs, key.bytes) }
            try {
                for ((val key, val tombstone, val retainedDeletion) in deletionReads) {
                    val deletion = tombstone.awaitResult()?.readReplicationTombstoneVersion()
                    val retained = retainedDeletion.awaitResult()?.readReplicationTombstoneVersion()
                    checkRestoreCreationVersion(key, creations[key], deletion?.let { maxOf(it, retained ?: it) } ?: retained)
                }
                for ((key, rows) in reads) {
                    checkRecordDirectory(key.bytes, directoryPresent = false, { rows.any { it.awaitResult().isNotEmpty() } })
                }
            } finally {
                for ((val tombstone, val retainedDeletion) in deletionReads) {
                    tombstone.cancel()
                    retainedDeletion.cancel()
                }
                reads.forEach { (_, rows) -> rows.forEach { it.cancel() } }
            }
        }
    }

    override suspend fun processRestoreVersionRequest(request: RestoreVersionRequest) = withContext(Dispatchers.IO) {
        check(!executionConfiguration.coordinatedHistory) { "Historical restore requires a separate directory" }
        val parentJob = requireNotNull(currentCoroutineContext()[Job])
        val migrationRequest = currentCoroutineContext()[FoundationDBMigrationRequestContext]?.takeIf { it.owner === this@FoundationDBDataStore }
        var updates: List<Update<*>> = emptyList()
        tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Atomic)) { transaction ->
            transaction.options().setTimeout(FOUNDATION_DB_TRANSACTION_TIMEOUT_MS)
            transaction.options().setRetryLimit(10)
            transaction.options().setSizeLimit(4_194_304)
            migrationRequest?.transactionGuard?.invoke(transaction)
            request.targets.keys.forEach {
                val modelId = getDataModelId(it)
                requireModelSchemaReady(transaction, modelId)
                requireCrossModelMutationTarget(transaction, modelId, migrationRequest)
            }
            val atomic = AtomicMutationContext(this@FoundationDBDataStore, transaction)
            val readContext = FoundationDBReadContext(
                transaction.getReadVersion().awaitResult(), transaction,
                readBudget = FoundationDBReadBudget(executionConfiguration.maxRequestReadBytes),
            )
            atomicTransactions.update { it + transaction }
            try {
                runBlocking(parentJob + atomic + (migrationRequest ?: EmptyCoroutineContext) +
                    FoundationDBRestoreContext(this@FoundationDBDataStore) + RestoreCreationContext(request)
                ) {
                    applyRestoreVersion(request,
                        read = { model, key ->
                            val response = CompletableDeferred<ValuesResponse<IsRootDataModel>>()
                            val getRequest = model.get(key, filterSoftDeleted = false)
                            processGetRequest(StoreAction(getRequest, response), Cache.forRequest(getRequest), readContext)
                            response.await().values.singleOrNull().also { current ->
                                if (current == null) verifyAbsentRestoreKeys(transaction, getTableDirs(getDataModelId(model)), listOf(key),
                                    request.creationVersion(model, key)?.let { mapOf(key to it) }.orEmpty())
                            }
                        },
                        clearUnique = { claims -> claims.forEach { claim ->
                            val id = getDataModelId(claim.model)
                            val dirs = getTableDirs(id)
                            for (value in mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)) {
                                val key = packKey(dirs.uniquePrefix, claim.qualifier, value)
                                val existing = transaction.get(key).awaitResult()
                                if (existing?.size == 8 + claim.key.size && existing.copyOfRange(8, existing.size).contentEquals(claim.key.bytes)) {
                                    transaction.clear(key)
                                    writeHistoricUniqueRelease(transaction, dirs, claim.qualifier + value, HLC.toStorageBytes(HLC(request.version)))
                                }
                            }
                        } },
                        apply = { update ->
                            val response = CompletableDeferred<ProcessResponse<IsRootDataModel>>()
                            processInitialChangesUpdate(StoreAction(update, response))
                            response.await()
                        },
                        installUnique = { claims -> claims.forEach { claim ->
                            val id = getDataModelId(claim.model)
                            val dirs = getTableDirs(id)
                            val candidates = mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)
                            for (value in candidates) {
                                val existing = transaction.get(packKey(dirs.uniquePrefix, claim.qualifier, value)).awaitResult()
                                if (existing != null && (existing.size != 8 + claim.key.size || !existing.copyOfRange(8, existing.size).contentEquals(claim.key.bytes))) {
                                    throw RequestException("Restore conflicts with existing unique ownership")
                                }
                            }
                            setUniqueIndexValue(transaction, dirs, claim.qualifier + candidates.first(), HLC.toStorageBytes(HLC(request.version)), claim.key.bytes)
                        } },
                        installHistoryAllocations = { allocations ->
                            allocations.forEachHistoryAllocation { model, key, reference, maximum ->
                                val dirs = getTableDirs(model)
                                writeIncrementingMapMaximum(transaction, dirs, key.bytes, reference, allocationVersionBytes(request.version), maximum.bytes, fromArchive = true)
                            }
                        },
                    )
                }
                for ((key, firstVersion) in request.stateCreationVersions) {
                    val dirs = getTableDirs(request.dataModel)
                    setCreationMetadata(transaction, dirs, key.bytes, HLC.toStorageBytes(HLC(firstVersion)))
                    val collector = StateBackupAllocationCollector(request.dataModel)
                    for ((reference, maximum) in request.stateAllocations[key].orEmpty()) {
                        val metadataKey = packKey(dirs.modelPrefix, incrementingMapWatermarkPrefix(dirs.modelId, key.bytes), reference.bytes)
                        transaction.get(metadataKey).awaitResult()?.let { collector.add(reference.bytes, it) }
                        collector.add(reference.bytes, maximum.bytes)
                    }
                    for ((reference, maximum) in collector.snapshot()) transaction.set(
                        packKey(dirs.modelPrefix, incrementingMapWatermarkPrefix(dirs.modelId, key.bytes), reference.bytes), maximum.bytes)
                    transaction.set(packKey(dirs.modelPrefix, legacyIncrementingMapProofKey(dirs.modelId, key.bytes)), byteArrayOf(1))
                }
                advanceTransactionRevision(transaction)
                workMetrics.measure {
                    FoundationDBWriteSample(FoundationDBTransactionKind.Atomic, transaction.getApproximateSize().awaitResult(), null)
                }
                updates = atomic.updates.toList()
            } finally {
                atomicTransactions.update { it - transaction }
            }
        }
        observeCommittedVersion(request.version)
        if (clusterUpdateLog == null) {
            publishCommittedTransactionUpdates { updates.forEach { emitFlowUpdate(it) } }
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

    private suspend fun processTransaction(request: TransactionRequest, version: HLC?, origin: Uuid? = null): TransactionResponse = withContext(Dispatchers.IO) {
        val codec = AtomicReceiptCodec(dataModelsById)
        val fingerprint = if (request.commit && version != null) codec.transactionFingerprint(request) else null
        val originKey = origin?.let { packKey(storageFormatPrefix, transactionReceiptOriginKey(request.transactionId)) }
        val parentJob = requireNotNull(currentCoroutineContext()[Job])
        val migrationRequest = currentCoroutineContext()[FoundationDBMigrationRequestContext]?.takeIf { it.owner === this@FoundationDBDataStore }
        val mutationKeys = request.mutationKeys()
        val localDeliveryReceipt = if (version != null && request.commit && clusterUpdateLog == null && mutationKeys.values.any { it.isNotEmpty() }) {
            ordinaryReceiptKey()
        } else null
        var updates: List<Update<*>> = emptyList()
        var localDeliveryPrepared = false
        var committed = false
        try {
            val result = tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Atomic)) { transaction ->
                transaction.options().setTimeout(FOUNDATION_DB_TRANSACTION_TIMEOUT_MS)
                transaction.options().setRetryLimit(10)
                transaction.options().setSizeLimit(4_194_304)
                if (version == null && originKey != null &&
                    transaction.get(originKey).awaitResult()?.contentEquals(requireNotNull(origin).toByteArray()) != true
                ) return@runConfigured transactionReceiptUnavailable()
                readAtomicReceipt(transaction, atomicReceiptsPrefix, request.transactionId)?.let { receipt ->
                    // A retry can see a competitor's receipt. Keep local notifications only when
                    // our own attempt committed the receipt and its updates together.
                    localDeliveryPrepared = localDeliveryPrepared && transaction.get(requireNotNull(localDeliveryReceipt)).awaitResult() != null
                    if (!localDeliveryPrepared) updates = emptyList()
                    return@runConfigured runBlocking(parentJob) {
                        val fingerprints = codec.transactionFingerprints(request, receipt)
                        val opened = openTransactionReceipt(receipt, request.transactionId, fieldEncryptionProvider, fingerprints.current)
                        codec.replayTransaction(opened, fingerprints, request)
                    }
                }
                if (version == null) return@runConfigured transactionReceiptUnavailable()
                updates = emptyList()
                localDeliveryPrepared = false
                migrationRequest?.transactionGuard?.invoke(transaction)
                // Only replayed scopes need a datastore-wide conflict fence. A request
                // without an expected revision is protected by its native record/range reads.
                val revision = transaction.readTransactionRevision(transactionRevisionKey, request.expectedRevision != null)
                val readStoreClock = if (request.commit) request.stagingVersion != null else request.stagingVersion == null
                var observedVersion = if (readStoreClock) clockWatermarks.readMaximum(transaction) else 0uL
                if (executionConfiguration.coordinatedHistory) {
                    observedVersion = maxOf(observedVersion, historyFence(transaction))
                }
                // Atomic targets are distinct. Only homogeneous batches can reuse these
                // reads without hiding earlier mutations in an ordered journal.
                val allAdds = request.initialStateChecks && request.requests.all { it is AddRequest<*> }
                val allDeletes = request.initialStateChecks && request.requests.all { it is DeleteRequest<*> }
                val bulkMutation = if (allAdds || allDeletes) FoundationDBBulkMutationContext(this@FoundationDBDataStore) else null
                val pendingReads = mutableListOf<FdbFuture<*>>()
                val recordReads = mutableListOf<FoundationDBAtomicRecordReads>()
                try {
                    for ((model, keys) in mutationKeys) {
                        val id = getDataModelId(model)
                        requireModelSchemaReady(transaction, id)
                        if (keys.isNotEmpty()) requireCrossModelMutationTarget(transaction, id, migrationRequest)
                        bulkMutation?.schemaCheckedModels?.add(id)
                        val dirs = getTableDirs(id)
                        for (key in keys) {
                            val current = transaction.get(packKey(dirs.tablePrefix, key.bytes)).also { pendingReads += it }
                            val tombstone = transaction.get(packKey(dirs.replicationTombstonePrefix, key.bytes)).also { pendingReads += it }
                            val receiptFloor = transaction.get(transactionReceiptFloorKey(dirs.modelPrefix, key.bytes)).also { pendingReads += it }
                            val existing = bulkMutation?.let {
                                transaction.get(packKey(dirs.keysPrefix, key.bytes)).also { pendingReads += it }
                            }
                            val primary = if (!allAdds) emptyList() else readPrimaryRecordRows(transaction, dirs, key.bytes)
                            pendingReads.addAll(primary)
                            recordReads += FoundationDBAtomicRecordReads(id, key, current, tombstone, receiptFloor, existing, primary)
                        }
                    }
                    for (read in recordReads) {
                        val latest = read.current.awaitResult()
                        val current = latest?.readHLCTimestampIfExact() ?: 0uL
                        val tombstone = read.tombstone.awaitResult()?.readReplicationTombstoneVersion()
                        val acknowledged = read.receiptFloor.awaitResult()?.readReplicationTombstoneVersion()
                        observedVersion = maxOf(observedVersion, current, maxOf(tombstone ?: 0uL, acknowledged ?: 0uL))
                        read.existing?.let { existing ->
                            val directory = existing.awaitResult()
                            val batch = requireNotNull(bulkMutation)
                            val target = read.modelId to read.key
                            if (allAdds) {
                                val hasPrimaryRows = directory == null && read.primary.any { it.awaitResult().isNotEmpty() }
                                batch.initialAdds[target] = FoundationDBInitialAddState(directory, tombstone, hasPrimaryRows)
                            } else {
                                batch.initialDeletes[target] = FoundationDBInitialDeleteState(
                                    tombstone, directory?.readHLCTimestampIfExact(), latest, acknowledged ?: 0uL,
                                )
                            }
                        }
                    }
                } finally {
                    pendingReads.filterNot { it.isDone }.forEach { it.cancel() }
                }
                // The client's staging version only identifies provisional revisions in its journal.
                // A durable revision is allocated from the observed store clock.
                val executionVersion = if (request.commit) nextTransactionClock(version, observedVersion)
                    else HLC(request.stagingVersion ?: nextTransactionClock(version, observedVersion).timestamp)
                val atomic = AtomicMutationContext(this@FoundationDBDataStore, transaction)
                val readContext = FoundationDBReadContext(
                    transaction.getReadVersion().awaitResult(), transaction,
                    readBudget = FoundationDBReadBudget(executionConfiguration.maxRequestReadBytes),
                )
                atomicTransactions.update { it + transaction }
                val result = try {
                    runBlocking(parentJob + atomic + (bulkMutation ?: EmptyCoroutineContext) + (migrationRequest ?: EmptyCoroutineContext)) {
                        applyTransactionMembers(request, revision, executionVersion) { member, memberVersion ->
                            val response = CompletableDeferred<IsResponse>()
                            val action = StoreAction(member, response)
                            if (member is IsFetchRequest<*, *>) readContext.referencedModelIds = member.referencedModelIds()
                            @Suppress("UNCHECKED_CAST")
                            when (member) {
                                is AddRequest<*> -> processAddRequest(memberVersion, action as AnyAddStoreAction)
                                is ChangeRequest<*> -> processChangeRequest(memberVersion, action as AnyChangeStoreAction)
                                is DeleteRequest<*> -> processDeleteRequest(memberVersion, action as AnyDeleteStoreAction, Cache.forRequest())
                                is GetRequest<*> -> processGetRequest(action as AnyGetStoreAction, Cache.forRequest(action.request), readContext)
                                is ScanRequest<*> -> processScanRequest(action as AnyScanStoreAction, Cache.forRequest(action.request), readContext)
                                else -> error("Invalid transaction member")
                            }
                            response.await() as IsDataModelResponse<*>
                        }
                    }
                } finally {
                    atomicTransactions.update { it - transaction }
                }
                if (fingerprint == null) throw TransactionPreview(result)
                val receipt = runBlocking(parentJob) {
                    protectTransactionReceipt(
                        codec.transactionReceipt(fingerprint, result, request), request.transactionId,
                        requireNotNull(result.version), fieldEncryptionProvider,
                        sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() },
                    )
                }
                writeAtomicReceipt(transaction, atomicReceiptsPrefix, request.transactionId, receipt)
                if (originKey != null) transaction.set(originKey, requireNotNull(origin).toByteArray())
                result.version?.let { version ->
                    clockWatermarks.recordReceipt(transaction, request.transactionId, version)
                    val versionBytes = HLC.toStorageBytes(HLC(version))
                    for ((model, keys) in mutationKeys) {
                        val prefix = getTableDirs(getDataModelId(model)).modelPrefix
                        keys.forEach { key -> clockWatermarks.recordAcknowledgedMutation(transaction, prefix, key.bytes, versionBytes) }
                    }
                }
                updates = atomic.updates.toList()
                if (localDeliveryReceipt != null && updates.isNotEmpty()) {
                    transaction.set(localDeliveryReceipt, ordinaryMutationReceiptValue)
                    localDeliveryPrepared = true
                }
                workMetrics.measure {
                    FoundationDBWriteSample(FoundationDBTransactionKind.Atomic, transaction.getApproximateSize().awaitResult(),
                        encodedRequestSize(request).requestBytes)
                }
                afterTransactionPrepared.value?.invoke(transaction)
                result
            }
            if (version == null) return@withContext result
            committed = true
            if (localDeliveryPrepared) completedOrdinaryReceipts.offer(requireNotNull(localDeliveryReceipt))
            result.version?.let { receiptVersion ->
                durableVersionFloor.update { maxOf(it, receiptVersion) }
                observeCommittedVersion(receiptVersion)
            }
            val affectedIds = request.requests.map { getDataModelId(it.dataModel) }.toSet()
            uniqueIndicesByDataModelIndex.update { it - affectedIds }
            publishCommittedTransactionUpdates { updates.forEach { emitCommittedUpdate(it) } }
            result
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            val cause = error.unwrapFdb()
            when (cause) {
                is TransactionPreview -> cause.response
                is TransactionAbort -> if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = cause.message) else cause.response
                is AtomicAbort -> if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = cause.message) else cause.response.asTransactionResponse()
                else -> {
                    val limit = if (!committed && cause is FDBException) when (cause.getCode()) {
                        2101 -> "transactionBytes" to atomicCapabilities.maxTransactionBytes!!
                        2102 -> "storageKeyBytes" to atomicCapabilities.maxStorageKeyBytes!!
                        2103 -> "storageValueBytes" to atomicCapabilities.maxStorageValueBytes!!
                        else -> null
                    } else null
                    if (limit == null) throw cause
                    TransactionResponse(TransactionStatus.Aborted, message = cause.message,
                        failure = AtomicFailure(AtomicFailureCode.LimitExceeded, limit.first, limit.second.toULong()))
                }
            }
        }
    }

    internal var clusterUpdateLog: ClusterUpdateLog? = null

    internal val afterDeleteUpdatePrepared = atomic<((Transaction) -> Unit)?>(null)
    internal val beforeUpdateEmission = atomic<(suspend () -> Unit)?>(null)
    internal val beforeBulkUpdatePublication = atomic<(suspend () -> Unit)?>(null)

    internal suspend fun emitUpdate(update: Update<*>?) {
        if (update == null) return
        currentAtomicContext(this)?.let { it.updates += update; return }
        currentCoroutineContext()[FoundationDBBulkImportContext]?.takeIf { it.owner === this }?.let {
            it.updates += update
            return
        }
        publishCommittedTransactionUpdates { emitCommittedUpdate(update) }
    }

    private suspend fun emitCommittedUpdate(update: Update<*>) {
        durableVersionFloor.update { maxOf(it, update.version) }
        observeCommittedVersion(update.version)
        // Local and peer writes share the shard's native commit order.
        if (clusterUpdateLog != null) return
        val flowUpdate = prepareFlowUpdate(update)
        beforeUpdateEmission.value?.invoke()
        emitFlowUpdate(flowUpdate)
    }

    /** Persist the store clock floor in the same transaction as the record mutation. */
    internal fun persistDurableClockWatermark(
        transaction: Transaction,
        modelId: UInt,
        tableDirectories: IsTableDirectories,
        recordKey: ByteArray,
        version: HLC,
    ) = persistDurableClockWatermark(transaction, modelId, tableDirectories, recordKey, HLC.toStorageBytes(version))

    internal fun persistDurableClockWatermark(
        transaction: Transaction,
        modelId: UInt,
        tableDirectories: IsTableDirectories,
        recordKey: ByteArray,
        versionBytes: ByteArray,
    ) {
        // A non-atomic request may have allocated its version before another server
        // captured a cutoff. Never let it commit below the cutoff, even after an FDB retry.
        if (executionConfiguration.coordinatedHistory && transaction !in atomicTransactions.value) {
            val fence = historyFence(transaction)
            if (requireNotNull(versionBytes.readHLCTimestampIfExact()) <= fence) {
                throw StorageException("Write crossed a FoundationDB history cutoff. Retry the request.")
            }
        }
        clockWatermarks.record(transaction, modelId, recordKey, versionBytes)
        if (!keepAllVersions) transaction.set(packKey(tableDirectories.modelPrefix, modelHistoryGapKey), byteArrayOf(1))
        // Only accepted data mutations advance the application revision. Reads,
        // failed validations and unchanged values must leave suspended scopes valid.
        advanceTransactionRevision(transaction)
    }

    override suspend fun compactReplicationTombstones(upToVersionInclusive: ULong) {
        check(currentTransaction(this) == null) { "Tombstone compaction cannot run inside a transaction" }
        for ((modelId, tableDirectories) in directoriesByDataModelIndex) {
            val prefix = tableDirectories.replicationTombstonePrefix
            val keySize = dataModelsById.getValue(modelId).Meta.keyByteSize
            var nextStart = prefix
            val end = prefix.nextByteInSameLength()
            while (true) {
                val next = runTransaction(modelId) { tr ->
                    val iterator = tr.getRange(Range(nextStart, end), 256, false).iterator()
                    var lastKey: ByteArray? = null
                    var changed = false
                    try {
                        while (iterator.hasNext()) {
                            val entry = iterator.nextBlocking()
                            lastKey = entry.key
                            if (entry.key.size != prefix.size + keySize) continue
                            val version = entry.value.readReplicationTombstoneVersion()
                            if (version > upToVersionInclusive) continue
                            val key = entry.key.copyOfRange(prefix.size, entry.key.size)
                            val creation = tr.readCreationVersion(tableDirectories, key, toVersion = null)
                            if (creation == null) requireAbsentRecord(tr, tableDirectories, key)
                            if ((tableDirectories.updateHistoryPrefix != null || tableDirectories is HistoricTableDirectories) &&
                                (creation == null || creation > version)
                            ) {
                                tr.recordHardDelete(tableDirectories, version, key, repair = true)
                            }
                            tr.clear(entry.key)
                            changed = true
                        }
                    } finally {
                        iterator.cancel()
                    }
                    if (changed) advanceTransactionRevision(tr)
                    lastKey?.let { it + nextKeySuffix }
                } ?: break
                nextStart = next
            }
        }
    }

    override suspend fun close(): Unit = withContext(NonCancellable) {
        if (!isClosing.compareAndSet(false, update = true)) return@withContext

        cancelPendingMigrations("Datastore closing")

        if (startClosingDataStore()) {
            val storeJob = this@FoundationDBDataStore.coroutineContext[Job]
            storeJob?.cancel()
            tc.cancelActive()
            // Closing the native handle aborts FDB futures blocked inside the legacy runBlocking
            // bridge. Scope cancellation is requested first so ordinary migration cleanup can run,
            // but joining still comes after close because a blocking bridge ignores cancellation.
            closeDatabaseAfterReceiptCleanup()
            joinDataStoreScopeAfterNativeClose(storeJob)
        }
    }

    private suspend fun shutdownAfterInitFailure() = withContext(NonCancellable) {
        if (!isClosing.compareAndSet(false, update = true)) return@withContext

        cancelPendingMigrations("Datastore init failed")
        runCatchingNonFatal { startClosingDataStore() }

        val storeJob = this@FoundationDBDataStore.coroutineContext[Job]
        storeJob?.cancel()
        tc.cancelActive()
        closeDatabaseAfterReceiptCleanup()
        runCatchingNonFatal { joinDataStoreScopeAfterNativeClose(storeJob) }
        Unit
    }

    private suspend fun closeDatabaseAfterReceiptCleanup() {
        try {
            cleanupOrdinaryReceiptsOnClose()
        } finally {
            runCatchingNonFatal { db.close() }
        }
    }

    private suspend fun cleanupOrdinaryReceiptsOnClose() = withContext(NonCancellable + Dispatchers.IO) {
        if (!this@FoundationDBDataStore::ordinaryReceiptsPrefix.isInitialized) return@withContext
        val receiptRange = ordinaryReceiptSession.range(ordinaryReceiptsPrefix) ?: return@withContext
        // New attempts are rejected before reclaiming this instance's namespace.
        // A commit already in flight can still leave an orphan, but cannot retry
        // against a deleted marker through this closed transaction context.
        try {
            val transaction = db.createTransaction()
            try {
                transaction.options().setTimeout(250)
                transaction.clear(receiptRange)
                withTimeoutOrNull(500.milliseconds) { transaction.commit().await() }
            } finally {
                runCatchingNonFatal { transaction.cancel() }
                runCatchingNonFatal { transaction.close() }
            }
        } catch (error: Throwable) {
            error.rethrowIfFatal()
        }
    }

    private suspend fun joinDataStoreScopeAfterNativeClose(storeJob: Job?) {
        if (storeJob == null) return
        val completed = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeoutOrNull(FOUNDATION_DB_CLOSE_JOIN_TIMEOUT_MS.milliseconds) {
                storeJob.join()
                true
            }
        } ?: false
        if (!completed) {
            throw StorageException(
                "Timed out waiting for FoundationDB datastore scope after native close; " +
                    "native work may still be in flight"
            )
        }
    }

    override suspend fun closeAllListeners() {
        if (isClosing.value) return

        super.closeAllListeners()
    }

    override fun onActiveUpdateListenerRegistrationChanged(modelIds: Set<UInt>, added: Boolean) {
        if (clusterUpdateLog == null) return
        for (modelId in modelIds) {
            val counter = activeUpdateListenersByModelId.getValue(modelId)
            if (added) counter.incrementAndGet() else counter.decrementAndGet()
        }
        listenerWakeups.trySend(Unit)
    }

    internal fun getClusterUpdateLogStats(): ClusterUpdateLogStats? =
        clusterUpdateLog?.let {
            ClusterUpdateLogStats(
                tailTransactions = clusterLogTailTransactions.value,
                decodedUpdates = clusterLogDecodedUpdates.value,
                tailErrors = clusterLogTailErrors.value,
                gcRuns = clusterLogGcRuns.value,
                gcErrors = clusterLogGcErrors.value,
                currentBackoffMs = clusterLogCurrentBackoffMs.value,
                hlcSyncTransactions = clusterLogHlcSyncTransactions.value,
                hlcSyncErrors = clusterLogHlcSyncErrors.value,
                hlcSyncCurrentBackoffMs = clusterLogHlcCurrentBackoffMs.value,
                observedClusterHlc = observedClusterHlc.value,
                observedClusterUnixMs = HLC(observedClusterHlc.value).toPhysicalUnixTime().toLong(),
                lastTailAtUnixMs = clusterLogLastTailAtMs.value,
                lastDecodedAtUnixMs = clusterLogLastDecodedAtMs.value,
                lastHlcSyncAtUnixMs = clusterLogLastHlcSyncAtMs.value,
                activeListenerCountsByModelId = activeUpdateListenersByModelId.mapValues { it.value.value },
            )
        }

    private val listenerWakeups = Channel<Unit>(Channel.CONFLATED)
    private val clusterHeadSnapshots = atomic<Map<Int, List<Bytes?>>>(emptyMap())
    internal val clusterLogWatchRegistrations = atomic(0L)

    private suspend fun waitForAnyClusterLogHeadChange(headGroupCount: Int, timeoutMs: Long, reader: Int = 0) {
        if (headGroupCount <= 0 || timeoutMs <= 0) return
        val log = clusterUpdateLog ?: return
        val previous = clusterHeadSnapshots.value[reader]
        var watches = emptyList<FdbFuture<Unit>>()
        try {
            val heads = tc.runSuspending(FoundationDBTransactionContext(FoundationDBTransactionKind.Maintenance)) { transaction ->
                watches.forEach { it.cancel() }
                watches = emptyList()
                val reads = (0 until headGroupCount).map { transaction.get(log.headKey(it)) }
                val current = try { reads.map { it.await()?.let(::Bytes) } }
                    finally { reads.forEach { it.cancel() } }
                // Compare with the previous idle pass to cover writes that landed
                // between scanning and arming the watch. First use rescans once.
                if (previous != null && current == previous) {
                    val created = mutableListOf<FdbFuture<Unit>>()
                    watches = created
                    for (group in 0 until headGroupCount) created += transaction.watch(log.headKey(group))
                }
                current
            }
            clusterHeadSnapshots.update { it + (reader to heads) }
            if (watches.isEmpty()) return
            clusterLogWatchRegistrations.addAndGet(watches.size.toLong())
            withTimeoutOrNull(maxOf(timeoutMs, executionConfiguration.watchFallbackMillis)) {
                coroutineScope {
                    val waiting = watches.map { watch -> async { watch.await() } }
                    try {
                        select {
                            waiting.forEach { wait -> wait.onAwait { } }
                            if (reader == 0) listenerWakeups.onReceive { }
                        }
                    }
                    finally { waiting.forEach { it.cancel() } }
                }
            }
        } finally {
            watches.forEach { it.cancel() }
        }
    }

    internal fun encryptValueIfSensitive(
        modelId: UInt,
        recordKey: ByteArray,
        reference: ByteArray,
        value: ByteArray,
    ): ByteArray {
        if (!isSensitiveReference(modelId, reference)) return value
        val provider = fieldEncryptionProvider as? ContextualFieldEncryptionProvider
            ?: throw RequestException("No contextual fieldEncryptionProvider configured for sensitive property write")
        val encrypted = runBlocking { provider.encrypt(FieldEncryptionContext(modelId, recordKey, reference), value) }
        return combineToByteArray(CONTEXTUAL_ENCRYPTED_VALUE_MAGIC, encrypted)
    }

    internal fun decryptValueIfNeeded(
        modelId: UInt,
        recordKey: ByteArray,
        reference: ByteArray,
        value: ByteArray,
        offset: Int = 0,
        length: Int = value.size - offset,
    ): ByteArray {
        if (!isSensitiveReference(modelId, reference)) {
            return if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
        }
        val envelope = FieldEncryptionEnvelope.fromSensitiveValue(value, offset, length)
            ?: return if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
        val provider = fieldEncryptionProvider
            ?: throw RequestException("Encrypted value encountered but no fieldEncryptionProvider configured")
        return runBlocking {
            when (envelope) {
                FieldEncryptionEnvelope.Legacy -> provider.decrypt(
                    value,
                    offset + envelope.magic.size,
                    length - envelope.magic.size,
                )
                FieldEncryptionEnvelope.Contextual -> (provider as? ContextualFieldEncryptionProvider
                    ?: throw RequestException("MKE2 encrypted value encountered but no contextual fieldEncryptionProvider configured"))
                    .decrypt(
                        FieldEncryptionContext(modelId, recordKey, reference),
                        value,
                        offset + envelope.magic.size,
                        length - envelope.magic.size,
                    )
            }
        }
    }

    internal inline fun <T> withDecryptedValueIfNeeded(
        modelId: UInt,
        recordKey: ByteArray,
        reference: ByteArray,
        value: ByteArray,
        offset: Int = 0,
        length: Int = value.size - offset,
        handle: (ByteArray, Int, Int) -> T
    ): T {
        val decrypted = decryptValueIfNeeded(modelId, recordKey, reference, value, offset, length)
        return handle(decrypted, 0, decrypted.size)
    }

    internal fun mapUniqueValueBytes(modelId: UInt, reference: ByteArray, value: ByteArray): ByteArray {
        if (!isSensitiveUniqueReference(modelId, reference)) return value
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runBlocking { tokenProvider.deriveDeterministicToken(modelId, reference, value) }
    }

    internal fun mapUniqueValueByteCandidates(
        modelId: UInt,
        reference: ByteArray,
        value: ByteArray,
    ): List<ByteArray> {
        if (!isSensitiveUniqueReference(modelId, reference)) return listOf(value)
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runBlocking {
            tokenProvider.deriveDeterministicTokenCandidates(modelId, reference, value)
        }
    }

    internal fun mapUniqueValueByteCandidates(
        modelId: UInt,
        reference: ByteArray,
        value: ByteArray,
        offset: Int,
        length: Int,
    ): List<ByteArray> {
        if (!isSensitiveUniqueReference(modelId, reference)) {
            return listOf(
                if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
            )
        }
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runBlocking {
            tokenProvider.deriveDeterministicTokenCandidates(modelId, reference, value, offset, length)
        }
    }

    internal fun mapUniqueValueBytes(
        modelId: UInt,
        reference: ByteArray,
        value: ByteArray,
        offset: Int,
        length: Int
    ): ByteArray {
        if (!isSensitiveUniqueReference(modelId, reference)) {
            return if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
        }
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runBlocking { tokenProvider.deriveDeterministicToken(modelId, reference, value, offset, length) }
    }

    internal fun getUniqueIndices(dbIndex: UInt, uniquePrefix: ByteArray) =
        uniqueIndicesByDataModelIndex.value[dbIndex] ?: mergeUniqueReferences(
            declaredUniqueReferencesByModelId[dbIndex].orEmpty(),
            searchExistingUniqueIndices(uniquePrefix)
        ).also { existingDbUniques ->
            uniqueIndicesByDataModelIndex.value =
                uniqueIndicesByDataModelIndex.value.plus(dbIndex to existingDbUniques)
        }

    /** Mutations include other writers' descriptors and earlier staged additions in their own snapshot. */
    internal fun getUniqueIndices(dbIndex: UInt, uniquePrefix: ByteArray, transaction: Transaction): List<ByteArray> =
        mergeUniqueReferences(
            declaredUniqueReferencesByModelId[dbIndex].orEmpty(), searchExistingUniqueIndices(uniquePrefix, transaction),
        )

    internal fun createUniqueIndexIfNotExists(dbIndex: UInt, uniquePrefix: ByteArray, uniqueName: ByteArray, transaction: Transaction) {
        if (transaction !in atomicTransactions.value) {
            createUniqueIndexIfNotExists(dbIndex, uniquePrefix, uniqueName)
        } else if (declaredUniqueReferencesByModelId[dbIndex].orEmpty().none { it.contentEquals(uniqueName) }) {
            val descriptor = packKey(uniquePrefix, byteArrayOf(0), uniqueName)
            if (transaction.get(descriptor).awaitResult() == null) transaction.set(descriptor, EMPTY_BYTEARRAY)
        }
    }

    internal fun createUniqueIndexIfNotExists(dbIndex: UInt, uniquePrefix: ByteArray, uniqueName: ByteArray) {
        if (declaredUniqueReferencesByModelId[dbIndex].orEmpty().any { it.contentEquals(uniqueName) }) return
        val existingDbUniques = getUniqueIndices(dbIndex, uniquePrefix)
        val existingValue = existingDbUniques.find { it.contentEquals(uniqueName) }

        if (existingValue == null) {
            runTransaction { tr ->
                tr.set(packKey(uniquePrefix, byteArrayOf(0), uniqueName), EMPTY_BYTEARRAY)
            }

            uniqueIndicesByDataModelIndex.value =
                uniqueIndicesByDataModelIndex.value.plus(dbIndex to existingDbUniques.plus(uniqueName))
        }
    }

    private fun searchExistingUniqueIndices(uniquePrefix: ByteArray, transaction: Transaction) = buildList {
        val descriptorPrefix = packKey(uniquePrefix, byteArrayOf(0))
        val iterator = transaction.getRange(Range.startsWith(descriptorPrefix)).iterator()
        try {
            while (iterator.hasNext()) {
                val key = iterator.nextBlocking().key
                add(key.copyOfRange(descriptorPrefix.size, key.size))
            }
        } finally {
            iterator.cancel()
        }
    }

    private fun searchExistingUniqueIndices(uniquePrefix: ByteArray) =
        runTransaction { tr -> searchExistingUniqueIndices(uniquePrefix, tr) }

    private fun isSensitiveReference(modelId: UInt, reference: ByteArray): Boolean {
        val prefixes = sensitiveReferencePrefixesByModelId[modelId] ?: return false
        return prefixes.any { prefix -> reference.hasPrefix(prefix) }
    }

    private fun isSensitiveUniqueReference(modelId: UInt, reference: ByteArray): Boolean {
        val references = sensitiveUniqueReferencesByModelId[modelId] ?: return false
        return references.any { it.contentEquals(reference) }
    }

    override suspend fun <DM : IsRootDataModel> readReferencedOwnerRows(
        request: GetRequest<DM>,
        boundary: FlowSnapshotBoundary,
    ): List<ValuesWithMetaData<DM>> {
        val readContext = FoundationDBReadContext(
            readVersion = checkNotNull(boundary.foundationDbReadVersion),
            readBudget = FoundationDBReadBudget(executionConfiguration.maxRequestReadBytes),
        )
        val response = CompletableDeferred<ValuesResponse<DM>>()
        processGetRequest(StoreAction(request, response), Cache.forRequest(request), readContext)
        return response.await().values
    }

    override suspend fun readReferencedViewCheckpoint(boundary: FlowSnapshotBoundary): ULong? {
        if (clusterUpdateLog == null) return null
        val readVersion = checkNotNull(boundary.foundationDbReadVersion)
        return withContext(Dispatchers.IO) {
            tc.runConfigured(FoundationDBTransactionContext(FoundationDBTransactionKind.Read)) { transaction ->
                transaction.options().setRetryLimit(0)
                transaction.setReadVersion(readVersion)
                // History replays preserve source HLCs. The shard maxima supply a
                // logical checkpoint floor and do not determine native inclusion.
                clockWatermarks.readMaximum(transaction)
            }
        }
    }

    private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    fun pendingMigrations(): Map<UInt, String> = pendingMigrationsInternal()

    fun migrationStatus(modelId: UInt): MigrationRuntimeStatus = migrationStatusInternal(modelId)

    fun migrationStatuses(): Map<UInt, MigrationRuntimeStatus> = migrationStatusesInternal()

    fun pauseMigration(modelId: UInt): Boolean = pauseMigrationInternal(modelId)

    fun resumeMigration(modelId: UInt): Boolean = resumeMigrationInternal(modelId)

    fun cancelMigration(modelId: UInt, reason: String = "Canceled by operator"): Boolean = cancelMigrationInternal(modelId, reason)

    fun migrationMetrics(modelId: UInt): MigrationMetrics = migrationMetricsInternal(modelId)

    fun migrationMetrics(): Map<UInt, MigrationMetrics> = migrationMetricsInternal()

    override suspend fun getMigrationStatuses(): Map<UInt, MigrationRuntimeStatus> = migrationStatuses()

    override suspend fun getMigrationMetrics(): Map<UInt, MigrationMetrics> = migrationMetrics()

    override suspend fun requestMigrationPause(modelId: UInt): Boolean = pauseMigration(modelId)

    override suspend fun requestMigrationResume(modelId: UInt): Boolean = resumeMigration(modelId)

    override suspend fun requestMigrationCancel(modelId: UInt, reason: String): Boolean =
        cancelMigration(modelId, reason)

    suspend fun migrationAuditEvents(modelId: UInt, limit: Int = 100): List<MigrationAuditEvent> = migrationAuditEventsInternal(modelId, limit)

    suspend fun awaitMigration(modelId: UInt) = awaitMigrationInternal(modelId)

    internal fun ensurePendingMigrationWaiter(modelId: UInt): CompletableDeferred<Unit> = ensurePendingMigrationWaiterInternal(modelId)

    internal fun completePendingMigration(modelId: UInt) = completePendingMigrationInternal(modelId)

    internal fun failPendingMigration(modelId: UInt, reason: String) = failPendingMigrationInternal(modelId, reason)

    internal fun cancelPendingMigrations(reason: String) = cancelPendingMigrationsInternal(reason)

    internal fun updateMigrationRuntimeDetails(modelId: UInt, state: MigrationState) = updateMigrationRuntimeDetailsInternal(modelId, state)

    internal suspend fun appendMigrationAuditEvent(
        modelId: UInt,
        migrationId: String,
        type: MigrationAuditEventType,
        phase: MigrationPhase? = null,
        attempt: UInt? = null,
        message: String? = null,
    ) = appendMigrationAuditEventInternal(modelId, migrationId, type, phase, attempt, message)

    internal suspend fun appendMigrationAuditEventOwned(
        modelId: UInt,
        migrationId: String,
        type: MigrationAuditEventType,
        phase: MigrationPhase? = null,
        attempt: UInt? = null,
        message: String? = null,
        transactionGuard: (Transaction) -> Unit,
    ) = appendMigrationAuditEventInternal(
        modelId, migrationId, type, phase, attempt, message, transactionGuard
    )

    override fun assertModelReady(dataModelId: UInt) {
        if (isClosing.value) {
            throw StorageException("DataStore is closed")
        }
        assertModelReadyForMigrations(dataModelId)
    }

    override suspend fun assertRequestModelReady(dataModelId: UInt) {
        if (isClosing.value) throw StorageException("DataStore is closed")
        if (currentCoroutineContext()[FoundationDBMigrationRequestContext]?.let { it.owner === this && it.modelId == dataModelId } == true) return
        assertModelReady(dataModelId)
    }

    override suspend fun requestExecutionContext(): Any? =
        currentCoroutineContext()[FoundationDBMigrationRequestContext]?.takeIf { it.owner === this }

    companion object {
        /**
         * Open a FoundationDB-backed Maryk store.
         *
         * Cluster update log (optional):
         * - `clusterUpdateLogConfiguration.enableClusterUpdateLog`: write each local mutation (add/change/delete) into an FDB-backed log and tail it back into this store's update flow.
         *   This enables `executeFlow` listeners to observe updates made by other processes connected to the same FDB cluster + `directoryPath`.
         * - `clusterUpdateLogConfiguration.clusterUpdateLogConsumerId`: identifies the tailer cursor location. Must be unique per node/process if multiple nodes tail the same store root.
         *   Required when `clusterUpdateLogConfiguration.enableClusterUpdateLog = true`.
         * - `clusterUpdateLogConfiguration.clusterUpdateLogOriginId`: defaults to consumer id and labels entries written by this node.
         * - `clusterUpdateLogConfiguration.clusterUpdateLogRetention`: time window to keep update entries; old entries cleared by time-based range clears.
         * - `migrationConfiguration`: contains migration hooks, retry policy, startup budget, audit settings, and optional custom lease.
         * - `migrationLeaseConfiguration`: configures FoundationDB's default distributed migration lease heartbeat + timeout.
         * - Cluster HLC safety: writes update per-node and shard-max HLC markers; a background syncer keeps local version generation
         *   at/above observed cluster HLC even without active `executeFlow` listeners.
         * - `fieldEncryptionProvider`: optional field-value encryption provider for properties marked with `sensitive = true`.
         *   Sensitive properties are restricted to simple values.
         *   Sensitive+unique requires the provider to also implement [SensitiveIndexTokenProvider].
         *   Sensitive+index is not supported yet.
         */
        suspend fun open(
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            fdbClusterFilePath: String? = null,
            directoryPath: List<String> = listOf("maryk"),
            dataModelsById: Map<UInt, IsRootDataModel>,
            onlyCheckModelVersion: Boolean = false,
            databaseOptionsSetter: DatabaseOptions.() -> Unit = {},
            migrationConfiguration: MigrationConfiguration<FoundationDBDataStore> = MigrationConfiguration(),
            migrationLeaseConfiguration: FoundationDBMigrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<FoundationDBDataStore>? = null,
            clusterUpdateLogConfiguration: FoundationDBClusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(),
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
        ): FoundationDBDataStore {
            return open(
                keepAllVersions, keepUpdateHistoryIndex, fdbClusterFilePath, directoryPath,
                dataModelsById, onlyCheckModelVersion, databaseOptionsSetter, migrationConfiguration,
                migrationLeaseConfiguration, versionUpdateHandler, clusterUpdateLogConfiguration,
                fieldEncryptionProvider, maxConcurrentReads, FoundationDBTransactionConfiguration(),
            )
        }

        /** Open with request/maintenance limits and a per-attempt diagnostic/options hook. */
        suspend fun open(
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            fdbClusterFilePath: String? = null,
            directoryPath: List<String> = listOf("maryk"),
            dataModelsById: Map<UInt, IsRootDataModel>,
            onlyCheckModelVersion: Boolean = false,
            databaseOptionsSetter: DatabaseOptions.() -> Unit = {},
            migrationConfiguration: MigrationConfiguration<FoundationDBDataStore> = MigrationConfiguration(),
            migrationLeaseConfiguration: FoundationDBMigrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<FoundationDBDataStore>? = null,
            clusterUpdateLogConfiguration: FoundationDBClusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(),
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
            transactionConfiguration: FoundationDBTransactionConfiguration,
            executionConfiguration: FoundationDBExecutionConfiguration = FoundationDBExecutionConfiguration(),
        ): FoundationDBDataStore {
            return open(
                keepAllVersions, keepUpdateHistoryIndex, fdbClusterFilePath, directoryPath,
                dataModelsById, onlyCheckModelVersion, databaseOptionsSetter, migrationConfiguration,
                migrationLeaseConfiguration, versionUpdateHandler, clusterUpdateLogConfiguration,
                fieldEncryptionProvider, maxConcurrentReads, transactionConfiguration,
                executionConfiguration, DirectoryLayer.getDefault(),
            )
        }

        /** Open an explicitly configured directory layer, including a verified migration destination. */
        suspend fun open(
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            fdbClusterFilePath: String? = null,
            directoryPath: List<String> = listOf("maryk"),
            dataModelsById: Map<UInt, IsRootDataModel>,
            onlyCheckModelVersion: Boolean = false,
            databaseOptionsSetter: DatabaseOptions.() -> Unit = {},
            migrationConfiguration: MigrationConfiguration<FoundationDBDataStore> = MigrationConfiguration(),
            migrationLeaseConfiguration: FoundationDBMigrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<FoundationDBDataStore>? = null,
            clusterUpdateLogConfiguration: FoundationDBClusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(),
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
            transactionConfiguration: FoundationDBTransactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration: FoundationDBExecutionConfiguration = FoundationDBExecutionConfiguration(),
            directoryLayer: DirectoryLayer,
        ): FoundationDBDataStore {
            orderMigrationModelIds(dataModelsById)
            if (clusterUpdateLogConfiguration.enableClusterUpdateLog) {
                clusterUpdateLogConfiguration.validateCursorCapacity(dataModelsById.size)
            }

            return openDatabase(fdbClusterFilePath) { db ->
                FoundationDBDataStore(
                    db = db,
                    keepAllVersions = keepAllVersions,
                    keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                    fdbClusterFilePath = fdbClusterFilePath,
                    directoryRootPath = directoryPath,
                    dataModelsById = dataModelsById,
                    onlyCheckModelVersion = onlyCheckModelVersion,
                    databaseOptionsSetter = databaseOptionsSetter,
                    migrationConfiguration = migrationConfiguration,
                    migrationLeaseConfiguration = migrationLeaseConfiguration,
                    versionUpdateHandler = versionUpdateHandler,
                    clusterUpdateLogConfiguration = clusterUpdateLogConfiguration,
                    fieldEncryptionProvider = fieldEncryptionProvider,
                    maxConcurrentReads = maxConcurrentReads,
                    transactionConfiguration = transactionConfiguration,
                    executionConfiguration = executionConfiguration,
                    directoryLayer = directoryLayer,
                )
            }
        }

        /** Open stored models without enabling, disabling or rebuilding their update-history indexes. */
        suspend fun openExisting(
            fdbClusterFilePath: String? = null,
            directoryPath: List<String> = listOf("maryk"),
            dataModelsById: Map<UInt, IsRootDataModel>,
        ): FoundationDBDataStore {
            orderMigrationModelIds(dataModelsById)
            val directoryLayer = DirectoryLayer.getDefault()
            return openDatabase(fdbClusterFilePath) { db ->
                val layout = inspectStoredHistoryLayout(
                    db, directoryLayer, directoryPath, dataModelsById.values.map { it.Meta.name },
                )
                FoundationDBDataStore(
                    db = db,
                    keepAllVersions = layout.keepAllVersions,
                    keepUpdateHistoryIndex = layout.keepUpdateHistoryIndex,
                    fdbClusterFilePath = fdbClusterFilePath,
                    directoryRootPath = directoryPath,
                    dataModelsById = dataModelsById,
                    transactionConfiguration = FoundationDBTransactionConfiguration(),
                    executionConfiguration = FoundationDBExecutionConfiguration(),
                    directoryLayer = directoryLayer,
                    preserveExistingHistoryLayout = true,
                )
            }
        }

        private suspend fun openDatabase(
            clusterFilePath: String?,
            createStore: suspend (Database) -> FoundationDBDataStore,
        ): FoundationDBDataStore {
            val db = openFoundationDatabase(clusterFilePath)
            val dataStore = try {
                createStore(db)
            } catch (e: Throwable) {
                runCatchingNonFatal { db.close() }
                throw e.unwrapFdb()
            }

            return dataStore.apply {
                try {
                    initAsync()
                } catch (e: Throwable) {
                    shutdownAfterInitFailure()
                    throw e.unwrapFdb()
                }
            }
        }
    }
}

private const val DEFAULT_MAX_CONCURRENT_READS = 4
// Leave half a second before FoundationDB's usual five-second transaction lifetime.
private const val FOUNDATION_DB_TRANSACTION_TIMEOUT_MS = 4_500L
private const val FOUNDATION_DB_CLOSE_JOIN_TIMEOUT_MS = 5_000L

internal data class ClusterUpdateLogStats(
    val tailTransactions: Long,
    val decodedUpdates: Long,
    val tailErrors: Long,
    val gcRuns: Long,
    val gcErrors: Long,
    val currentBackoffMs: Long,
    val hlcSyncTransactions: Long,
    val hlcSyncErrors: Long,
    val hlcSyncCurrentBackoffMs: Long,
    val observedClusterHlc: ULong,
    val observedClusterUnixMs: Long,
    val lastTailAtUnixMs: Long,
    val lastDecodedAtUnixMs: Long,
    val lastHlcSyncAtUnixMs: Long,
    val activeListenerCountsByModelId: Map<UInt, Int>,
)

private class TransactionPreview(val response: TransactionResponse) : RuntimeException()

private data class FoundationDBAtomicRecordReads(
    val modelId: UInt,
    val key: Bytes,
    val current: FdbFuture<ByteArray?>,
    val tombstone: FdbFuture<ByteArray?>,
    val receiptFloor: FdbFuture<ByteArray?>,
    val existing: FdbFuture<ByteArray?>?,
    val primary: List<FdbFuture<List<KeyValue>>>,
)

internal class OrdinaryMutationResult<T>(val value: T)

// Fixed metadata suffixes are copied by packKey; no record or transaction state is shared.

private val ordinaryMutationReceiptValue = byteArrayOf(1)

private const val REPLICATION_TOMBSTONES_BACKFILLED = 2
private const val HISTORY_GAP_MESSAGE = "Model has writes without retained history and requires a new history baseline"
private val SecondaryIndexCoverageKey = "maryk.storage/secondary-index-coverage".encodeToByteArray()
