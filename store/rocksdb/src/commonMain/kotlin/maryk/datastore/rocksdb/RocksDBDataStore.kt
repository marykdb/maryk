package maryk.datastore.rocksdb

import maryk.core.query.requests.IsFetchRequest
import maryk.datastore.shared.isPersistableModelName
import maryk.datastore.shared.asTransactionRequest
import maryk.datastore.shared.referencedFilterModels

import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.hasSecondaryIndexCoverage
import maryk.datastore.shared.secondaryIndexCoverageStamp
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.rocksdb.processors.isSoftDeleted
import maryk.datastore.rocksdb.processors.StoreValuesGetter
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.extensions.bytes.toByteArray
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
import maryk.datastore.rocksdb.processors.helpers.writeIncrementingMapMaximum
import maryk.datastore.shared.forEachHistoryAllocation
import maryk.datastore.shared.incrementingMapWatermarkPrefix

import maryk.datastore.shared.collectSensitiveReferences
import maryk.datastore.shared.collectUniqueReferences
import maryk.datastore.shared.mergeUniqueReferences
import maryk.datastore.shared.SensitiveModelReferences

import maryk.datastore.rocksdb.processors.helpers.setCreatedVersion
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreCreationContext
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.checkRestoreCreationVersion
import maryk.datastore.shared.VerifyRestoreTargetAbsenceRequest
import maryk.datastore.shared.VerifyRestoreTargetAbsenceResponse
import maryk.datastore.shared.applyRestoreVersion
import maryk.datastore.rocksdb.processors.helpers.deleteUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.setUniqueIndexValue
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.models.migration.StorageFormat
import maryk.datastore.shared.migration.validatePendingModelMigration
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.datastore.shared.SecondaryIndexCheck
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.datastore.shared.UpdateHistoryScanIntegrity
import maryk.datastore.shared.VerifiedUpdateHistoryRequest
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import kotlin.uuid.Uuid
import maryk.datastore.shared.UpdateHistoryVerificationScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.responses.IsResponse
import maryk.datastore.shared.TransactionAbort
import maryk.datastore.shared.AtomicAbort
import maryk.datastore.shared.MAX_ATOMIC_WORK_BYTES
import kotlinx.coroutines.yield
import maryk.datastore.shared.ReceiptStorageStatistics
import maryk.datastore.shared.ReceiptStorageStatisticsSource
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.shared.openTransactionReceipt
import maryk.datastore.shared.protectTransactionReceipt
import maryk.datastore.shared.AtomicMutationContext
import maryk.datastore.shared.currentAtomicContext
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.StoreAction
import maryk.core.clock.HLC
import maryk.core.definitions.MarykPrimitive
import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.exceptions.TypeException
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationAuditEvent
import maryk.core.models.migration.MigrationAuditEventType
import maryk.core.models.migration.MigrationAuditLogStore
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationException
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
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.GetRequest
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
import maryk.datastore.rocksdb.TableType.HistoricIndex
import maryk.datastore.rocksdb.TableType.HistoricTable
import maryk.datastore.rocksdb.TableType.FramedHistoricUnique
import maryk.datastore.rocksdb.TableType.HistoricUnique
import maryk.datastore.rocksdb.TableType.Index
import maryk.datastore.rocksdb.TableType.Keys
import maryk.datastore.rocksdb.TableType.Model
import maryk.datastore.rocksdb.TableType.ReplicationTombstone
import maryk.datastore.rocksdb.TableType.Table
import maryk.datastore.rocksdb.TableType.UpdateHistory
import maryk.datastore.rocksdb.TableType.Unique
import maryk.datastore.rocksdb.metadata.CURRENT_INDEX_KEY_FORMAT_VERSION
import maryk.datastore.rocksdb.metadata.ModelMeta
import maryk.datastore.rocksdb.metadata.StoreMeta
import maryk.datastore.rocksdb.metadata.parseStoreMeta
import maryk.datastore.rocksdb.metadata.readStoreMetaFile
import maryk.datastore.rocksdb.metadata.writeStoreMetaFile
import maryk.datastore.rocksdb.model.RocksDBLocalMigrationLease
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.datastore.rocksdb.model.RocksDBMigrationAuditLogStore
import maryk.datastore.rocksdb.model.RocksDBMigrationStateStore
import maryk.datastore.rocksdb.model.UPDATE_HISTORY_COVERAGE_FLAGS
import maryk.datastore.rocksdb.model.UPDATE_HISTORY_COVERAGE_VERIFIED
import maryk.datastore.rocksdb.model.checkModelIfMigrationIsNeeded
import maryk.datastore.rocksdb.model.currentStorageMaintenanceFlags
import maryk.datastore.rocksdb.model.readStoredModelDefinition
import maryk.datastore.rocksdb.model.modelHlcWatermarkKey
import maryk.datastore.rocksdb.model.modelHistoryGapKey
import maryk.datastore.rocksdb.model.modelInitializationSchemaKey
import maryk.datastore.rocksdb.model.modelInitializationNameKey
import maryk.datastore.rocksdb.model.modelInitializationWithoutHandlerKey
import maryk.datastore.rocksdb.model.modelIndexTransitionKey
import maryk.datastore.rocksdb.model.modelSecondaryIndexCoverageKey
import maryk.datastore.rocksdb.model.modelPendingHistoryDeletePrefix
import maryk.datastore.rocksdb.processors.recordHardDelete
import maryk.datastore.rocksdb.processors.retainRestoreDeletionVersion
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.rocksdb.model.modelTransactionHlcWatermarkRepairCompleteKey
import maryk.datastore.rocksdb.model.modelReplicationTombstoneBackfillCompleteKey
import maryk.datastore.rocksdb.model.storeModelDefinition
import maryk.datastore.shared.migration.migrationTargetIdentity
import maryk.datastore.shared.migration.requireMigrationTargetIdentity
import maryk.datastore.shared.retiredSecondaryIndexesFrom
import maryk.datastore.rocksdb.processors.AnyAddStoreAction
import maryk.datastore.rocksdb.processors.AnyChangeStoreAction
import maryk.datastore.rocksdb.processors.AnyDeleteStoreAction
import maryk.datastore.rocksdb.processors.AnyGetChangesStoreAction
import maryk.datastore.rocksdb.processors.AnyGetStoreAction
import maryk.datastore.rocksdb.processors.AnyGetUpdatesStoreAction
import maryk.datastore.rocksdb.processors.AnyProcessUpdateResponseStoreAction
import maryk.datastore.rocksdb.processors.AnyScanChangesStoreAction
import maryk.datastore.rocksdb.processors.AnyScanStoreAction
import maryk.datastore.rocksdb.processors.AnyScanUpdateHistoryStoreAction
import maryk.datastore.rocksdb.processors.AnyScanUpdatesStoreAction
import maryk.datastore.rocksdb.processors.EMPTY_ARRAY
import maryk.datastore.rocksdb.processors.deleteCompleteIndexContents
import maryk.datastore.rocksdb.processors.processAddRequest
import maryk.datastore.rocksdb.processors.processAdditionUpdate
import maryk.datastore.rocksdb.processors.processChangeRequest
import maryk.datastore.rocksdb.processors.processChangeUpdate
import maryk.datastore.rocksdb.processors.processDeleteRequest
import maryk.datastore.rocksdb.processors.processDeleteUpdate
import maryk.datastore.rocksdb.processors.processGetChangesRequest
import maryk.datastore.rocksdb.processors.processGetRequest
import maryk.datastore.rocksdb.processors.processGetUpdatesRequest
import maryk.datastore.rocksdb.processors.processInitialChangesUpdate
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.rocksdb.processors.processScanChangesRequest
import maryk.datastore.rocksdb.processors.processScanRequest
import maryk.datastore.rocksdb.processors.processScanUpdateHistoryRequest
import maryk.datastore.rocksdb.processors.processScanUpdatesRequest
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfPresent
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.Cache
import maryk.datastore.shared.RequestExecutionKind
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.encryption.FieldEncryptionProvider
import maryk.datastore.shared.encryption.ContextualFieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionContext
import maryk.datastore.shared.encryption.FieldEncryptionEnvelope
import maryk.datastore.shared.encryption.SensitiveIndexTokenProvider
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.datastore.shared.migration.legacyIncrementingMapProofKey
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.MigrationRuntimeDetails
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.mutationKeys
import maryk.datastore.shared.readCommittedTransactionReceiptVersion
import maryk.datastore.shared.retainedRestoreDeletionKey
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requestExecutionKind
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.TRANSACTION_RECEIPT_STORE_ID_KEY
import maryk.datastore.shared.transactionReceiptOriginKey
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.updates.Update
import maryk.file.File
import maryk.rocksdb.ColumnFamilyDescriptor
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.DBOptions
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.Statistics
import maryk.rocksdb.TickerType
import maryk.rocksdb.MemoryUsageType
import maryk.rocksdb.approximateMemoryUsage
import maryk.rocksdb.getSortedWalFiles
import maryk.rocksdb.StatsLevel
import maryk.rocksdb.setWriteBufferManager
import maryk.rocksdb.OptimisticTransactionDB
import maryk.rocksdb.Options
import maryk.rocksdb.WriteBatch
import maryk.rocksdb.WriteOptions
import maryk.rocksdb.defaultColumnFamily
import maryk.rocksdb.listColumnFamilies
import maryk.rocksdb.openOptimisticTransactionDB
import maryk.rocksdb.readConfiguration
import maryk.rocksdb.rocksDBVersion
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.recyclableByteArray
import kotlin.time.TimeSource

class RocksDBDataStore private constructor(
    override val keepAllVersions: Boolean = true,
    override val keepUpdateHistoryIndex: Boolean = false,
    relativePath: String,
    dataModelsById: Map<UInt, IsRootDataModel>,
    rocksDBOptions: DBOptions? = null,
    private val onlyCheckModelVersion: Boolean = false,
    val migrationConfiguration: MigrationConfiguration<RocksDBDataStore> = MigrationConfiguration(),
    val versionUpdateHandler: VersionUpdateHandler<RocksDBDataStore>? = null,
    val fieldEncryptionProvider: FieldEncryptionProvider? = null,
    maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
    private val tuning: RocksDBTuning = RocksDBTuning(),
    tableConfiguration: RocksDBTableConfiguration = RocksDBTableConfiguration(),
    val writeDurability: RocksDBWriteDurability,
) : AbstractDataStore(
    dataModelsById = dataModelsById,
    coroutineContext = Dispatchers.IO,
    maxConcurrentReads = maxConcurrentReads,
    readWorkerCoroutineContext = Dispatchers.IO.limitedParallelism(maxConcurrentReads),
), MigrationAdmin, SnapshotVersionProvider, ReplicationTombstoneCompactor, HistoryBackupAllocationSource, HistoryBackupCoverage, SecondaryIndexMaintenance, UpdateHistoryIndexMaintenance, RestoreTargetCreationVerifier, ReceiptStorageStatisticsSource {
    private val columnFamilyHandlesByDataModelIndex = mutableMapOf<UInt, TableColumnFamilies>()
    internal val transactionMetadataHandle get() = retainedColumnFamilyHandles.first()
    private var retainedColumnFamilyHandles: List<ColumnFamilyHandle> = emptyList()
    internal var columnFamilyHandles: List<ColumnFamilyHandle> = emptyList()
        private set
    private val prefixSizesByColumnFamilyHandlesIndex = mutableMapOf<Int, Int>()
    private val uniqueIndicesByDataModelIndex = atomic(mapOf<UInt, List<ByteArray>>())
    private val resourcesClosed = atomic(false)
    private val synchronousNativeAccess = SynchronizedObject()
    private val physicalBackupMutex = Mutex()
    // 0 = idle, 1 = a backup or snapshot reservation owns the DB, -1 = closing/closed.
    private val physicalBackupState = atomic(0)
    private val sensitiveReferencesByModelId: Map<UInt, SensitiveModelReferences> =
        dataModelsById.mapValues { (modelId, model) ->
            collectSensitiveReferences(modelId, model)
        }
    private val sensitiveReferencePrefixesByModelId: Map<UInt, List<ByteArray>> =
        sensitiveReferencesByModelId.mapValues { it.value.sensitiveReferences }
    private val sensitiveUniqueReferencesByModelId: Map<UInt, List<ByteArray>> =
        sensitiveReferencesByModelId.mapValues { it.value.sensitiveUniqueReferences }
    private val declaredUniqueReferencesByModelId: Map<UInt, List<ByteArray>> =
        dataModelsById.mapValues { (_, model) -> collectUniqueReferences(model) }

    override val streamsScanBatches: Boolean get() = true
    override val independentReadSnapshotsReady: Boolean
        get() = storeInitializationReady.isCompleted && indexKeyFormatReady.value && !anyPendingMigration { it.isNotEmpty() }

    override val supportsFuzzyQualifierFiltering: Boolean = true
    override val hasAuthoritativeLiveNotices: Boolean get() = true
    override val supportsSubReferenceFiltering: Boolean = true

    // Guarded by the mutation barrier. Only this open can spend the range. On restart
    // initializeDurableClockWatermark skips the whole reservation, including unused ticks.
    private var snapshotCeiling = 0uL
    private var snapshotSequence = -1L

    override suspend fun captureSnapshotVersion(): ULong = withOpenNativeResources {
        reserveSnapshotVersion { current ->
            val boundary = if (current == ULong.MAX_VALUE) current else current + 1uL
            val sequence = db.getLatestSequenceNumber()
            // Even a write inside the reserved range must be covered by a new WAL sync.
            // Compare against the sequence expected for our one Put, not a later sample
            // that could accidentally include an unrelated unsynced write.
            if (boundary > snapshotCeiling || sequence != snapshotSequence) {
                val ceiling = snapshotReservationEnd(boundary)
                withContext(Dispatchers.IO) {
                    WriteOptions().setSync(true).use { options ->
                        db.put(transactionMetadataHandle, options, SnapshotVersionWatermarkKey, HLC.toStorageBytes(HLC(ceiling)))
                    }
                }
                snapshotCeiling = ceiling
                snapshotSequence = sequence + 1L
            }
            boundary
        }
    }

    private val storePath = prepareRocksOpenPath(relativePath, rocksDBOptions?.createIfMissing() ?: true)
    private val defaultMigrationLease = RocksDBLocalMigrationLease(storePath)
    private var storeMeta: StoreMeta = readStoreMetaFile(storePath).also { meta ->
        val storedIdsByName = meta.models.entries.associate { (id, model) -> model.name to id }
        for ((id, model) in dataModelsById) {
            val existing = meta.models[id]
            if (existing == null) {
                val existingId = storedIdsByName[model.Meta.name] ?: continue
                throw StorageException("Model ${model.Meta.name} is stored with id $existingId but configured with id $id")
            } else if (existing.name != model.Meta.name) {
                throw StorageException("Model id $id is stored as ${existing.name} but configured as ${model.Meta.name}")
            }
        }
        if (meta.indexKeyFormatVersion > CURRENT_INDEX_KEY_FORMAT_VERSION) {
            throw StorageException(
                "Unsupported RocksDB index key format version ${meta.indexKeyFormatVersion}; " +
                    "this Maryk version supports up to $CURRENT_INDEX_KEY_FORMAT_VERSION"
            )
        }
    }
    private val modelMetas: MutableMap<UInt, ModelMeta> = storeMeta.models.toMutableMap()
    private val storeInitializationComplete = atomic(false)
    private var hasRequiredModelMigration = false
    private val indexKeyFormatReady = atomic(
        storeMeta.indexKeyFormatVersion == CURRENT_INDEX_KEY_FORMAT_VERSION
    )
    private val indexKeyFormatMigrationMutex = Mutex()
    private val storeMetaMutex = Mutex()

    private val blockCache = RocksDBBlockCache(tuning, tableConfiguration, rocksDBOptions == null)
    private val ownStatistics = if (rocksDBOptions == null && tuning.enableStatistics) Statistics().apply {
        setStatsLevel(StatsLevel.EXCEPT_DETAILED_TIMERS)
    } else null
    private val managesMemtableBudget = rocksDBOptions == null

    // Only create Options if no Options were passed. Will take ownership and close it if this object is closed
    private val ownRocksDBOptions: DBOptions? =
        if (rocksDBOptions == null) {
            DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true).apply {
                setWriteBufferManager(blockCache.writeBufferManager)
                ownStatistics?.let { setStatistics(it) }
            }
        } else null

    internal val db: OptimisticTransactionDB
    override var transactionReceiptStoreId: String? = null
        private set

    internal val defaultWriteOptions = WriteOptions().setSync(writeDurability == RocksDBWriteDurability.SyncWal)
    internal val defaultReadOptions = ReadOptions().apply {
        setPrefixSameAsStart(true)
    }
    internal val sequentialReadOptions = ReadOptions().setTotalOrderSeek(true)
    internal val maintenanceReadOptions = ReadOptions().setTotalOrderSeek(true).setFillCache(false)

    internal val readAccessor = DBAccessor(this)

    internal fun createReadContext() = RocksDBReadContext.create(db)

    private val scheduledVersionUpdateHandlers = linkedMapOf<UInt, suspend () -> Unit>()
    private val storedDefinitionsContext = StoredModelDefinitionsContext()
    private val updateHistoryReadyModelIds = atomic(setOf<UInt>())
    internal val pendingMigrationModelIds = atomic(setOf<UInt>())
    internal val dependencyWaitingMigrationModelIds = atomic(setOf<UInt>())
    internal val pendingMigrationReasons = atomic(mapOf<UInt, String>())
    internal val pausedMigrationModelIds = atomic(setOf<UInt>())
    internal val canceledMigrationReasons = atomic(mapOf<UInt, String>())
    internal val pendingMigrationWaiters = atomic(mapOf<UInt, CompletableDeferred<Unit>>())
    internal val migrationRuntimeDetailsByModelId = atomic(mapOf<UInt, MigrationRuntimeDetails>())
    internal val migrationMetricsByModelId = atomic(mapOf<UInt, MigrationMetrics>())
    internal var migrationAuditLogStore: MigrationAuditLogStore? = null
    private val storeInitializationReady = CompletableDeferred<Unit>()

    init {
        val descriptors: MutableList<ColumnFamilyDescriptor> = mutableListOf()
        val handles = mutableListOf<ColumnFamilyHandle>()
        this.db = try {
            descriptors.add(ColumnFamilyDescriptor(defaultColumnFamily, blockCache.createColumnFamilyOptions(metadata = true)))
            for ((index, db) in dataModelsById) {
                createColumnFamilyHandles(descriptors, index, db)
            }
            addRetainedColumnFamilyDescriptors(descriptors)
            openOptimisticTransactionDB(rocksDBOptions ?: ownRocksDBOptions!!, storePath, descriptors, handles)
        } catch (throwable: Throwable) {
            handles.forEach { it.close() }
            defaultWriteOptions.close()
            defaultReadOptions.close()
            sequentialReadOptions.close()
            maintenanceReadOptions.close()
            ownRocksDBOptions?.close()
            blockCache.close()
            ownStatistics?.close()
            throw throwable
        }

        try {
            var handleIndex = 1
            if (keepAllVersions) {
                for ((index, db) in dataModelsById) {
                    prefixSizesByColumnFamilyHandlesIndex[handles[handleIndex+2].getID()] = db.Meta.keyByteSize
                    val historicTableOffset = 6 + if (keepUpdateHistoryIndex) 1 else 0
                    prefixSizesByColumnFamilyHandlesIndex[handles[handleIndex + historicTableOffset].getID()] = db.Meta.keyByteSize
                    columnFamilyHandlesByDataModelIndex[index] = HistoricTableColumnFamilies(
                        modelId = index,
                        keyByteSize = db.Meta.keyByteSize,
                        model = handles[handleIndex++],
                        keys = handles[handleIndex++],
                        table = handles[handleIndex++],
                        index = handles[handleIndex++],
                        unique = handles[handleIndex++],
                        replicationTombstones = handles[handleIndex++],
                        updateHistory = if (keepUpdateHistoryIndex) handles[handleIndex++] else null,
                        historic = BasicTableColumnFamilies(
                            table = handles[handleIndex++],
                            index = handles[handleIndex++],
                            unique = handles[handleIndex++]
                        )
                    )
                }
            } else {
                for ((index, db) in dataModelsById) {
                    prefixSizesByColumnFamilyHandlesIndex[handles[handleIndex+2].getID()] = db.Meta.keyByteSize
                    columnFamilyHandlesByDataModelIndex[index] = TableColumnFamilies(
                        modelId = index,
                        keyByteSize = db.Meta.keyByteSize,
                        model = handles[handleIndex++],
                        keys = handles[handleIndex++],
                        table = handles[handleIndex++],
                        index = handles[handleIndex++],
                        unique = handles[handleIndex++],
                        replicationTombstones = handles[handleIndex++],
                        updateHistory = if (keepUpdateHistoryIndex) handles[handleIndex++] else null
                    )
                }
            }
            retainedColumnFamilyHandles = listOf(handles.first()) + handles.drop(handleIndex)
            columnFamilyHandles = handles.toList()
            decodeStorageFormat(db.get(handles.first(), StorageFormatMetadataKey), db.get(handles.first(), StorageFormatUpgradeStateKey))
            validateStoredModelsBeforeMigration()
        } catch (e: Throwable) {
            releaseNativeResources()
            throw e
        }
    }

    private suspend fun initAsync() {
        if (keepAllVersions) {
            for ((id, families) in columnFamilyHandlesByDataModelIndex) {
                if (db.keyExists(families.model, modelHistoryGapKey)) {
                    throw StorageException("Model ${dataModelsById.getValue(id).Meta.name} has writes without retained history and requires a new history baseline")
                }
            }
        }
        if (sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() } && fieldEncryptionProvider == null) {
            throw RequestException(
                "Sensitive properties configured but no fieldEncryptionProvider set on RocksDBDataStore.open"
            )
        }
        if (sensitiveUniqueReferencesByModelId.values.any { it.isNotEmpty() } && fieldEncryptionProvider !is SensitiveIndexTokenProvider) {
            throw RequestException(
                "Sensitive unique properties configured but fieldEncryptionProvider does not implement SensitiveIndexTokenProvider"
            )
        }

        val startupStarted = TimeSource.Monotonic.markNow()
        if (!keepUpdateHistoryIndex) invalidateUpdateHistoryCoverage()
        val effectiveMigrationLease = migrationConfiguration.migrationLease ?: defaultMigrationLease
        val migrationStateStore = RocksDBMigrationStateStore(
            db,
            columnFamilyHandlesByDataModelIndex.mapValues { (_, tableColumnFamilies) -> tableColumnFamilies.model },
            dataModelsById,
        )
        for ((index, dataModel) in dataModelsById) {
            val families = getColumnFamilies(index)
            db.get(families.model, modelIndexTransitionKey)?.let { requireMigrationTargetIdentity(it, dataModel) }
            if (db.keyExists(families.model, modelInitializationSchemaKey)) {
                validatePendingInitialization(families, dataModel)
            }
            val (state, identity) = migrationStateStore.readProgress(index) ?: continue
            val storedModel = readStoredModelDefinition(db, families.model, storedDefinitionsContext)
            if (validatePendingModelMigration(state, storedModel, dataModel, identity)) {
                migrationStateStore.clear(index)
            }
        }
        if (migrationConfiguration.persistMigrationAuditEvents) {
            migrationAuditLogStore = RocksDBMigrationAuditLogStore(
                rocksDB = db,
                modelColumnFamiliesById = columnFamilyHandlesByDataModelIndex.mapValues { (_, tableColumnFamilies) -> tableColumnFamilies.model },
                maxEntries = migrationConfiguration.migrationAuditLogMaxEntries
            )
        }

        upgradeRocksStorageFormat(
            storePath = storePath,
            storeMeta = storeMeta,
            hasRequiredModelMigration = hasRequiredModelMigration,
            preparePublication = { rebuildLegacyIndexes ->
                if (rebuildLegacyIndexes) {
                    migrateStoredIndexKeyFormat()
                    indexKeyFormatReady.value = true
                }
                initializeDurableClockWatermark(persistReceiptRepair = false)
                if (keepUpdateHistoryIndex) {
                    for ((index, _) in dataModelsById) {
                        ensureOpeningHistoryReady(index, getColumnFamilies(index))
                    }
                }
            },
        )
        if (keepAllVersions) {
            val rebuilt = mutableListOf<ColumnFamilyHandle>()
            val retired = mutableListOf<ColumnFamilyHandle>()
            for ((id, dataModel) in dataModelsById) {
                val legacyName = HistoricUnique.getName(id)
                val legacy = retainedColumnFamilyHandles.firstOrNull { it.getName().contentEquals(legacyName) } ?: continue
                val families = getColumnFamilies(id) as HistoricTableColumnFamilies
                if (!db.keyExists(families.model, FramedHistoricUniqueReadyKey)) {
                    if (hasRequiredModelMigration) {
                        throw MigrationException("Open with compatible source models to rebuild historical unique indexes before changing schemas")
                    }
                    rebuildHistoricUniqueIndex(dataModel, families)
                    rebuilt += families.model
                }
                retired += legacy
            }
            if (rebuilt.isNotEmpty()) {
                // Before this point an older runtime can reopen and write. Any unpublished
                // scratch rows are rebuilt on the next attempt, including after a crash.
                writeStoreMetaFile(storePath, storeMeta)
                WriteBatch().use { batch ->
                    rebuilt.forEach { batch.put(it, FramedHistoricUniqueReadyKey, byteArrayOf(1)) }
                    WriteOptions().setSync(true).use { db.write(it, batch) }
                }
            }
            for (legacy in retired) {
                db.dropColumnFamily(legacy)
                retainedColumnFamilyHandles = retainedColumnFamilyHandles - legacy
                columnFamilyHandles = columnFamilyHandles - legacy
                legacy.close()
            }
        }
        initializeDurableClockWatermark()
        if (!onlyCheckModelVersion) {
            val identityKey = TRANSACTION_RECEIPT_STORE_ID_KEY.encodeToByteArray()
            val identity = db.get(transactionMetadataHandle, defaultReadOptions, identityKey)
                ?: Uuid.random().toByteArray().also { bytes ->
                    WriteOptions().setSync(true).use { db.put(transactionMetadataHandle, it, identityKey, bytes) }
                }
            transactionReceiptStoreId = Uuid.fromByteArray(identity).toString()
        }
        for (families in columnFamilyHandlesByDataModelIndex.values) backfillRetainedRestoreDeletions(families)
        // Compatible schemas can convert legacy index bytes before dependency version hooks
        // use the normal request API. Incompatible schemas must still backfill first.
        if (!indexKeyFormatReady.value && !hasRequiredModelMigration) {
            validateStoredIndexKeyFormat()
            indexKeyFormatReady.value = true
        }
        reserveStartupSchemaTargets()
        startFlows()

        suspend fun processModelMigration(
            index: UInt,
            deferFinalization: suspend (suspend () -> Unit) -> Unit,
        ) {
            val dataModel = dataModelsById.getValue(index)
            columnFamilyHandlesByDataModelIndex[index]?.let { tableColumnFamilies ->
                val indexes = dataModel.Meta.indexes.orEmpty()
                val needsIndexRepair = !hasRebuiltSecondaryIndexes(tableColumnFamilies)
                fun indexesToBuild(added: List<IsIndexable>?) = if (needsIndexRepair) indexes else added.orEmpty()
                val repairCoverage = if (needsIndexRepair) secondaryIndexCoverage(tableColumnFamilies) else null
                fun coverageAfterBuild() = repairCoverage ?: if (!keepAllVersions) secondaryIndexCoverage(tableColumnFamilies) else null
                suspend fun fenceIndexRemoval(retired: List<IsIndexable>) {
                    if (retired.isEmpty()) return
                    val identity = migrationTargetIdentity(dataModel)
                    WriteOptions().setSync(true).use { options ->
                        db.put(tableColumnFamilies.model, options, modelIndexTransitionKey, identity)
                    }
                }
                when (
                    val migrationStatus = checkModelIfMigrationIsNeeded(
                        db,
                        modelMetas[index],
                        index,
                        tableColumnFamilies.model,
                        dataModel,
                        onlyCheckModelVersion,
                        storedDefinitionsContext
                    )
                ) {
                    UpToDate, MigrationStatus.AlreadyProcessed -> if (needsIndexRepair) {
                        fillIndex(indexes, tableColumnFamilies, replaceAll = true)
                        markSecondaryIndexesRebuilt(tableColumnFamilies)
                    }
                    NewModel -> {
                        deferFinalization {
                            initializeModelDefinition(index, tableColumnFamilies, dataModel, repairCoverage)
                        }
                    }
                    is OnlySafeAdds -> {
                        val stored = migrationStatus.storedDataModel as StoredRootDataModelDefinition
                        val retired = dataModel.retiredSecondaryIndexesFrom(stored)
                        fenceIndexRemoval(retired)
                        fillIndex(indexesToBuild(null), tableColumnFamilies, retired, replaceAll = needsIndexRepair)
                        deferFinalization {
                            versionUpdateHandler?.invoke(this, stored, dataModel)
                            storeDataModelDefinition(index, tableColumnFamilies.model, dataModel, repairCoverage)
                        }
                    }
                    is NewIndicesOnExistingProperties -> {
                        val stored = migrationStatus.storedDataModel as StoredRootDataModelDefinition
                        val retired = dataModel.retiredSecondaryIndexesFrom(stored)
                        fenceIndexRemoval(retired)
                        fillIndex(indexesToBuild(migrationStatus.indexesToIndex), tableColumnFamilies, retired, replaceAll = needsIndexRepair)
                        deferFinalization {
                            versionUpdateHandler?.invoke(this, stored, dataModel)
                            storeDataModelDefinition(index, tableColumnFamilies.model, dataModel, coverageAfterBuild())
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
                            checkModelIfMigrationIsNeeded(
                                rocksDB = db,
                                modelMeta = modelMetas[index],
                                modelId = index,
                                modelColumnFamily = tableColumnFamilies.model,
                                dataModel = dataModel,
                                onlyCheckVersion = onlyCheckModelVersion,
                                conversionContext = storedDefinitionsContext,
                            )
                        },
                        finalizeMigration = { storedModel ->
                            val rebuilt = indexesToBuild(migrationStatus.indexesToIndex)
                            fillIndex(rebuilt, tableColumnFamilies, dataModel.retiredSecondaryIndexesFrom(storedModel), replaceAll = needsIndexRepair)
                            versionUpdateHandler?.invoke(this, storedModel, dataModel)
                            ensureUpdateHistoryIndexReady(index, tableColumnFamilies)
                            writeStoreMeta()
                            storeDataModelDefinition(
                                index, tableColumnFamilies.model, dataModel,
                                if (rebuilt.isNotEmpty()) coverageAfterBuild() else repairCoverage,
                            )
                        },
                        deferStartupFinalization = deferFinalization,
                    )
                }
            }
        }

        val modelIdsByName = dataModelsById.entries.associate { (modelId, model) -> model.Meta.name to modelId }
        val dependencyIdsByModelId = dataModelsById.mapValues { (modelId, dataModel) ->
            val dependencies = mutableListOf<MarykPrimitive>()
            dataModel.getAllDependencies(dependencies)
            dependencies.mapNotNullTo(linkedSetOf()) { dependency ->
                modelIdsByName[dependency.Meta.name]?.takeIf { it != modelId }
            }
        }

        for (index in orderMigrationModelIds(dataModelsById)) {
            val pendingDependencies = dependencyIdsByModelId[index].orEmpty().filter { dependencyId ->
                anyPendingMigration { dependencyId in it }
            }
            if (pendingDependencies.isEmpty()) {
                // Publish dependency indexes, version-hook writes, and schema metadata before
                // dependent migration phases can read or copy their data.
                for (dependencyId in dependencyIdsByModelId[index].orEmpty()) {
                    scheduledVersionUpdateHandlers.remove(dependencyId)?.let { finalizer ->
                        finalizer()
                        writeStoreMeta()
                    }
                }
                processModelMigration(index) { finalizer ->
                    scheduledVersionUpdateHandlers[index] = finalizer
                }
                continue
            }

            dependencyWaitingMigrationModelIds.update { it + index }
            pendingMigrationReasons.update {
                it + (index to "Migration is waiting for dependencies ${pendingDependencies.joinToString()}")
            }
            ensurePendingMigrationWaiter(index)
            launch {
                try {
                    pendingDependencies.forEach { dependencyId -> awaitMigration(dependencyId) }
                    storeInitializationReady.await()
                    withContext(RocksDBMigrationRequestContext(this@RocksDBDataStore, index)) {
                        processModelMigration(index) { finalizer ->
                            finalizer()
                            writeStoreMeta()
                        }
                    }

                    if (index !in pendingMigrationModelIds.value) {
                        if (keepUpdateHistoryIndex) {
                            val columnFamilies = getColumnFamilies(index)
                            ensureOpeningHistoryReady(index, columnFamilies)
                        }
                        migrateStoredIndexKeyFormatIfReady(index)
                        pendingMigrationReasons.update { it - index }
                        dependencyWaitingMigrationModelIds.update { it - index }
                        completePendingMigration(index)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    val reason = "Migration dependency failed for ${dataModelsById.getValue(index).Meta.name}: ${error.message ?: "unknown error"}"
                    pendingMigrationModelIds.update { it + index }
                    pendingMigrationReasons.update { it + (index to reason) }
                    failPendingMigration(index, reason)
                } finally {
                    dependencyWaitingMigrationModelIds.update { it - index }
                }
            }
        }

        if (keepUpdateHistoryIndex) {
            for ((index, _) in dataModelsById) {
                if (!anyPendingMigration { index in it }) {
                    ensureOpeningHistoryReady(index, getColumnFamilies(index))
                }
            }
        }


        storeInitializationComplete.value = true
        migrateStoredIndexKeyFormatIfReady()

        scheduledVersionUpdateHandlers.values.forEach {
            it()
            writeStoreMeta()
        }
        storeInitializationReady.complete(Unit)
    }

    private suspend fun writeStoreMeta(indexKeyFormatVersion: Int? = null) {
        storeMetaMutex.withLock {
            dataModelsById.forEach { (modelId, dataModel) ->
                if (modelId !in modelMetas) {
                    modelMetas[modelId] = ModelMeta(dataModel.Meta.name, dataModel.Meta.keyByteSize)
                }
            }
            storeMeta = StoreMeta(
                models = modelMetas.toMap(),
                indexKeyFormatVersion = indexKeyFormatVersion ?: storeMeta.indexKeyFormatVersion,
            )
            writeStoreMetaFile(storePath, storeMeta)
        }
    }

    /** A startup callback can write to another configured model before its finalizer runs. */
    private suspend fun reserveStartupSchemaTargets() {
        val hasVersionHandler = versionUpdateHandler != null
        if (!hasVersionHandler && migrationConfiguration.migrationExpandHandler == null &&
            migrationConfiguration.migrationHandler == null && migrationConfiguration.migrationVerifyHandler == null &&
            migrationConfiguration.migrationContractHandler == null
        ) return

        var reservedNewModel = false
        WriteBatch().use { batch ->
            for ((id, model) in dataModelsById) {
                val families = getColumnFamilies(id)
                when (checkModelIfMigrationIsNeeded(
                    db, modelMetas[id], id, families.model, model, onlyCheckModelVersion, storedDefinitionsContext,
                )) {
                    NewModel -> if (!validatePendingInitialization(families, model)) {
                        batch.put(families.model, modelInitializationSchemaKey, migrationTargetIdentity(model))
                        batch.put(families.model, modelInitializationNameKey, model.Meta.name.encodeToByteArray())
                        if (!hasVersionHandler) {
                            batch.put(families.model, modelInitializationWithoutHandlerKey, byteArrayOf(1))
                        }
                        reservedNewModel = true
                    }
                    is OnlySafeAdds, is NewIndicesOnExistingProperties -> {
                        batch.put(families.model, modelIndexTransitionKey, migrationTargetIdentity(model))
                    }
                    else -> Unit
                }
            }
            if (batch.count() > 0) WriteOptions().setSync(true).use { db.write(it, batch) }
        }
        if (reservedNewModel && storeMeta.models.isEmpty()) writeStoreMeta()
    }

    private suspend fun validatePendingInitialization(
        families: TableColumnFamilies,
        dataModel: IsRootDataModel,
    ): Boolean {
        val pending = db.get(families.model, modelInitializationSchemaKey)
        if (pending != null) {
            if (!pending.contentEquals(migrationTargetIdentity(dataModel))) {
                throw MigrationException("Pending initialization schema changed for ${dataModel.Meta.name}")
            }
            if (versionUpdateHandler == null && !db.keyExists(families.model, modelInitializationWithoutHandlerKey)) {
                throw MigrationException("Resume initialization of ${dataModel.Meta.name} with its original version update handler")
            }
            return true
        }

        val recordFamilies = listOfNotNull(families.keys, families.table, retainedPrimaryTable(families), families.replicationTombstones)
        val hasRetainedData = recordFamilies.any { family ->
            DBIterator(db.newIterator(family, maintenanceReadOptions)).use { iterator ->
                iterator.seekToFirst()
                iterator.isValid()
            }
        }
        if (hasRetainedData) {
            throw MigrationException(
                "Model ${dataModel.Meta.name} has retained data without a published schema or initialization identity. Recover its writing schema before opening.",
            )
        }
        return false
    }

    private suspend fun initializeModelDefinition(
        id: UInt,
        families: TableColumnFamilies,
        dataModel: IsRootDataModel,
        secondaryIndexCoverage: ByteArray?,
    ) {
        val reserved = validatePendingInitialization(families, dataModel)
        versionUpdateHandler?.let { handler ->
            check(reserved) { "Startup schema target was not reserved for ${dataModel.Meta.name}" }
            handler(this, null, dataModel)
        }
        storeDataModelDefinition(id, families.model, dataModel, secondaryIndexCoverage)
    }

    private suspend fun storeDataModelDefinition(
        modelId: UInt,
        modelColumnFamily: ColumnFamilyHandle,
        dataModel: IsRootDataModel,
        secondaryIndexCoverage: ByteArray?,
    ) {
        storeMetaMutex.withLock {
            storeModelDefinition(db, modelMetas, modelId, modelColumnFamily, dataModel, secondaryIndexCoverage)
        }
    }

    private suspend fun validateStoredIndexKeyFormat() {
        val hasIndexOrUniqueData = !isIndexAndUniqueStorageEmpty()
        val storedFormat = storeMetaMutex.withLock { storeMeta.indexKeyFormatVersion }
        if (storedFormat == CURRENT_INDEX_KEY_FORMAT_VERSION) {
            return
        }

        if (!hasIndexOrUniqueData) {
            writeStoreMeta(CURRENT_INDEX_KEY_FORMAT_VERSION)
            return
        }

        migrateStoredIndexKeyFormat()
    }

    internal suspend fun migrateStoredIndexKeyFormatIfReady(completingModelId: UInt? = null) {
        indexKeyFormatMigrationMutex.withLock {
            if (completingModelId != null && !storeInitializationComplete.value) {
                pendingMigrationModelIds.update { it - completingModelId }
                return@withLock
            }
            if (indexKeyFormatReady.value) {
                if (completingModelId != null) {
                    pendingMigrationModelIds.update { it - completingModelId }
                }
                return@withLock
            }
            if (!storeInitializationComplete.value) return@withLock

            if (anyPendingMigration { models -> models.any { it != completingModelId } }) {
                if (completingModelId != null) {
                    pendingMigrationModelIds.update { it - completingModelId }
                }
                return@withLock
            }

            validateStoredIndexKeyFormat()
            indexKeyFormatReady.value = true
            if (completingModelId != null) {
                pendingMigrationModelIds.update { it - completingModelId }
            }
        }
    }

    private fun validateStoredModelsBeforeMigration() {
        val modelFamilies = columnFamilyHandles.mapNotNull { handle ->
            val name = handle.getName()
            if (name.firstOrNull() != TableType.Model.byte) return@mapNotNull null
            val id = TableType.Model.readModelId(name)
            id to handle
        }.toMap()
        // Reference protobuf metadata names its target without repeating its schema.
        // Load every persisted source root before asking a reference for its width.
        val sourceModels = loadStoredModelDefinitions(modelFamilies.keys) { id ->
            readStoredModelDefinition(db, modelFamilies.getValue(id), storedDefinitionsContext)
        }
        validateRetainedModelNames(modelFamilies, sourceModels)
        for (index in orderMigrationModelIds(dataModelsById)) {
            val dataModel = dataModelsById.getValue(index)
            val columnFamilies = columnFamilyHandlesByDataModelIndex[index] ?: continue
            val migrationStatus = checkModelIfMigrationIsNeeded(
                rocksDB = db,
                modelMeta = modelMetas[index],
                modelId = index,
                modelColumnFamily = columnFamilies.model,
                dataModel = dataModel,
                onlyCheckVersion = onlyCheckModelVersion,
                conversionContext = storedDefinitionsContext,
            )
            if (migrationStatus is NeedsMigration) hasRequiredModelMigration = true
            if (
                migrationStatus is NeedsMigration &&
                migrationConfiguration.migrationExpandHandler == null &&
                migrationConfiguration.migrationHandler == null &&
                migrationConfiguration.migrationVerifyHandler == null &&
                migrationConfiguration.migrationContractHandler == null
            ) {
                throw MigrationException("Migration needed: No migration handler present. \n$migrationStatus")
            }
        }
    }

    private fun validateRetainedModelNames(
        modelFamilies: Map<UInt, ColumnFamilyHandle>,
        sourceModels: Map<UInt, IsRootDataModel>,
    ) {
        val namesById = modelMetas.mapValuesTo(mutableMapOf()) { (_, model) -> model.name }
        val idsByName = namesById.entries.associateTo(mutableMapOf()) { (id, name) -> name to id }
        for ((id, model) in sourceModels) {
            val name = model.Meta.name
            if (!name.isPersistableModelName() || modelMetas[id]?.keySize?.let { it != model.Meta.keyByteSize } == true) {
                throw StorageException("Invalid stored model name or key size for ID $id")
            }
            val storedName = namesById.put(id, name)
            val storedId = idsByName.put(name, id)
            if (storedName != null && storedName != name) {
                throw StorageException("Model id $id is stored as $name in RocksDB but as $storedName in the meta file")
            }
            if (storedId != null && storedId != id) {
                throw StorageException("Model $name is stored with ids $storedId and $id")
            }
        }

        val configuredIdsByName = dataModelsById.entries.associate { (id, model) -> model.Meta.name to id }
        for ((id, handle) in modelFamilies) {
            if (id in sourceModels || !db.keyExists(handle, modelInitializationSchemaKey)) continue
            val name = db.get(handle, modelInitializationNameKey)?.decodeToString(throwOnInvalidSequence = true) ?: namesById[id]
            if (name == null) {
                // Earlier builds retained a schema digest but no recoverable name.
                if (dataModelsById.keys.any { it != id && it !in namesById }) {
                    throw MigrationException("Resume the unfinished initialization of model id $id before registering another new model")
                }
                continue
            }
            if (!name.isPersistableModelName()) throw MigrationException("Invalid pending model name for ID $id")
            val configuredId = configuredIdsByName[name]
            val storedId = idsByName.put(name, id)
            val previousName = namesById.put(id, name)
            val configuredName = dataModelsById[id]?.Meta?.name
            if ((storedId != null && storedId != id) || (configuredId != null && configuredId != id) ||
                (previousName != null && previousName != name) || (configuredName != null && configuredName != name)) {
                throw MigrationException("Pending initialization for $name must resume under its original model id $id")
            }
        }

        for ((id, model) in dataModelsById) {
            val name = model.Meta.name
            val storedId = idsByName[name]
            if (storedId != null && storedId != id) {
                throw StorageException("Model $name is stored with id $storedId but configured with id $id")
            }
        }
    }

    private suspend fun migrateStoredIndexKeyFormat() {
        Transaction(this).use { transaction ->
            for ((_, columnFamilies) in columnFamilyHandlesByDataModelIndex) {
                verifyPrimaryCreationMetadata(transaction, columnFamilies, maintenanceReadOptions)
                clearColumnFamily(transaction, columnFamilies.index)
                clearColumnFamily(transaction, columnFamilies.unique)
                if (columnFamilies is HistoricTableColumnFamilies) {
                    clearColumnFamily(transaction, columnFamilies.historic.index)
                }
            }
            transaction.commit()
        }

        for ((modelId, dataModel) in dataModelsById) {
            val columnFamilies = getColumnFamilies(modelId)
            val indexes = dataModel.Meta.indexes.orEmpty()
            if (indexes.isNotEmpty()) {
                walkDataRecordsAndFillIndex(this, columnFamilies, indexes)
            }
            rebuildCurrentUniqueIndex(modelId, dataModel, columnFamilies)
        }

        uniqueIndicesByDataModelIndex.value = emptyMap()
        writeStoreMeta(CURRENT_INDEX_KEY_FORMAT_VERSION)
    }

    private fun rebuildCurrentUniqueIndex(
        modelId: UInt,
        dataModel: IsRootDataModel,
        columnFamilies: TableColumnFamilies
    ) {
        val uniqueReferences = declaredUniqueReferencesByModelId[modelId].orEmpty()
        if (uniqueReferences.isEmpty()) return

        Transaction(this).use { transaction ->
            val storeGetter = StoreValuesGetter(
                null,
                this,
                columnFamilies,
                maintenanceReadOptions,
                captureVersion = true,
                decryptValue = { key, reference, value, offset, length ->
                    decryptValueIfNeeded(columnFamilies.modelId, key, reference, value, offset, length)
                }
            )

            transaction.getIterator(maintenanceReadOptions, columnFamilies.keys).use { iterator ->
                iterator.seekToFirst()
                while (iterator.isValid()) {
                    val keyBytes = iterator.key()
                    if (iterator.value().readVersionBytesIfExact() == null) {
                        iterator.next()
                        continue
                    }
                    if (isSoftDeleted(transaction, columnFamilies, maintenanceReadOptions, null, keyBytes)) {
                        iterator.next()
                        continue
                    }

                    storeGetter.moveToKey(keyBytes)
                    val key = Key<IsRootDataModel>(keyBytes)
                    for (reference in uniqueReferences) {
                        writeCurrentUniqueValue(
                            modelId = modelId,
                            dataModel = dataModel,
                            transaction = transaction,
                            columnFamilies = columnFamilies,
                            storeGetter = storeGetter,
                            key = key,
                            reference = reference
                        )
                    }
                    iterator.next()
                }
            }
            transaction.commit()
        }
    }

    private fun writeCurrentUniqueValue(
        modelId: UInt,
        dataModel: IsRootDataModel,
        transaction: Transaction,
        columnFamilies: TableColumnFamilies,
        storeGetter: StoreValuesGetter,
        key: Key<*>,
        reference: ByteArray
    ) {
        try {
            var index = 0
            @Suppress("UNCHECKED_CAST")
            val propertyReference = dataModel.getPropertyReferenceByStorageBytes(
                reference.size,
                { reference[index++] },
                null
            ) as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>

            storeGetter.lastVersion = null
            val value = storeGetter[propertyReference] ?: return
            val storableDefinition = Value.castDefinition(propertyReference.comparablePropertyDefinition)
            @Suppress("UNCHECKED_CAST")
            val valueBytes = (storableDefinition as IsStorageBytesEncodable<Any>).toStorageBytes(
                value,
                TypeIndicator.NoTypeIndicator.byte
            )
            val uniqueReferenceWithValue = reference + mapUniqueValueBytes(modelId, reference, valueBytes)
            val versionBytes = storeGetter.lastVersion?.toByteArray() ?: return

            createUniqueIndexIfNotExists(modelId, columnFamilies.unique, reference)
            setUniqueIndexValue(columnFamilies, transaction, uniqueReferenceWithValue, reference.size, versionBytes, key,
                retainOwnershipHistory = false)
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (!error.isSkippableDataError()) {
                throw error
            }
        }
    }

    private fun clearColumnFamily(
        transaction: Transaction,
        columnFamily: ColumnFamilyHandle
    ) {
        do {
            val keysToDelete = ArrayList<ByteArray>(INDEX_FORMAT_MIGRATION_DELETE_BATCH_SIZE)
            transaction.getIterator(maintenanceReadOptions, columnFamily).use { iterator ->
                iterator.seekToFirst()
                while (iterator.isValid() && keysToDelete.size < INDEX_FORMAT_MIGRATION_DELETE_BATCH_SIZE) {
                    keysToDelete += iterator.key()
                    iterator.next()
                }
            }

            keysToDelete.forEach { transaction.delete(columnFamily, it) }
        } while (keysToDelete.size == INDEX_FORMAT_MIGRATION_DELETE_BATCH_SIZE)
    }

    private fun isIndexAndUniqueStorageEmpty(): Boolean {
        for ((_, columnFamilies) in columnFamilyHandlesByDataModelIndex) {
            if (!isColumnFamilyEmpty(columnFamilies.index)) return false
            if (!isColumnFamilyEmpty(columnFamilies.unique)) return false
            if (columnFamilies is HistoricTableColumnFamilies) {
                if (!isColumnFamilyEmpty(columnFamilies.historic.index)) return false
                if (!isColumnFamilyEmpty(columnFamilies.historic.unique)) return false
            }
        }
        return true
    }

    private fun isColumnFamilyEmpty(columnFamily: ColumnFamilyHandle): Boolean =
        DBIterator(db.newIterator(columnFamily, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            !iterator.isValid()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startFlows() {
        super.startFlows()

        this.launch {
            var clock = HLC()
            storeActorHasStarted.complete(Unit)
            try {
                processStoreActions(
                    createReadContext = ::createReadContext,
                    closeReadContext = RocksDBReadContext::close,
                    verifyStateBackupPrimaryData = { context ->
                        val coroutineContext = currentCoroutineContext()
                        val snapshot = requireNotNull(context)
                        snapshot.withAccessor(this@RocksDBDataStore) { accessor ->
                            for (modelId in dataModelsById.keys) {
                                verifyPrimaryCreationMetadata(
                                    accessor, getColumnFamilies(modelId), snapshot.sequentialReadOptions,
                                    coroutineContext::ensureActive, useRetainedHistory = false,
                                )
                            }
                        }
                    },
                    readStateAllocations = { model, key, context ->
                        val collector = StateBackupAllocationCollector(model)
                        val families = getColumnFamilies(model)
                        val prefix = incrementingMapWatermarkPrefix(families.modelId, key.bytes)
                        requireNotNull(context).withAccessor(this@RocksDBDataStore) { accessor ->
                            accessor.getIterator(context.sequentialReadOptions, families.model).use { iterator ->
                                iterator.seek(prefix)
                                while (iterator.isValid()) {
                                    val metadataKey = iterator.key()
                                    if (!metadataKey.matchesRangePart(0, prefix)) break
                                    collector.add(metadataKey.copyOfRange(prefix.size, metadataKey.size), iterator.value())
                                    iterator.next()
                                }
                            }
                        }
                        collector.snapshot()
                    },
                    createFlowSnapshotBoundary = {
                        this@RocksDBDataStore.createFlowSnapshotBoundary()
                    },
                ) { storeAction, readContext ->
                    fun requestCache() = Cache.forRequest(storeAction.request)
                    var watermark: MutationClockWatermark? = null
                    try {
                        if (storeAction.request.requestExecutionKind == RequestExecutionKind.Mutation) {
                            val sourceVersion = (storeAction.request as? UpdateResponse<*>)?.update?.version
                            val next = nextMutationClock(clock, sourceVersion)
                            if (sourceVersion == null) requireSafeUpdateVersion(next.timestamp)
                            clock = next
                            val modelId = getDataModelId(storeAction.request.dataModel)
                            val version = clock.timestamp
                            val canShareCommit = when (val request = storeAction.request) {
                                is AddRequest<*> -> request.objects.isNotEmpty()
                                is ChangeRequest<*> -> request.objects.isNotEmpty()
                                is DeleteRequest<*> -> !request.hardDelete && request.keys.isNotEmpty()
                                else -> false
                            }
                            if (canShareCommit) {
                                watermark = MutationClockWatermark(db, getColumnFamilies(modelId).model, clock) {
                                    observeCommittedVersion(version)
                                }
                            } else {
                                persistDurableClockWatermark(modelId, version)
                                observeCommittedVersion(version)
                            }
                        }

                        @Suppress("UNCHECKED_CAST")
                        when (storeAction.request) {
                            is AddRequest<*> ->
                                processAddRequest(clock, storeAction as AnyAddStoreAction, watermark)
                            is ChangeRequest<*> ->
                                processChangeRequest(clock, storeAction as AnyChangeStoreAction, watermark)
                            is DeleteRequest<*> ->
                                processDeleteRequest(clock, storeAction as AnyDeleteStoreAction, requestCache(), watermark)
                            is HistoryAllocationsRequest -> {
                                val request = storeAction.request as HistoryAllocationsRequest
                                val context = requireNotNull(readContext)
                                val result = context.withAccessor(this@RocksDBDataStore) { accessor ->
                                    val families = getColumnFamilies(request.dataModel)
                                    val id = families.modelId
                                    val key = request.key.bytes
                                    val creation = accessor.get(families.keys, context.defaultReadOptions, key)?.readVersionBytesIfExact()
                                    if (creation != request.creationVersion) throw RequestException("Record lifetime changed during history backup")
                                    val headVersion = accessor.get(families.table, context.defaultReadOptions, key + LAST_VERSION_INDICATOR)
                                        ?.readVersionBytesIfExact()
                                    val currentMaxima = if (headVersion != null && headVersion <= request.toVersion) {
                                        StateBackupAllocationCollector(request.dataModel)
                                    } else null
                                    val current = incrementingMapWatermarkPrefix(id, key)
                                    val history = incrementingMapHistoryPrefix(id, key)
                                    val coverage = history + allocationVersionBytes(ALLOCATION_COVERAGE_VERSION)
                                    accessor.getIterator(context.sequentialReadOptions, families.model).use { iterator ->
                                        iterator.seek(current)
                                        while (iterator.isValid()) {
                                            val row = iterator.key()
                                            if (!row.matchesRangePart(0, current)) break
                                            val reference = row.copyOfRange(current.size, row.size)
                                            requireAllocationHistoryCoverage(accessor.get(families.model, context.defaultReadOptions, coverage + reference) != null)
                                            currentMaxima?.add(reference, iterator.value())
                                            iterator.next()
                                        }
                                        val collector = HistoryAllocationCollector(request.dataModel, creation, request.toVersion, request.maxVersions)
                                        iterator.seek(history)
                                        val limit = allocationHistoryUpperBound(history, request.toVersion)
                                        while (iterator.isValid()) {
                                            val row = iterator.key()
                                            if ((row compareTo limit) >= 0) break
                                            collector.addRow(row, history.size, iterator.value())
                                            iterator.next()
                                        }
                                        collector.snapshot(currentMaxima?.snapshot())
                                    }
                                }
                                (storeAction.response as CompletableDeferred<HistoryAllocationsResponse>).complete(HistoryAllocationsResponse(result))
                            }
                            is HistoryBackupCoverageRequest -> {
                                val request = storeAction.request as HistoryBackupCoverageRequest
                                val context = requireNotNull(readContext)
                                request.checkCoverage {
                                    val coroutineContext = currentCoroutineContext()
                                    context.withAccessor(this@RocksDBDataStore) { accessor ->
                                        verifyPrimaryCreationMetadata(
                                            accessor, getColumnFamilies(request.dataModel), context.sequentialReadOptions,
                                            coroutineContext::ensureActive, useRetainedHistory = request.historyCutoff != null,
                                            historyCutoff = request.historyCutoff,
                                        )
                                    }
                                    val cutoff = request.historyCutoff
                                    val modelId = getDataModelId(request.dataModel)
                                    if (cutoff != null && canUseUpdateHistoryIndex(modelId) &&
                                        !checkUpdateHistoryIndex(modelId, repair = false, readOptions = context.sequentialReadOptions, backupCutoff = cutoff)
                                    ) {
                                        throw StorageException("Backup update-history index for ${request.dataModel.Meta.name} refers to revisions missing from primary history")
                                    }
                                }
                                (storeAction.response as CompletableDeferred<HistoryBackupCoverageResponse>).complete(HistoryBackupCoverageResponse)
                            }
                            is VerifyRestoreTargetAbsenceRequest -> {
                                val request = storeAction.request as VerifyRestoreTargetAbsenceRequest
                                val context = requireNotNull(readContext)
                                context.withAccessor(this@RocksDBDataStore) { accessor ->
                                    verifyAbsentRestoreKeys(accessor, getColumnFamilies(request.dataModel), context.sequentialReadOptions, request.keys, request.creations)
                                }
                                (storeAction.response as CompletableDeferred<VerifyRestoreTargetAbsenceResponse>).complete(VerifyRestoreTargetAbsenceResponse)
                            }
                            is GetRequest<*> ->
                                processGetRequest(storeAction as AnyGetStoreAction, requireNotNull(readContext))
                            is GetChangesRequest<*> ->
                                processGetChangesRequest(storeAction as AnyGetChangesStoreAction, requestCache(), requireNotNull(readContext))
                            is GetUpdatesRequest<*> ->
                                processGetUpdatesRequest(storeAction as AnyGetUpdatesStoreAction, requestCache(), requireNotNull(readContext))
                            is ScanRequest<*> ->
                                processScanRequest(storeAction as AnyScanStoreAction, requireNotNull(readContext))
                            is ScanChangesRequest<*> ->
                                processScanChangesRequest(storeAction as AnyScanChangesStoreAction, requestCache(), requireNotNull(readContext))
                            is ScanUpdateHistoryRequest<*>, is GetUpdateHistoryRequest<*>, is VerifiedUpdateHistoryRequest<*> ->
                                processScanUpdateHistoryRequest(storeAction as AnyScanUpdateHistoryStoreAction, requestCache(), requireNotNull(readContext))
                            is ScanUpdatesRequest<*> ->
                                processScanUpdatesRequest(storeAction as AnyScanUpdatesStoreAction, requestCache(), requireNotNull(readContext))
                            is UpdateResponse<*> -> when(val update = (storeAction.request as UpdateResponse<*>).update) {
                                is AdditionUpdate<*> -> processAdditionUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is ChangeUpdate<*> -> processChangeUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is RemovalUpdate<*> -> processDeleteUpdate(storeAction as AnyProcessUpdateResponseStoreAction, requestCache())
                                is InitialChangesUpdate<*> -> processInitialChangesUpdate(storeAction as AnyProcessUpdateResponseStoreAction)
                                is InitialValuesUpdate<*> -> throw RequestException("Cannot process Values requests into data store since they do not contain all version information, do a changes request")
                                is OrderedKeysUpdate<*> -> throw RequestException("Cannot process Update requests into data store since they do not contain all change information, do a changes request")
                                else -> throw TypeException("Unknown update type $update for datastore processing")
                            }
                            else -> throw TypeException("Unknown request type ${storeAction.request}")
                        }
                    } catch (e: Throwable) {
                        try {
                            watermark?.persistIfNeeded()
                        } catch (persistenceError: Throwable) {
                            persistenceError.rethrowIfFatal()
                            e.addSuppressed(persistenceError)
                        }
                        if (e is CancellationException) {
                            storeAction.response.cancel(e)
                            throw e
                        }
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

    override suspend fun verifyUpdateHistoryIndex(dataModelId: UInt): Boolean =
        executeIndexMaintenance(dataModelId, repair = false) { checkUpdateHistoryIndex(it, repair = false) }

    override suspend fun repairUpdateHistoryIndex(dataModelId: UInt) {
        executeIndexMaintenance(dataModelId) { checkUpdateHistoryIndex(it, repair = true) }
    }

    override suspend fun verifySecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = false)

    override suspend fun repairSecondaryIndexes(dataModelId: UInt) = executeSecondaryIndexMaintenance(dataModelId, repair = true)

    override suspend fun processSecondaryIndexMaintenance(dataModelId: UInt, repair: Boolean): SecondaryIndexCheck {
        if (!storeInitializationReady.isCompleted) throw RequestException("Index maintenance requires an open RocksDB datastore")
        val families = getColumnFamilies(dataModelId)
        val indexes = dataModelsById.getValue(dataModelId).Meta.indexes.orEmpty()
        val context = currentCoroutineContext()
        val report = walkDataRecordsAndFillIndex(this, families, indexes, verify = true, checkActive = context::ensureActive)
        if (repair && !report.isComplete) {
            // Delete and regenerate the derived rows in one transaction. Existing readers keep their snapshots.
            walkDataRecordsAndFillIndex(this, families, indexes, replaceExisting = true, checkActive = context::ensureActive)
        }
        return report
    }

    /** Walk all current values in [tableColumnFamilies] and fill [indexesToIndex] */
    private fun fillIndex(
        indexesToIndex: List<IsIndexable>,
        tableColumnFamilies: TableColumnFamilies,
        retiredIndexes: List<IsIndexable> = emptyList(),
        replaceAll: Boolean = false,
    ) {
        val historicFamilies = tableColumnFamilies as? HistoricTableColumnFamilies
        val activeHistory = historicFamilies?.historic?.index
        val retainedHistory = if (retiredIndexes.isEmpty()) activeHistory else
            activeHistory ?: retainedFamily(tableColumnFamilies.modelId, HistoricIndex)
        if (replaceAll || indexesToIndex.isNotEmpty()) {
            Transaction(this).use { verifyPrimaryCreationMetadata(it, tableColumnFamilies, maintenanceReadOptions) }
        }
        if (replaceAll) {
            clearSecondaryIndexFamily(tableColumnFamilies.index)
            activeHistory?.let(::clearSecondaryIndexFamily)
        }
        val selected = if (replaceAll) emptyList() else indexesToIndex
        if (selected.isNotEmpty() || retiredIndexes.isNotEmpty()) {
            Transaction(this).use { transaction ->
                for (indexable in selected) deleteCompleteIndexContents(transaction, tableColumnFamilies, indexable)
                for (indexable in retiredIndexes) {
                    deleteCompleteIndexContents(transaction, tableColumnFamilies, indexable, retainedHistory)
                }
                transaction.commit()
            }
        }
        if (indexesToIndex.isNotEmpty()) walkDataRecordsAndFillIndex(this, tableColumnFamilies, indexesToIndex)
    }

    private fun clearSecondaryIndexFamily(family: ColumnFamilyHandle) {
        DBIterator(db.newIterator(family, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            while (iterator.isValid()) {
                WriteBatch().use { batch ->
                    repeat(INDEX_FORMAT_MIGRATION_DELETE_BATCH_SIZE) {
                        if (iterator.isValid()) {
                            batch.delete(family, iterator.key())
                            iterator.next()
                        }
                    }
                    db.write(defaultWriteOptions, batch)
                }
            }
        }
    }

    private fun hasRebuiltSecondaryIndexes(families: TableColumnFamilies): Boolean =
        hasSecondaryIndexCoverage(db.get(families.model, modelSecondaryIndexCoverageKey), families is HistoricTableColumnFamilies)

    private fun secondaryIndexCoverage(families: TableColumnFamilies) =
        secondaryIndexCoverageStamp(families is HistoricTableColumnFamilies)

    private fun markSecondaryIndexesRebuilt(families: TableColumnFamilies) {
        WriteOptions().setSync(true).use { options ->
            db.put(families.model, options, modelSecondaryIndexCoverageKey, secondaryIndexCoverage(families))
        }
    }

    internal fun canUseUpdateHistoryIndex(dbIndex: UInt) =
        keepUpdateHistoryIndex && dbIndex in updateHistoryReadyModelIds.value

    private fun invalidateUpdateHistoryCoverage() {
        // RocksDB's exclusive open means this happens before any unindexed write can commit.
        WriteBatch().use { batch ->
            for (families in columnFamilyHandlesByDataModelIndex.values) {
                val completed = db.get(families.model, StorageMaintenanceMetadataKey) ?: continue
                val flags = completed.getOrNull(1)?.toInt() ?: continue
                if (flags and UPDATE_HISTORY_COVERAGE_FLAGS != 0) {
                    completed[1] = (flags and UPDATE_HISTORY_COVERAGE_FLAGS.inv()).toByte()
                    batch.put(families.model, StorageMaintenanceMetadataKey, completed)
                }
            }
            if (batch.count() != 0) {
                WriteOptions().setSync(true).use { options -> db.write(options, batch) }
            }
        }
    }

    private fun ensureOpeningHistoryReady(dbIndex: UInt, families: TableColumnFamilies) {
        if (!keepUpdateHistoryIndex || families.updateHistory == null) return
        val flags = db.get(families.model, StorageMaintenanceMetadataKey).currentStorageMaintenanceFlags()
        if (flags and UPDATE_HISTORY_COVERAGE_VERIFIED != 0) {
            updateHistoryReadyModelIds.value += dbIndex
            return
        }
        if (flags and REPLICATION_TOMBSTONES_BACKFILLED == 0) backfillReplicationTombstones(families)
        ensureUpdateHistoryIndexReady(dbIndex, families)
        val verifiedFlags = (flags and UPDATE_HISTORY_COVERAGE_FLAGS.inv()) or
            REPLICATION_TOMBSTONES_BACKFILLED or UPDATE_HISTORY_COVERAGE_VERIFIED
        WriteOptions().setSync(true).use { options ->
            db.put(families.model, options, StorageMaintenanceMetadataKey, byteArrayOf(StorageFormat.CURRENT.toByte(), verifiedFlags.toByte()))
        }
    }

    private fun backfillHardDeletesIntoUpdateHistory(families: TableColumnFamilies) {
        val updateHistory = families.updateHistory ?: return
        DBIterator(db.newIterator(families.replicationTombstones, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            while (iterator.isValid()) {
                val key = iterator.key()
                val version = iterator.value().readVersionBytesIfExact()
                if (key.size == families.keyByteSize && version != null) {
                    val creation = creationForDeletionEvidence(readAccessor, families, maintenanceReadOptions, key)
                    if (creation == null || creation > version) {
                        val row = version.toReversedVersionBytes() + key
                        WriteBatch().use { batch ->
                            batch.put(updateHistory, row, byteArrayOf(1))
                            batch.put(families.model, families.recordHistoryKey(row), EMPTY_ARRAY)
                            db.write(defaultWriteOptions, batch)
                        }
                    }
                }
                iterator.next()
            }
        }
    }

    private fun publishPendingHardDeletes(families: TableColumnFamilies) {
        val updateHistory = families.updateHistory ?: return
        val prefix = modelPendingHistoryDeletePrefix
        val pending = ArrayList<ByteArray>(256)
        fun flush() {
            if (pending.isEmpty()) return
            WriteBatch().use { batch ->
                for (key in pending) {
                    val row = key.copyOfRange(prefix.size, key.size)
                    batch.put(updateHistory, row, byteArrayOf(1))
                    batch.put(families.model, families.recordHistoryKey(row), EMPTY_ARRAY)
                    batch.delete(families.model, key)
                }
                db.write(defaultWriteOptions, batch)
            }
            pending.clear()
        }
        DBIterator(db.newIterator(families.model, maintenanceReadOptions)).use { iterator ->
            iterator.seek(prefix)
            while (iterator.isValid()) {
                val key = iterator.key()
                if (!key.matchesRangePart(0, prefix, sourceLength = key.size, length = prefix.size)) break
                if (key.size != prefix.size + ULong.SIZE_BYTES + families.keyByteSize ||
                    iterator.value().singleOrNull() != 1.toByte()) {
                    throw StorageException("Invalid pending hard delete in model ${families.modelId}")
                }
                pending += key
                if (pending.size == 256) flush()
                iterator.next()
            }
            flush()
        }
    }

    private fun ensureUpdateHistoryIndexReady(
        dbIndex: UInt,
        tableColumnFamilies: TableColumnFamilies,
    ) {
        if (!keepUpdateHistoryIndex || tableColumnFamilies.updateHistory == null || canUseUpdateHistoryIndex(dbIndex)) return
        backfillUpdateHistoryIndex(tableColumnFamilies)
        backfillHardDeletesIntoUpdateHistory(tableColumnFamilies)
        publishPendingHardDeletes(tableColumnFamilies)
        updateHistoryReadyModelIds.value += dbIndex
    }

    internal suspend fun checkUpdateHistoryIndex(
        modelId: UInt, repair: Boolean, readOptions: ReadOptions = maintenanceReadOptions,
        scope: UpdateHistoryVerificationScope? = null,
        backupCutoff: ULong? = null,
        revisionPageSize: Int = HistoryRevisionWindow.DEFAULT_PAGE_SIZE,
    ): Boolean {
        val families = getColumnFamilies(modelId)
        val history = families.updateHistory
        if (!storeInitializationReady.isCompleted || history == null || !canUseUpdateHistoryIndex(modelId)) {
            throw RequestException("Index maintenance requires a ready update-history index")
        }
        val context = currentCoroutineContext()
        if (scope == null && backupCutoff == null) {
            DBAccessor(this).use { accessor ->
                verifyPrimaryCreationMetadata(accessor, families, readOptions, context::ensureActive, historyCutoff = ULong.MAX_VALUE)
            }
        }
        var complete = true
        val verifyRetainedRevisions = scope == null && families is HistoricTableColumnFamilies
        var matchedRevisions = 0L
        fun checkEntry(row: ByteArray, value: ByteArray): Boolean {
            context.ensureActive()
            val valid = if (scope != null && value.isEmpty()) db.keyExists(history, readOptions, row)
                else db.get(history, readOptions, row)?.contentEquals(value) == true
            val point = if (repair) families.recordHistoryKey(row) else null
            if (point != null && valid && !db.keyExists(families.model, readOptions, point)) {
                db.put(families.model, point, EMPTY_ARRAY)
            }
            if (!valid && backupCutoff == null) {
                complete = false
                if (repair) {
                    WriteBatch().use { batch ->
                        batch.put(history, row, value)
                        batch.put(families.model, requireNotNull(point), EMPTY_ARRAY)
                        batch.put(families.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
                        db.write(defaultWriteOptions, batch)
                    }
                }
            }
            return valid || repair
        }
        fun verify(key: Key<IsRootDataModel>, version: ULong) {
            val matched = checkEntry(version.toReversedVersionBytes() + key.bytes, EMPTY_ARRAY)
            if (verifyRetainedRevisions && matched) matchedRevisions++
        }
        val revisions = if (verifyRetainedRevisions) HistoryRevisionWindow<Key<IsRootDataModel>>(
            replay = { key, offer ->
                backfillUpdateHistoryIndex(families, readOptions, scope, context::ensureActive, backupCutoff, key.bytes) { _, version ->
                    if (backupCutoff == null || version <= backupCutoff) offer(version)
                }
            },
            visit = ::verify,
            pageSize = revisionPageSize,
        ) else null
        backfillUpdateHistoryIndex(families, readOptions, scope, context::ensureActive, backupCutoff) { key, version ->
            if ((backupCutoff == null || version <= backupCutoff) && scope?.includes(key.bytes, version) != false) {
                if (revisions == null) verify(key, version) else revisions.add(key, version)
            }
        }
        revisions?.finish()
        if (verifyRetainedRevisions) {
            // We counted only distinct primary revisions with an actual index row.
            // A larger count of live index rows proves some have no primary evidence.
            var remaining = matchedRevisions
            DBAccessor(this).use { accessor ->
                accessor.getIterator(readOptions, history).use { rows ->
                    if (backupCutoff == null) rows.seekToFirst() else rows.seek(backupCutoff.toReversedVersionBytes())
                    while (rows.isValid()) {
                        context.ensureActive()
                        val row = rows.key()
                        if (row.size == ULong.SIZE_BYTES + families.keyByteSize && rows.value().isEmpty()) {
                            val version = row.readReversedVersionBytes(0)
                            val key = row.copyOfRange(ULong.SIZE_BYTES, row.size)
                            val creation = accessor.get(families.keys, readOptions, key)?.readVersionBytesIfExact()
                            if (creation != null && creation <= version) {
                                remaining--
                                if (remaining < 0L) {
                                    val name = dataModelsById.getValue(modelId).Meta.name
                                    if (repair) throw StorageException("Update-history index for $name refers to revisions missing from primary history")
                                    complete = false
                                    break
                                }
                            }
                        }
                        rows.next()
                    }
                }
            }
        }
        if (backupCutoff != null) return complete
        fun checkMetadata(
            table: ColumnFamilyHandle, isTombstone: Boolean = false, marker: (ByteArray, ULong) -> ByteArray?,
        ) {
            DBIterator(db.newIterator(table, readOptions)).use { iterator ->
                val scopedKey = scope?.key
                if (scopedKey == null) iterator.seekToFirst() else iterator.seek(scopedKey)
                while (iterator.isValid()) {
                    context.ensureActive()
                    val key = iterator.key()
                    if (scopedKey != null && !key.contentEquals(scopedKey)) break
                    if (key.size == families.keyByteSize) {
                        val version = iterator.value().readVersionBytesIfExact()
                        if (version == null && isTombstone && scope == null) {
                            if (repair) throw StorageException("Invalid RocksDB replication tombstone version for ${Bytes(key)}")
                            complete = false
                        } else if (version != null && scope?.includes(key, version) != false) {
                            marker(key, version)?.let { checkEntry(version.toReversedVersionBytes() + key, it) }
                        }
                    }
                    iterator.next()
                }
            }
        }
        // A current creation timestamp also attests to a revision if the historic owner rows are gone.
        if (scope != null) checkMetadata(families.keys) { _, _ -> EMPTY_ARRAY }
        checkMetadata(families.replicationTombstones, isTombstone = true) { key, version ->
            val anchor = if (scope != null && families is HistoricTableColumnFamilies) families.historic.table else families.keys
            val creation = db.get(anchor, readOptions, key)?.readVersionBytesIfExact()
            if (creation == null || creation > version) byteArrayOf(1) else null
        }
        return complete
    }

    private fun backfillUpdateHistoryIndex(
        tableColumnFamilies: TableColumnFamilies,
        readOptions: ReadOptions = maintenanceReadOptions,
        scope: UpdateHistoryVerificationScope? = null,
        checkActive: () -> Unit = {},
        backupCutoff: ULong? = null,
        onlyKey: ByteArray? = null,
        visit: (Key<IsRootDataModel>, ULong) -> Unit = { key, version ->
            writeSingleUpdateHistoryVersion(tableColumnFamilies, key, version)
        },
    ) {
        if (tableColumnFamilies.updateHistory == null) return

        val anchor = if (scope != null && tableColumnFamilies is HistoricTableColumnFamilies) {
            tableColumnFamilies.historic.table
        } else tableColumnFamilies.keys
        DBAccessor(this).use { dbAccessor ->
            dbAccessor.getIterator(readOptions, anchor).use { keyIterator ->
                val scopedKey = onlyKey ?: scope?.key
                if (scopedKey != null) keyIterator.seek(scopedKey) else keyIterator.seekToFirst()

                if (keepAllVersions && tableColumnFamilies is HistoricTableColumnFamilies) {
                    val keySize = tableColumnFamilies.keyByteSize
                    fun visitHistoricRecords(historicIterator: DBIterator) {
                        val sharesKeyIterator = historicIterator === keyIterator
                        // The independent directory already owns its key. Read common
                        // qualifier shapes into one buffer while walking its history.
                        val historicKeyBuffer = ByteArray(keySize + 64)
                        var nextRow: ByteArray? = null
                        while (keyIterator.isValid()) {
                            checkActive()
                            val row = nextRow ?: keyIterator.key()
                            nextRow = null
                            if (row.size < keySize || !sharesKeyIterator && row.size != keySize) {
                                keyIterator.next()
                                continue
                            }
                            val keyBytes = if (row.size == keySize) row else row.copyOf(keySize)
                            if (scopedKey != null && !keyBytes.contentEquals(scopedKey)) break
                            val key = Key<IsRootDataModel>(keyBytes)
                            // During audit the first retained qualifier can survive without its anchor.
                            val anchorVersion = if (row.size == keySize) keyIterator.value().readVersionBytesIfExact() else null
                            val creation = anchorVersion ?: if (!sharesKeyIterator) {
                                dbAccessor.get(tableColumnFamilies.historic.table, readOptions, keyBytes)?.readVersionBytesIfExact()
                            } else null
                            if (!sharesKeyIterator && (creation == null || backupCutoff != null && creation > backupCutoff)) {
                                keyIterator.next()
                                continue
                            }
                            if (creation != null) visit(key, creation)

                            fun includeVersion(version: ULong): Boolean = scope?.includesRetainedVersion(keyBytes, version, creation)
                                ?: (creation != null && version >= creation)

                            if (!sharesKeyIterator) historicIterator.seek(keyBytes)
                            var historicKey = if (sharesKeyIterator) row else null
                            while (historicIterator.isValid()) {
                                checkActive()
                                val storedSize = if (sharesKeyIterator) 0 else historicIterator.readKey(historicKeyBuffer)
                                val current = historicKey ?: if (!sharesKeyIterator && storedSize <= historicKeyBuffer.size) {
                                    historicKeyBuffer
                                } else historicIterator.key()
                                val currentSize = if (current === historicKeyBuffer) storedSize else current.size
                                historicKey = null
                                if (!current.matchesRangePart(0, keyBytes, sourceLength = currentSize)) {
                                    if (sharesKeyIterator) nextRow = current
                                    break
                                }
                                val versionOffset = currentSize - ULong.SIZE_BYTES
                                if (versionOffset > keySize) {
                                    val version = current.readReversedVersionBytes(versionOffset)
                                    if (includeVersion(version)) visit(key, version)
                                }
                                historicIterator.next()
                            }

                            val softDeleteValueLength = dbAccessor.get(
                                tableColumnFamilies.table, readOptions, keyBytes + SOFT_DELETE_INDICATOR, recyclableByteArray,
                            )
                            if (softDeleteValueLength == ULong.SIZE_BYTES + 1) {
                                val version = recyclableByteArray.readVersionBytes()
                                if (includeVersion(version)) visit(key, version)
                            }

                            if (scopedKey != null) break
                            if (!sharesKeyIterator) keyIterator.next()
                        }
                    }
                    if (scope != null) {
                        visitHistoricRecords(keyIterator)
                    } else {
                        dbAccessor.getIterator(readOptions, tableColumnFamilies.historic.table).use(::visitHistoricRecords)
                    }
                } else {
                    while (keyIterator.isValid()) {
                        checkActive()
                        val keyBytes = keyIterator.key()
                        if (keyBytes.size != tableColumnFamilies.keyByteSize) {
                            keyIterator.next()
                            continue
                        }
                        val key = Key<IsRootDataModel>(keyBytes)
                        val latestKey = key.bytes + LAST_VERSION_INDICATOR
                        val latestLength = dbAccessor.get(tableColumnFamilies.table, readOptions, latestKey, recyclableByteArray)
                        val lastVersion = recyclableByteArray.readVersionBytesIfExact(latestLength) ?: run {
                            keyIterator.next()
                            continue
                        }
                        visit(key, lastVersion)
                        keyIterator.next()
                    }
                }
            }
        }
    }

    private fun writeSingleUpdateHistoryVersion(
        tableColumnFamilies: TableColumnFamilies,
        key: Key<IsRootDataModel>,
        version: ULong,
    ) {
        val updateHistory = tableColumnFamilies.updateHistory ?: return
        val row = version.toReversedVersionBytes() + key.bytes
        WriteBatch().use { batch ->
            batch.put(updateHistory, row, EMPTY_ARRAY)
            batch.put(tableColumnFamilies.model, tableColumnFamilies.recordHistoryKey(row), EMPTY_ARRAY)
            db.write(defaultWriteOptions, batch)
        }
    }

    private fun backfillReplicationTombstones(tableColumnFamilies: TableColumnFamilies) {
        val updateHistory = tableColumnFamilies.updateHistory ?: return
        if (db.keyExists(tableColumnFamilies.model, maintenanceReadOptions, modelReplicationTombstoneBackfillCompleteKey)) return

        DBIterator(db.newIterator(updateHistory, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            while (iterator.isValid()) {
                val historyKey = iterator.key()
                val historyValue = iterator.value()
                iterator.next()
                if (historyKey.size != ULong.SIZE_BYTES + tableColumnFamilies.keyByteSize ||
                    historyValue.singleOrNull() != 1.toByte()
                ) continue
                val key = historyKey.copyOfRange(ULong.SIZE_BYTES, historyKey.size)
                // An older lifetime can have a history marker even while this key exists again.
                if (db.get(tableColumnFamilies.keys, maintenanceReadOptions, key) != null) continue
                requireAbsentRecord(readAccessor, tableColumnFamilies, key, maintenanceReadOptions)
                val version = historyKey.readReversedVersionBytes()
                val current = db.get(tableColumnFamilies.replicationTombstones, maintenanceReadOptions, key)
                    ?.readVersionBytesIfExact()
                if (current == null || version > current) {
                    db.put(tableColumnFamilies.replicationTombstones, key, HLC.toStorageBytes(HLC(version)))
                }
            }
        }
        db.put(tableColumnFamilies.model, modelReplicationTombstoneBackfillCompleteKey, byteArrayOf(1))
    }

    private fun initializeDurableClockWatermark(persistReceiptRepair: Boolean = true) {
        var storeWatermark = db.get(transactionMetadataHandle, maintenanceReadOptions, SnapshotVersionWatermarkKey)?.let {
            it.readVersionBytesIfExact() ?: throw StorageException("Invalid RocksDB snapshot version watermark")
        } ?: 0uL
        storeWatermark = maxOf(storeWatermark, readTransactionReceiptWatermark(persistReceiptRepair))
        val retained = retainedColumnFamilyHandles.drop(1).associateBy { Bytes(it.getName()) }
        for ((id, columnFamilies) in columnFamilyHandlesByDataModelIndex) {
            storeWatermark = maxOf(storeWatermark, readModelClockWatermark(
                columnFamilies.model, columnFamilies.keys, columnFamilies.table, columnFamilies.replicationTombstones,
                columnFamilies.updateHistory ?: retained[Bytes(UpdateHistory.getName(id))],
            ))
        }
        // The snapshot clock belongs to the whole store, including models
        // that are not configured in this open.
        for ((name, model) in retained) {
            val nameBytes = name.bytes
            if (nameBytes.firstOrNull() != Model.byte) continue
            val id = Model.readModelId(nameBytes)
            storeWatermark = maxOf(storeWatermark, readModelClockWatermark(
                model,
                retained[Bytes(Keys.getName(id))],
                retained[Bytes(Table.getName(id))],
                retained[Bytes(ReplicationTombstone.getName(id))],
                retained[Bytes(UpdateHistory.getName(id))],
                repair = false,
            ))
        }
        observeCommittedVersion(storeWatermark)
    }

    private fun readTransactionReceiptWatermark(persistRepair: Boolean): ULong {
        db.get(transactionMetadataHandle, maintenanceReadOptions, TransactionReceiptWatermarkKey)?.let {
            return it.readVersionBytesIfExact() ?: throw StorageException("Invalid RocksDB transaction receipt watermark")
        }
        var maximum = 0uL
        DBIterator(db.newIterator(transactionMetadataHandle, maintenanceReadOptions)).use { iterator ->
            iterator.seek(TransactionReceiptPrefix)
            while (iterator.isValid() && iterator.key().hasPrefix(TransactionReceiptPrefix)) {
                maximum = maxOf(maximum, readCommittedTransactionReceiptVersion(iterator.value()))
                iterator.next()
            }
        }
        if (persistRepair) {
            db.put(transactionMetadataHandle, TransactionReceiptWatermarkKey, HLC.toStorageBytes(HLC(maximum)))
        }
        return maximum
    }

    private fun readModelClockWatermark(
        model: ColumnFamilyHandle,
        keys: ColumnFamilyHandle?,
        table: ColumnFamilyHandle?,
        replicationTombstones: ColumnFamilyHandle?,
        updateHistory: ColumnFamilyHandle?,
        repair: Boolean = true,
    ): ULong {
        val storedWatermark = db.get(model, maintenanceReadOptions, modelHlcWatermarkKey)?.readVersionBytesIfExact()
        val maintenance = db.get(model, maintenanceReadOptions, StorageMaintenanceMetadataKey)
        val needsRepair = maintenance?.firstOrNull() != StorageFormat.CURRENT.toByte() ||
            maintenance.getOrNull(1)?.toInt()?.and(HISTORY_CLOCK_REPAIRED) != HISTORY_CLOCK_REPAIRED
        if (storedWatermark != null && !needsRepair) return storedWatermark

        val primaryAlreadyRepaired = storedWatermark != null && maintenance?.firstOrNull() == StorageFormat.CURRENT.toByte() &&
            maintenance.getOrNull(1)?.toInt()?.and(1) == 1
        val version = maxOf(
            storedWatermark ?: 0uL,
            if (primaryAlreadyRepaired) 0uL else findMaximumStoredVersion(keys, table, replicationTombstones),
            readRetainedHistoryWatermark(model, updateHistory),
        )
        if (!repair) return version
        db.put(model, modelHlcWatermarkKey, HLC.toStorageBytes(HLC(version)))
        db.put(model, modelTransactionHlcWatermarkRepairCompleteKey, byteArrayOf(1))
        val maintenanceFlags = (maintenance?.getOrNull(1)?.toInt() ?: 0) or 1 or HISTORY_CLOCK_REPAIRED
        db.put(model, StorageMaintenanceMetadataKey, byteArrayOf(StorageFormat.CURRENT.toByte(), maintenanceFlags.toByte()))
        return version
    }

    private fun findMaximumStoredVersion(
        keys: ColumnFamilyHandle?,
        table: ColumnFamilyHandle?,
        replicationTombstones: ColumnFamilyHandle?,
    ): ULong {
        var maximumVersion = 0uL

        fun observeValues(columnFamily: ColumnFamilyHandle, exact: Boolean) {
            DBIterator(db.newIterator(columnFamily, maintenanceReadOptions)).use { iterator ->
                iterator.seekToFirst()
                while (iterator.isValid()) {
                    val value = iterator.value()
                    val version = if (exact) {
                        value.readVersionBytesIfExact()
                    } else {
                        value.readVersionBytesIfPresent(value.size)
                    }
                    if (version != null) maximumVersion = maxOf(maximumVersion, version)
                    iterator.next()
                }
            }
        }

        keys?.let { observeValues(it, exact = true) }
        table?.let { observeValues(it, exact = false) }
        replicationTombstones?.let { observeValues(it, exact = true) }
        return maximumVersion
    }

    private fun readRetainedHistoryWatermark(model: ColumnFamilyHandle, updateHistory: ColumnFamilyHandle?): ULong {
        var maximumVersion = 0uL
        // Both retained history forms sort newest first within their prefix.
        updateHistory?.let { handle ->
            DBIterator(db.newIterator(handle, maintenanceReadOptions)).use { iterator ->
                iterator.seekToFirst()
                if (iterator.isValid()) {
                    val key = iterator.key()
                    if (key.size > ULong.SIZE_BYTES) maximumVersion = maxOf(maximumVersion, key.readReversedVersionBytes())
                }
            }
        }
        DBIterator(db.newIterator(model, maintenanceReadOptions)).use { iterator ->
            iterator.seek(modelPendingHistoryDeletePrefix)
            if (iterator.isValid()) {
                val key = iterator.key()
                if (key.hasPrefix(modelPendingHistoryDeletePrefix) && key.size > modelPendingHistoryDeletePrefix.size + ULong.SIZE_BYTES) {
                    maximumVersion = maxOf(maximumVersion, key.readReversedVersionBytes(modelPendingHistoryDeletePrefix.size))
                }
            }
        }
        return maximumVersion
    }

    private suspend fun backfillRetainedRestoreDeletions(families: TableColumnFamilies) {
        if (db.keyExists(families.model, RestoreDeletionBackfillKey)) return
        val context = currentCoroutineContext()
        suspend fun backfill(table: ColumnFamilyHandle, prefix: ByteArray) {
            val keyOffset = prefix.size + ULong.SIZE_BYTES
            var start: ByteArray? = null
            do {
                context.ensureActive()
                start = withTransaction { transaction ->
                    var last: ByteArray? = null
                    var scanned = 0
                    transaction.getIterator(maintenanceReadOptions, table).use { rows ->
                        start?.let(rows::seek) ?: if (prefix.isEmpty()) rows.seekToFirst() else rows.seek(prefix)
                        while (rows.isValid() && scanned < 256) {
                            val row = rows.key()
                            if (!row.hasPrefix(prefix)) break
                            last = row
                            scanned++
                            if (row.size == keyOffset + families.keyByteSize) {
                                if (prefix.isEmpty()) transaction.put(families.model, families.recordHistoryKey(row), EMPTY_ARRAY)
                                if (rows.value().singleOrNull() == 1.toByte()) {
                                    val key = row.copyOfRange(keyOffset, row.size)
                                    val version = row.readReversedVersionBytes(prefix.size)
                                    val creation = creationForDeletionEvidence(transaction, families, maintenanceReadOptions, key)
                                    if (creation == null || creation > version) {
                                        transaction.retainRestoreDeletionVersion(families.model, key, version)
                                    }
                                }
                            }
                            rows.next()
                        }
                    }
                    transaction.commit()
                    if (scanned == 256) last?.let { it + byteArrayOf(0) } else null
                }
            } while (start != null)
        }
        (families.updateHistory ?: retainedUpdateHistory(families.modelId))?.let { backfill(it, byteArrayOf()) }
        backfill(families.model, modelPendingHistoryDeletePrefix)
        db.put(families.model, RestoreDeletionBackfillKey, byteArrayOf(1))
    }

    private fun persistDurableClockWatermark(dataModelId: UInt, version: ULong) {
        db.put(
            getColumnFamilies(dataModelId).model,
            modelHlcWatermarkKey,
            HLC.toStorageBytes(HLC(version)),
        )
    }

    private fun createColumnFamilyHandles(descriptors: MutableList<ColumnFamilyDescriptor>, tableIndex: UInt, db: IsRootDataModel) {
        val nameSize = tableIndex.calculateVarByteLength() + 1

        // Prefix set to key size for more optimal search.
        val tableOptions = blockCache.createColumnFamilyOptions() {
            useFixedLengthPrefixExtractor(db.Meta.keyByteSize)
        }

        descriptors += Model.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        descriptors += Keys.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        descriptors += Table.getDescriptor(tableIndex, nameSize, tableOptions)
        descriptors += Index.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        descriptors += Unique.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        descriptors += ReplicationTombstone.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        if (keepUpdateHistoryIndex) {
            descriptors += UpdateHistory.getDescriptor(tableIndex, nameSize, blockCache.createColumnFamilyOptions(metadata = true))
        }

        if (keepAllVersions) {
            // Prefix set to key size for more optimal search.
            val tableOptionsHistoric = blockCache.createVersionedColumnFamilyOptions(db.Meta.keyByteSize) {
                useFixedLengthPrefixExtractor(db.Meta.keyByteSize)
            }

            val indexOptionsHistoric = blockCache.createVersionedColumnFamilyOptions(db.Meta.keyByteSize, metadata = true)

            val uniqueOptionsHistoric = blockCache.createColumnFamilyOptions(metadata = true)

            descriptors += HistoricTable.getDescriptor(tableIndex, nameSize, tableOptionsHistoric)
            descriptors += HistoricIndex.getDescriptor(tableIndex, nameSize, indexOptionsHistoric)
            descriptors += FramedHistoricUnique.getDescriptor(tableIndex, nameSize, uniqueOptionsHistoric)
        }
    }

    /**
     * RocksDB requires descriptors for every persisted column family at open time. Keep handles for
     * models or history modes no longer configured so callers can explicitly migrate or remove them.
     */
    private fun addRetainedColumnFamilyDescriptors(descriptors: MutableList<ColumnFamilyDescriptor>) {
        if (storeMeta.models.isEmpty()) return

        val configuredNames = descriptors.mapTo(HashSet(descriptors.size)) { Bytes(it.getName()) }
        val options = Options()
        val persistedNames = try {
            listColumnFamilies(options, storePath)
        } finally {
            options.close()
        }

        persistedNames
            .filter { Bytes(it) !in configuredNames }
            .forEach { name -> descriptors += blockCache.retainedDescriptor(name, storeMeta.models) }
    }

    private fun retainedFamily(modelId: UInt, type: TableType): ColumnFamilyHandle? {
        val name = type.getName(modelId)
        return retainedColumnFamilyHandles.firstOrNull { it.getName().contentEquals(name) }
    }

    internal fun retainedUpdateHistory(modelId: UInt): ColumnFamilyHandle? = retainedFamily(modelId, UpdateHistory)

    internal fun historyForHardDelete(families: TableColumnFamilies): HistoricTableColumnFamilies? {
        if (families is HistoricTableColumnFamilies) return families
        fun retained(type: TableType) = retainedFamily(families.modelId, type)
        val table = retained(HistoricTable)
        val index = retained(HistoricIndex)
        val legacyUnique = retained(HistoricUnique)
        if (legacyUnique != null) {
            DBIterator(db.newIterator(legacyUnique, maintenanceReadOptions)).use { iterator ->
                iterator.seekToFirst()
                if (iterator.isValid()) throw StorageException(
                    "Complete the historical unique index upgrade before permanently deleting records for model ${families.modelId}",
                )
            }
        }
        val unique = retained(FramedHistoricUnique) ?: legacyUnique
        if (table == null && index == null && unique == null) return null
        if (table == null || index == null || unique == null) {
            throw StorageException("Incomplete retained history for model ${families.modelId}; recover its history namespaces before hard deletion")
        }
        return HistoricTableColumnFamilies(
            families.modelId, families.keyByteSize, families.model, families.keys, families.table, families.index,
            families.unique, families.replicationTombstones, families.updateHistory, BasicTableColumnFamilies(table, index, unique),
        )
    }

    override suspend fun compactReplicationTombstones(upToVersionInclusive: ULong) {
        check(currentTransaction(this) == null) { "Tombstone compaction cannot run inside a transaction" }
        for (columnFamilies in columnFamilyHandlesByDataModelIndex.values) {
            var nextStart: ByteArray? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                val next = withOpenNativeResources {
                    compactReplicationTombstonePage(columnFamilies, nextStart, upToVersionInclusive)
                }
                nextStart = next ?: break
            }
        }
    }

    private suspend fun compactReplicationTombstonePage(
        columnFamilies: TableColumnFamilies,
        start: ByteArray?,
        upToVersionInclusive: ULong,
    ): ByteArray? = withTransaction { transaction ->
        val keysToDelete = mutableListOf<ByteArray>()
        var lastKey: ByteArray? = null
        var scanned = 0
        transaction.getIterator(maintenanceReadOptions, columnFamilies.replicationTombstones).use { iterator ->
            start?.let(iterator::seek) ?: iterator.seekToFirst()
            while (iterator.isValid() && scanned < 256) {
                lastKey = iterator.key()
                scanned++
                if (lastKey.size == columnFamilies.keyByteSize &&
                    iterator.value().readReplicationTombstoneVersion() <= upToVersionInclusive
                ) {
                    keysToDelete += lastKey
                }
                iterator.next()
            }
        }
        for (key in keysToDelete) {
            val version = transaction.getForUpdate(defaultReadOptions, columnFamilies.replicationTombstones, key)
                ?.readReplicationTombstoneVersion() ?: continue
            if (version > upToVersionInclusive) continue
            val creation = readCreationVersion(transaction, columnFamilies, defaultReadOptions, key)
            if (creation == null) requireAbsentRecord(transaction, columnFamilies, key, defaultReadOptions)
            if ((columnFamilies.updateHistory != null || columnFamilies is HistoricTableColumnFamilies) &&
                (creation == null || creation > version)
            ) {
                transaction.recordHardDelete(columnFamilies, version, key, repair = true)
            }
            transaction.delete(columnFamilies.replicationTombstones, key)
        }
        transaction.commit()
        if (scanned == 256) lastKey?.let { it + byteArrayOf(0) } else null
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            physicalBackupMutex.withLock {
                physicalBackupState.value = -1
                cancelPendingMigrations("Datastore closing")
                try {
                    super.close()
                } finally {
                    // A native worker can be cancelled before its background migration finalizer runs.
                    // The default lease is process-local, so closing its owner can release it safely here.
                    defaultMigrationLease.releaseOwnedLeases()
                    releaseNativeResources()
                }
            }
        }
    }

    /** Close the datastore and wait for its workers. Call from outside the datastore's own callbacks. */
    fun closeResources() {
        check(physicalBackupState.compareAndSet(0, -1) || physicalBackupState.value == -1) {
            "Cannot close datastore resources during a backup or snapshot reservation; use suspend close()"
        }
        awaitResourceClose { close() }
    }

    private fun releaseNativeResources() {
        synchronized(synchronousNativeAccess) {
            if (resourcesClosed.getAndSet(true)) return@synchronized

            columnFamilyHandlesByDataModelIndex.values.forEach {
                it.close()
            }
            retainedColumnFamilyHandles.forEach { it.close() }
            db.close()
            blockCache.close()
            defaultWriteOptions.close()
            defaultReadOptions.close()
            sequentialReadOptions.close()
            maintenanceReadOptions.close()
            ownRocksDBOptions?.close()
            ownStatistics?.close()
        }
    }

    internal fun getColumnFamilies(dbIndex: UInt) =
        columnFamilyHandlesByDataModelIndex[dbIndex]
            ?: throw DefNotFoundException("DataModel definition not found for $dbIndex")

    internal fun getColumnFamilies(dataModel: IsRootDataModel) =
        getColumnFamilies(getDataModelId(dataModel))

    internal fun readStoredModelNamesById(): Map<UInt, String> =
        modelMetas.mapValues { it.value.name }

    /** Get the unique indexes for [dbIndex] and [uniqueHandle] */
    internal fun getUniqueIndices(dbIndex: UInt, uniqueHandle: ColumnFamilyHandle) =
        uniqueIndicesByDataModelIndex.value[dbIndex] ?: mergeUniqueReferences(
            declaredUniqueReferencesByModelId[dbIndex].orEmpty(),
            searchExistingUniqueIndices(uniqueHandle)
        ).also { existingDbUniques ->
            uniqueIndicesByDataModelIndex.value =
                uniqueIndicesByDataModelIndex.value.plus(dbIndex to existingDbUniques)
        }

    internal fun getUniqueIndices(dbIndex: UInt, uniqueHandle: ColumnFamilyHandle, transaction: Transaction): List<ByteArray> =
        if (transaction.atomicOwner) mergeUniqueReferences(
            declaredUniqueReferencesByModelId[dbIndex].orEmpty(),
            buildList {
                transaction.getIterator(maintenanceReadOptions, uniqueHandle).use { iterator ->
                    iterator.seekToFirst()
                    while (iterator.isValid()) {
                        val key = iterator.key()
                        if (key.isEmpty() || key[0] != 0.toByte()) break
                        add(key.copyOfRange(1, key.size))
                        iterator.next()
                    }
                }
            },
        ) else getUniqueIndices(dbIndex, uniqueHandle)

    internal fun createUniqueIndexIfNotExists(dbIndex: UInt, uniqueHandle: ColumnFamilyHandle, uniqueName: ByteArray, transaction: Transaction) {
        if (!transaction.atomicOwner) createUniqueIndexIfNotExists(dbIndex, uniqueHandle, uniqueName)
        else if (getUniqueIndices(dbIndex, uniqueHandle, transaction).none { it.contentEquals(uniqueName) }) {
            transaction.put(uniqueHandle, byteArrayOf(0, *uniqueName), EMPTY_ARRAY)
        }
    }

    /**
     * Checks if a unique index exists and creates it if not otherwise.
     * This is needed so delete knows which indexes to scan for values to delete.
     */
    internal fun createUniqueIndexIfNotExists(dbIndex: UInt, uniqueHandle: ColumnFamilyHandle, uniqueName: ByteArray) {
        val existingDbUniques = getUniqueIndices(dbIndex, uniqueHandle)
        val existingValue = existingDbUniques.find { it.contentEquals(uniqueName) }

        if (existingValue == null) {
            val uniqueReference = byteArrayOf(0, *uniqueName)
            db.put(uniqueHandle, uniqueReference, EMPTY_ARRAY)

            uniqueIndicesByDataModelIndex.value =
                uniqueIndicesByDataModelIndex.value.plus(
                    dbIndex to existingDbUniques.plus(uniqueName)
                )
        }
    }

    /** Search for existing unique indexes in the data store by [uniqueHandle] */
    private fun searchExistingUniqueIndices(
        uniqueHandle: ColumnFamilyHandle
    ) = buildList {
        DBIterator(db.newIterator(uniqueHandle, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            while (iterator.isValid()) {
                val key = iterator.key()
                if (key.isEmpty() || key[0] != 0.toByte()) {
                    break // break because it is not describing an index
                }
                this += key.copyOfRange(1, key.size)
                iterator.next()
            }
        }
    }

    override suspend fun receiptStorageStatistics(): ReceiptStorageStatistics = withContext(Dispatchers.IO) {
        var totals = ReceiptStorageStatistics()
        var start = TransactionReceiptPrefix
        do {
            val more = withSynchronousNativeResources {
                DBIterator(db.newIterator(transactionMetadataHandle, maintenanceReadOptions)).use { iterator ->
                    iterator.seek(start)
                    var count = 0
                    while (count++ < 256 && iterator.isValid()) {
                        val key = iterator.key()
                        if (!key.hasPrefix(TransactionReceiptPrefix)) return@use false
                        totals = totals.withEntry(key.size, iterator.value())
                        iterator.next()
                    }
                    if (!iterator.isValid()) return@use false
                    start = iterator.key()
                    true
                }
            }
            yield()
        } while (more)
        totals
    }

    override val atomicCapabilities: AtomicCapabilities = AtomicCapabilities(maxWorkBytes = MAX_ATOMIC_WORK_BYTES.toUInt())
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

    private fun retainedPrimaryTable(families: TableColumnFamilies): ColumnFamilyHandle? =
        (families as? HistoricTableColumnFamilies)?.historic?.table ?: retainedFamily(families.modelId, HistoricTable)

    private fun creationForDeletionEvidence(
        accessor: DBAccessor, families: TableColumnFamilies, options: ReadOptions, key: ByteArray,
    ): ULong? {
        val creation = readCreationVersion(accessor, families, options, key, ULong.MAX_VALUE)
        if (creation == null) requireAbsentRecord(accessor, families, key, options)
        return creation
    }

    internal fun requireAbsentRecord(
        accessor: DBAccessor, families: TableColumnFamilies, key: ByteArray, options: ReadOptions,
    ) {
        checkRecordDirectory(key, directoryPresent = false, { hasPrimaryRecordRows(accessor, families, key, options) })
    }

    private fun DBIterator.hasRowsFor(key: ByteArray): Boolean {
        seek(key)
        return isValid() && key().matchesRangePart(0, key)
    }

    internal fun hasPrimaryRecordRows(
        accessor: DBAccessor, families: TableColumnFamilies, key: ByteArray, options: ReadOptions = defaultReadOptions,
    ): Boolean {
        fun hasRows(table: ColumnFamilyHandle, readOptions: ReadOptions) =
            accessor.getIterator(readOptions, table).use { it.hasRowsFor(key) }
        return hasRows(families.table, options) || retainedPrimaryTable(families)?.let { table ->
            val historicalOptions = if (families !is HistoricTableColumnFamilies && options === defaultReadOptions) maintenanceReadOptions else options
            hasRows(table, historicalOptions)
        } == true
    }

    private fun verifyAbsentRestoreKeys(accessor: DBAccessor, families: TableColumnFamilies, options: ReadOptions, keys: List<Key<*>>, creations: Map<out Key<*>, ULong> = emptyMap()) {
        for (key in keys) {
            val creation = creations[key] ?: continue
            val deletion = accessor.get(families.replicationTombstones, options, key.bytes)?.readReplicationTombstoneVersion()
            val retained = accessor.get(families.model, options, retainedRestoreDeletionKey(key.bytes))?.readReplicationTombstoneVersion()
            checkRestoreCreationVersion(key, creation, deletion?.let { maxOf(it, retained ?: it) } ?: retained)
        }
        val tables = listOfNotNull(families.table, retainedPrimaryTable(families))
        for (table in tables) accessor.getIterator(options, table).use { rows ->
            for (key in keys) {
                checkRecordDirectory(key.bytes, directoryPresent = false, { rows.hasRowsFor(key.bytes) })
            }
        }
    }

    override suspend fun processRestoreVersionRequest(request: RestoreVersionRequest) {
        val transaction = Transaction(this).also { it.atomicOwner = true }
        val atomic = AtomicMutationContext(this, transaction)
        val versionBytes = HLC.toStorageBytes(HLC(request.version))
        try {
            RocksDBReadContext.create(db, transaction).use { readContext ->
                withContext(atomic) {
                    applyRestoreVersion(request,
                        read = { model, key ->
                            val response = CompletableDeferred<ValuesResponse<IsRootDataModel>>()
                            val getRequest = model.get(key, filterSoftDeleted = false)
                            processGetRequest(StoreAction(getRequest, response), readContext)
                            response.await().values.singleOrNull().also { current ->
                                if (current == null) verifyAbsentRestoreKeys(transaction, getColumnFamilies(model),
                                    readContext.sequentialReadOptions, listOf(key),
                                    request.creationVersion(model, key)?.let { mapOf(key to it) }.orEmpty())
                            }
                        },
                        clearUnique = { claims -> claims.forEach { claim ->
                            val id = getDataModelId(claim.model)
                            val families = getColumnFamilies(id)
                            for (value in mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)) {
                                val reference = claim.qualifier + value
                                val existing = transaction.get(families.unique, defaultReadOptions, reference)
                                if (existing?.size == 8 + claim.key.size && existing.copyOfRange(8, existing.size).contentEquals(claim.key.bytes)) {
                                    deleteUniqueIndexValue(transaction, families, claim.qualifier, value, 0, value.size, versionBytes)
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
                            val families = getColumnFamilies(id)
                            val candidates = mapUniqueValueByteCandidates(id, claim.qualifier, claim.encodedValue)
                            for (value in candidates) {
                                val existing = transaction.get(families.unique, defaultReadOptions, claim.qualifier + value)
                                if (existing != null && (existing.size != 8 + claim.key.size || !existing.copyOfRange(8, existing.size).contentEquals(claim.key.bytes))) {
                                    throw RequestException("Restore conflicts with existing unique ownership")
                                }
                            }
                            setUniqueIndexValue(families, transaction, claim.qualifier + candidates.first(), claim.qualifier.size, versionBytes, claim.key)
                        } },
                        installHistoryAllocations = { allocations ->
                            allocations.forEachHistoryAllocation { model, key, reference, maximum ->
                                val families = getColumnFamilies(model)
                                writeIncrementingMapMaximum(transaction, families, key.bytes, reference, versionBytes, maximum.bytes, fromArchive = true)
                            }
                        },
                    )
                }
            }
            for ((key, firstVersion) in request.stateCreationVersions) {
                val families = getColumnFamilies(request.dataModel)
                setCreatedVersion(transaction, families, key, HLC.toStorageBytes(HLC(firstVersion)))
                val collector = StateBackupAllocationCollector(request.dataModel)
                for ((reference, maximum) in request.stateAllocations[key].orEmpty()) {
                    val metadataKey = incrementingMapWatermarkPrefix(families.modelId, key.bytes) + reference.bytes
                    transaction.get(families.model, defaultReadOptions, metadataKey)?.let { collector.add(reference.bytes, it) }
                    collector.add(reference.bytes, maximum.bytes)
                }
                for ((reference, maximum) in collector.snapshot()) transaction.put(families.model,
                    incrementingMapWatermarkPrefix(families.modelId, key.bytes) + reference.bytes, maximum.bytes)
                transaction.put(families.model, legacyIncrementingMapProofKey(families.modelId, key.bytes), byteArrayOf(1))
            }
            for (model in request.targets.keys) {
                val family = getColumnFamilies(getDataModelId(model)).model
                val current = transaction.get(family, defaultReadOptions, modelHlcWatermarkKey)?.readVersionBytesIfExact() ?: 0uL
                if (request.version > current) transaction.put(family, modelHlcWatermarkKey, versionBytes)
            }
            transaction.atomicOwner = false
            transaction.commit()
            observeCommittedVersion(request.version)
            val creation = RestoreCreationContext(request)
            publishCommittedTransactionUpdates { atomic.updates.forEach { emitFlowUpdate(creation.withCreationVersion(it)) } }
        } finally {
            uniqueIndicesByDataModelIndex.update { it - request.targets.keys.map(::getDataModelId).toSet() }
            transaction.close()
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

    private suspend fun processTransaction(request: TransactionRequest, version: HLC?, origin: Uuid? = null): TransactionResponse {
        val codec = AtomicReceiptCodec(dataModelsById)
        val receiptKey = TransactionReceiptPrefix + request.transactionId.encodeToByteArray()
        val originKey = origin?.let { transactionReceiptOriginKey(request.transactionId) }
        val transaction = Transaction(this).apply { atomicOwner = true }
        val atomic = AtomicMutationContext(this, transaction)
        var committed = false
        try {
            if (version == null && originKey != null &&
                transaction.get(transactionMetadataHandle, defaultReadOptions, originKey)?.contentEquals(requireNotNull(origin).toByteArray()) != true
            ) return transactionReceiptUnavailable()
            transaction.get(transactionMetadataHandle, defaultReadOptions, receiptKey)?.let { receipt ->
                val fingerprints = codec.transactionFingerprints(request, receipt)
                return codec.replayTransaction(openTransactionReceipt(receipt, request.transactionId, fieldEncryptionProvider,
                    fingerprints.current), fingerprints, request)
            }
            if (version == null) return transactionReceiptUnavailable()
            val fingerprint = if (request.commit) codec.transactionFingerprint(request) else null
            val revision = Bytes(transaction.get(transactionMetadataHandle, defaultReadOptions, TransactionRevisionKey)
                ?: byteArrayOf(0))
            val executionVersion = if (request.commit) version else HLC(request.stagingVersion ?: version.timestamp)
            val result = RocksDBReadContext.create(db, transaction).use { readContext ->
                withContext(atomic) {
                    applyTransactionMembers(request, revision, executionVersion) { member, memberVersion ->
                        val response = CompletableDeferred<IsResponse>()
                        val action = StoreAction(member, response)
                        @Suppress("UNCHECKED_CAST")
                        when (member) {
                            is AddRequest<*> -> processAddRequest(memberVersion, action as AnyAddStoreAction)
                            is ChangeRequest<*> -> processChangeRequest(memberVersion, action as AnyChangeStoreAction)
                            is DeleteRequest<*> -> processDeleteRequest(memberVersion, action as AnyDeleteStoreAction, Cache.forRequest())
                            is GetRequest<*> -> processGetRequest(action as AnyGetStoreAction, readContext)
                            is ScanRequest<*> -> processScanRequest(action as AnyScanStoreAction, readContext)
                            else -> error("Invalid transaction member")
                        }
                        response.await() as IsDataModelResponse<*>
                    }
                }
            }
            if (fingerprint != null) {
                val receipt = protectTransactionReceipt(
                    codec.transactionReceipt(fingerprint, result, request), request.transactionId,
                    requireNotNull(result.version), fieldEncryptionProvider,
                    sensitiveReferencePrefixesByModelId.values.any { it.isNotEmpty() },
                )
                transaction.put(transactionMetadataHandle, receiptKey, receipt)
                if (originKey != null) transaction.put(transactionMetadataHandle, originKey, requireNotNull(origin).toByteArray())
                val committedVersion = requireNotNull(result.version)
                val watermark = HLC.toStorageBytes(HLC(committedVersion))
                transaction.put(transactionMetadataHandle, TransactionReceiptWatermarkKey, watermark)
                for ((model, keys) in request.mutationKeys()) {
                    if (keys.isEmpty()) continue
                    transaction.put(
                        getColumnFamilies(getDataModelId(model)).model,
                        modelHlcWatermarkKey,
                        watermark,
                    )
                }
                transaction.atomicOwner = false
                transaction.commit()
                committed = true
                val affectedIds = request.requests.map { getDataModelId(it.dataModel) }.toSet()
                uniqueIndicesByDataModelIndex.update { it - affectedIds }
                observeCommittedVersion(committedVersion)
                publishCommittedTransactionUpdates { atomic.updates.forEach { emitFlowUpdate(it) } }
            }
            return result
        } catch (abort: TransactionAbort) {
            return if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response
        } catch (abort: AtomicAbort) {
            return if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response.asTransactionResponse()
        } finally {
            transaction.close()
        }
    }

    internal suspend fun emitUpdate(updateToEmit: Update<*>?) {
        if (updateToEmit != null) {
            currentAtomicContext(this)?.let { it.updates += updateToEmit; return }
            emitFlowUpdate(updateToEmit)
        }
    }

    internal suspend fun emitUpdates(updatesToEmit: List<Update<*>>) {
        currentAtomicContext(this)?.let { it.updates += updatesToEmit; return }
        updatesToEmit.forEach { emitFlowUpdate(it) }
    }

    internal fun encryptValueIfSensitive(modelId: UInt, key: ByteArray, reference: ByteArray, value: ByteArray): ByteArray {
        if (!isSensitiveReference(modelId, reference)) return value
        val provider = fieldEncryptionProvider as? ContextualFieldEncryptionProvider
            ?: throw RequestException("No contextual fieldEncryptionProvider configured for sensitive property write")
        val encrypted = runProviderBlocking { provider.encrypt(FieldEncryptionContext(modelId, key, reference), value) }
        return FieldEncryptionEnvelope.Contextual.magic + encrypted
    }

    internal fun decryptValueIfNeeded(modelId: UInt, key: ByteArray, reference: ByteArray, value: ByteArray): ByteArray =
        decryptValueIfNeeded(modelId, key, reference, value, 0, value.size)

    internal fun decryptValueIfNeeded(
        modelId: UInt,
        key: ByteArray,
        reference: ByteArray,
        value: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        if (!isSensitiveReference(modelId, reference)) {
            return if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
        }
        val envelope = FieldEncryptionEnvelope.fromSensitiveValue(value, offset, length)
            ?: return if (offset == 0 && length == value.size) value else value.copyOfRange(offset, offset + length)
        val provider = fieldEncryptionProvider
            ?: throw RequestException("Encrypted value encountered but no fieldEncryptionProvider configured")
        val payloadOffset = offset + envelope.magic.size
        val payloadLength = length - envelope.magic.size
        return when (envelope) {
            FieldEncryptionEnvelope.Legacy -> runProviderBlocking { provider.decrypt(value, payloadOffset, payloadLength) }
            FieldEncryptionEnvelope.Contextual -> {
                val contextualProvider = provider as? ContextualFieldEncryptionProvider
                    ?: throw RequestException("Contextual encrypted value encountered but no contextual fieldEncryptionProvider configured")
                runProviderBlocking { contextualProvider.decrypt(FieldEncryptionContext(modelId, key, reference), value, payloadOffset, payloadLength) }
            }
        }
    }

    internal fun hasSensitiveFields(modelId: UInt): Boolean =
        !sensitiveReferencePrefixesByModelId[modelId].isNullOrEmpty()

    /** Avoid encoding context metadata for models with no sensitive qualifiers. */
    internal inline fun <T> withDecryptedValueIfNeeded(
        modelId: UInt,
        key: () -> ByteArray,
        reference: () -> ByteArray,
        value: ByteArray,
        offset: Int = 0,
        length: Int = value.size - offset,
        handle: (ByteArray, Int, Int) -> T,
    ): T = if (!hasSensitiveFields(modelId)) {
        handle(value, offset, length)
    } else {
        withDecryptedValueIfNeeded(modelId, key(), reference(), value, offset, length, handle)
    }

    internal inline fun <T> withDecryptedValueIfNeeded(
        modelId: UInt,
        key: ByteArray,
        reference: ByteArray,
        value: ByteArray,
        offset: Int = 0,
        length: Int = value.size - offset,
        handle: (ByteArray, Int, Int) -> T
    ): T {
        if (!isSensitiveReference(modelId, reference) || FieldEncryptionEnvelope.fromSensitiveValue(value, offset, length) == null) {
            return handle(value, offset, length)
        }
        val decrypted = decryptValueIfNeeded(modelId, key, reference, value, offset, length)
        return handle(decrypted, 0, decrypted.size)
    }

    internal fun mapUniqueValueBytes(modelId: UInt, reference: ByteArray, value: ByteArray): ByteArray {
        if (!isSensitiveUniqueReference(modelId, reference)) return value
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runProviderBlocking { tokenProvider.deriveDeterministicToken(modelId, reference, value) }
    }

    internal fun mapUniqueValueByteCandidates(
        modelId: UInt,
        reference: ByteArray,
        value: ByteArray,
    ): List<ByteArray> {
        if (!isSensitiveUniqueReference(modelId, reference)) return listOf(value)
        val tokenProvider = fieldEncryptionProvider as? SensitiveIndexTokenProvider
            ?: throw RequestException("Sensitive unique property requires SensitiveIndexTokenProvider")
        return runProviderBlocking {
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
        return runProviderBlocking {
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
        return runProviderBlocking { tokenProvider.deriveDeterministicToken(modelId, reference, value, offset, length) }
    }

    private fun <T> runProviderBlocking(block: suspend () -> T): T =
        runBlocking(requireNotNull(coroutineContext[Job])) { block() }

    private fun isSensitiveReference(modelId: UInt, reference: ByteArray): Boolean =
        sensitiveReferencePrefixesByModelId[modelId]?.any { prefix -> reference.hasPrefix(prefix) } == true

    private fun isSensitiveUniqueReference(modelId: UInt, reference: ByteArray): Boolean =
        sensitiveUniqueReferencesByModelId[modelId]?.any { it.contentEquals(reference) } == true

    private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    private suspend fun <T> withOpenNativeResources(block: suspend () -> T): T =
        physicalBackupMutex.withLock {
            check(physicalBackupState.compareAndSet(0, 1)) { "Datastore is closed" }
            try {
                block()
            } finally {
                physicalBackupState.value = 0
            }
        }

    internal suspend fun <T> withPhysicalBackup(block: (OptimisticTransactionDB, String, String) -> T): T =
        withOpenNativeResources {
            storeMetaMutex.withLock {
                check(storeInitializationReady.isCompleted && !resourcesClosed.value) { "Datastore is not ready" }
                check(!anyPendingMigration { it.isNotEmpty() } && pendingMigrationsInternal().isEmpty() && indexKeyFormatReady.value) {
                    "Finish schema and index migrations before creating a physical backup"
                }
                val metadata = requireNotNull(File.readText("$storePath/MARYK_META.yml", 4 * 1024 * 1024)) {
                    "Missing or oversized Maryk store metadata"
                }
                check(parseStoreMeta(metadata) == storeMeta) { "Maryk metadata changed outside the datastore" }
                block(db, storePath, metadata)
            }
        }

    internal fun <T> withSynchronousNativeResources(block: () -> T): T = synchronized(synchronousNativeAccess) {
        check(!resourcesClosed.value) { "Datastore is closed" }
        block()
    }

    /** Call while the store is open; counters are cumulative and are not reset by sampling. */
    fun diagnostics(): RocksDBDiagnostics = withSynchronousNativeResources {
        val memory = approximateMemoryUsage(listOf(db), listOf(blockCache.cache))
        fun sum(property: String) = columnFamilyHandles.sumOf { db.getLongProperty(it, property) }
        val counters = ownStatistics?.let { statistics ->
            mapOf(
                "blockCacheHits" to statistics.getTickerCount(TickerType.BLOCK_CACHE_HIT),
                "blockCacheMisses" to statistics.getTickerCount(TickerType.BLOCK_CACHE_MISS),
                "walSyncs" to statistics.getTickerCount(TickerType.WAL_FILE_SYNCED),
                "writeStallMicros" to statistics.getTickerCount(TickerType.STALL_MICROS),
            )
        } ?: emptyMap()
        RocksDBDiagnostics(
            blockCacheCapacityBytes = tuning.blockCacheBytes,
            blockCacheUsageBytes = blockCache.cache.getUsage(),
            blockCachePinnedBytes = blockCache.cache.getPinnedUsage(),
            memtableBytes = memory.getValue(MemoryUsageType.kMemTableTotal),
            unflushedMemtableBytes = memory.getValue(MemoryUsageType.kMemTableUnFlushed),
            tableReaderBytes = memory.getValue(MemoryUsageType.kTableReadersTotal),
            pendingCompactionBytes = sum("rocksdb.estimate-pending-compaction-bytes"),
            immutableMemtables = sum("rocksdb.num-immutable-mem-table"),
            writeStopped = columnFamilyHandles.any { db.getLongProperty(it, "rocksdb.is-write-stopped") != 0L },
            memtableBudgetManaged = managesMemtableBudget,
            counters = counters,
        )
    }

    /** Returns the engine version and live settings for each open column family. */
    fun configurationDiagnostics(): RocksDBConfigurationDiagnostics = withSynchronousNativeResources {
        RocksDBConfigurationDiagnostics(rocksDBVersion(), ROCKSDB_SST_FORMAT, columnFamilyHandles.map { it.readConfiguration() })
    }

    /** Samples disk inventories on the IO dispatcher without scanning application records. */
    suspend fun storageDiagnostics(): RocksDBStorageDiagnostics = withContext(Dispatchers.IO) {
        withOpenNativeResources {
            val files = db.getLiveFilesMetaData()
            val logs = db.getSortedWalFiles()
            RocksDBStorageDiagnostics(
                liveSstFiles = files.size,
                liveSstBytes = files.sumOf { it.size() },
                liveSstBytesByLevel = files.groupBy { it.level() }.mapValues { (_, levelFiles) -> levelFiles.sumOf { it.size() } },
                walFiles = logs.size,
                walBytes = logs.sumOf { it.sizeFileBytes() },
            )
        }
    }

    /** Checks the SST files currently owned by RocksDB; corruption is reported as an exception. */
    suspend fun verifyStorageChecksums() = withContext(Dispatchers.IO) {
        withOpenNativeResources { db.verifyChecksum() }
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

    override fun assertModelReady(dataModelId: UInt) {
        if (!indexKeyFormatReady.value) {
            throw MigrationException("RocksDB index key format migration is pending")
        }
        assertModelReadyForMigrations(dataModelId)
    }

    override suspend fun assertRequestModelReady(dataModelId: UInt) {
        val migrationRequest = currentCoroutineContext()[RocksDBMigrationRequestContext]
        if (migrationRequest?.owner === this && migrationRequest.modelId == dataModelId) {
            if (!indexKeyFormatReady.value) {
                throw MigrationException("RocksDB index key format migration is pending")
            }
            return
        }
        assertModelReady(dataModelId)
    }

    override suspend fun assertReferencedModelsReady(request: IsFetchRequest<*, *>) {
        if (!anyPendingMigration { it.isNotEmpty() }) return
        for (model in request.referencedFilterModels()) {
            val id = dataModelIdsByString[model.Meta.name] ?: continue
            assertRequestModelReady(id)
        }
    }

    companion object {
        suspend fun open(
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            relativePath: String,
            dataModelsById: Map<UInt, IsRootDataModel>,
            rocksDBOptions: DBOptions? = null,
            onlyCheckModelVersion: Boolean = false,
            migrationConfiguration: MigrationConfiguration<RocksDBDataStore> = MigrationConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<RocksDBDataStore>? = null,
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
        ): RocksDBDataStore {
            return open(
                tuning = RocksDBTuning(), keepAllVersions = keepAllVersions,
                keepUpdateHistoryIndex = keepUpdateHistoryIndex, relativePath = relativePath,
                dataModelsById = dataModelsById, rocksDBOptions = rocksDBOptions,
                onlyCheckModelVersion = onlyCheckModelVersion, migrationConfiguration = migrationConfiguration,
                versionUpdateHandler = versionUpdateHandler, fieldEncryptionProvider = fieldEncryptionProvider,
                maxConcurrentReads = maxConcurrentReads,
            )
        }

        suspend fun open(
            tuning: RocksDBTuning,
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            relativePath: String,
            dataModelsById: Map<UInt, IsRootDataModel>,
            rocksDBOptions: DBOptions? = null,
            onlyCheckModelVersion: Boolean = false,
            migrationConfiguration: MigrationConfiguration<RocksDBDataStore> = MigrationConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<RocksDBDataStore>? = null,
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
        ): RocksDBDataStore {
            return open(
                tableConfiguration = RocksDBTableConfiguration(), tuning = tuning,
                keepAllVersions = keepAllVersions, keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                relativePath = relativePath, dataModelsById = dataModelsById, rocksDBOptions = rocksDBOptions,
                onlyCheckModelVersion = onlyCheckModelVersion, migrationConfiguration = migrationConfiguration,
                versionUpdateHandler = versionUpdateHandler, fieldEncryptionProvider = fieldEncryptionProvider,
                maxConcurrentReads = maxConcurrentReads,
            )
        }

        suspend fun open(
            tableConfiguration: RocksDBTableConfiguration,
            tuning: RocksDBTuning = RocksDBTuning(),
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            relativePath: String,
            dataModelsById: Map<UInt, IsRootDataModel>,
            rocksDBOptions: DBOptions? = null,
            onlyCheckModelVersion: Boolean = false,
            migrationConfiguration: MigrationConfiguration<RocksDBDataStore> = MigrationConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<RocksDBDataStore>? = null,
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
        ): RocksDBDataStore {
            return open(
                writeDurability = RocksDBWriteDurability.AsyncWal,
                tableConfiguration = tableConfiguration, tuning = tuning,
                keepAllVersions = keepAllVersions, keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                relativePath = relativePath, dataModelsById = dataModelsById, rocksDBOptions = rocksDBOptions,
                onlyCheckModelVersion = onlyCheckModelVersion, migrationConfiguration = migrationConfiguration,
                versionUpdateHandler = versionUpdateHandler, fieldEncryptionProvider = fieldEncryptionProvider,
                maxConcurrentReads = maxConcurrentReads,
            )
        }

        /** The durability choice applies to this open instance and is independent of the stored format. */
        suspend fun open(
            writeDurability: RocksDBWriteDurability,
            tableConfiguration: RocksDBTableConfiguration = RocksDBTableConfiguration(),
            tuning: RocksDBTuning = RocksDBTuning(),
            keepAllVersions: Boolean = true,
            keepUpdateHistoryIndex: Boolean = false,
            relativePath: String,
            dataModelsById: Map<UInt, IsRootDataModel>,
            rocksDBOptions: DBOptions? = null,
            onlyCheckModelVersion: Boolean = false,
            migrationConfiguration: MigrationConfiguration<RocksDBDataStore> = MigrationConfiguration(),
            versionUpdateHandler: VersionUpdateHandler<RocksDBDataStore>? = null,
            fieldEncryptionProvider: FieldEncryptionProvider? = null,
            maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
        ): RocksDBDataStore {
            require(tableConfiguration.persistentCache?.isOwningHandle() != false) { "Persistent cache is closed" }
            val tableSnapshot = tableConfiguration.copy(compressionPerLevel = tableConfiguration.compressionPerLevel.toList())
            return RocksDBDataStore(
                keepAllVersions = keepAllVersions,
                keepUpdateHistoryIndex = keepUpdateHistoryIndex,
                relativePath = relativePath,
                dataModelsById = dataModelsById,
                rocksDBOptions = rocksDBOptions,
                onlyCheckModelVersion = onlyCheckModelVersion,
                migrationConfiguration = migrationConfiguration,
                versionUpdateHandler = versionUpdateHandler,
                fieldEncryptionProvider = fieldEncryptionProvider,
                maxConcurrentReads = maxConcurrentReads,
                tuning = tuning,
                tableConfiguration = tableSnapshot,
                writeDurability = writeDurability,
            ).apply {
                try {
                    initAsync()
                } catch (e: Throwable) {
                    this.close()
                    throw e
                }
            }
        }

    }
}

private val SnapshotVersionWatermarkKey = "maryk.history/snapshot-watermark".encodeToByteArray()
internal val TransactionReceiptWatermarkKey = "maryk.storage/transaction-receipt-watermark".encodeToByteArray()
internal val RestoreDeletionBackfillKey = "maryk.history/restore-deletion-backfill-v1".encodeToByteArray()
private const val INDEX_FORMAT_MIGRATION_DELETE_BATCH_SIZE = 1024
private const val DEFAULT_MAX_CONCURRENT_READS = 4
private const val REPLICATION_TOMBSTONES_BACKFILLED = 2
private const val HISTORY_CLOCK_REPAIRED = 16
