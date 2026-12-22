package maryk.datastore.shared

import kotlin.uuid.Uuid
import kotlinx.atomicfu.AtomicBoolean
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.properties.graph.selectsEachMapValue
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.AtomicStatus
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsGetRequest
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.resolveCursor
import maryk.core.query.requests.copyWithOwnedQuery
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.shared.updates.ActivatePendingUpdateListenerAction
import maryk.datastore.shared.updates.FlowSnapshotBoundary
import maryk.datastore.shared.updates.FlowUpdate
import maryk.datastore.shared.updates.FailAllUpdateListenersAction
import maryk.datastore.shared.updates.FailModelUpdateListenersAction
import maryk.datastore.shared.updates.IsUpdateAction
import maryk.datastore.shared.updates.PendingUpdateListener
import maryk.datastore.shared.updates.ReferencedView
import maryk.datastore.shared.updates.ReferencedViewFence
import maryk.datastore.shared.updates.referencedOwnerReader
import maryk.datastore.shared.updates.referencedViewModels
import maryk.datastore.shared.updates.referencedViewReader
import maryk.datastore.shared.updates.AddPendingUpdateListenerAction
import maryk.datastore.shared.updates.RemoveAllUpdateListenersAction
import maryk.datastore.shared.updates.RemovePendingUpdateListenerAction
import maryk.datastore.shared.updates.RemoveUpdateListenerAction
import maryk.datastore.shared.updates.SetPendingListenerBoundaryAction
import maryk.datastore.shared.updates.UpdateListenerForGet
import maryk.datastore.shared.updates.UpdateListenerForScan
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.startProcessUpdateFlow
import kotlin.coroutines.CoroutineContext

/**
 * Abstract DataStore implementation that takes care of the HLC clock
 */
abstract class AbstractDataStore(
    dataModelsById: Map<UInt, IsRootDataModel>,
    coroutineContext: CoroutineContext,
    protected val maxConcurrentReads: Int = 1,
    readWorkerCoroutineContext: CoroutineContext = coroutineContext,
): IsDataStore, ScanPageStore, RowStreamStore, CoroutineScope, AtomicDataStore, TransactionalDataStore, TransactionReceiptDataStore,
    VersionedRestoreDataStore, StateBackupDataStore {
    init {
        require(maxConcurrentReads > 0) { "maxConcurrentReads must be greater than zero" }
    }

    override val coroutineContext = coroutineContext + SupervisorJob() + CoroutineName("MarykDataStore")
    // A worker inherits its lifetime from the datastore, including when a backend supplies a scope context.
    private val readCoroutineContext = readWorkerCoroutineContext.minusKey(Job)
    private val readSemaphore = Semaphore(maxConcurrentReads)
    private val readAdmission = SynchronizedObject()
    private val independentRead = atomic<(suspend (StoreAction<*, *, *>) -> Boolean)?>(null)
    private var activeIndependentReads = 0
    private var maintenanceDrain: CompletableDeferred<Unit>? = null
    private val localEmissionSequence = atomic(0L)

    private val dataModelRegistry = validatedDataModelRegistry(dataModelsById)
    final override val dataModelsById = dataModelRegistry.dataModelsById
    final override val dataModelIdsByString = dataModelRegistry.dataModelIdsByString

    private val initIsDone: AtomicBoolean = atomic(false)
    private val closeCause = atomic<StorageException?>(null)
    private val isClosed get() = closeCause.value != null
    private val updateProcessorFailure = atomic<Throwable?>(null)
    // Removing a cancelled request must never suspend, even when many callers leave at once.
    private val pendingResponsesLock = SynchronizedObject()
    private val pendingResponses = mutableSetOf<CompletableDeferred<*>>()
    private val mutationBarrier = Mutex()
    private val committedVersion = atomic(HLC().timestamp)

    protected val storeActorHasStarted = CompletableDeferred<Unit>()
    /** StoreActor to send actions to.*/
    protected val storeChannel = Channel<StoreAction<*, *, *>>(capacity = 64)

    /** True when ordinary reads can acquire their own consistent backend view alongside a writer. */
    protected open val independentReadSnapshotsReady: Boolean get() = false

    // Listener repairs issue ordinary-looking Gets and Scans from the update processor.
    private object OrderedReadContext : CoroutineContext.Element, CoroutineContext.Key<OrderedReadContext> {
        override val key get() = OrderedReadContext
    }

    private suspend fun tryIndependentRead(action: StoreAction<*, *, *>, drainRows: (suspend () -> Unit)?): Boolean {
        val read = independentRead.value ?: return false
        if (!independentReadSnapshotsReady || currentCoroutineContext()[OrderedReadContext] != null) return false
        // Store ownership lets shutdown cancel and join even a caller-cancelled blocking native read.
        val worker = async(readCoroutineContext) {
            readSemaphore.withPermit {
                synchronized(readAdmission) {
                    ensureOpen()
                    if (maintenanceDrain != null || !independentReadSnapshotsReady) return@async false
                    activeIndependentReads++
                }
                try {
                    read(action)
                } finally {
                    val drained = synchronized(readAdmission) {
                        if (--activeIndependentReads == 0) maintenanceDrain else null
                    }
                    drained?.complete(Unit)
                }
            }
        }
        try {
            if (drainRows != null) {
                // The worker can fail before it completes the response, or decline
                // admission during maintenance. In either case unblock the collector.
                worker.invokeOnCompletion { action.rowOutput?.close() }
                drainRows()
            }
            return worker.await()
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            ensureOpen()
            throw error
        } finally {
            worker.cancel()
        }
    }

    // Some index repairs publish multiple native commits. Finish admitted snapshots and
    // route subsequent reads through the actor until the complete index is available.
    private suspend fun <T> withIndependentReadsPaused(block: suspend () -> T): T {
        if (independentRead.value == null) return block()
        val drained = CompletableDeferred<Unit>()
        synchronized(readAdmission) {
            maintenanceDrain = drained
            if (activeIndependentReads == 0) drained.complete(Unit)
        }
        try {
            drained.await()
            return block()
        } finally {
            synchronized(readAdmission) { maintenanceDrain = null }
        }
    }

    /**
     * Persist up to 256 logical ticks at once. Stay in the same HLC millisecond and
     * reserve one at a time in the final millisecond to preserve clock exhaustion semantics.
     */
    protected fun snapshotReservationEnd(boundary: ULong): ULong =
        if (HLC(boundary).toPhysicalUnixTime() == HLC(ULong.MAX_VALUE).toPhysicalUnixTime()) boundary
        else boundary or 255uL

    /** Reserve the exclusive upper boundary used by historic-change reads. */
    protected suspend fun captureLocalSnapshotVersion(): ULong = reserveSnapshotVersion { current ->
        if (current == ULong.MAX_VALUE) current else current + 1uL
    }

    /** Keep the local mutation barrier outside backend writer locks when reserving a durable boundary. */
    protected suspend fun reserveSnapshotVersion(reserve: suspend (ULong) -> ULong): ULong = mutationBarrier.withLock {
        reserve(committedVersion.value).also(::observeCommittedVersion)
    }

    protected suspend fun executeSecondaryIndexMaintenance(dataModelId: UInt, repair: Boolean): SecondaryIndexCheck =
        executeIndexMaintenance(dataModelId, repair) { processSecondaryIndexMaintenance(it, repair) }

    protected open suspend fun processSecondaryIndexMaintenance(dataModelId: UInt, repair: Boolean): SecondaryIndexCheck =
        throw RequestException("Secondary index maintenance is unsupported")

    protected suspend fun <T> executeIndexMaintenance(dataModelId: UInt, process: suspend (UInt) -> T): T =
        executeIndexMaintenance(dataModelId, repair = true, process)

    protected suspend fun <T> executeIndexMaintenance(dataModelId: UInt, repair: Boolean, process: suspend (UInt) -> T): T {
        check(currentTransaction(this) == null) { "Index maintenance cannot run inside a transaction" }
        val model = dataModelsById[dataModelId] ?: throw RequestException("Unknown data model ID $dataModelId")
        return withRequestLifetime { lifetime ->
            execute(IndexMaintenanceRequest(model, lifetime) { id ->
                if (repair) withIndependentReadsPaused { process(id) } else process(id)
            }).result
        }
    }

    private class IndexMaintenanceRequest<T>(
        override val dataModel: IsRootDataModel,
        val callerJob: Job?,
        val process: suspend (UInt) -> T,
    ) : IsStoreRequest<IsRootDataModel, IndexMaintenanceResponse<T>>

    private class IndexMaintenanceResponse<T>(val result: T) : IsResponse

    private suspend fun processIndexMaintenanceAction(action: StoreAction<*, *, *>, request: IndexMaintenanceRequest<*>) {
        @Suppress("UNCHECKED_CAST")
        val response = action.response as CompletableDeferred<IndexMaintenanceResponse<*>>
        try {
            val modelId = getDataModelId(request.dataModel)
            assertModelReady(modelId)
            val result = coroutineScope {
                val job = requireNotNull(currentCoroutineContext()[Job])
                val cancellation = request.callerJob?.invokeOnCompletion { cause ->
                    if (cause != null) job.cancel(CancellationException("Index maintenance caller cancelled", cause))
                }
                try {
                    currentCoroutineContext().ensureActive()
                    request.process(modelId)
                } finally {
                    cancellation?.dispose()
                }
            }
            response.complete(IndexMaintenanceResponse(result))
        } catch (error: Throwable) {
            response.completeExceptionally(error)
            if (error is Error) throw error
        }
    }

    /** Publish an upper mutation boundary before processing so snapshot capture cannot lag its response. */
    protected fun observeCommittedVersion(version: ULong) {
        committedVersion.update { current -> maxOf(current, version) }
    }

    /** Generate a mutation version strictly beyond captured local snapshot boundaries. */
    protected fun nextMutationClock(clock: HLC, observedVersion: ULong? = null): HLC =
        clock.calculateMaxTimeStamp(HLC(maxOf(committedVersion.value, observedVersion ?: 0uL)))

    /** Let receipt lookup run even when no incrementable local revision remains. */
    protected fun nextTransactionClock(clock: HLC, observedVersion: ULong = 0uL): HLC =
        if (maxOf(clock.timestamp, committedVersion.value, observedVersion) == ULong.MAX_VALUE) HLC(ULong.MAX_VALUE)
        else nextMutationClock(clock, observedVersion)

    private val updateSharedFlowHasStarted = CompletableDeferred<Unit>()
    val updateSharedFlow: Flow<IsUpdateAction>
        field = MutableSharedFlow<IsUpdateAction>(extraBufferCapacity = 64)

    open fun startFlows() {
        this.launch(OrderedReadContext) {
            startProcessUpdateFlow(
                updateSharedFlow,
                updateSharedFlowHasStarted,
                onActiveRegistrationChanged = ::onActiveUpdateListenerRegistrationChanged,
            ) { error ->
                updateProcessorFailure.value = error
                failPendingResponses(error)
            }
        }
    }

    private suspend fun waitForInit() {
        ensureOpen()
        if (!initIsDone.value) {
            storeActorHasStarted.await()
            updateSharedFlowHasStarted.await()
            initIsDone.value = true
        }
        ensureOpen()
    }

    private fun ensureOpen() {
        updateProcessorFailure.value?.let { failure ->
            throw StorageException("DataStore update processor failed", failure)
        }
        closeCause.value?.let { throw it }
    }

    override val supportsAtomicRequests: Boolean get() = false

    /** Whether an overtaking primary mutation has an ordered notice or invalidates active listeners. */
    protected open val hasAuthoritativeLiveNotices: Boolean get() = false

    internal fun canAwaitLiveNotice(): Boolean = hasAuthoritativeLiveNotices

    override val atomicCapabilities: AtomicCapabilities? get() = null

    override val transactionCapabilities: TransactionCapabilities? get() = null

    override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse =
        submitTransaction(request, receiptOnly = false)

    override val transactionReceiptStoreId: String? get() = null

    override suspend fun executeTransactionWithReceiptOrigin(request: TransactionRequest, origin: Uuid): TransactionResponse {
        require(request.commit) { "A receipt origin requires a commit request" }
        return submitTransaction(request, receiptOnly = false, origin = origin)
    }

    override suspend fun readTransactionReceipt(request: TransactionRequest, origin: Uuid?): TransactionResponse {
        require(request.commit) { "A receipt lookup requires a commit request" }
        val response = submitTransaction(request, receiptOnly = true, origin = origin)
        return if (response.status == TransactionStatus.Committed) response else transactionReceiptUnavailable()
    }

    private suspend fun submitTransaction(
        request: TransactionRequest,
        receiptOnly: Boolean,
        origin: Uuid? = null,
    ): TransactionResponse {
        val capabilities = transactionCapabilities ?: return TransactionResponse(TransactionStatus.Unsupported)
        val modelIds = (request.requests + request.initialGuards).mapTo(linkedSetOf()) { getDataModelId(it.dataModel) }
        val codec = AtomicReceiptCodec(dataModelsById)
        val submitted = try {
            codec.snapshotTransactionRequest(request, minOf(MAX_ATOMIC_BYTES.toUInt(), capabilities.storage.maxRequestBytes).toInt())
        } catch (abort: AtomicAbort) {
            return abort.response.asTransactionResponse()
        }
        modelIds.forEach { assertRequestModelReady(it) }
        for (member in submitted.requests) {
            if (member is IsFetchRequest<*, *>) assertReferencedModelsReady(member)
        }
        val anchor = dataModelsById.values.firstOrNull() ?: EmptyTransactionAnchor
        val response = execute(TransactionStoreRequest(submitted, anchor, receiptOnly, origin))
        // A preview has no receipt. Measure its actual response, including read rows
        // and generated values that the durable receipt can omit.
        if (response.status == TransactionStatus.Staged) {
            val maximum = minOf(MAX_ATOMIC_BYTES.toUInt(), capabilities.storage.maxResponseBytes)
            val size = codec.transactionResponseBytes(response)
            if (size.toUInt() > maximum) return TransactionResponse(TransactionStatus.Aborted,
                failure = AtomicFailure(AtomicFailureCode.LimitExceeded, "responseBytes", maximum.toULong(), size.toULong()))
        }
        return response
    }

    protected open suspend fun processTransactionRequest(request: TransactionRequest, version: HLC): TransactionResponse =
        TransactionResponse(TransactionStatus.Unsupported)

    protected open suspend fun processTransactionRequestWithReceiptOrigin(
        request: TransactionRequest, version: HLC, origin: Uuid,
    ): TransactionResponse = processTransactionRequest(request, version)

    protected open suspend fun processTransactionReceiptRequest(request: TransactionRequest, origin: Uuid?): TransactionResponse =
        transactionReceiptUnavailable()

    override val supportsStateBackup: Boolean get() = false

    override suspend fun writeStateBackup(writer: DataStoreStateBackupWriter, options: DataStoreStateBackupOptions): DataStoreStateBackupManifest {
        if (!supportsStateBackup) throw RequestException("Consistent state backup is unsupported")
        check(currentTransaction(this) == null) { "Backup is not a transaction operation" }
        val anchor = dataModelsById.values.firstOrNull() ?: EmptyStateBackupModel
        return withRequestLifetime { lifetime ->
            execute(StateBackupRequest(anchor, writer, options, lifetime)).manifest
        }
    }

    /** Engines without a persistent read context must fence external writers for the whole export. */
    protected open suspend fun withStateBackupReadLock(block: suspend () -> Unit) = block()

    /** Validate an engine's export fence before the destination publishes its archive. */
    protected open suspend fun validateStateBackupSnapshot() {}

    /** Whether a failed backup page may be retried with fewer records in the same capture. */
    protected open fun isStateBackupReadLimitExceeded(error: RequestException): Boolean = error is DataStoreReadBudgetExceeded

    override suspend fun restoreStateVersion(model: IsRootDataModel, records: List<ValuesWithMetaData<IsRootDataModel>>, allocations: Map<Key<IsRootDataModel>, StateBackupAllocations>) {
        if (!supportsStateBackup || keepAllVersions) throw RequestException("State import requires a supporting store with history disabled")
        restoreVersion(RestoreVersionRequest.state(model, records, allocations))
    }

    override val supportsRestoreTargetEmptiness: Boolean
        get() = this is HistoryBackupCoverage && supportsHistoryBackupCoverage

    open val supportsVersionedRestore: Boolean get() = false

    override val restoreCapabilities get() = atomicCapabilities.takeIf { supportsVersionedRestore }

    override suspend fun restoreVersion(request: RestoreVersionRequest) {
        execute(request)
    }

    protected open suspend fun processRestoreVersionRequest(request: RestoreVersionRequest) {
        throw RequestException("This datastore does not support atomic version-group restore")
    }

    override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
        currentTransaction(this)?.let { return it.executeAtomic(request) }
        if (!supportsAtomicRequests) return AtomicResponse(AtomicStatus.Unsupported)
        val modelIds = (request.requests + request.guards).mapTo(linkedSetOf()) { getDataModelId(it.dataModel) }
        val submitted = try {
            AtomicReceiptCodec(dataModelsById).snapshotAtomicRequest(request)
        } catch (abort: AtomicAbort) {
            return abort.response
        }
        modelIds.forEach { assertRequestModelReady(it) }
        return execute(AtomicStoreRequest(submitted))
    }

    protected open suspend fun processAtomicRequest(request: AtomicRequest, version: HLC): AtomicResponse =
        AtomicResponse(AtomicStatus.Unsupported)

    override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
        request: RQ
    ): RP {
        if (request !is TransactionStoreRequest) currentTransaction(this)?.let {
            check(request !is RestoreVersionRequest) { "Restore is not a transaction operation" }
            return it.execute(request).response
        }
        return submit(request.snapshotMutationInput().snapshotQueryInput(), null)
    }

    final override suspend fun <DM : IsRootDataModel> executeScanPage(
        request: ScanRequest<DM>, capture: ScanPageCapture,
    ): ValuesResponse<DM> {
        if (currentTransaction(this) != null) throw RequestException("Scan prefixes cannot join a transaction")
        if (request.aggregations != null) throw RequestException("Scan prefixes cannot include aggregations")
        return submit(request.snapshotQueryInput(), capture)
    }

    protected open val streamsScanBatches: Boolean get() = false
    protected open val sharesResidentStrings: Boolean get() = false

    final override fun <DM : IsRootDataModel> streamRows(request: ScanRequest<DM>): Flow<ValuesWithMetaData<DM>>? {
        if (!streamsScanBatches && !sharesResidentStrings) return null
        return flow {
            val query = request.snapshotQueryInput().withByteLimitedPages()
            if (currentTransaction(this@AbstractDataStore) != null || query.aggregations != null) {
                scanPages(query).collect { page -> for (row in page.values) emit(row) }
                return@flow
            }
            val progress = ScanPageProgress(query)
            var page = query
            while (true) {
                val response = if (sharesResidentStrings) {
                    submit(page, null, shareResidentStrings = true)
                } else {
                    // A reader must never wait for the collector while holding a native snapshot.
                    // If the collector is busy the processor ends the page at its usual cursor.
                    val output = Channel<List<ValuesWithMetaData<DM>>>(Channel.RENDEZVOUS)
                    try {
                        submit(page, null, rowOutput = output, drainRows = {
                            for (batch in output) for (row in batch) emit(row)
                        })
                    } finally {
                        output.cancel()
                    }
                }
                val next = progress.advance(response)
                for (row in response.values) emit(row)
                page = query.withPage(next ?: break)
            }
        }
    }

    /** Route a backend-pinned read through the normal admission, ownership and shutdown checks. */
    protected suspend fun <DM : IsRootDataModel> executeSnapshotRead(
        request: IsFetchRequest<DM, ValuesResponse<DM>>,
        snapshot: DeferredReadSnapshot,
    ): ValuesResponse<DM> {
        require(request is GetRequest<*> || request is ScanRequest<*>)
        check(currentTransaction(this) == null) { "A native snapshot cannot join a transaction" }
        return submit(request.snapshotQueryInput(), null, snapshot = snapshot)
    }

    private suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> submit(
        owned: RQ, capture: ScanPageCapture?,
        snapshot: DeferredReadSnapshot? = null,
        rowOutput: Channel<List<ValuesWithMetaData<DM>>>? = null,
        shareResidentStrings: Boolean = false,
        drainRows: (suspend () -> Unit)? = null,
    ): RP {
        waitForInit()
        val submitted = if (owned is RestoreVersionRequest) {
            val capabilities = restoreCapabilities ?: throw RequestException("Atomic version-group restore is unsupported")
            val replay = owned.snapshotForSubmission()
            validateRestoreVersion(replay, capabilities)
            for (update in replay.updates) {
                assertRequestModelReady(getDataModelId(update.dataModel))
                update.validateForReplication(envelopeIsSnapshot = true)
            }
            @Suppress("UNCHECKED_CAST")
            replay as RQ
        } else {
            if (owned !is TransactionStoreRequest && owned !is StateBackupRequest) {
                assertRequestModelReady(getDataModelId(owned.dataModel))
                if (owned is IsFetchRequest<*, *>) assertReferencedModelsReady(owned)
                if (owned is UpdateResponse<*>) owned.validateForReplication()
            }
            owned
        }

        val response = CompletableDeferred<RP>()
        val context = requestExecutionContext()
        check(snapshot == null || context == null) { "A native snapshot cannot override a request context" }
        val action = StoreAction(submitted, response, null, null, snapshot ?: context)
        action.rowOutput = rowOutput
        action.shareResidentStrings = shareResidentStrings
        if (capture != null) action.withScanCapture(capture)
        // A send to a channel with room need not suspend or check cancellation. Once
        // accepted, a mutation can still commit even if the caller loses its response.
        currentCoroutineContext().ensureActive()
        if (context == null && submitted.isOrdinaryRead && tryIndependentRead(action, drainRows)) {
            currentCoroutineContext().ensureActive()
            ensureOpen()
            return response.await()
        }

        trackPendingResponse(response)
        try {
            storeChannel.send(action)
            if (drainRows != null) {
                response.invokeOnCompletion { rowOutput?.close() }
                drainRows()
            }
            return response.await()
        } catch (error: Throwable) {
            response.completeExceptionally(error)
            throw error
        } finally {
            untrackPendingResponse(response)
        }
    }

    internal suspend fun <DM : IsRootDataModel, RQ : IsFetchRequest<DM, RP>, RP : IsDataResponse<DM>> executeReferencedViewRead(
        request: RQ,
    ): Pair<RP, FlowSnapshotBoundary> {
        waitForInit()
        assertRequestModelReady(getDataModelId(request.dataModel))
        assertReferencedModelsReady(request)
        val response = CompletableDeferred<RP>()
        val boundary = CompletableDeferred<FlowSnapshotBoundary>()
        trackPendingResponse(response)
        try {
            val executionContext = requestExecutionContext()
            storeChannel.send(StoreAction(
                request, response, null, { boundary.complete(it) }, executionContext,
            ).also { it.isReferencedViewRead = true })
            return response.await() to boundary.await()
        } finally {
            untrackPendingResponse(response)
        }
    }

    override suspend fun <DM : IsRootDataModel> processUpdate(
        updateResponse: UpdateResponse<DM>
    ): ProcessResponse<DM> {
        check(currentTransaction(this) == null) { "Replication is not a transaction operation" }
        return execute(updateResponse)
    }

    override suspend fun <DM : IsRootDataModel, RQ: IsFlowRequest<DM, RP>, RP: IsDataResponse<DM>> executeFlow(
        request: RQ
    ): Flow<IsUpdateResponse<DM>> {
        check(currentTransaction(this) == null) { "Subscriptions are not transaction operations" }
        val submitted = request.copyWithOwnedQuery()
        if (submitted.select?.selectsEachMapValue() == true) {
            throw RequestException("eachValueGraph is only supported for finite Get and Scan")
        }
        if (submitted.toVersion != null) {
            throw RequestException("Cannot use toVersion on an executeFlow request")
        }
        val referencedModels = submitted.referencedViewModels()
        val referencedModelIds = if (referencedModels.isEmpty()) emptySet() else
            referencedModels.mapNotNullTo(mutableSetOf()) { dataModelIdsByString[it.Meta.name] }

        waitForInit()
        assertRequestModelReady(getDataModelId(submitted.dataModel))

        return flow {
            waitForInit()

            val dataModelId = getDataModelId(submitted.dataModel)
            assertRequestModelReady(dataModelId)
            assertReferencedModelsReady(submitted)

            val pendingListener = PendingUpdateListener(referencedModelIds)
            val listenerModelIds = referencedModelIds + dataModelId
            var listenerAddedToStore = false
            var listenerCleanupComplete = false
            try {
                val response = CompletableDeferred<RP>()
                val snapshotBoundary = CompletableDeferred<FlowSnapshotBoundary>()
                trackPendingResponse(response)
                val initialResponse = try {
                    storeChannel.send(
                        StoreAction(
                            request = submitted.withFullValuesForListener(),
                            response = response,
                            onBeforeReadContext = {
                                val pendingListenerAdded = CompletableDeferred<Unit>()
                                awaitPendingResponse(pendingListenerAdded) {
                                    updateSharedFlow.emit(
                                        AddPendingUpdateListenerAction(
                                            dataModelId,
                                            pendingListener,
                                            pendingListenerAdded,
                                        )
                                    )
                                }
                            },
                            onFlowSnapshotBoundary = { boundary ->
                                val boundarySet = CompletableDeferred<Unit>()
                                awaitPendingResponse(boundarySet) {
                                    updateSharedFlow.emit(
                                        SetPendingListenerBoundaryAction(
                                            dataModelId,
                                            pendingListener,
                                            boundary,
                                            boundarySet,
                                        )
                                    )
                                }
                                snapshotBoundary.complete(boundary)
                            },
                            executionContext = requestExecutionContext(),
                        )
                    )
                    response.await()
                } finally {
                    untrackPendingResponse(response)
                }
                val boundary = snapshotBoundary.await()
                val listener = submitted.createUpdateListener(initialResponse)
                val referencedView = if (referencedModelIds.isEmpty()) null else ReferencedView(
                    listener, referencedViewReader(listener), referencedOwnerReader(submitted.dataModel, ::readReferencedOwnerRows),
                    ::readReferencedViewCheckpoint,
                )
                val listenerActivated = CompletableDeferred<Unit>()
                awaitPendingResponse(listenerActivated) {
                    updateSharedFlow.emit(
                        ActivatePendingUpdateListenerAction(
                            dataModelId,
                            pendingListener,
                            listener,
                            boundary,
                            listenerActivated,
                            referencedView?.let { view ->
                                { notifications, queued ->
                                    view.refresh(notifications) {
                                        awaitReferencedViewFence()
                                        queued()
                                    }
                                }
                            },
                        ) {
                            onUpdateListenerActivatedBeforeCompletion(dataModelId)
                        }
                    )
                }
                listenerModelIds.forEach(::onUpdateListenerAdded)
                listenerAddedToStore = true

                listener.getFlow().onCompletion {
                    cleanupFlowListener {
                        val listenerRemoved = CompletableDeferred<Unit>()
                        awaitPendingResponse(listenerRemoved) {
                            updateSharedFlow.emit(RemoveUpdateListenerAction(dataModelId, listener, listenerRemoved))
                        }
                        listenerModelIds.forEach(::onUpdateListenerRemoved)
                        listenerCleanupComplete = true
                    }
                }.collect { emit(it) }
            } catch (error: Throwable) {
                cleanupFlowListener {
                    if (!listenerCleanupComplete) {
                        val listenerRemoved = CompletableDeferred<Unit>()
                        awaitPendingResponse(listenerRemoved) {
                            updateSharedFlow.emit(RemovePendingUpdateListenerAction(dataModelId, pendingListener, listenerRemoved))
                        }
                        if (listenerAddedToStore) {
                            listenerModelIds.forEach(::onUpdateListenerRemoved)
                        }
                    }
                }
                throw error
            }
        }
    }

    /** Closure may fail a pending removal acknowledgement after cleanup has started. */
    private suspend fun cleanupFlowListener(cleanup: suspend () -> Unit) {
        withContext(NonCancellable) {
            if (isClosed) return@withContext
            try {
                cleanup()
            } catch (error: Throwable) {
                if (!isShutdownSignal(error)) throw error
            }
        }
    }

    private suspend fun awaitReferencedViewFence() {
        val routed = CompletableDeferred<Unit>()
        awaitPendingResponse(routed) { updateSharedFlow.emit(ReferencedViewFence(routed)) }
    }

    private fun isShutdownSignal(error: Throwable): Boolean {
        // Coroutine stacktrace recovery can copy an exception while retaining
        // the original as its cause. Match only this store's shutdown signal.
        val shutdown = closeCause.value ?: return false
        return error === shutdown || error.cause === shutdown
    }

    protected open fun onUpdateListenerAdded(dataModelId: UInt) {}
    protected open suspend fun onUpdateListenerActivatedBeforeCompletion(dataModelId: UInt) {}
    protected open fun onUpdateListenerRemoved(dataModelId: UInt) {}
    protected open fun onAllUpdateListenersRemoved() {}
    /** Observe active registrations on the update actor, independently of downstream collection. */
    protected open fun onActiveUpdateListenerRegistrationChanged(modelIds: Set<UInt>, added: Boolean) {}
    protected open suspend fun onBeforeFlowSnapshotBoundary() {}
    /** Logical upper revision from this exact read when notification delivery can lag it. */
    protected open suspend fun readReferencedViewCheckpoint(boundary: FlowSnapshotBoundary): ULong? = null

    /** Read the primary metadata at the referenced view's native snapshot when available. */
    protected open suspend fun <DM : IsRootDataModel> readReferencedOwnerRows(
        request: GetRequest<DM>,
        boundary: FlowSnapshotBoundary,
    ): List<ValuesWithMetaData<DM>> = execute(request).values
    /** Preserve existing preparation hooks while allowing a backend to specialize ordinary reads. */
    protected open suspend fun onBeforeReadBoundary(isFlowSnapshot: Boolean) = onBeforeFlowSnapshotBoundary()
    /** A backend that retries its opening read must publish the boundary for the accepted attempt. */
    protected open val capturesFlowBoundaryDuringRead: Boolean get() = false
    /** Backend hook for coroutine-scoped request permissions such as migration handlers. */
    protected open suspend fun assertRequestModelReady(dataModelId: UInt) = assertModelReady(dataModelId)
    /** Check local readiness before admitting a snapshot that can read other models. */
    protected open suspend fun assertReferencedModelsReady(request: IsFetchRequest<*, *>) {}
    /** Backend hook to carry coroutine-scoped permissions to the request processor. */
    protected open suspend fun requestExecutionContext(): Any? = null
    protected open fun assertModelReady(dataModelId: UInt) {}

    /** Allocate an update position before its backend publishes it to the listener actor. */
    protected fun prepareFlowUpdate(
        update: Update<out IsRootDataModel>,
        foundationDbCommitVersion: Long? = null,
    ): FlowUpdate {
        @Suppress("UNCHECKED_CAST")
        val rootUpdate = update as Update<IsRootDataModel>
        return FlowUpdate(
            update = rootUpdate,
            localEmissionSequence = localEmissionSequence.incrementAndGet(),
            foundationDbCommitVersion = foundationDbCommitVersion,
        )
    }

    protected suspend fun emitFlowUpdate(
        update: Update<out IsRootDataModel>,
        foundationDbCommitVersion: Long? = null,
    ) {
        updateSharedFlow.emit(prepareFlowUpdate(update, foundationDbCommitVersion))
    }

    protected suspend fun emitFlowUpdate(update: FlowUpdate) {
        updateSharedFlow.emit(update)
    }

    /** A committed write must never leave a live subscription silently missing its updates. */
    protected suspend fun publishCommittedTransactionUpdates(block: suspend () -> Unit) {
        try { block() }
        catch (error: Throwable) {
            withContext(NonCancellable) {
                try {
                    failAllListeners(UpdateStreamGapException(
                        "Committed transaction notifications were interrupted; resubscribe for a fresh snapshot",
                        error,
                    ))
                } catch (notificationError: Throwable) {
                    error.addSuppressed(notificationError)
                }
            }
            throw error
        }
    }

    protected fun createFlowSnapshotBoundary(foundationDbReadVersion: Long? = null) =
        FlowSnapshotBoundary(
            localEmissionSequence = localEmissionSequence.value,
            foundationDbReadVersion = foundationDbReadVersion,
        )

    private suspend fun processStateBackupAction(
        action: StoreAction<*, *, *>,
        request: StateBackupRequest,
        verifyPrimaryData: suspend () -> Unit,
        scan: suspend (ScanRequest<IsRootDataModel>) -> ValuesResponse<IsRootDataModel>,
        readAllocations: suspend (IsRootDataModel, Key<IsRootDataModel>) -> StateBackupAllocations,
    ) {
        @Suppress("UNCHECKED_CAST")
        val response = action.response as CompletableDeferred<StateBackupResponse>
        try {
            val result = coroutineScope {
                val job = requireNotNull(currentCoroutineContext()[Job])
                val cancellation = request.callerJob?.invokeOnCompletion { cause ->
                    if (cause != null) job.cancel(CancellationException("State backup caller cancelled", cause))
                }
                try {
                    currentCoroutineContext().ensureActive()
                    var captured: StateBackupResponse? = null
                    withStateBackupReadLock {
                        verifyPrimaryData()
                        captured = captureStateBackup(
                            request, scan, readAllocations, ::validateStateBackupSnapshot, ::isStateBackupReadLimitExceeded,
                        )
                    }
                    requireNotNull(captured)
                } finally {
                    cancellation?.dispose()
                }
            }
            response.complete(result)
        } catch (error: Throwable) {
            response.completeExceptionally(error)
            if (error is Error) throw error
        }
    }

    /** Preserve the actor entry point for custom backends without state backup support. */
    protected suspend fun processStoreActions(
        processAction: suspend (StoreAction<*, *, *>) -> Unit,
    ) = processStoreActions(
        readStateAllocations = { _, _ -> throw RequestException("State allocation capture is not implemented") },
        processAction = processAction,
    )

    /** Consume store actions with bounded reads and write exclusion. */
    protected suspend fun processStoreActions(
        readStateAllocations: suspend (IsRootDataModel, Key<IsRootDataModel>) -> StateBackupAllocations,
        processAction: suspend (StoreAction<*, *, *>) -> Unit,
    ) = processStoreActions<Unit>(
        createReadContext = null,
        closeReadContext = {},
        readStateAllocations = { model, key, _ -> readStateAllocations(model, key) },
    ) { action, _ ->
        processAction(action)
    }

    /** Preserve the native-read actor entry point for custom backends. */
    protected suspend fun <ReadContext : Any> processStoreActions(
        createReadContext: (suspend () -> ReadContext)?,
        closeReadContext: suspend (ReadContext) -> Unit,
        createFlowSnapshotBoundary: (ReadContext?) -> FlowSnapshotBoundary = {
            this@AbstractDataStore.createFlowSnapshotBoundary()
        },
        processAction: suspend (StoreAction<*, *, *>, ReadContext?) -> Unit,
    ) = processStoreActions(
        createReadContext, closeReadContext, createFlowSnapshotBoundary,
        readStateAllocations = { _, _, _ -> throw RequestException("State allocation capture is not implemented") },
        processAction = processAction,
    )

    /**
     * Consume store actions with bounded reads. A prepared native read context allows
     * mutations to overlap reads because it fixes the database state before dispatch.
     */
    protected suspend fun <ReadContext : Any> processStoreActions(
        createReadContext: (suspend () -> ReadContext)?,
        closeReadContext: suspend (ReadContext) -> Unit,
        createFlowSnapshotBoundary: (ReadContext?) -> FlowSnapshotBoundary = {
            this@AbstractDataStore.createFlowSnapshotBoundary()
        },
        readStateAllocations: suspend (IsRootDataModel, Key<IsRootDataModel>, ReadContext?) -> StateBackupAllocations,
        processAction: suspend (StoreAction<*, *, *>, ReadContext?) -> Unit,
    ) = processStoreActions(
        createReadContext, closeReadContext, createFlowSnapshotBoundary, readStateAllocations,
        verifyStateBackupPrimaryData = {},
        processAction = processAction,
    )

    @OptIn(DelicateCoroutinesApi::class)
    protected suspend fun <ReadContext : Any> processStoreActions(
        createReadContext: (suspend () -> ReadContext)?,
        closeReadContext: suspend (ReadContext) -> Unit,
        createFlowSnapshotBoundary: (ReadContext?) -> FlowSnapshotBoundary,
        readStateAllocations: suspend (IsRootDataModel, Key<IsRootDataModel>, ReadContext?) -> StateBackupAllocations,
        verifyStateBackupPrimaryData: suspend (ReadContext?) -> Unit,
        processAction: suspend (StoreAction<*, *, *>, ReadContext?) -> Unit,
    ) {
        if (createReadContext != null) {
            val actor = requireNotNull(currentCoroutineContext()[Job])
            independentRead.value = { action ->
                if (!actor.isActive) false else {
                    val snapshot = createReadContext()
                    try {
                        onBeforeReadBoundary(isFlowSnapshot = false)
                        processAction(action, snapshot)
                    } finally {
                        withContext(NonCancellable) { closeReadContext(snapshot) }
                    }
                    true
                }
            }
        }
        val readJobs = mutableListOf<Job>()

        suspend fun drainReads() {
            readJobs.joinAll()
            readJobs.clear()
        }

        for (action in storeChannel) {
            readJobs.removeAll { it.isCompleted }
            if (action.request.requestExecutionKind == RequestExecutionKind.Read) {
                val deferFlowBoundary = action.onFlowSnapshotBoundary != null && capturesFlowBoundaryDuringRead
                readSemaphore.acquire()
                // A finite read can lose its caller in the queue or while waiting for this permit.
                // Leave listener registration and backend-specific read protocols to their owners.
                if (action.response.isCancelled && action.request.isOrdinaryRead &&
                    action.onBeforeReadContext == null && action.onFlowSnapshotBoundary == null
                ) {
                    readSemaphore.release()
                    continue
                }
                try {
                    action.onBeforeReadContext?.invoke()
                    if (action.request is StateBackupRequest) {
                        // Pin only a ready schema. A background migration must not finish
                        // underneath an older read view while the destination suspends.
                        for (modelId in dataModelsById.keys) assertRequestModelReady(modelId)
                    }
                } catch (e: CancellationException) {
                    readSemaphore.release()
                    throw e
                } catch (e: Throwable) {
                    readSemaphore.release()
                    e.rethrowIfFatal()
                    action.response.completeExceptionally(e)
                    continue
                }
                val readContext = try {
                    createReadContext?.invoke()
                } catch (e: CancellationException) {
                    readSemaphore.release()
                    throw e
                } catch (e: Throwable) {
                    readSemaphore.release()
                    e.rethrowIfFatal()
                    action.response.completeExceptionally(e)
                    continue
                }
                try {
                    if (action.onFlowSnapshotBoundary != null || action.request is StateBackupRequest) {
                        (readContext as? DeferredReadSnapshot)?.captureSnapshot()
                    }
                    if (!deferFlowBoundary) onBeforeReadBoundary(action.onFlowSnapshotBoundary != null || action.request is StateBackupRequest)
                } catch (e: CancellationException) {
                    if (readContext != null) {
                        try {
                            withContext(NonCancellable) {
                                closeReadContext(readContext)
                            }
                        } catch (closeError: Throwable) {
                            closeError.rethrowIfFatal()
                        }
                    }
                    readSemaphore.release()
                    throw e
                } catch (e: Throwable) {
                    if (readContext != null) {
                        try {
                            withContext(NonCancellable) {
                                closeReadContext(readContext)
                            }
                        } catch (closeError: Throwable) {
                            closeError.rethrowIfFatal()
                        }
                    }
                    readSemaphore.release()
                    e.rethrowIfFatal()
                    action.response.completeExceptionally(e)
                    continue
                }
                try {
                    if (!deferFlowBoundary) action.onFlowSnapshotBoundary?.invoke(createFlowSnapshotBoundary(readContext))
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    action.response.completeExceptionally(e)
                    if (readContext != null) {
                        try {
                            withContext(NonCancellable) {
                                closeReadContext(readContext)
                            }
                        } catch (closeError: Throwable) {
                            closeError.rethrowIfFatal()
                        }
                    }
                    readSemaphore.release()
                    continue
                }
                // Dispatch directly to the worker while ensuring it owns cleanup
                // even if cancellation arrives before it gets to run.
                readJobs += launch(readCoroutineContext, start = CoroutineStart.ATOMIC) {
                    try {
                        ensureActive()
                        val backup = action.request as? StateBackupRequest
                        if (backup == null) {
                            processAction(action, readContext)
                        } else {
                            processStateBackupAction(action, backup, verifyPrimaryData = {
                                verifyStateBackupPrimaryData(readContext)
                            }, scan = { request ->
                                assertRequestModelReady(getDataModelId(request.dataModel))
                                val page = CompletableDeferred<ValuesResponse<IsRootDataModel>>()
                                processAction(StoreAction(request, page, null, null, action.executionContext), readContext)
                                page.await()
                            }, readAllocations = { model, key -> readStateAllocations(model, key, readContext) })
                        }
                    } catch (e: CancellationException) {
                        action.response.cancel(e)
                        throw e
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        action.response.completeExceptionally(e)
                    } finally {
                        if (readContext != null) {
                            try {
                                withContext(NonCancellable) {
                                    closeReadContext(readContext)
                                }
                            } catch (e: Throwable) {
                                e.rethrowIfFatal()
                                action.response.completeExceptionally(e)
                            }
                        }
                        readSemaphore.release()
                    }
                }
            } else {
                if (createReadContext == null) {
                    drainReads()
                }
                mutationBarrier.withLock {
                    val indexMaintenance = action.request as? IndexMaintenanceRequest<*>
                    val restore = action.request as? RestoreVersionRequest
                    val transaction = action.request as? TransactionStoreRequest
                    val atomic = action.request as? AtomicStoreRequest
                    if (indexMaintenance != null) {
                        processIndexMaintenanceAction(action, indexMaintenance)
                    } else if (restore != null) {
                        try {
                            action.withCapturedRequestContext { processRestoreVersionRequest(restore) }
                            @Suppress("UNCHECKED_CAST")
                            (action.response as CompletableDeferred<RestoreVersionResponse>).complete(RestoreVersionResponse)
                        } catch (error: Throwable) {
                            action.rethrowIfFatalMutationFailure(error)
                            action.response.completeExceptionally(error)
                        }
                    } else if (transaction != null) {
                        @Suppress("UNCHECKED_CAST")
                        val response = action.response as CompletableDeferred<TransactionResponse>
                        try {
                            response.complete(action.withCapturedRequestContext {
                                val request = transaction.transaction
                                val origin = transaction.receiptOrigin
                                when {
                                    transaction.receiptOnly -> processTransactionReceiptRequest(request, origin)
                                    origin != null -> processTransactionRequestWithReceiptOrigin(request, nextTransactionClock(HLC()), origin)
                                    else -> processTransactionRequest(request, nextTransactionClock(HLC()))
                                }
                            })
                        }
                        catch (abort: TransactionAbort) { response.complete(abort.response) }
                        catch (abort: AtomicAbort) { response.complete(abort.response.asTransactionResponse()) }
                        catch (error: Throwable) {
                            response.complete(TransactionResponse(if (transaction.transaction.commit) TransactionStatus.OutcomeUnknown else TransactionStatus.Aborted, message = error.message))
                            action.rethrowIfFatalMutationFailure(error)
                        }
                    } else if (atomic == null) {
                        processAction(action, null)
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        val response = action.response as CompletableDeferred<AtomicResponse>
                        try {
                            response.complete(action.withCapturedRequestContext {
                                processAtomicRequest(atomic.atomic, nextTransactionClock(HLC()))
                            })
                        } catch (abort: AtomicAbort) {
                            response.complete(abort.response)
                        } catch (error: Throwable) {
                            response.complete(AtomicResponse(AtomicStatus.OutcomeUnknown, message = error.message))
                            action.rethrowIfFatalMutationFailure(error)
                        }
                    }
                }
            }
        }
        drainReads()
    }

    private suspend inline fun <T> StoreAction<*, *, *>.withCapturedRequestContext(crossinline block: suspend () -> T): T {
        val context = executionContext as? CoroutineContext ?: return block()
        return withContext(context) { block() }
    }

    private suspend fun StoreAction<*, *, *>.rethrowIfFatalMutationFailure(error: Throwable) {
        if (error is CancellationException && executionContext is CoroutineContext) {
            // A captured migration request can lose ownership while the store actor stays active.
            currentCoroutineContext().ensureActive()
        } else error.rethrowIfFatal()
    }

    /** Get [dataModel] id to identify it for storage */
    fun getDataModelId(dataModel: IsRootDataModel) =
        dataModelRegistry.getDataModelId(dataModel)

    override suspend fun close() {
        if (!startClosingDataStore()) return
        cancelAndJoinDataStoreScope()
    }

    override suspend fun closeAllListeners() {
        if (isClosed) return

        try {
            waitForInit()

            if (isClosed) return

            val listenersRemoved = CompletableDeferred<Unit>()
            awaitPendingResponse(listenersRemoved) {
                updateSharedFlow.emit(RemoveAllUpdateListenersAction(listenersRemoved))
            }
            onAllUpdateListenersRemoved()
        } catch (error: Throwable) {
            // Closing the store also closes every listener, including removals
            // waiting for initialization or for the update actor's acknowledgement.
            if (!isShutdownSignal(error)) throw error
        }
    }

    /** Fail live listeners when a backend cannot safely continue an incremental stream. */
    protected suspend fun failAllListeners(cause: Throwable) {
        if (isClosed) return
        updateSharedFlow.emit(FailAllUpdateListenersAction(cause))
    }

    /** Fail views whose incremental stream includes the affected model. */
    protected suspend fun failModelListeners(modelId: UInt, cause: Throwable) {
        if (isClosed) return
        updateSharedFlow.emit(FailModelUpdateListenersAction(modelId, cause))
    }

    suspend fun use(block: suspend AbstractDataStore.() -> Unit) {
        try {
            block()
        } finally {
            close()
        }
    }

    private fun trackPendingResponse(response: CompletableDeferred<*>) {
        synchronized(pendingResponsesLock) {
            ensureOpen()
            pendingResponses += response
        }
    }

    private fun untrackPendingResponse(response: CompletableDeferred<*>) {
        synchronized(pendingResponsesLock) {
            pendingResponses -= response
        }
    }

    private fun failPendingResponses(error: Throwable) {
        val responses = synchronized(pendingResponsesLock) {
            pendingResponses.toList().also { pendingResponses.clear() }
        }
        responses.forEach { it.completeExceptionally(error) }
    }

    protected suspend fun startClosingDataStore(): Boolean {
        val closeError = StorageException("DataStore is closed")
        if (!closeCause.compareAndSet(null, closeError)) return false
        storeChannel.close()
        storeActorHasStarted.completeExceptionally(closeError)
        updateSharedFlowHasStarted.completeExceptionally(closeError)
        failPendingResponses(closeError)

        return true
    }

    protected suspend fun cancelAndJoinDataStoreScope() {
        this@AbstractDataStore.coroutineContext[Job]?.cancelAndJoin()
    }

    private suspend fun awaitPendingResponse(
        response: CompletableDeferred<Unit>,
        sendAction: suspend () -> Unit,
    ) {
        trackPendingResponse(response)
        try {
            sendAction()
            response.await()
        } catch (error: Throwable) {
            response.completeExceptionally(error)
            throw error
        } finally {
            untrackPendingResponse(response)
        }
    }
}

/** Creates update listener for request with [response] */
private fun <DM: IsRootDataModel, RP: IsDataResponse<DM>> IsFlowRequest<DM, RP>.createUpdateListener(
    response: RP
) =
    when (this) {
        is IsScanRequest<DM, RP> -> {
            val continuation = (this as? ScanRequest<DM>)?.resolveCursor()
            UpdateListenerForScan(
                request = this,
                scanRange = this.dataModel.createScanRange(
                    this.where,
                    continuation?.key?.bytes ?: this.startKey?.bytes,
                    continuation == null && this.includeStart,
                ),
                response = response
            )
        }
        is IsGetRequest<DM, RP> -> {
            UpdateListenerForGet(
                request = this,
                response = response
            )
        }
        else -> throw RequestException("Unsupported request type for update listener: $this")
    }

/**
 * Index listeners need complete initial values to retain ordering independently from the public projection.
 * The listener applies the original projection when emitting the initial values update.
 */
@Suppress("UNCHECKED_CAST")
private fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> RQ.withFullValuesForListener(): RQ =
    when (this) {
        is ScanRequest<*> -> (this as ScanRequest<DM>).let { request ->
            val continuation = request.resolveCursor()
            fun fullScan(cursor: ScanCursor?) = request.dataModel.scan(
                startKey = request.startKey,
                select = null,
                where = request.where,
                order = request.order,
                limit = request.limit,
                includeStart = request.includeStart,
                toVersion = request.toVersion,
                filterSoftDeleted = request.filterSoftDeleted,
                aggregations = request.aggregations,
                allowTableScan = request.allowTableScan,
                cursor = cursor,
            )
            val cursor = continuation?.let {
                fullScan(null).createCursor(Key(it.key.bytes), it.orderKey?.bytes, it.originalWindow)
            }
            fullScan(cursor) as RQ
        }
        else -> this
    }
