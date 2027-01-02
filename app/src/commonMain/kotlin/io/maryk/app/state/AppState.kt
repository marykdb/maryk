package io.maryk.app.state

import maryk.core.query.createRequestContext
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.maryk.app.config.ConnectResult
import io.maryk.app.config.StoreConnection
import io.maryk.app.config.StoreConnector
import io.maryk.app.config.StoreDefinition
import io.maryk.app.data.AggregationConfig
import io.maryk.app.data.AggregationDefinition
import io.maryk.app.data.ApplyResult
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.DataImportScope
import io.maryk.app.data.ImportPreview
import io.maryk.app.data.ImportSnapshot
import io.maryk.app.data.ImportPartialFailure
import io.maryk.app.data.ModelExportFormat
import io.maryk.app.data.modelExportFileNames
import io.maryk.app.data.ProtoDataSchemaMismatch
import io.maryk.app.data.ScanQueryParser
import io.maryk.app.data.ambiguousTimeTravelInput
import io.maryk.app.data.aggregationLimitHint
import io.maryk.app.data.aggregationScanLimits
import io.maryk.app.data.applyChanges
import io.maryk.app.data.buildAggregations
import io.maryk.app.data.buildSummary
import io.maryk.app.data.dataExportFileNames
import io.maryk.app.data.detectImportFormat
import io.maryk.app.data.detectImportScope
import io.maryk.app.data.detectVersionedImport
import io.maryk.app.data.exportAllDataToManagedRevision
import io.maryk.app.data.exportModelDataToFolder
import io.maryk.app.data.exportModelToFolder
import io.maryk.app.data.fileNameHash
import io.maryk.app.data.singleModelExportFileName
import io.maryk.app.data.serializeAllModelDefinitions
import io.maryk.app.data.exportRowDataToFolder
import io.maryk.app.data.extensionsForImport
import io.maryk.app.data.importDataFromSnapshot
import io.maryk.app.data.importVersionedDataFromSnapshot
import io.maryk.app.data.loadCompleteChangesForKey
import io.maryk.app.data.parseValuesFromYaml
import io.maryk.app.data.pickDirectory
import io.maryk.app.data.pickFile
import io.maryk.app.data.preview
import io.maryk.app.data.rethrowIfFatalUnlessDocumentParse
import io.maryk.app.data.resolveDisplayFields
import io.maryk.app.data.resolveTimeTravel
import io.maryk.app.data.runCatchingDocumentInput
import io.maryk.app.data.rowExportModelFileParts
import io.maryk.app.data.serializeRecordToYaml
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import maryk.core.aggregations.AggregationsResponse
import maryk.core.clock.HLC
import maryk.core.exceptions.DefNotFoundException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.requests.ScanCursor as CoreScanCursor
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.AuthFail
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.migration.hasLegacyIncrementingMapStorage
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.migration.MigrationAdminSnapshot
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.datastore.shared.captureSnapshotVersion
import maryk.file.publishManagedRevisionStreaming
import kotlin.time.Instant

private const val checkingHistoricalCutoff = "Checking the historical cutoff…"

@Stable
class BrowserState internal constructor(
    private val connector: StoreConnector,
    private val scope: CoroutineScope,
    private val transferDispatcher: CoroutineDispatcher,
) {
    constructor(connector: StoreConnector, scope: CoroutineScope) : this(connector, scope, Dispatchers.IO)

    val sqlConsole = SqlConsoleState(scope).also { it.onStoreChanged = ::refreshAfterSqlWrite }

    fun runSql(parameterCount: Int, explain: Boolean = false) {
        if (isClosing) return
        if (timeTravelEnabled) {
            val version = timeTravelVersion ?: return
            sqlConsole.runAtHistoricalCutoff(parameterCount, explain, version)
        } else sqlConsole.run(parameterCount, explain)
    }

    var activeConnection by mutableStateOf<StoreConnection?>(null)
        private set
    internal val hasRetainedHistory get() = activeConnection?.dataStore?.keepAllVersions == true
    internal val canExportHistory
        get() = hasRetainedHistory && (timeTravelVersion != null || activeConnection?.dataStore?.supportsSnapshotVersion == true)

    var isClosing by mutableStateOf(false)
        private set

    var models by mutableStateOf<List<ModelEntry>>(emptyList())
        private set

    var selectedModelId by mutableStateOf<UInt?>(null)
        private set

    var scanConfig by mutableStateOf(ScanConfig())
        private set

    var scanResults by mutableStateOf<List<ScanRow>>(emptyList())
        private set

    var scanStatus by mutableStateOf<String?>(null)
        private set

    private var scanFailure by mutableStateOf<ScanPageResult.Error?>(null)
    val scanError: String? get() = scanFailure?.message
    internal val scanRecovery: ScanRecovery? get() = scanFailure?.recovery

    var scanGeneration by mutableStateOf(0)
        private set

    private var isWorkingInBackground by mutableStateOf(false)
    internal var isLoadingRecord by mutableStateOf(false)
        private set
    private var pendingStoreWrites by mutableStateOf(0)
    private var activeExports by mutableStateOf(0)

    var isWorking: Boolean
        get() = isWorkingInBackground || isLoadingRecord || isAggregating || isScanning || timeTravelInputError == checkingHistoricalCutoff ||
            pendingStoreWrites > 0 || activeExports > 0 || isPreparingImport
        private set(value) {
            isWorkingInBackground = value
        }

    private val scanBusyState = ScanBusyState()
    private var scanJob: Job? = null
    private val deleteSubmissionGuard = DeleteSubmissionGuard()

    val isScanning: Boolean
        get() = scanBusyState.isScanning

    val isDeleting: Boolean
        get() = deleteSubmissionGuard.isDeleting

    var aggregationConfig by mutableStateOf(AggregationConfig())
        private set

    var aggregationResult by mutableStateOf<AggregationsResponse?>(null)
        private set

    var aggregationStatus by mutableStateOf<String?>(null)
        private set

    var isAggregating by mutableStateOf(false)
        private set

    var timeTravelEnabled by mutableStateOf(false)
        private set

    var timeTravelDate by mutableStateOf("")
        private set

    var timeTravelTime by mutableStateOf("")
        private set

    internal var timeTravelVersion by mutableStateOf<ULong?>(null)
        private set

    internal var timeTravelRevision by mutableStateOf<ULong?>(null)
        private set

    internal val canViewRevision: Boolean
        get() = !isClosing && !timeTravelEnabled && hasRetainedHistory && !isLoadingRecord &&
            !sqlConsole.running && !sqlConsole.transactionActive && sqlConsole.pendingCommit == null

    internal var timeTravelOffsets by mutableStateOf<List<UtcOffset>>(emptyList())
        private set

    internal var timeTravelOffset by mutableStateOf<UtcOffset?>(null)
        private set

    private var preferredTimeTravelOffset: UtcOffset? = null
    private var timeTravelLookup: Job? = null
    private var timeTravelSnapshotBoundary: ULong? = null
    private var timeTravelUsesDefault = false

    var timeTravelInputError by mutableStateOf<String?>(null)
        private set

    private var aggregationGeneration = 0
    private var aggregationJob: Job? = null

    private var modelCountGeneration = 0

    private var connectJob: Job? = null
    internal var requestedStore by mutableStateOf<StoreDefinition?>(null)
        private set
    internal var connectionError by mutableStateOf<String?>(null)
        private set
    internal val isConnecting: Boolean get() = isWorkingInBackground

    private var modelCountJob: Job? = null
    private val pendingModelCounts = linkedSetOf<UInt>()

    fun currentTimeTravelVersion(): ULong? {
        if (!timeTravelEnabled) return null
        return checkNotNull(timeTravelVersion) {
            timeTravelInputError ?: "Time travel error: enter a valid date and time."
        }
    }

    var recordDetails by mutableStateOf<RecordDetails?>(null)
        private set
    internal var recordOpenRequest by mutableStateOf(0)
        private set
    internal var recordReadNotice by mutableStateOf<RecordReadNotice?>(null)
        private set

    var selectedModelField by mutableStateOf<ModelFieldRef?>(null)
        private set

    var pendingHighlightKey by mutableStateOf<Key<IsRootDataModel>?>(null)
        private set

    var pendingHighlightModelId by mutableStateOf<UInt?>(null)
        private set

    private var recordLoadGeneration = 0
    private var selectedRecord: RecordSelection? = null
    private var recordLoadJob: Job? = null
    private var historyJob: Job? = null
    private var historyGeneration = 0
    private var historyVisible = true
    private var historyReady = false
    internal var isLoadingHistory by mutableStateOf(false)
        private set
    internal var historyLoadError by mutableStateOf<String?>(null)
        private set

    var referenceBackTarget by mutableStateOf<ReferenceBackTarget?>(null)
        private set

    internal var actionNotice by mutableStateOf<BrowserActionNotice?>(null)
        private set

    val lastActionMessage: String? get() = actionNotice?.text ?: connectionError

    var migrationDialogVisible by mutableStateOf(false)
        private set

    var migrationSnapshot by mutableStateOf<MigrationAdminSnapshot?>(null)
        private set

    var migrationStatusMessage by mutableStateOf<String?>(null)
        private set

    var isMigrationAdminWorking by mutableStateOf(false)
        private set

    var exportDialog by mutableStateOf<ExportDialogRequest?>(null)
        private set

    var dataExportDialog by mutableStateOf<ExportDataDialogRequest?>(null)
        private set

    var dataExportFormatDialog by mutableStateOf<DataExportFormatDialogRequest?>(null)
        private set

    var dataImportDialog by mutableStateOf<ImportDataDialogRequest?>(null)
        private set

    private var preparedImport by mutableStateOf<PreparedImport?>(null)
    private var isPreparingImport by mutableStateOf(false)
    private var isWritingImport by mutableStateOf(false)
    private var importPreparationJob: Job? = null

    internal val canOpenImportDialog: Boolean
        get() = !isClosing && !timeTravelEnabled && !isPreparingImport && !isWritingImport &&
            preparedImport == null && dataImportDialog == null

    val dataImportModelDialog: ImportModelDialogRequest?
        get() = preparedImport?.request
    internal val suggestedImportModelId: UInt?
        get() = preparedImport?.suggestedModelId

    var exportToastMessage by mutableStateOf<String?>(null)
        private set

    var historyChanges by mutableStateOf<List<VersionedChanges>>(emptyList())
        private set

    internal var deleteTarget by mutableStateOf<RecordEditTarget?>(null)
        private set

    val showDeleteDialog: Boolean
        get() = deleteTarget != null

    var pendingHardDelete by mutableStateOf(false)
        private set

    private var scanCursor by mutableStateOf(ScanPageCursor())

    private val modelRowCounts = mutableStateMapOf<UInt, ModelRowCount>()
    private val orderFieldsByModel = mutableStateMapOf<UInt, String>()
    private val filterTextByModel = mutableStateMapOf<UInt, String>()
    private val aggregationConfigByModel = mutableStateMapOf<UInt, AggregationConfig>()

    fun connect(definition: StoreDefinition) {
        if (isClosing || waitForStoreOperations()) return
        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
            reportAction("Finish or cancel SQL writes and resolve any pending commit before changing stores.")
            return
        }
        connectJob?.cancel()
        requestedStore = definition
        connectionError = null
        isWorking = true
        clearLastActionMessage()
        scanStatus = null
        connectJob = scope.launch {
            var unclaimedConnection: StoreConnection? = null
            try {
                val result = runCatchingNonFatal {
                    withContext(Dispatchers.IO + NonCancellable) {
                        connector.connect(definition).also { connectionResult ->
                            if (connectionResult is ConnectResult.Success) {
                                unclaimedConnection = connectionResult.connection
                            }
                        }
                    }
                }.getOrElse { error ->
                    reportConnectionError(error.message ?: error::class.simpleName ?: "Unknown error")
                    isWorking = false
                    return@launch
                }
                if (isClosing) return@launch
                when (result) {
                    is ConnectResult.Error -> {
                        reportConnectionError(result.message)
                        isWorking = false
                    }
                    is ConnectResult.Success -> {
                        if (waitForStoreOperations()) {
                            isWorking = false
                            return@launch
                        }
                        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
                            reportAction("Finish SQL writes and resolve any pending commit before changing stores.")
                            isWorking = false
                            return@launch
                        }
                        sqlConsole.detach()
                        clearTimeTravelLookup()
                        timeTravelVersion = null
                        timeTravelInputError = null
                        scanConfig = scanConfig.copy(toVersion = "")
                        val closeFailure = runCatchingNonFatal { activeConnection?.close() }.exceptionOrNull()
                        activeConnection = result.connection
                        resetImport()
                        resetMigrationAdmin()
                        sqlConsole.attach(result.connection.dataStore)
                        unclaimedConnection = null
                        models = collectModels(result.connection.dataStore)
                        resetModelCounts()
                        aggregationConfigByModel.clear()
                        aggregationConfig = AggregationConfig()
                        invalidateAggregations()
                        selectedModelId = models.firstOrNull()?.id
                        resetScan()
                        scanStatus = if (models.isEmpty()) {
                            "No models found in the connected store."
                        } else {
                            null
                        }
                        clearRecordSelection()
                        referenceBackTarget = null
                        closeFailure?.let { reportAction("Previous store cleanup failed: ${it.message ?: it::class.simpleName ?: "Unknown error"}") }
                        isWorking = false
                        if (timeTravelEnabled && !hasRetainedHistory) {
                            updateTimeTravelEnabled(false)
                        }
                        if (timeTravelEnabled) {
                            updateTimeTravelVersion(useLatest = timeTravelUsesDefault)
                        } else {
                            refreshModelCounts()
                            if (selectedModelId != null) scanFromStart()
                        }
                    }
                }
            } finally {
                unclaimedConnection?.let { connection ->
                    withContext(Dispatchers.IO + NonCancellable) {
                        runCatchingNonFatal { connection.close() }
                    }
                }
            }
        }
    }

    internal fun retryConnection() {
        if (activeConnection == null && !isConnecting) requestedStore?.let(::connect)
    }

    private fun reportConnectionError(error: String) {
        if (activeConnection == null) connectionError = error else reportAction(error)
    }

    fun disconnect() {
        if (isClosing || waitForStoreOperations()) return
        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
            reportAction("Finish or cancel SQL writes and resolve any pending commit before disconnecting.")
            return
        }
        val connection = detachConnection()
        reportDisconnected(runCatchingNonFatal { connection?.close() }.exceptionOrNull())
    }

    internal var confirmWindowClose: ((proceed: () -> Unit) -> Boolean)? = null

    internal fun requestClose(onClosed: () -> Unit) {
        if (confirmWindowClose?.invoke { closeWindow(onClosed) } == true) return
        closeWindow(onClosed)
    }

    private fun closeWindow(onClosed: () -> Unit) {
        if (isClosing || waitForStoreOperations()) return
        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
            reportAction("Window close failed. Open SQL console to finish or cancel writes and resolve any pending commit.")
            return
        }
        isClosing = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val finishSql = sqlConsole.finishForWindowClose()
                if (finishSql.isFailure) {
                    reportAction(
                        "Window close failed. Open SQL console to finish the transaction. " +
                            (finishSql.exceptionOrNull()?.message ?: "Transaction cleanup failed."),
                    )
                    return@launch
                }
                val opening = connectJob
                val connection = detachConnection()
                val closeFailure = withContext(NonCancellable) {
                    opening?.join()
                    if (connection == null) null else withContext(Dispatchers.IO) {
                        runCatchingNonFatal { connection.close() }.exceptionOrNull()
                    }
                }
                reportDisconnected(closeFailure)
                onClosed()
            } finally {
                isClosing = false
            }
        }
    }

    private fun detachConnection(): StoreConnection? {
        sqlConsole.detach()
        clearTimeTravelLookup()
        timeTravelVersion = null
        timeTravelInputError = null
        scanConfig = scanConfig.copy(toVersion = "")
        connectJob?.cancel()
        connectJob = null
        requestedStore = null
        connectionError = null
        resetModelCounts()
        isWorking = false
        val connection = activeConnection
        activeConnection = null
        resetImport()
        resetMigrationAdmin()
        invalidateScanRequests()
        models = emptyList()
        selectedModelId = null
        scanResults = emptyList()
        scanCursor = ScanPageCursor()
        clearRecordSelection()
        referenceBackTarget = null
        clearPendingHighlight()
        scanStatus = null
        orderFieldsByModel.clear()
        filterTextByModel.clear()
        aggregationConfigByModel.clear()
        aggregationConfig = AggregationConfig()
        invalidateAggregations()
        return connection
    }

    private fun waitForStoreOperations(): Boolean {
        val operation = when {
            pendingStoreWrites > 0 -> "A write"
            activeExports > 0 -> "An export"
            else -> return false
        }
        reportAction("$operation is in progress. Wait for it to finish before changing or closing the store.")
        return true
    }

    private fun launchStoreWrite(block: suspend () -> Unit) {
        pendingStoreWrites += 1
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block()
            } finally {
                pendingStoreWrites -= 1
            }
        }
    }

    private fun reportDisconnected(closeFailure: Throwable?) {
        val message = closeFailure?.let {
            "Disconnected with cleanup errors: ${it.message ?: it::class.simpleName ?: "Unknown error"}"
        } ?: "Disconnected."
        reportAction(message, isError = closeFailure != null)
        if (closeFailure != null) {
            System.err.println(message)
        }
    }

    fun clearLastActionMessage() {
        actionNotice = null
    }

    internal fun reportColumnPinError(text: String) = reportAction(text)

    private fun reportAction(text: String, isError: Boolean = true) {
        actionNotice = BrowserActionNotice(text, isError)
    }

    fun selectModel(modelId: UInt) {
        selectedModelId = modelId
        clearRecordSelection()
        referenceBackTarget = null
        clearPendingHighlight()
        scanConfig = scanConfig.copy(
            orderFields = orderFieldsByModel[modelId].orEmpty(),
            filterText = filterTextByModel[modelId].orEmpty(),
        )
        aggregationConfig = aggregationConfigByModel[modelId] ?: AggregationConfig()
        invalidateAggregations()
        scanFromStart()
    }

    fun updateOrderFields(orderFields: String) {
        selectedModelId?.let { orderFieldsByModel[it] = orderFields }
        scanConfig = scanConfig.copy(orderFields = orderFields)
        scanFromStart()
    }

    fun updateFilterText(filterText: String) {
        selectedModelId?.let { filterTextByModel[it] = filterText }
        scanConfig = scanConfig.copy(filterText = filterText)
        scanFromStart()
    }

    fun updateIncludeDeleted(includeDeleted: Boolean) {
        if (scanConfig.includeDeleted == includeDeleted) return
        scanConfig = scanConfig.copy(includeDeleted = includeDeleted)
        invalidateAggregations()
        scanFromStart()
    }

    fun updateAggregationFilterText(filterText: String) {
        updateAggregationConfig(aggregationConfig.copy(filterText = filterText))
    }

    fun updateAggregationLimit(limit: Int) {
        updateAggregationConfig(aggregationConfig.copy(limit = limit))
    }

    fun addAggregationDefinition(definition: AggregationDefinition) {
        updateAggregationConfig(
            aggregationConfig.copy(definitions = aggregationConfig.definitions + definition)
        )
        aggregationStatus = null
    }

    fun updateAggregationDefinition(definition: AggregationDefinition) {
        val updated = aggregationConfig.definitions.map { current ->
            if (current.id == definition.id) definition else current
        }
        updateAggregationConfig(aggregationConfig.copy(definitions = updated))
        aggregationStatus = null
    }

    fun removeAggregationDefinition(id: String) {
        updateAggregationConfig(
            aggregationConfig.copy(definitions = aggregationConfig.definitions.filterNot { it.id == id })
        )
    }

    fun clearAggregationResults() {
        invalidateAggregations()
    }

    fun runAggregations() {
        if (isAggregating) return
        timeTravelInputError?.let { error ->
            aggregationResult = null
            aggregationStatus = error
            return
        }
        val connection = activeConnection ?: return
        val dataModel = resolveSelectedModel(connection.dataStore) ?: return
        val config = aggregationConfig
        if (config.definitions.isEmpty()) {
            aggregationStatus = "Add an aggregation first."
            return
        }
        val limit = config.limit
        if (limit !in aggregationScanLimits) {
            aggregationStatus = aggregationLimitHint
            return
        }

        val requestContext = ScanQueryParser.createRequestContext(dataModel)
        val where = config.filterText.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseFilter(dataModel, raw)
            } catch (e: Throwable) {
                e.rethrowIfFatalUnlessDocumentParse()
                aggregationStatus = "Filter error: ${e.message ?: e::class.simpleName}"
                return
            }
        }

        val aggregations = try {
            buildAggregations(dataModel, requestContext, config.definitions)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            aggregationStatus = "Aggregation error: ${e.message ?: e::class.simpleName}"
            return
        }

        val toVersion = currentTimeTravelVersion()
        val filterSoftDeleted = !scanConfig.includeDeleted
        val requestGeneration = ++aggregationGeneration
        isAggregating = true
        aggregationResult = null
        aggregationStatus = "Running aggregation..."
        aggregationJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    dataModel.scan(
                        where = where,
                        limit = limit.toUInt(),
                        filterSoftDeleted = filterSoftDeleted,
                        aggregations = aggregations,
                        allowTableScan = true,
                        toVersion = toVersion,
                    ).let { connection.dataStore.execute(it) }
                }
            }
            if (requestGeneration != aggregationGeneration) return@launch
            if (result.isSuccess) {
                val response = result.getOrNull()
                aggregationResult = response?.aggregations
                val count = response?.values?.size ?: 0
                val sample = if (count == 1) "1 matching record" else "$count matching records"
                aggregationStatus = when {
                    response == null || response.aggregations == null -> "Aggregation returned no results."
                    count == 0 -> "No matching records."
                    count == limit -> "Based on $sample · limit reached"
                    else -> "Based on $sample"
                }
            } else {
                aggregationResult = null
                aggregationStatus = "Aggregation failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isAggregating = false
            aggregationJob = null
        }
    }

    private fun updateAggregationConfig(config: AggregationConfig) {
        if (aggregationConfig == config) return
        aggregationConfig = config
        selectedModelId?.let { aggregationConfigByModel[it] = config }
        invalidateAggregations()
    }

    fun selectModelField(field: ModelFieldRef?) {
        selectedModelField = field
    }

    fun openReference(
        modelName: String,
        key: Key<IsRootDataModel>,
        setBackTarget: Boolean = true,
    ) {
        val (modelId, _) = resolveModelByName(modelName) ?: return
        openReferenceById(modelId, key, setBackTarget)
    }

    fun openReferenceById(
        modelId: UInt,
        key: Key<IsRootDataModel>,
        setBackTarget: Boolean = true,
    ) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val targetModel = connection.dataStore.dataModelsById[modelId] ?: return
        var backTarget = referenceBackTarget
        if (setBackTarget) {
            val details = recordDetails
            if (details != null) {
                val backModelId = models.firstOrNull { it.name == details.model.Meta.name }?.id
                    ?: selectedModelId
                if (backModelId != null) {
                    backTarget = ReferenceBackTarget(
                        modelId = backModelId,
                        modelName = details.model.Meta.name,
                        key = details.key,
                        keyText = details.keyText,
                    )
                }
            }
        }
        selectModel(modelId)
        referenceBackTarget = backTarget
        pendingHighlightKey = key
        pendingHighlightModelId = modelId
        openRecord(connection, targetModel, key)
    }

    fun clearPendingHighlight() {
        pendingHighlightKey = null
        pendingHighlightModelId = null
    }

    fun backToReferenceTarget() {
        if (hasInvalidTimeTravelInput()) return
        val target = referenceBackTarget ?: return
        referenceBackTarget = null
        openReferenceById(target.modelId, target.key, setBackTarget = false)
    }

    fun clearReferenceBackTarget() {
        referenceBackTarget = null
    }

    fun toggleTimeTravel() {
        updateTimeTravelEnabled(!timeTravelEnabled)
    }

    internal fun viewRevision(version: ULong) {
        if (!canViewRevision || historyChanges.none { it.version == version }) return
        // Keep the full logical timestamp. A round trip through local time would
        // include later edits made in the same second as this revision.
        sqlConsole.writeMode = false
        timeTravelRevision = version
        timeTravelEnabled = true
        updateTimeTravelVersion()
    }

    fun updateTimeTravelEnabled(enabled: Boolean) {
        if (timeTravelEnabled == enabled) return
        if (enabled && activeConnection?.dataStore?.keepAllVersions == false) {
            reportAction("This store retains the current version only.")
            return
        }
        if (enabled) sqlConsole.writeMode = false
        timeTravelEnabled = enabled
        val useLatest = enabled && (timeTravelUsesDefault || timeTravelDate.isBlank() && timeTravelTime.isBlank())
        updateTimeTravelVersion(useLatest)
    }

    fun updateTimeTravelDate(value: String) {
        if (timeTravelDate == value && timeTravelRevision == null) return
        timeTravelRevision = null
        timeTravelUsesDefault = false
        timeTravelDate = value
        preferredTimeTravelOffset = null
        updateTimeTravelVersion()
    }

    fun updateTimeTravelTime(value: String) {
        if (timeTravelTime == value && timeTravelRevision == null) return
        timeTravelRevision = null
        timeTravelUsesDefault = false
        timeTravelTime = value
        updateTimeTravelVersion()
    }

    internal fun chooseTimeTravelOffset(offset: UtcOffset) {
        if (offset !in timeTravelOffsets || offset == timeTravelOffset) return
        timeTravelUsesDefault = false
        preferredTimeTravelOffset = offset
        updateTimeTravelVersion()
    }

    private fun clearTimeTravelLookup() {
        timeTravelLookup?.cancel()
        timeTravelLookup = null
        timeTravelSnapshotBoundary = null
        // A selected revision belongs to one connection. Keep the date/time
        // inputs separate so switching stores cannot reuse its version.
        if (timeTravelRevision != null) {
            timeTravelRevision = null
            timeTravelEnabled = false
        }
    }

    private fun setDefaultTimeTravelFields(version: ULong) {
        val instant = Instant.fromEpochMilliseconds(HLC(version).toPhysicalUnixTime().toLong())
        val zone = TimeZoneContext.System.currentTimeZone()
        val dateTime = instant.toLocalDateTime(zone)
        val offset = zone.offsetAt(instant)
        preferredTimeTravelOffset = offset
        timeTravelDate = "%04d-%02d-%02d".format(dateTime.year, dateTime.month.number, dateTime.day)
        timeTravelTime = "%02d:%02d:%02d".format(dateTime.hour, dateTime.minute, dateTime.second)
        val choices = resolveTimeTravel(timeTravelDate, timeTravelTime, zone).choices
        timeTravelOffsets = if (choices.size > 1) choices.map { it.offset } else emptyList()
        timeTravelOffset = offset
    }

    private fun updateTimeTravelVersion(useLatest: Boolean = false) {
        timeTravelLookup?.cancel()
        if (!timeTravelEnabled) {
            clearTimeTravelLookup()
            timeTravelOffsets = emptyList()
            timeTravelOffset = null
            applyTimeTravelVersion(null, null)
            return
        }

        val connection = activeConnection
        val store = connection?.dataStore
        val latestWallClockVersion = HLC(HLC().toPhysicalUnixTime() - 1uL, 0xFFFFFu).timestamp
        if (useLatest) {
            timeTravelUsesDefault = true
            setDefaultTimeTravelFields(latestWallClockVersion)
            if (store?.supportsSnapshotVersion == true) checkTimeTravelBoundary(connection, requested = null)
            else applyTimeTravelVersion(latestWallClockVersion, null)
            return
        }

        val requested = timeTravelRevision ?: resolveTimeTravelInput() ?: return
        val boundary = timeTravelSnapshotBoundary
        if (store?.supportsSnapshotVersion == true) {
            if (boundary != null && requested < boundary) applyTimeTravelVersion(requested, null)
            else checkTimeTravelBoundary(connection, requested)
        } else if (requested > latestWallClockVersion) {
            applyTimeTravelVersion(null, "Choose a time that has already elapsed.")
        } else applyTimeTravelVersion(requested, null)
    }

    private fun resolveTimeTravelInput(): ULong? {
        val resolution = resolveTimeTravel(timeTravelDate, timeTravelTime, TimeZoneContext.System.currentTimeZone())
        val choices = resolution.choices
        timeTravelOffsets = if (choices.size > 1) choices.map { it.offset } else emptyList()
        val chosen = choices.singleOrNull() ?: choices.firstOrNull { it.offset == preferredTimeTravelOffset }
        timeTravelOffset = chosen?.offset
        if (choices.size < 2) preferredTimeTravelOffset = null
        if (chosen == null) {
            applyTimeTravelVersion(null, resolution.error ?: ambiguousTimeTravelInput)
        }
        return chosen?.version
    }

    private fun checkTimeTravelBoundary(connection: StoreConnection, requested: ULong?) {
        applyTimeTravelVersion(null, checkingHistoricalCutoff)
        timeTravelLookup = scope.launch {
            val boundary = runCatchingNonFatal { connection.dataStore.captureSnapshotVersion() }
            if (!isActive || activeConnection !== connection || !timeTravelEnabled) return@launch
            boundary.onSuccess { upperBound ->
                timeTravelSnapshotBoundary = upperBound
                when {
                    upperBound == 0uL -> applyTimeTravelVersion(null, "The store has no historical read boundary.")
                    requested == null -> {
                        setDefaultTimeTravelFields(upperBound - 1uL)
                        applyTimeTravelVersion(upperBound - 1uL, null)
                    }
                    requested < upperBound -> applyTimeTravelVersion(requested, null)
                    else -> applyTimeTravelVersion(null, "Choose a time before the store's latest snapshot boundary.")
                }
            }.onFailure { failure ->
                applyTimeTravelVersion(null, "Could not check the store's historical cutoff. ${failure.message.orEmpty()}".trimEnd())
            }
        }
    }

    private fun applyTimeTravelVersion(version: ULong?, inputError: String?) {
        if (timeTravelVersion == version && timeTravelInputError == inputError) return
        timeTravelVersion = version
        timeTravelInputError = inputError
        sqlConsole.invalidateReadContext()
        invalidateRecordLoadRequests()
        clearRecordContents()
        scanConfig = scanConfig.copy(
            toVersion = version?.toString().orEmpty()
        )
        if (inputError != null) {
            scanResults = emptyList()
            scanCursor = ScanPageCursor()
            invalidateScanRequests()
            scanStatus = inputError
            invalidateAggregations(inputError)
            resetModelCounts()
            return
        }
        invalidateAggregations()
        resetModelCounts()
        scanFromStart()
        refreshModelCounts()
        selectedRecord?.let { record -> activeConnection?.let { loadRecord(it, record) } }
    }

    internal fun requestRecordDeletion(details: RecordDetails) {
        val connection = activeConnection ?: return
        if (timeTravelEnabled || isDeleting || isLoadingRecord || recordReadNotice != null) return
        deleteTarget = RecordEditTarget(connection, details)
        pendingHardDelete = false
    }

    fun closeDeleteDialog() {
        pendingHardDelete = false
        deleteTarget = null
    }

    fun markPendingHardDelete(enabled: Boolean) {
        pendingHardDelete = enabled
    }

    fun scanFromStart() {
        if (hasInvalidTimeTravelInput()) return
        resetScan()
        loadNextPage(reset = true)
    }

    internal fun refreshBrowser() {
        if (hasInvalidTimeTravelInput()) return
        refreshModelCounts()
        scanFromStart()
        markAggregationStale()
        if (recordDetails?.dirty != true) refreshRecord()
    }

    private fun refreshAfterSqlWrite() {
        if (timeTravelEnabled) return
        refreshBrowser()
    }

    fun loadMoreScanResults() {
        loadNextPage(reset = false)
    }

    fun canLoadMoreScanResults(): Boolean {
        return !scanCursor.endReached && !isScanning && scanError == null
    }

    fun hasMoreScanResults(): Boolean {
        return !scanCursor.endReached
    }

    fun openRecord(row: ScanRow) = openRecord(row, onLoaded = null)

    internal fun openRecordForEditing(row: ScanRow, onLoaded: (RecordEditTarget) -> Unit) = openRecord(row, onLoaded)

    private fun openRecord(row: ScanRow, onLoaded: ((RecordEditTarget) -> Unit)?) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val dataModel = resolveSelectedModel(connection.dataStore) ?: return
        if (row.values.dataModel !== dataModel) return
        clearPendingHighlight()
        openRecord(connection, dataModel, row.key, onLoaded)
    }

    private fun openRecord(
        connection: StoreConnection,
        dataModel: IsRootDataModel,
        key: Key<IsRootDataModel>,
        onLoaded: ((RecordEditTarget) -> Unit)? = null,
    ) {
        val selection = RecordSelection(dataModel, key)
        selectedRecord = selection
        recordOpenRequest += 1
        loadRecord(connection, selection, onLoaded = onLoaded)
    }

    private fun loadRecord(
        connection: StoreConnection,
        selection: RecordSelection,
        retainContents: Boolean = false,
        onLoaded: ((RecordEditTarget) -> Unit)? = null,
    ) {
        invalidateRecordLoadRequests()
        if (!retainContents) clearRecordContents()
        val toVersion = currentTimeTravelVersion()
        val generation = recordLoadGeneration
        isLoadingRecord = true
        recordLoadJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatchingNonFatal {
                        loadRecordDetails(connection.dataStore, selection.model, selection.key, toVersion)
                    }
                }
                if (generation != recordLoadGeneration) return@launch
                val details = result.getOrElse { failure ->
                    if (!retainContents) clearRecordContents()
                    recordReadNotice = RecordReadNotice(failure.message ?: "The store could not return this record.", retryable = true)
                    return@launch
                }
                if (details == null) {
                    clearRecordContents()
                    val message = if (toVersion == null) "This record is no longer available."
                    else "Record not found at the selected time."
                    recordReadNotice = RecordReadNotice(message)
                    return@launch
                }
                recordDetails = details
                historyChanges = emptyList()
                loadHistory(connection, details, toVersion)
                onLoaded?.invoke(RecordEditTarget(connection, details))
            } finally {
                if (generation == recordLoadGeneration) {
                    recordLoadJob = null
                    isLoadingRecord = false
                }
            }
        }
    }

    fun updateRecordEditor(text: String) {
        recordDetails = recordDetails?.copy(
            editedYaml = text,
            dirty = text != recordDetails?.yaml,
        )
    }

    fun resetRecordEditor() {
        recordDetails = recordDetails?.copy(
            editedYaml = recordDetails?.yaml.orEmpty(),
            dirty = false,
        )
    }

    fun applyRecordChanges(useVersionGuard: Boolean = true) {
        if (timeTravelEnabled) {
            reportAction("Time travel mode active.")
            return
        }
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        launchStoreWrite {
            val result = withContext(Dispatchers.IO) {
                try {
                    val values = parseValuesFromYaml(details.model, details.editedYaml)
                    val changes = values.toChanges().toList()
                    val ifVersion = if (useVersionGuard) details.lastVersion else null
                    applyChanges(
                        dataStore = connection.dataStore,
                        dataModel = details.model,
                        key = details.key,
                        changes = changes,
                        ifVersion = ifVersion,
                        action = "Updated",
                    )
                } catch (e: Throwable) {
                    e.rethrowIfFatalUnlessDocumentParse()
                    ApplyResult("Update failed: ${e.message ?: e::class.simpleName}", success = false)
                }
            }
            reportAction(result.message, isError = !result.success)
            if (result.success) {
                refreshRecord()
                markAggregationStale(details.model)
                scanFromStart()
            }
        }
    }

    fun applyRecordChanges(changes: List<IsChange>, useVersionGuard: Boolean = true) {
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        applyRecordChanges(RecordEditTarget(connection, details), changes, useVersionGuard) {}
    }

    internal fun applyRecordChanges(
        target: RecordEditTarget,
        changes: List<IsChange>,
        useVersionGuard: Boolean = true,
        onCompleted: (ApplyResult) -> Unit,
    ) {
        if (timeTravelEnabled) {
            val result = ApplyResult("Time travel mode active.", success = false)
            reportAction(result.message, isError = !result.success)
            onCompleted(result)
            return
        }
        val (connection, details) = target
        if (activeConnection !== connection) {
            val result = ApplyResult("Store changed. Reopen this record to edit it.", success = false)
            reportAction(result.message, isError = !result.success)
            onCompleted(result)
            return
        }
        launchStoreWrite {
            val result = withContext(Dispatchers.IO) {
                try {
                    val ifVersion = if (useVersionGuard) details.lastVersion else null
                    applyChanges(
                        dataStore = connection.dataStore,
                        dataModel = details.model,
                        key = details.key,
                        changes = changes,
                        ifVersion = ifVersion,
                        action = "Updated",
                    )
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    ApplyResult("Update failed: ${e.message ?: e::class.simpleName}", success = false)
                }
            }
            if (activeConnection === connection) {
                reportAction(result.message, isError = !result.success)
                if (result.success) {
                    val current = recordDetails
                    if (current?.model === details.model && current.key == details.key) refreshRecord()
                    markAggregationStale(details.model)
                    if (currentDataModel() === details.model) scanFromStart()
                }
            }
            onCompleted(result)
        }
    }

    fun addRecord(values: Values<IsRootDataModel>, key: Key<IsRootDataModel>?) {
        val connection = activeConnection ?: return
        val dataModel = currentDataModel() ?: return
        addRecord(connection, dataModel, values, key) {}
    }

    internal fun addRecord(
        connection: StoreConnection?,
        dataModel: IsRootDataModel,
        values: Values<IsRootDataModel>,
        key: Key<IsRootDataModel>?,
        onCompleted: (ApplyResult) -> Unit,
    ) {
        val error = when {
            timeTravelEnabled -> "Time travel mode active."
            connection == null || activeConnection !== connection -> "Store changed. Reopen the editor to add a record."
            currentDataModel() !== dataModel -> "Model changed. Reopen the editor to add a record."
            else -> null
        }
        if (error != null) {
            reportAction(error)
            onCompleted(ApplyResult(error, success = false))
            return
        }
        checkNotNull(connection)
        val modelId = selectedModelId
        launchStoreWrite {
            val result = withContext(Dispatchers.IO) {
                try {
                    val request = if (key != null) dataModel.add(key to values) else dataModel.add(values)
                    val response: AddResponse<IsRootDataModel> = connection.dataStore.execute(request)
                    formatAddStatus(dataModel, response.statuses.firstOrNull())
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    ApplyResult("Add failed: ${e.message ?: e::class.simpleName}", success = false)
                }
            }
            if (activeConnection === connection) {
                reportAction(result.message, isError = !result.success)
                if (result.success) {
                    if (!timeTravelEnabled && modelId != null) refreshModelCounts(listOf(modelId))
                    markAggregationStale(dataModel)
                    if (selectedModelId == modelId) {
                        result.targetKey?.let { newKey ->
                            pendingHighlightKey = newKey
                            pendingHighlightModelId = modelId
                            openRecord(connection, dataModel, newKey)
                        }
                        scanFromStart()
                    }
                }
            }
            onCompleted(result)
        }
    }

    fun deleteRecord(hardDelete: Boolean) {
        val connection = activeConnection ?: return
        val target = deleteTarget
        if (target != null && target.connection !== connection) {
            closeDeleteDialog()
            return
        }
        val details = target?.details ?: recordDetails ?: return
        deleteRecord(connection, details.model, details.key, details.lastVersion, details.isDeleted, hardDelete)
    }

    fun deleteRow(row: ScanRow, hardDelete: Boolean = false) {
        val connection = activeConnection ?: return
        val model = currentDataModel() ?: return
        if (row.values.dataModel !== model) return
        deleteRecord(connection, model, row.key, row.lastVersion, row.isDeleted, hardDelete)
    }

    private fun deleteRecord(
        connection: StoreConnection,
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        lastVersion: ULong,
        isDeleted: Boolean,
        hardDelete: Boolean,
    ) {
        if (timeTravelEnabled) {
            reportAction("Time travel mode active.")
            return
        }
        if (isDeleted && !hardDelete) {
            reportAction("This record is already marked deleted.")
            return
        }
        if (!deleteSubmissionGuard.tryStart()) return
        closeDeleteDialog()
        launchStoreWrite {
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val response = connection.dataStore.execute(
                            model.delete(key, hardDelete = hardDelete, lastVersion = lastVersion),
                        )
                        formatDeleteStatus(
                            label = "${model.Meta.name} $key",
                            hardDelete = hardDelete,
                            status = response.statuses.firstOrNull(),
                        )
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        ApplyResult("Delete failed: ${e.message ?: e::class.simpleName}", success = false)
                    }
                }
                if (activeConnection !== connection) return@launchStoreWrite
                reportAction(result.message, isError = !result.success)
                if (result.success) {
                    if (!timeTravelEnabled) refreshModelCount(model)
                    markAggregationStale(model)
                    val current = selectedRecord
                    if (current?.model === model && current.key == key) {
                        if (hardDelete) clearRecordSelection() else refreshRecord()
                    }
                    if (currentDataModel() === model) scanFromStart()
                }
            } finally {
                deleteSubmissionGuard.complete()
            }
        }
    }

    internal fun refreshRecord() {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val selection = selectedRecord ?: return
        loadRecord(connection, selection, retainContents = true)
    }

    internal fun setRecordHistoryVisible(visible: Boolean) {
        if (historyVisible == visible) return
        historyVisible = visible
        if (!visible) {
            cancelHistoryLoad()
            return
        }
        requestRecordHistory()
    }

    internal fun requestRecordHistory() {
        if (isLoadingRecord || timeTravelInputError != null) return
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        loadHistory(connection, details, currentTimeTravelVersion())
    }

    private fun loadHistory(
        connection: StoreConnection,
        details: RecordDetails,
        toVersion: ULong?,
    ) {
        if (!historyVisible || historyReady || isLoadingHistory) return
        val generation = ++historyGeneration
        historyLoadError = null
        isLoadingHistory = true
        historyJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    loadAllChanges(connection.dataStore, details.model, details.key, toVersion)
                }
            }
            if (generation != historyGeneration) return@launch
            historyJob = null
            isLoadingHistory = false
            result.onSuccess { changes ->
                historyReady = true
                historyChanges = changes.filter { it.version <= details.lastVersion }
            }.onFailure { failure ->
                historyLoadError = "History load failed: ${failure.message ?: "Unknown error"}"
            }
        }
    }

    private fun loadNextPage(reset: Boolean) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val dataModel = resolveSelectedModel(connection.dataStore) ?: return
        if (isScanning || scanCursor.endReached && !reset) return
        val config = scanConfig
        val cursor = scanCursor
        val requestGeneration = scanGeneration
        val scanRequest = scanBusyState.start()
        scanFailure = null
        scanJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    buildScanPage(connection.dataStore, dataModel, config, cursor, reset)
                }
                if (requestGeneration != scanGeneration) return@launch
                when (result) {
                    is ScanPageResult.Error -> {
                        scanStatus = result.message
                        scanFailure = result
                    }
                    is ScanPageResult.Success -> {
                        scanStatus = result.message
                        scanCursor = result.cursor
                        scanResults = if (reset) result.rows else scanResults + result.rows
                    }
                }
            } finally {
                if (scanBusyState.complete(scanRequest)) scanJob = null
            }
        }
    }

    private suspend fun buildScanPage(
        dataStore: IsDataStore,
        dataModel: IsRootDataModel,
        config: ScanConfig,
        page: ScanPageCursor,
        reset: Boolean,
    ): ScanPageResult {
        val requestContext = ScanQueryParser.createRequestContext(dataModel)
        val showPaths = ScanQueryParser.parseReferencePaths(listOf(config.showFields))
        val selectPaths = ScanQueryParser.parseReferencePaths(listOf(config.selectFields))
        val displayFields = resolveDisplayFields(dataModel, showPaths, requestContext)
        val selectGraph = try {
            val merged = (showPaths + selectPaths).distinct()
            ScanQueryParser.parseSelectGraph(dataModel, merged)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return ScanPageResult.Error("Select error: ${e.message ?: e::class.simpleName}")
        }

        val where = config.filterText.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseFilter(dataModel, raw)
            } catch (e: Throwable) {
                e.rethrowIfFatalUnlessDocumentParse()
                return ScanPageResult.Error("Filter error: ${e.message ?: e::class.simpleName}", ScanRecovery.EDIT_FILTER)
            }
        }

        val order = config.orderFields.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseOrder(dataModel, listOf(raw))
            } catch (e: Throwable) {
                e.rethrowIfFatal()
                return ScanPageResult.Error("Order error: ${e.message ?: e::class.simpleName}", ScanRecovery.RESET_ORDER)
            }
        }

        val limit = config.limit.coerceIn(1, 500)
        val startKey = if (reset) {
            config.startKey.trim().takeIf { it.isNotBlank() }?.let { token ->
                try {
                    dataModel.key(token)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    return ScanPageResult.Error("Start key error: ${e.message ?: e::class.simpleName}")
                }
            }
        } else null

        val includeStart = if (reset) config.includeStart else page.includeStart
        val cursor = if (reset) null else page.nextCursor
        val toVersion = try {
            parseScanToVersion(config.toVersion)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return ScanPageResult.Error(e.message ?: e::class.simpleName ?: "Invalid to version.")
        }

        return try {
            val response = dataStore.execute(
                dataModel.scan(
                    startKey = startKey,
                    select = selectGraph,
                    where = where,
                    order = order,
                    limit = limit.toUInt(),
                    includeStart = includeStart,
                    toVersion = toVersion,
                    filterSoftDeleted = !config.includeDeleted,
                    allowTableScan = true,
                    cursor = cursor,
                )
            )

            val rows = response.values.map { valuesWithMeta ->
                ScanRow(
                    key = valuesWithMeta.key,
                    keyText = valuesWithMeta.key.toString(),
                    values = valuesWithMeta.values,
                    isDeleted = valuesWithMeta.isDeleted,
                    lastVersion = valuesWithMeta.lastVersion,
                    summary = buildSummary(
                        dataModel = dataModel,
                        values = valuesWithMeta.values,
                        displayFields = displayFields,
                        requestContext = requestContext,
                        maxChars = 320,
                    ),
                )
            }
            val filteredRows = if (config.includeDeleted) rows else rows.filterNot { it.isDeleted }

            val endReached = response.nextCursor == null
            ScanPageResult.Success(
                rows = filteredRows,
                cursor = ScanPageCursor(
                    nextCursor = response.nextCursor,
                    includeStart = false,
                    endReached = endReached,
                ),
                message = if (filteredRows.isEmpty()) "No results." else "Loaded ${filteredRows.size} rows.",
            )
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            ScanPageResult.Error("Scan failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun resolveSelectedModel(dataStore: IsDataStore): IsRootDataModel? {
        val modelId = selectedModelId ?: return null
        return dataStore.dataModelsById[modelId]
    }

    fun currentDataModel(): IsRootDataModel? {
        val connection = activeConnection ?: return null
        return selectedModelId?.let { connection.dataStore.dataModelsById[it] }
    }

    fun resolveModelByName(name: String): Pair<UInt, IsRootDataModel>? {
        val connection = activeConnection ?: return null
        return connection.dataStore.dataModelsById.entries
            .firstOrNull { it.value.Meta.name == name }
            ?.let { it.key to it.value }
    }

    fun modelRowCount(modelId: UInt): ModelRowCount? = modelRowCounts[modelId]

    fun requestMigrationDialog() {
        migrationDialogVisible = true
        refreshMigrationAdmin()
    }

    fun closeMigrationDialog() {
        migrationDialogVisible = false
    }

    private fun resetMigrationAdmin() {
        migrationDialogVisible = false
        migrationSnapshot = null
        migrationStatusMessage = null
        isMigrationAdminWorking = false
    }

    fun refreshMigrationAdmin() {
        refreshMigrationAdmin(keepMessage = false)
    }

    private fun refreshMigrationAdmin(keepMessage: Boolean) {
        if (isMigrationAdminWorking) return
        val connection = activeConnection
        val admin = connection?.dataStore as? MigrationAdmin
        if (admin == null) {
            migrationSnapshot = null
            migrationStatusMessage = "This store does not expose migration administration."
            return
        }
        isMigrationAdminWorking = true
        if (!keepMessage) migrationStatusMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatchingNonFatal { admin.getMigrationSnapshot() } }
            if (activeConnection !== connection) return@launch
            result.onSuccess {
                migrationSnapshot = it
            }.onFailure {
                val failure = "Could not load migration state. ${it.message.orEmpty()}".trimEnd()
                migrationStatusMessage = listOfNotNull(migrationStatusMessage, failure).joinToString(" ")
            }
            isMigrationAdminWorking = false
        }
    }

    fun controlMigration(modelId: UInt, operation: String) {
        if (isMigrationAdminWorking) return
        val connection = activeConnection ?: return
        val admin = connection.dataStore as? MigrationAdmin ?: return
        isMigrationAdminWorking = true
        migrationStatusMessage = null
        launchStoreWrite {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    when (operation) {
                        "pause" -> admin.requestMigrationPause(modelId)
                        "resume" -> admin.requestMigrationResume(modelId)
                        "cancel" -> admin.requestMigrationCancel(modelId)
                        else -> false
                    }
                }
            }
            if (activeConnection !== connection) return@launchStoreWrite
            migrationStatusMessage = result.fold(
                onSuccess = { accepted -> formatMigrationControlMessage(operation, accepted) },
                onFailure = { it.message ?: "Migration control failed." },
            )
            isMigrationAdminWorking = false
            if (result.getOrNull() == true) refreshMigrationAdmin(keepMessage = true)
        }
    }

    fun requestExportAllDialog() {
        exportDialog = ExportDialogRequest(modelId = null)
    }

    fun requestExportModelDialog(modelId: UInt) {
        exportDialog = ExportDialogRequest(modelId = modelId)
    }

    fun requestExportDataDialog() {
        dataExportDialog = ExportDataDialogRequest(defaultModelId = selectedModelId)
    }

    fun requestImportDataDialog() {
        if (rejectImportDuringTimeTravel()) return
        if (!canOpenImportDialog) return
        dataImportDialog = ImportDataDialogRequest(defaultModelId = selectedModelId)
    }

    fun requestExportRowDialog(row: ScanRow) {
        val modelId = selectedModelId ?: return
        if (row.values.dataModel !== currentDataModel()) return
        requestExportRecordDialog(modelId, row.key, row.keyText)
    }

    internal fun requestExportRecordDialog(details: RecordDetails) {
        val modelId = selectedModelId ?: return
        if (details.model !== currentDataModel()) return
        requestExportRecordDialog(modelId, details.key, details.keyText)
    }

    private fun requestExportRecordDialog(modelId: UInt, key: Key<IsRootDataModel>, keyText: String) {
        dataExportFormatDialog = DataExportFormatDialogRequest(
            scope = DataExportScope.ROW,
            modelId = modelId,
            rowKey = key,
            rowKeyText = keyText,
        )
    }

    fun requestExportModelDataDialog(modelId: UInt) {
        dataExportFormatDialog = DataExportFormatDialogRequest(
            scope = DataExportScope.MODEL,
            modelId = modelId,
            rowKey = null,
            rowKeyText = null,
        )
    }

    fun clearExportDialog() {
        exportDialog = null
    }

    fun clearDataExportDialog() {
        dataExportDialog = null
    }

    fun clearDataImportDialog() {
        dataImportDialog = null
    }

    fun clearDataImportModelDialog() {
        preparedImport = null
    }

    private fun resetImport() {
        importPreparationJob?.cancel()
        importPreparationJob = null
        isPreparingImport = false
        clearDataImportDialog()
        clearDataImportModelDialog()
    }

    fun clearDataExportFormatDialog() {
        dataExportFormatDialog = null
    }

    fun clearExportToast() {
        exportToastMessage = null
    }

    fun exportModelById(modelId: UInt, format: ModelExportFormat) {
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val folder = pickDirectory("Export ${model.Meta.name}") ?: return
        launchExport(connection, "Exported ${model.Meta.name} as ${format.label}.") {
            exportModelToFolder(model, format, folder, buildAllModelsByName(connection))
        }
    }

    fun exportAllModels(format: ModelExportFormat) {
        val connection = activeConnection ?: return
        val folder = pickDirectory("Export all models") ?: return
        val allModels = connection.dataStore.dataModelsById.values.toList()
        launchExport(connection, "Exported ${allModels.size} models as ${format.label}; read .maryk-export/current in $folder.") {
            val files = serializeAllModelDefinitions(allModels, format)
            publishManagedRevisionStreaming(folder) {
                files.forEach { (fileName, content) -> writeText(fileName, content) }
            }
        }
    }

    fun exportRowDataByKey(
        modelId: UInt,
        key: Key<IsRootDataModel>,
        keyText: String,
        format: DataExportFormat,
        includeVersionHistory: Boolean = false,
    ) = exportRowDataByKey(modelId, key, keyText, format, includeVersionHistory, destination = null)

    internal fun exportRowDataByKey(
        modelId: UInt,
        key: Key<IsRootDataModel>,
        keyText: String,
        format: DataExportFormat,
        includeVersionHistory: Boolean,
        destination: String?,
    ) {
        if (hasInvalidExportTimeTravelInput()) return
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val version = currentTimeTravelVersion()
        val folder = destination ?: pickDirectory("Export ${model.Meta.name} row") ?: return
        launchExport(connection, "Exported ${model.Meta.name} row as ${format.label}.") {
            exportRowDataToFolder(
                dataStore = connection.dataStore,
                model = model,
                key = key,
                keyText = keyText,
                format = format,
                folder = folder,
                includeVersionHistory = includeVersionHistory,
                toVersion = version,
            )
        }
    }

    fun exportModelData(
        modelId: UInt,
        format: DataExportFormat,
        folder: String? = null,
        includeVersionHistory: Boolean = false,
    ) {
        if (hasInvalidExportTimeTravelInput()) return
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val version = currentTimeTravelVersion()
        val exportFolder = folder ?: pickDirectory("Export ${model.Meta.name} data") ?: return
        launchExport(connection, "Exported ${model.Meta.name} data as ${format.label}.") {
            exportModelDataToFolder(
                dataStore = connection.dataStore,
                model = model,
                format = format,
                folder = exportFolder,
                includeVersionHistory = includeVersionHistory,
                snapshotVersion = version,
            )
        }
    }

    fun exportAllData(
        format: DataExportFormat,
        folder: String? = null,
        includeVersionHistory: Boolean = false,
    ) {
        if (hasInvalidExportTimeTravelInput()) return
        val connection = activeConnection ?: return
        val version = currentTimeTravelVersion()
        val exportFolder = folder ?: pickDirectory("Export all data") ?: return
        launchExport(connection, "Exported all data as ${format.label}; read .maryk-export/current in $exportFolder.") {
            exportAllDataToManagedRevision(
                dataStore = connection.dataStore,
                models = connection.dataStore.dataModelsById.values,
                format = format,
                folder = exportFolder,
                includeVersionHistory = includeVersionHistory,
                snapshotVersion = version,
            )
        }
    }

    private fun hasInvalidExportTimeTravelInput(): Boolean {
        if (!hasInvalidTimeTravelInput()) return false
        clearExportToast()
        return true
    }

    private fun launchExport(
        connection: StoreConnection,
        successMessage: String,
        export: suspend () -> Unit,
    ) {
        if (isClosing) return
        activeExports += 1
        exportToastMessage = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(transferDispatcher) { runCatchingNonFatal { export() } }
                if (activeConnection !== connection) return@launch
                result.onSuccess {
                    exportToastMessage = successMessage
                }.onFailure { failure ->
                    reportAction("Export failed: ${failure.message ?: "Unknown error"}")
                }
            } finally {
                activeExports -= 1
            }
        }
    }

    fun importData(
        modelId: UInt,
        format: DataExportFormat,
        importScope: DataImportScope,
        path: String? = null,
        allowRetryOnModelMismatch: Boolean = false,
    ) {
        if (rejectImportDuringTimeTravel() || rejectOverlappingImport()) return
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val extensions = format.extensionsForImport()
        val filePath = path?.takeIf { it.isNotBlank() }
            ?: pickFile("Import ${model.Meta.name} data", extensions) ?: return
        executeImport(connection, model, ImportModelDialogRequest(filePath, format, importScope), null, allowRetryOnModelMismatch)
    }

    internal suspend fun reviewPreparedImport(modelId: UInt): Result<ImportReview> = runCatchingDocumentInput {
        val prepared = checkNotNull(preparedImport) { "Choose an import file." }
        val store = prepared.connection.dataStore
        val model = store.dataModelsById.getValue(modelId)
        val request = prepared.request
        val preview = withContext(Dispatchers.Default) {
            prepared.snapshot.preview(model, request.format, request.scope)
        }
        check(preparedImport === prepared && activeConnection === prepared.connection) { "The import changed." }
        // This is an early explanation only. Restore rechecks the target at write time.
        val problem = when {
            preview.records == 0 -> "This file contains no records."
            preview.revisions == null -> null
            model.hasLegacyIncrementingMapStorage() ->
                "Use a portable history backup for models with incrementing maps."
            !store.keepAllVersions || (store as? VersionedRestoreDataStore)?.restoreCapabilities == null ->
                "Choose a store that retains history and supports atomic version restore."
            else -> withContext(Dispatchers.IO) {
                runCatchingNonFatal { store.verifyEmptyRestoreTarget(model) }.exceptionOrNull()?.let { error ->
                    error.message?.replace("`", "") ?: "Could not verify that ${model.Meta.name} is empty."
                }
            }
        }
        ImportReview(preview, problem)
    }

    internal fun importPreparedData(modelId: UInt) {
        val prepared = preparedImport ?: return
        if (isClosing || isWritingImport) return
        clearDataImportModelDialog()
        if (rejectImportDuringTimeTravel() || activeConnection !== prepared.connection) return
        val model = prepared.connection.dataStore.dataModelsById[modelId] ?: return
        executeImport(prepared.connection, model, prepared.request, prepared.snapshot, allowRetryOnModelMismatch = false)
    }

    private fun executeImport(
        connection: StoreConnection,
        model: IsRootDataModel,
        request: ImportModelDialogRequest,
        snapshot: ImportSnapshot?,
        allowRetryOnModelMismatch: Boolean,
    ) {
        isWritingImport = true
        exportToastMessage = null
        launchStoreWrite {
            try {
                val loadedSnapshot = if (snapshot != null) {
                    Result.success(snapshot)
                } else {
                    withContext(transferDispatcher) { runCatchingDocumentInput { ImportSnapshot.read(request.path) } }
                }
                if (activeConnection !== connection) return@launchStoreWrite
                // A parser failure after a write starts cannot be reported as a clean input rejection.
                var writeStarted = false
                val result = withContext(transferDispatcher) {
                    runCatchingDocumentInput(parseFailureIsInput = { !writeStarted }) {
                        val context = model.createRequestContext()
                        val input = loadedSnapshot.getOrThrow()
                        val versioned = detectVersionedImport(input, request.format, context)
                        val beforeWrite = {
                            check(activeConnection === connection) { "Store changed during import." }
                            check(!timeTravelEnabled) { "Time travel mode active." }
                            writeStarted = true
                        }
                        if (versioned) {
                            importVersionedDataFromSnapshot(
                                dataStore = connection.dataStore,
                                model = model,
                                format = request.format,
                                scope = request.scope,
                                snapshot = input,
                                beforeWrite = beforeWrite,
                            )
                        } else {
                            importDataFromSnapshot(
                                dataStore = connection.dataStore,
                                model = model,
                                format = request.format,
                                scope = request.scope,
                                snapshot = input,
                                beforeWrite = beforeWrite,
                            )
                        }
                    }
                }
                if (activeConnection !== connection) return@launchStoreWrite
                if (result.isSuccess) {
                    val summary = result.getOrNull()
                    exportToastMessage = if (summary?.imported == 1) "Imported 1 record." else "Imported ${summary?.imported ?: 0} records."
                    if (summary != null && summary.failed > 0) {
                        reportAction("Import finished with ${summary.failed} failures.")
                    }
                    refreshModelCount(model)
                    scanFromStart()
                    if (summary != null && summary.imported > 0) refreshAfterImport(model)
                } else {
                    val error = result.exceptionOrNull()
                    val partial = error as? ImportPartialFailure
                    if (partial != null) {
                        reportPartialImport(partial, model)
                        return@launchStoreWrite
                    }
                    val input = loadedSnapshot.getOrNull()
                    if (input != null && allowRetryOnModelMismatch && (error is ProtoDataSchemaMismatch || error.hasDefNotFound())) {
                        preparedImport = PreparedImport(connection, request, input)
                        reportAction("Import failed for detected model. Select correct model.")
                        return@launchStoreWrite
                    }
                    reportAction("Import failed: ${error?.message ?: "Unknown error"}")
                }
            } finally {
                isWritingImport = false
            }
        }
    }

    internal fun reportPartialImport(partial: ImportPartialFailure, model: IsRootDataModel? = null) {
        exportToastMessage = if (partial.outcomeUncertain) {
            "Confirmed imports: ${partial.outcome.imported}. The last write is unconfirmed."
        } else "Imported ${partial.outcome.imported} records."
        reportAction(partial.message ?: "Import did not complete.")
        model?.let(::refreshModelCount)
        scanFromStart()
        refreshAfterImport(model)
    }

    private fun refreshAfterImport(model: IsRootDataModel?) {
        markAggregationStale(model)
        if (recordDetails?.dirty != true && (model == null || selectedRecord?.model === model)) refreshRecord()
    }

    fun startImportFromPath(path: String) {
        if (rejectImportDuringTimeTravel() || rejectOverlappingImport()) return
        val connection = activeConnection ?: return
        if (path.isBlank()) return
        isPreparingImport = true
        exportToastMessage = null
        importPreparationJob = scope.launch {
            try {
                val detection = withContext(Dispatchers.IO) {
                    runCatchingDocumentInput {
                        val snapshot = ImportSnapshot.read(path)
                        val format = detectImportFormat(path, snapshot)
                        val scopeDetected = format?.let { detectImportScope(snapshot, it) }
                        require(format != null && scopeDetected != null) { "Unsupported or unreadable file." }
                        PreparedImport(connection, ImportModelDialogRequest(path, format, scopeDetected), snapshot)
                    }
                }
                if (activeConnection !== connection || isClosing) return@launch
                val prepared = detection.getOrElse { error ->
                    reportAction("Import failed: ${error.message ?: error::class.simpleName}")
                    return@launch
                }
                if (rejectImportDuringTimeTravel()) return@launch
                preparedImport = prepared.copy(suggestedModelId = detectModelIdFromPath(path))
            } finally {
                if (activeConnection === connection) {
                    isPreparingImport = false
                    importPreparationJob = null
                }
            }
        }
    }

    private fun rejectOverlappingImport(): Boolean {
        if (isClosing) return true
        if (!isPreparingImport && !isWritingImport && preparedImport == null) return false
        reportAction("Finish the current import before opening another file.")
        return true
    }

    private fun rejectImportDuringTimeTravel(): Boolean {
        if (!timeTravelEnabled) return false
        reportAction("Time travel mode active.")
        return true
    }

    private fun Throwable?.hasDefNotFound(): Boolean {
        return generateSequence(this) { it.cause }.any { it is DefNotFoundException }
    }

    private fun detectModelIdFromPath(path: String): UInt? {
        return resolveModelIdFromImportPath(path, models)
    }

    private fun buildAllModelsByName(connection: StoreConnection): Map<String, IsRootDataModel> {
        return connection.dataStore.dataModelsById.values.associateBy { it.Meta.name }
    }

    private fun resetModelCounts() {
        modelCountGeneration += 1
        modelCountJob?.cancel()
        modelCountJob = null
        pendingModelCounts.clear()
        modelRowCounts.clear()
    }

    private fun refreshModelCount(model: IsRootDataModel) {
        val id = activeConnection?.dataStore?.dataModelsById?.entries
            ?.firstOrNull { it.value === model }?.key ?: return
        refreshModelCounts(listOf(id))
    }

    private fun refreshModelCounts(modelIds: List<UInt> = models.map { it.id }) {
        val dataStore = activeConnection?.dataStore ?: return
        if (timeTravelInputError != null) return
        pendingModelCounts.addAll(modelIds)
        modelIds.forEach { modelRowCounts.remove(it) }
        if (pendingModelCounts.isEmpty() || modelCountJob?.isActive == true) return
        val generation = modelCountGeneration
        val toVersion = currentTimeTravelVersion()
        modelCountJob = scope.launch {
            while (pendingModelCounts.isNotEmpty()) {
                val id = pendingModelCounts.first()
                pendingModelCounts.remove(id)
                val count = withContext(Dispatchers.IO) {
                    fetchModelRowCount(dataStore, id, toVersion)
                }
                if (generation != modelCountGeneration) return@launch
                if (id !in pendingModelCounts && count != null) {
                    modelRowCounts[id] = count
                }
            }
        }
    }

    private suspend fun fetchModelRowCount(
        dataStore: IsDataStore,
        modelId: UInt,
        toVersion: ULong?,
    ): ModelRowCount? {
        val dataModel = dataStore.dataModelsById[modelId] ?: return null
        return try {
            val response = dataStore.execute(
                dataModel.scan(
                    select = dataModel.graph { emptyList() },
                    limit = 101u,
                    filterSoftDeleted = true,
                    allowTableScan = true,
                    toVersion = toVersion,
                )
            )
            val size = response.values.size
            if (size > 100) {
                ModelRowCount(100, true)
            } else {
                ModelRowCount(size, false)
            }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            null
        }
    }

    private fun collectModels(dataStore: IsDataStore): List<ModelEntry> {
        return dataStore.dataModelsById.entries
            .map { (id, model) -> ModelEntry(model.Meta.name, id) }
            .sortedBy { it.name.lowercase() }
    }

    private fun resetScan() {
        scanResults = emptyList()
        scanCursor = ScanPageCursor()
        scanStatus = null
        invalidateScanRequests()
    }

    private fun hasInvalidTimeTravelInput(): Boolean {
        val error = timeTravelInputError ?: return false
        scanResults = emptyList()
        scanCursor = ScanPageCursor()
        scanStatus = error
        return true
    }

    private fun invalidateAggregations(status: String? = null) {
        aggregationGeneration += 1
        aggregationJob?.cancel()
        aggregationJob = null
        aggregationResult = null
        aggregationStatus = status
        isAggregating = false
    }

    private fun markAggregationStale(model: IsRootDataModel? = null) {
        if (model != null && currentDataModel() !== model) return
        if (aggregationResult != null || isAggregating) {
            invalidateAggregations("Data changed. Run again to update the results.")
        }
    }

    private fun invalidateRecordLoadRequests() {
        recordLoadGeneration += 1
        recordLoadJob?.cancel()
        recordLoadJob = null
        cancelHistoryLoad()
        historyReady = false
        historyLoadError = null
        recordReadNotice = null
        isLoadingRecord = false
    }

    private fun cancelHistoryLoad() {
        historyGeneration += 1
        historyJob?.cancel()
        historyJob = null
        isLoadingHistory = false
    }

    private fun clearRecordSelection() {
        closeDeleteDialog()
        selectedRecord = null
        invalidateRecordLoadRequests()
        clearRecordContents()
    }

    private fun clearRecordContents() {
        recordDetails = null
        historyChanges = emptyList()
        selectedModelField = null
    }

    private fun invalidateScanRequests() {
        scanGeneration += 1
        scanFailure = null
        scanBusyState.cancel()
        scanJob?.cancel()
        scanJob = null
    }
}

private fun formatAddStatus(
    dataModel: IsRootDataModel,
    status: IsAddResponseStatus<IsRootDataModel>?,
): ApplyResult {
    if (status == null) {
        return ApplyResult("Add failed: no response status.", success = false)
    }
    return when (status) {
        is AddSuccess -> ApplyResult(
            "Added ${dataModel.Meta.name} ${status.key} (version ${status.version}).",
            success = true,
            targetKey = status.key,
        )
        is AlreadyExists -> ApplyResult(
            "Add failed: ${dataModel.Meta.name} ${status.key} already exists.",
            success = false,
        )
        is ValidationFail -> {
            val details = status.exceptions.joinToString(separator = "; ") { exception ->
                exception.message ?: exception.toString()
            }
            ApplyResult("Add failed: $details", success = false)
        }
        is AuthFail -> ApplyResult("Add failed: authorization error.", success = false)
        is ServerFail -> ApplyResult("Add failed: ${status.reason}", success = false)
        else -> ApplyResult("Add failed: ${status.statusType}.", success = false)
    }
}

internal fun formatDeleteStatus(
    label: String,
    hardDelete: Boolean,
    status: IsDeleteResponseStatus<IsRootDataModel>?,
): ApplyResult {
    if (status == null) {
        return ApplyResult("Delete failed: no response status for $label.", success = false)
    }
    return when (status) {
        is DeleteSuccess -> ApplyResult(
            "${if (hardDelete) "Hard deleted" else "Deleted"} $label (version ${status.version}).",
            success = true,
        )
        is DoesNotExist -> ApplyResult("Delete failed: $label does not exist.", success = false)
        is AuthFail -> ApplyResult("Delete failed: authorization error.", success = false)
        is ValidationFail -> {
            val details = status.exceptions.joinToString(separator = ". ") { it.message ?: it.toString() }
            ApplyResult("Delete failed: $details. Reload the record before retrying.", success = false)
        }
        is ServerFail -> ApplyResult("Delete failed: ${status.reason}", success = false)
        else -> ApplyResult("Delete failed: ${status.statusType}.", success = false)
    }
}

internal fun resolveModelIdFromImportPath(path: String, models: List<ModelEntry>): UInt? {
    val fileName = path.substringAfterLast('/').substringAfterLast('\\')
    val baseName = fileName.substringBeforeLast('.')
    if (baseName.isBlank()) return null
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val names = models.map { it.name }
    if (baseName.endsWith('~')) {
        val schemaFormat = ModelExportFormat.entries.firstOrNull { it.extension == extension } ?: return null
        models.firstOrNull { singleModelExportFileName(it.name, schemaFormat) == "$baseName.$extension" }?.let { return it.id }
        val exportedNames = modelExportFileNames(names, schemaFormat)
        return models.firstOrNull { exportedNames[it.name] == "$baseName.$extension" }?.id
    }
    val format = DataExportFormat.entries.firstOrNull { extension in it.extensionsForImport() }
    if (format != null) {
        val canonicalName = "$baseName.${format.extension}"
        for (history in listOf(false, true)) {
            val exportedNames = dataExportFileNames(names, format, history)
            models.firstOrNull { exportedNames[it.name] == canonicalName }?.let { return it.id }
        }
        val rowModelPart = baseName.removeSuffix(".versions").substringBeforeLast('.', "")
        val rowModelParts = rowExportModelFileParts(names)
        models.firstOrNull { rowModelParts[it.name] == rowModelPart }?.let { return it.id }
    }
    val candidates = buildList {
        add(baseName)
        var current = baseName
        listOf("versions", "data").forEach { suffix ->
            if (current.endsWith(".$suffix", ignoreCase = true)) {
                current = current.removeSuffix(".$suffix")
                if (current.isNotBlank()) add(current)
            }
        }
        val trimmed = baseName.substringBefore('.')
        if (trimmed.isNotBlank()) add(trimmed)
    }.distinct().sortedByDescending { it.length }
    return candidates.firstNotNullOfOrNull { candidate ->
        models.firstOrNull { candidate == it.name || candidate == "${it.name}-${it.name.fileNameHash()}" }?.id
            ?: models.singleOrNull { it.name.equals(candidate, ignoreCase = true) }?.id
    }
}

internal fun formatMigrationControlMessage(operation: String, accepted: Boolean): String = when {
    !accepted -> "Migration $operation is not applicable."
    operation == "cancel" -> "Migration cancel accepted. The model remains blocked until the store is reopened."
    else -> "Migration $operation accepted."
}

data class ModelEntry(
    val name: String,
    val id: UInt,
)

internal data class BrowserActionNotice(val text: String, val isError: Boolean)

internal data class RecordReadNotice(val message: String, val retryable: Boolean = false)

data class ModelRowCount(
    val count: Int,
    val capped: Boolean,
)

data class ScanConfig(
    val filterText: String = "",
    val showFields: String = "",
    val selectFields: String = "",
    val orderFields: String = "",
    val limit: Int = 100,
    val includeDeleted: Boolean = false,
    val toVersion: String = "",
    val startKey: String = "",
    val includeStart: Boolean = true,
)

internal fun parseScanToVersion(value: String): ULong? {
    val trimmed = value.trim()
    if (trimmed.isBlank()) return null
    return trimmed.toULongOrNull()
        ?: throw IllegalArgumentException("To version error: invalid value `$trimmed`.")
}

data class ScanRow(
    val key: Key<IsRootDataModel>,
    val keyText: String,
    val values: Values<IsRootDataModel>,
    val isDeleted: Boolean,
    val lastVersion: ULong,
    val summary: String,
)

data class RecordDetails(
    val model: IsRootDataModel,
    val key: Key<IsRootDataModel>,
    val keyText: String,
    val firstVersion: ULong,
    val lastVersion: ULong,
    val isDeleted: Boolean,
    val values: Values<IsRootDataModel>,
    val yaml: String,
    val editedYaml: String,
    val dirty: Boolean = false,
)

internal suspend fun loadRecordDetails(
    store: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong?,
): RecordDetails? {
    val loaded = store.execute(model.get(key, toVersion = toVersion, filterSoftDeleted = false)).values.firstOrNull()
        ?: return null
    val yaml = serializeRecordToYaml(model, loaded)
    return RecordDetails(
        model = model,
        key = key,
        keyText = key.toString(),
        firstVersion = loaded.firstVersion,
        lastVersion = loaded.lastVersion,
        isDeleted = loaded.isDeleted,
        values = loaded.values,
        yaml = yaml,
        editedYaml = yaml,
    )
}

internal data class RecordEditTarget(val connection: StoreConnection, val details: RecordDetails)

data class ModelFieldRef(
    val path: String,
    val wrapper: maryk.core.properties.definitions.wrapper.IsDefinitionWrapper<*, *, *, *>?,
    val definition: maryk.core.properties.definitions.IsPropertyDefinition<*>? = null,
    val typeIndex: UInt? = null,
)

data class ReferenceBackTarget(
    val modelId: UInt,
    val modelName: String,
    val key: Key<IsRootDataModel>,
    val keyText: String,
)

data class ExportDialogRequest(
    val modelId: UInt?,
)

enum class DataExportScope {
    ROW,
    MODEL,
}

data class DataExportFormatDialogRequest(
    val scope: DataExportScope,
    val modelId: UInt,
    val rowKey: Key<IsRootDataModel>?,
    val rowKeyText: String?,
)

data class ExportDataDialogRequest(
    val defaultModelId: UInt?,
)

data class ImportDataDialogRequest(
    val defaultModelId: UInt?,
)

data class ImportModelDialogRequest(
    val path: String,
    val format: DataExportFormat,
    val scope: DataImportScope,
)

internal data class ImportReview(val preview: ImportPreview, val problem: String?)

private data class PreparedImport(
    val connection: StoreConnection,
    val request: ImportModelDialogRequest,
    val snapshot: ImportSnapshot,
    val suggestedModelId: UInt? = null,
)

internal suspend fun loadAllChanges(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong? = null,
): List<VersionedChanges> =
    loadCompleteChangesForKey(dataStore, model, key, toVersion)?.changes.orEmpty()

private data class RecordSelection(
    val model: IsRootDataModel,
    val key: Key<IsRootDataModel>,
)

private data class ScanPageCursor(
    val nextCursor: CoreScanCursor? = null,
    val includeStart: Boolean = true,
    val endReached: Boolean = false,
)

internal class ScanBusyState {
    var isScanning by mutableStateOf(false)
        private set

    private var nextRequest = 0
    private var activeRequest = 0

    fun start(): Int {
        val request = ++nextRequest
        activeRequest = request
        isScanning = true
        return request
    }

    fun complete(request: Int): Boolean {
        if (request != activeRequest) return false
        isScanning = false
        return true
    }

    fun cancel(): Boolean {
        if (!isScanning) return false
        activeRequest = ++nextRequest
        isScanning = false
        return true
    }
}

internal class DeleteSubmissionGuard {
    var isDeleting by mutableStateOf(false)
        private set

    fun tryStart(): Boolean {
        if (isDeleting) return false
        isDeleting = true
        return true
    }

    fun complete() {
        isDeleting = false
    }
}

internal enum class ScanRecovery { EDIT_FILTER, RESET_ORDER, RETRY }

private sealed class ScanPageResult {
    data class Success(
        val rows: List<ScanRow>,
        val cursor: ScanPageCursor,
        val message: String,
    ) : ScanPageResult()

    data class Error(
        val message: String,
        val recovery: ScanRecovery = ScanRecovery.RETRY,
    ) : ScanPageResult()
}
