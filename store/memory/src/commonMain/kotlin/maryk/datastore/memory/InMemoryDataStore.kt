package maryk.datastore.memory

import maryk.datastore.shared.HistoryAllocationCollector
import maryk.datastore.shared.HistoryAllocationsRequest
import maryk.datastore.shared.HistoryAllocationsResponse
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.HistoryBackupAllocations
import maryk.datastore.shared.asTransactionRequest
import maryk.datastore.shared.mergeStateAllocation
import maryk.datastore.shared.StateBackupAllocationCollector
import maryk.datastore.shared.incrementingMapKeysForQualifier
import maryk.datastore.shared.encodeIncrementingMapMaximum

import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreCreationContext
import maryk.datastore.shared.applyRestoreVersion
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.query.requests.get
import maryk.core.exceptions.StorageException
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.RetainedDeletedHistoryRequest
import maryk.datastore.shared.RetainedDeletedHistoryResponse
import maryk.datastore.shared.RetainedDeletedHistorySource
import maryk.datastore.shared.VerifyRestoreTargetAbsenceRequest
import maryk.datastore.shared.VerifyRestoreTargetAbsenceResponse
import maryk.datastore.shared.VerifyRestoreTargetEmptyRequest
import maryk.datastore.shared.VerifyRestoreTargetEmptyResponse
import maryk.datastore.shared.checkRestoreCreationVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.shared.mayContainUniqueValues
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
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.memory.processors.AnyAddStoreAction
import maryk.datastore.memory.processors.AnyChangeStoreAction
import maryk.datastore.memory.processors.AnyDeleteStoreAction
import maryk.datastore.memory.processors.AnyGetChangesStoreAction
import maryk.datastore.memory.processors.AnyGetStoreAction
import maryk.datastore.memory.processors.AnyGetUpdatesStoreAction
import maryk.datastore.memory.processors.AnyProcessUpdateResponseStoreAction
import maryk.datastore.memory.processors.AnyScanChangesStoreAction
import maryk.datastore.memory.processors.AnyScanStoreAction
import maryk.datastore.memory.processors.AnyScanUpdateHistoryStoreAction
import maryk.datastore.memory.processors.AnyScanUpdatesStoreAction
import maryk.datastore.memory.processors.processAddRequest
import maryk.datastore.memory.processors.processAdditionUpdate
import maryk.datastore.memory.processors.processChangeRequest
import maryk.datastore.memory.processors.processChangeUpdate
import maryk.datastore.memory.processors.processDeleteRequest
import maryk.datastore.memory.processors.processDeleteUpdate
import maryk.datastore.memory.processors.processGetChangesRequest
import maryk.datastore.memory.processors.processGetRequest
import maryk.datastore.memory.processors.processGetUpdatesRequest
import maryk.datastore.memory.processors.processInitialChangesUpdate
import maryk.datastore.memory.processors.processScanChangesRequest
import maryk.datastore.memory.processors.processScanRequest
import maryk.datastore.memory.processors.processScanUpdateHistoryRequest
import maryk.datastore.memory.processors.processScanUpdatesRequest
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.DeletedValue
import maryk.datastore.memory.records.DataStore
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.applyTransactionMembers
import maryk.datastore.shared.asAtomicResponse
import maryk.datastore.shared.asTransactionResponse
import maryk.datastore.shared.mutationKeys
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.IsDataModelResponse
import kotlin.uuid.Uuid
import maryk.core.properties.types.Bytes
import maryk.datastore.shared.rejectAtomicLimit
import maryk.datastore.shared.TransactionAbort
import maryk.datastore.shared.AtomicAbort
import maryk.datastore.shared.MAX_ATOMIC_STAGED_NODES
import kotlinx.coroutines.flow.MutableStateFlow
import maryk.datastore.shared.ReceiptStorageStatistics
import maryk.datastore.shared.ReceiptStorageStatisticsSource
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.RequestExecutionKind
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requestExecutionKind
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.requireSafeUpdateVersion

/**
 * DataProcessor that stores all data changes in local memory.
 * Very useful for tests.
 */
private data class CompactReplicationTombstonesRequest(
    override val dataModel: IsRootDataModel,
    val upToVersionInclusive: ULong,
) : IsStoreRequest<IsRootDataModel, CompactReplicationTombstonesResponse>

private object CompactReplicationTombstonesResponse : IsResponse

private typealias CompactReplicationTombstonesStoreAction = StoreAction<
    IsRootDataModel,
    CompactReplicationTombstonesRequest,
    CompactReplicationTombstonesResponse,
>

class InMemoryDataStore private constructor(
    override val keepAllVersions: Boolean = false,
    override val keepUpdateHistoryIndex: Boolean = false,
    dataModelsById: Map<UInt, IsRootDataModel>,
) : AbstractDataStore(dataModelsById, Dispatchers.Default.limitedParallelism(1)), SnapshotVersionProvider, ReplicationTombstoneCompactor, HistoryBackupAllocationSource, RestoreTargetCreationVerifier, RetainedDeletedHistorySource, ReceiptStorageStatisticsSource {

    override val sharesResidentStrings: Boolean get() = true
    private val receiptTotals = MutableStateFlow(ReceiptStorageStatistics())

    override suspend fun receiptStorageStatistics() = receiptTotals.value

    override val atomicCapabilities: AtomicCapabilities = AtomicCapabilities(maxStagedNodes = MAX_ATOMIC_STAGED_NODES.toUInt())
    override val supportsAtomicRequests: Boolean = true
    override val hasAuthoritativeLiveNotices: Boolean get() = true
    private val atomicDataStores = mutableMapOf<UInt, DataStore<*>>()
    private data class StoredReceipt(val bytes: ByteArray, val origin: Uuid?)
    private val atomicReceipts = mutableMapOf<String, StoredReceipt>()

    override suspend fun close() = withContext(NonCancellable) {
        if (!startClosingDataStore()) return@withContext
        cancelAndJoinDataStoreScope()
        atomicDataStores.clear()
        atomicReceipts.clear()
        receiptTotals.value = ReceiptStorageStatistics()
    }

    override val transactionCapabilities = TransactionCapabilities(atomicCapabilities)
    override val transactionReceiptStoreId: String = Uuid.random().toString()
    private var transactionRevision = freshTransactionRevision()

    override val supportsStateBackup = true

    override suspend fun retainedDeletedLifetimes(model: IsRootDataModel, offset: Int) =
        execute(RetainedDeletedHistoryRequest(model, offset)).lifetimes

    override suspend fun readHistoryAllocations(
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        creationVersion: ULong,
        toVersion: ULong,
        maxVersions: UInt,
    ): HistoryBackupAllocations = execute(HistoryAllocationsRequest(model, key, creationVersion, toVersion, maxVersions)).allocations

    override val supportsVersionedRestore = true
    override val supportsRestoreTargetEmptiness = true

    override suspend fun verifyEmptyRestoreTarget(model: IsRootDataModel) {
        execute(VerifyRestoreTargetEmptyRequest(model))
    }

    override suspend fun processRestoreVersionRequest(request: RestoreVersionRequest) {
        val target = request.targets.entries.singleOrNull()
        if (request.stateCreationVersions.isEmpty() && request.historyAllocations.isEmpty() && target != null && target.value.size == 1 &&
            target.key.Meta.indexes.isNullOrEmpty() && !target.key.mayContainUniqueValues()
        ) {
            restoreUnindexedRecord(request, target.key, target.value.single())
            return
        }
        var nodes = 0L
        val budget: (Int) -> Unit = { count ->
            nodes += count
            if (nodes > MAX_ATOMIC_STAGED_NODES) rejectAtomicLimit("stagedNodes", MAX_ATOMIC_STAGED_NODES.toULong(), nodes.toULong())
        }
        val staged = request.targets.map { (model, keys) ->
            val id = getDataModelId(model)
            @Suppress("UNCHECKED_CAST")
            val original = atomicDataStores[id] as? DataStore<IsRootDataModel>
            id to (original?.copyForAtomic(keys.map { Bytes(it.bytes) }.toSet(), budget)
                ?: DataStore<IsRootDataModel>(keepAllVersions, keepUpdateHistoryIndex, model))
        }.toMap()
        val fetcher: (IsRootDataModel) -> DataStore<IsRootDataModel> = { staged.getValue(getDataModelId(it)) }
        val updates = mutableListOf<Update<*>>()
        val version = HLC(request.version)
        applyRestoreVersion(request,
            read = { model, key ->
                val response = CompletableDeferred<ValuesResponse<IsRootDataModel>>()
                processGetRequest(StoreAction(model.get(key, filterSoftDeleted = false), response), fetcher)
                val record = response.await().values.singleOrNull()
                if (record == null && request.stateCreationVersions.isEmpty()) {
                    verifyHistoryRestoreCreation(fetcher(model), model, key, request.version)
                }
                record
            },
            clearUnique = { claims -> claims.forEach { claim ->
                val data = fetcher(claim.model)
                data.getByKey(claim.key.bytes)?.let { data.removeFromUniqueIndex(it, claim.qualifier, claim.value, version) }
            } },
            apply = { update ->
                val response = CompletableDeferred<ProcessResponse<IsRootDataModel>>()
                processInitialChangesUpdate(StoreAction(update, response), fetcher) { updates += it }
                response.await()
            },
            installUnique = { claims -> claims.forEach { claim ->
                val data = fetcher(claim.model)
                val record = requireNotNull(data.getByKey(claim.key.bytes))
                data.validateUniqueNotExists(DataRecordValue(claim.qualifier, claim.value, version), record)
                data.addToUniqueIndex(record, claim.qualifier, claim.value, version)
            } },
            installHistoryAllocations = { allocations ->
                for ((model, records) in allocations) {
                    val data = fetcher(model)
                    for ((key, allocation) in records) {
                        val record = data.getByKey(key.bytes) ?: throw RequestException("History allocation record is missing")
                        val maxima = allocation.maxima
                        val atVersion = record.restoredAllocationHistory[request.version].orEmpty().toMutableMap()
                        val lifetime = record.stateAllocations.toMutableMap()
                        for ((reference, maximum) in maxima) {
                            atVersion[reference] = mergeStateAllocation(model, reference, atVersion[reference], maximum)
                            lifetime[reference] = mergeStateAllocation(model, reference, lifetime[reference], maximum)
                        }
                        record.restoredAllocationHistory = record.restoredAllocationHistory + (request.version to atVersion)
                        record.stateAllocations = lifetime
                    }
                }
            },
        )
        if (request.stateCreationVersions.isNotEmpty()) {
            val data = fetcher(request.dataModel)
            for ((key, firstVersion) in request.stateCreationVersions) {
                val index = data.records.binarySearch { it.key compareTo key }
                check(index >= 0)
                data.records[index].firstVersion = HLC(firstVersion)
                data.records[index].stateAllocations = request.stateAllocations[key].orEmpty()
            }
        }
        staged.values.forEach { it.finishAtomicCopy() }
        atomicDataStores.putAll(staged)
        val creation = RestoreCreationContext(request)
        publishRestoredVersion(request.version, updates.map { creation.withCreationVersion(it) })
    }

    /** Ordinary record processors validate staged cells before committing an unindexed record. */
    private suspend fun restoreUnindexedRecord(request: RestoreVersionRequest, model: IsRootDataModel, key: Key<IsRootDataModel>) {
        val id = getDataModelId(model)
        @Suppress("UNCHECKED_CAST")
        val original = atomicDataStores[id] as? DataStore<IsRootDataModel>
        val data = original ?: DataStore(keepAllVersions, keepUpdateHistoryIndex, model)
        val record = data.getByKey(key)
        if (record != null) {
            val nodes = 1L + record.values.size
            if (nodes > MAX_ATOMIC_STAGED_NODES) rejectAtomicLimit("stagedNodes", MAX_ATOMIC_STAGED_NODES.toULong(), nodes.toULong())
        }
        val currentVersion = record?.currentVersion()?.timestamp
        val updates = mutableListOf<Update<*>>()
        if (currentVersion == null || currentVersion < request.version) {
            if (record == null) verifyHistoryRestoreCreation(data, model, key, request.version)
            val response = CompletableDeferred<ProcessResponse<IsRootDataModel>>()
            processInitialChangesUpdate(StoreAction(request.updates.single(), response), { data }) { updates += it }
            val statuses = (response.await().result as? AddOrChangeResponse<*>)?.statuses
            if (statuses == null || statuses.size != 1 || statuses.any { it !is AddSuccess<*> && it !is ChangeSuccess<*> }) {
                throw RequestException("Could not restore version ${request.version}: $statuses")
            }
        }
        if (original == null) atomicDataStores[id] = data
        publishRestoredVersion(request.version, updates)
    }

    private fun verifyHistoryRestoreCreation(
        data: DataStore<IsRootDataModel>,
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        version: ULong,
    ) {
        if (data.retainedHardDelete(key, version, null) != null) {
            throw RequestException("History restore conflicts with a hard deletion for ${model.Meta.name}/$key")
        }
    }

    private suspend fun publishRestoredVersion(version: ULong, updates: List<Update<*>>) {
        transactionRevision = freshTransactionRevision()
        observeCommittedVersion(version)
        publishCommittedTransactionUpdates { updates.forEach { emitFlowUpdate(it) } }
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
        atomicReceipts[request.transactionId]?.let { receipt ->
            if (version == null && origin != null && receipt.origin != origin) return transactionReceiptUnavailable()
            return codec.replayTransaction(receipt.bytes, codec.transactionFingerprint(request), request)
        }
        if (version == null) return transactionReceiptUnavailable()
        val fingerprint = if (request.commit) codec.transactionFingerprint(request) else null
        val revision = transactionRevision
        val staged = mutableMapOf<UInt, DataStore<IsRootDataModel>>()
        val targetKeys = request.mutationKeys().mapKeys { getDataModelId(it.key) }
        val executionVersion = if (request.commit) version else HLC(request.stagingVersion ?: version.timestamp)
        var committed = false
        var stagedNodes = 0L
        val budget: (Int) -> Unit = { count ->
            stagedNodes += count
            if (stagedNodes > MAX_ATOMIC_STAGED_NODES) rejectAtomicLimit("stagedNodes", MAX_ATOMIC_STAGED_NODES.toULong(), stagedNodes.toULong())
        }
        val updates = mutableListOf<Update<*>>()
        val fetcher: (IsRootDataModel) -> DataStore<IsRootDataModel> = { model ->
            val id = getDataModelId(model)
            @Suppress("UNCHECKED_CAST")
            val original = atomicDataStores[id] as? DataStore<IsRootDataModel>
            if (targetKeys[id].isNullOrEmpty()) original ?: DataStore(keepAllVersions, keepUpdateHistoryIndex, model)
            else staged.getOrPut(id) {
                original?.copyForAtomic(targetKeys[id].orEmpty(), budget)
                    ?: DataStore(keepAllVersions, keepUpdateHistoryIndex, model)
            }
        }
        return try {
            val result = applyTransactionMembers(request, revision, executionVersion) { member, memberVersion ->
                val response = CompletableDeferred<IsResponse>()
                val action = StoreAction(member, response)
                @Suppress("UNCHECKED_CAST")
                when (member) {
                    is AddRequest<*> -> processAddRequest(memberVersion, action as AnyAddStoreAction, fetcher) { updates += it }
                    is ChangeRequest<*> -> processChangeRequest(memberVersion, action as AnyChangeStoreAction, fetcher) { updates += it }
                    is DeleteRequest<*> -> processDeleteRequest(memberVersion, action as AnyDeleteStoreAction, fetcher) { updates += it }
                    is GetRequest<*> -> processGetRequest(action as AnyGetStoreAction, fetcher)
                    is ScanRequest<*> -> processScanRequest(action as AnyScanStoreAction, fetcher)
                    else -> error("Invalid transaction operation")
                }
                response.await() as IsDataModelResponse<*>
            }
            if (fingerprint != null) {
                val receipt = codec.transactionReceipt(fingerprint, result, request)
                // No suspension between publishing models and recording the receipt.
                staged.values.forEach { it.finishAtomicCopy() }
                atomicDataStores.putAll(staged)
                atomicReceipts[request.transactionId] = StoredReceipt(receipt, origin)
                receiptTotals.value = receiptTotals.value.withEntry(request.transactionId.encodeToByteArray().size, receipt)
                if (request.hasMutations) transactionRevision = freshTransactionRevision()
                committed = true
                observeCommittedVersion(requireNotNull(result.version))
                publishCommittedTransactionUpdates { updates.forEach { emitFlowUpdate(it) } }
            }
            result
        } catch (abort: TransactionAbort) {
            if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response
        } catch (abort: AtomicAbort) {
            if (committed) TransactionResponse(TransactionStatus.OutcomeUnknown, message = abort.message) else abort.response.asTransactionResponse()
        }
    }

    override val supportsFuzzyQualifierFiltering: Boolean = true
    override val supportsSubReferenceFiltering: Boolean = true

    override suspend fun captureSnapshotVersion(): ULong = captureLocalSnapshotVersion()

    init {
        startFlows()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startFlows() {
        super.startFlows()

        this.launch {
            val dataStores = atomicDataStores

            var clock = HLC()

            storeActorHasStarted.complete(Unit)
            try {

                processStoreActions(readStateAllocations = { model, key ->
                    val collector = StateBackupAllocationCollector(model)
                    val record = dataStores[getDataModelId(model)]?.getByKey(key.bytes)
                        ?: throw RequestException("State backup record disappeared")
                    record.stateAllocations.forEach { (reference, maximum) -> collector.add(reference.bytes, maximum.bytes) }
                    for (node in record.values) for (maximum in incrementingMapKeysForQualifier(model, node.reference)) {
                        collector.add(maximum.reference.toStorageByteArray(), encodeIncrementingMapMaximum(maximum))
                    }
                    collector.snapshot()
                }) { storeAction ->
                    try {
                        if (storeAction.request.requestExecutionKind == RequestExecutionKind.Mutation) {
                            val sourceVersion = (storeAction.request as? UpdateResponse<*>)?.update?.version
                            val next = nextMutationClock(clock, sourceVersion)
                            if (sourceVersion == null) requireSafeUpdateVersion(next.timestamp)
                            transactionRevision = freshTransactionRevision()
                            clock = next
                            observeCommittedVersion(clock.timestamp)
                        }

                        val dataStoreFetcher: (IsRootDataModel) -> DataStore<IsRootDataModel> = { model: IsRootDataModel ->
                            val index = getDataModelId(model)
                            @Suppress("UNCHECKED_CAST")
                            dataStores.getOrPut(index) {
                                DataStore<IsRootDataModel>(keepAllVersions, keepUpdateHistoryIndex, model)
                            } as DataStore<IsRootDataModel>
                        }

                        @Suppress("UNCHECKED_CAST")
                        when (storeAction.request) {
                            is VerifyRestoreTargetAbsenceRequest -> {
                                val request = storeAction.request as VerifyRestoreTargetAbsenceRequest
                                val store = dataStores[getDataModelId(request.dataModel)]
                                if (store != null) {
                                    for (key in request.keys) {
                                        if (store.getByKey(key) != null) throw StorageException("Restore target key is no longer absent")
                                        request.creations[key]?.let { creation ->
                                            checkRestoreCreationVersion(key, creation, store.retainedHardDelete(key, creation, null))
                                        }
                                    }
                                }
                                (storeAction.response as CompletableDeferred<VerifyRestoreTargetAbsenceResponse>)
                                    .complete(VerifyRestoreTargetAbsenceResponse)
                            }
                            is VerifyRestoreTargetEmptyRequest -> {
                                val model = (storeAction.request as VerifyRestoreTargetEmptyRequest).dataModel
                                val store = dataStores[getDataModelId(model)]
                                if (store != null && (store.records.isNotEmpty() || store.hasArchivedRecords)) {
                                    throw RequestException("Restore target model `${model.Meta.name}` is not empty")
                                }
                                (storeAction.response as CompletableDeferred<VerifyRestoreTargetEmptyResponse>)
                                    .complete(VerifyRestoreTargetEmptyResponse)
                            }
                            is RetainedDeletedHistoryRequest -> {
                                val request = storeAction.request as RetainedDeletedHistoryRequest
                                val history = dataStores[getDataModelId(request.dataModel)]?.retainedDeletedLifetimes(request.offset).orEmpty()
                                (storeAction.response as CompletableDeferred<RetainedDeletedHistoryResponse>)
                                    .complete(RetainedDeletedHistoryResponse(history))
                            }
                            is AddRequest<*> ->
                                processAddRequest(clock, storeAction as AnyAddStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                            is ChangeRequest<*> ->
                                processChangeRequest(clock, storeAction as AnyChangeStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                            is DeleteRequest<*> ->
                                processDeleteRequest(clock, storeAction as AnyDeleteStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                            is HistoryAllocationsRequest -> {
                                val request = storeAction.request as HistoryAllocationsRequest
                                val record = dataStores[getDataModelId(request.dataModel)]?.getByKey(request.key.bytes)
                                if (record == null || record.firstVersion.timestamp != request.creationVersion) {
                                    throw RequestException("Record lifetime changed during history backup")
                                }
                                val collector = HistoryAllocationCollector(request.dataModel, request.creationVersion, request.toVersion, request.maxVersions)
                                for (node in record.values) {
                                    val original = when (node) {
                                        is DataRecordHistoricValues<*> -> node.history.firstOrNull()
                                        is DataRecordValue<*> -> node
                                        is DeletedValue<*> -> null
                                    } ?: continue
                                    for (maximum in incrementingMapKeysForQualifier(request.dataModel, node.reference)) {
                                        collector.add(original.version.timestamp, maximum.reference.toStorageByteArray(), encodeIncrementingMapMaximum(maximum))
                                    }
                                }
                                for ((version, maxima) in record.restoredAllocationHistory) {
                                    for ((reference, maximum) in maxima) collector.add(version, reference.bytes, maximum.bytes)
                                }
                                (storeAction.response as CompletableDeferred<HistoryAllocationsResponse>).complete(HistoryAllocationsResponse(collector.snapshot()))
                            }
                            is GetRequest<*> ->
                                processGetRequest(storeAction as AnyGetStoreAction, dataStoreFetcher)
                            is GetChangesRequest<*> ->
                                processGetChangesRequest(storeAction as AnyGetChangesStoreAction, dataStoreFetcher)
                            is GetUpdatesRequest<*> ->
                                processGetUpdatesRequest(storeAction as AnyGetUpdatesStoreAction, dataStoreFetcher)
                            is ScanRequest<*> ->
                                processScanRequest(storeAction as AnyScanStoreAction, dataStoreFetcher)
                            is ScanChangesRequest<*> ->
                                processScanChangesRequest(storeAction as AnyScanChangesStoreAction, dataStoreFetcher)
                            is ScanUpdateHistoryRequest<*>, is GetUpdateHistoryRequest<*> ->
                                processScanUpdateHistoryRequest(storeAction as AnyScanUpdateHistoryStoreAction, dataStoreFetcher)
                            is ScanUpdatesRequest<*> ->
                                processScanUpdatesRequest(storeAction as AnyScanUpdatesStoreAction, dataStoreFetcher)
                            is CompactReplicationTombstonesRequest -> {
                                val compactionAction = storeAction as CompactReplicationTombstonesStoreAction
                                dataStores.values.forEach {
                                    it.compactHardDeleteTombstones(compactionAction.request.upToVersionInclusive)
                                }
                                compactionAction.response.complete(
                                    CompactReplicationTombstonesResponse
                                )
                            }
                            is UpdateResponse<*> -> when(val update = (storeAction.request as UpdateResponse<*>).update) {
                                is AdditionUpdate<*> -> processAdditionUpdate(storeAction as AnyProcessUpdateResponseStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                                is ChangeUpdate<*> -> processChangeUpdate(storeAction as AnyProcessUpdateResponseStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                                is RemovalUpdate<*> -> processDeleteUpdate(storeAction as AnyProcessUpdateResponseStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                                is InitialChangesUpdate<*> -> processInitialChangesUpdate(storeAction as AnyProcessUpdateResponseStoreAction, dataStoreFetcher) { update -> emitFlowUpdate(update) }
                                is InitialValuesUpdate<*> -> throw RequestException("Cannot process Values requests into data store since they do not contain all version information, do a changes request")
                                is OrderedKeysUpdate<*> -> throw RequestException("Cannot process Update requests into data store since they do not contain all change information, do a changes request")
                                else -> throw TypeException("Unknown update type $update for datastore processing")
                            }
                            else -> throw TypeException("Unknown request type ${storeAction.request}")
                        }
                    } catch (e: CancellationException) {
                        storeAction.response.cancel(e)
                        throw e // terminate the actor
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

    override suspend fun compactReplicationTombstones(upToVersionInclusive: ULong) {
        val dataModel = dataModelsById.values.firstOrNull() ?: return
        execute(CompactReplicationTombstonesRequest(dataModel, upToVersionInclusive))
    }

    companion object {
        fun open(
            keepAllVersions: Boolean = false,
            keepUpdateHistoryIndex: Boolean = false,
            dataModelsById: Map<UInt, IsRootDataModel>,
        ): InMemoryDataStore = InMemoryDataStore(
            keepAllVersions = keepAllVersions,
            keepUpdateHistoryIndex = keepUpdateHistoryIndex,
            dataModelsById = dataModelsById,
        )
    }
}

private fun freshTransactionRevision() = Bytes(Uuid.random().toByteArray())
