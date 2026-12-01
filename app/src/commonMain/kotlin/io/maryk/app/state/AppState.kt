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
import io.maryk.app.data.ImportSnapshot
import io.maryk.app.data.ImportPartialFailure
import io.maryk.app.data.ModelExportFormat
import io.maryk.app.data.ProtoDataSchemaMismatch
import io.maryk.app.data.ScanQueryParser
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
import io.maryk.app.data.modelExportFileNames
import io.maryk.app.data.singleModelExportFileName
import io.maryk.app.data.serializeModels
import io.maryk.app.data.serializeProtoModels
import io.maryk.app.data.exportRowDataToFolder
import io.maryk.app.data.extensionsForImport
import io.maryk.app.data.importDataFromSnapshot
import io.maryk.app.data.importVersionedDataFromSnapshot
import io.maryk.app.data.loadCompleteChangesForKey
import io.maryk.app.data.parseValuesFromYaml
import io.maryk.app.data.pickDirectory
import io.maryk.app.data.pickFile
import io.maryk.app.data.resolveDisplayFields
import io.maryk.app.data.rowExportModelFileParts
import io.maryk.app.data.serializeRecordToYaml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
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
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.migration.MigrationAdminSnapshot
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal
import maryk.file.publishManagedRevision
import kotlin.time.Instant

@Stable
class BrowserState(
    private val connector: StoreConnector,
    private val scope: CoroutineScope,
) {
    val sqlConsole = SqlConsoleState(scope)

    fun runSql(parameterCount: Int, explain: Boolean = false) {
        if (timeTravelEnabled && timeTravelVersion == null) return
        sqlConsole.run(parameterCount, explain, if (timeTravelEnabled) timeTravelVersion else null)
    }

    var activeConnection by mutableStateOf<StoreConnection?>(null)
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

    var scanGeneration by mutableStateOf(0)
        private set

    var isWorking by mutableStateOf(false)
        private set

    private val scanBusyState = ScanBusyState()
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

    private var timeTravelVersion by mutableStateOf<ULong?>(null)

    var timeTravelInputError by mutableStateOf<String?>(null)
        private set

    private var aggregationGeneration = 0

    private var modelCountGeneration = 0

    private var connectJob: Job? = null

    private var modelCountJob: Job? = null

    fun currentTimeTravelVersion(): ULong? {
        if (!timeTravelEnabled) return null
        return checkNotNull(timeTravelVersion) {
            timeTravelInputError ?: "Time travel error: enter a valid date and time."
        }
    }

    var recordDetails by mutableStateOf<RecordDetails?>(null)
        private set

    var selectedModelField by mutableStateOf<ModelFieldRef?>(null)
        private set

    var pendingHighlightKey by mutableStateOf<Key<IsRootDataModel>?>(null)
        private set

    var pendingHighlightModelId by mutableStateOf<UInt?>(null)
        private set

    private var recordLoadGeneration = 0

    var referenceBackTarget by mutableStateOf<ReferenceBackTarget?>(null)
        private set

    var lastActionMessage by mutableStateOf<String?>(null)
        private set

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

    var dataImportModelDialog by mutableStateOf<ImportModelDialogRequest?>(null)
        private set

    var exportToastMessage by mutableStateOf<String?>(null)
        private set

    var historyChanges by mutableStateOf<List<VersionedChanges>>(emptyList())
        private set

    var showDeleteDialog by mutableStateOf(false)
        private set

    var pendingHardDelete by mutableStateOf(false)
        private set

    private var scanCursor by mutableStateOf(ScanPageCursor())

    private val modelRowCounts = mutableStateMapOf<UInt, ModelRowCount>()
    private val orderFieldsByModel = mutableStateMapOf<UInt, String>()
    private val filterTextByModel = mutableStateMapOf<UInt, String>()
    private val aggregationConfigByModel = mutableStateMapOf<UInt, AggregationConfig>()

    fun connect(definition: StoreDefinition) {
        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
            lastActionMessage = "Finish or cancel SQL writes and resolve any pending commit before changing stores."
            return
        }
        connectJob?.cancel()
        isWorking = true
        lastActionMessage = null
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
                lastActionMessage = error.message ?: error::class.simpleName ?: "Unknown error"
                isWorking = false
                return@launch
            }
            when (result) {
                is ConnectResult.Error -> {
                    lastActionMessage = result.message
                    isWorking = false
                }
                is ConnectResult.Success -> {
                    if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
                        lastActionMessage = "Finish SQL writes and resolve any pending commit before changing stores."
                        isWorking = false
                        return@launch
                    }
                    sqlConsole.detach()
                    val closeFailure = runCatchingNonFatal { activeConnection?.close() }.exceptionOrNull()
                    activeConnection = result.connection
                    sqlConsole.attach(result.connection.dataStore)
                    unclaimedConnection = null
                    models = collectModels(result.connection.dataStore)
                    refreshModelCounts(result.connection.dataStore)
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
                    recordDetails = null
                    selectedModelField = null
                    referenceBackTarget = null
                    invalidateRecordLoadRequests()
                    lastActionMessage = closeFailure?.let {
                        "Previous store cleanup failed: ${it.message ?: it::class.simpleName ?: "Unknown error"}"
                    }
                    isWorking = false
                    if (selectedModelId != null) {
                        scanFromStart()
                    }
                }
            }
            } finally {
                unclaimedConnection?.let { connection ->
                    runCatchingNonFatal { connection.close() }
                }
            }
        }
    }

    fun disconnect() {
        tryDisconnect()
    }

    internal fun requestClose(onClosed: () -> Unit) {
        if (tryDisconnect()) {
            onClosed()
        } else {
            lastActionMessage = "Window close failed. Open SQL console to finish or cancel writes and resolve any pending commit."
        }
    }

    private fun tryDisconnect(): Boolean {
        if (sqlConsole.pendingCommit != null || sqlConsole.writeInFlight) {
            lastActionMessage = "Finish or cancel SQL writes and resolve any pending commit before disconnecting."
            return false
        }
        sqlConsole.detach()
        connectJob?.cancel()
        connectJob = null
        modelCountJob?.cancel()
        modelCountJob = null
        isWorking = false
        val closeFailure = runCatchingNonFatal { activeConnection?.close() }.exceptionOrNull()
        activeConnection = null
        invalidateScanRequests()
        models = emptyList()
        selectedModelId = null
        scanResults = emptyList()
        scanCursor = ScanPageCursor()
        recordDetails = null
        selectedModelField = null
        referenceBackTarget = null
        invalidateRecordLoadRequests()
        scanStatus = null
        modelRowCounts.clear()
        orderFieldsByModel.clear()
        filterTextByModel.clear()
        aggregationConfigByModel.clear()
        aggregationConfig = AggregationConfig()
        invalidateAggregations()
        modelCountGeneration += 1
        historyChanges = emptyList()
        lastActionMessage = closeFailure?.let {
            "Disconnected with cleanup errors: ${it.message ?: it::class.simpleName ?: "Unknown error"}"
        } ?: "Disconnected."
        if (closeFailure != null) {
            System.err.println(lastActionMessage)
        }
        return true
    }

    fun clearLastActionMessage() {
        lastActionMessage = null
    }

    fun selectModel(modelId: UInt) {
        selectedModelId = modelId
        recordDetails = null
        selectedModelField = null
        referenceBackTarget = null
        invalidateRecordLoadRequests()
        historyChanges = emptyList()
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
        aggregationResult = null
        aggregationStatus = null
    }

    fun runAggregations() {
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

        val requestContext = ScanQueryParser.createRequestContext(dataModel)
        val where = config.filterText.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseFilter(dataModel, raw)
            } catch (e: Throwable) {
                e.rethrowIfFatal()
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

        val limit = config.limit.coerceIn(1, 10_000)
        val toVersion = currentTimeTravelVersion()
        val requestGeneration = ++aggregationGeneration
        isWorking = true
        isAggregating = true
        aggregationStatus = "Running aggregation..."
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    dataModel.scan(
                        where = where,
                        limit = limit.toUInt(),
                        filterSoftDeleted = !scanConfig.includeDeleted,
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
                aggregationStatus = if (response?.aggregations == null) {
                    "Aggregation returned no results."
                } else {
                    null
                }
            } else {
                aggregationResult = null
                aggregationStatus = "Aggregation failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
            isAggregating = false
        }
    }

    private fun updateAggregationConfig(config: AggregationConfig) {
        aggregationConfig = config
        selectedModelId?.let { aggregationConfigByModel[it] = config }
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
        if (setBackTarget) {
            val details = recordDetails
            if (details != null) {
                val backModelId = models.firstOrNull { it.name == details.model.Meta.name }?.id
                    ?: selectedModelId
                if (backModelId != null) {
                    referenceBackTarget = ReferenceBackTarget(
                        modelId = backModelId,
                        modelName = details.model.Meta.name,
                        key = details.key,
                        keyText = details.keyText,
                    )
                }
            }
        }
        selectedModelId = modelId
        recordDetails = null
        selectedModelField = null
        historyChanges = emptyList()
        pendingHighlightKey = key
        pendingHighlightModelId = modelId
        invalidateRecordLoadRequests()
        scanFromStart()
    }

    fun clearPendingHighlight() {
        pendingHighlightKey = null
        pendingHighlightModelId = null
    }

    fun backToReferenceTarget() {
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

    fun updateTimeTravelEnabled(enabled: Boolean) {
        if (timeTravelEnabled == enabled) return
        if (enabled) sqlConsole.writeMode = false
        timeTravelEnabled = enabled
        invalidateRecordLoadRequests()
        if (enabled && timeTravelDate.isBlank() && timeTravelTime.isBlank()) {
            val now = HLC().toPhysicalUnixTime().toLong()
            val dateTime = Instant.fromEpochMilliseconds(now).toLocalDateTime(TimeZone.currentSystemDefault())
            timeTravelDate = "%04d-%02d-%02d".format(dateTime.year, dateTime.month.number, dateTime.day)
            timeTravelTime = "%02d:%02d".format(dateTime.hour, dateTime.minute)
        }
        updateTimeTravelVersion()
    }

    fun updateTimeTravelDate(value: String) {
        if (timeTravelDate == value) return
        timeTravelDate = value
        invalidateRecordLoadRequests()
        updateTimeTravelVersion()
    }

    fun updateTimeTravelTime(value: String) {
        if (timeTravelTime == value) return
        timeTravelTime = value
        invalidateRecordLoadRequests()
        updateTimeTravelVersion()
    }

    private fun updateTimeTravelVersion() {
        timeTravelVersion = if (timeTravelEnabled) parseTimeTravelVersion(timeTravelDate, timeTravelTime) else null
        timeTravelInputError = if (timeTravelEnabled && timeTravelVersion == null) {
            "Time travel error: enter a valid date and time."
        } else {
            null
        }
        scanConfig = scanConfig.copy(
            toVersion = if (timeTravelEnabled) timeTravelVersion?.toString().orEmpty() else ""
        )
        if (timeTravelInputError != null) {
            scanResults = emptyList()
            scanCursor = ScanPageCursor()
            invalidateScanRequests()
            scanStatus = timeTravelInputError
            invalidateAggregations(timeTravelInputError)
            modelCountGeneration += 1
            modelCountJob?.cancel()
            modelCountJob = null
            modelRowCounts.clear()
            return
        }
        invalidateAggregations()
        modelCountGeneration += 1
        modelCountJob?.cancel()
        modelRowCounts.clear()
        scanFromStart()
        activeConnection?.let { refreshModelCounts(it.dataStore) }
        refreshRecord()
    }

    private fun parseTimeTravelVersion(dateText: String, timeText: String): ULong? {
        val dateParts = dateText.trim().split("-")
        val normalizedTime = normalizeTimeTravelTime(timeText)
        val timeParts = normalizedTime.trim().split(":")
        if (dateParts.size != 3 || timeParts.size !in 2..3 || timeText.none { it in '0'..'9' } ||
            timeParts.any { part -> part.length != 2 || part.any { it !in '0'..'9' } }
        ) return null
        val year = dateParts[0].toIntOrNull() ?: return null
        val month = dateParts[1].toIntOrNull() ?: return null
        val day = dateParts[2].toIntOrNull() ?: return null
        val hour = timeParts[0].toInt()
        val minute = timeParts[1].toInt()
        val second = timeParts.getOrNull(2)?.toInt() ?: 59
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        return runCatchingNonFatal {
            val dateTime = LocalDateTime(year, month, day, hour, minute, second, 999_999_999)
            val instant = dateTime.toInstant(TimeZone.currentSystemDefault())
            HLC(instant.toEpochMilliseconds().toULong(), 0xFFFFFu).timestamp
        }.getOrNull()
    }

    private fun normalizeTimeTravelTime(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return ""
        if (!trimmed.all { it.isDigit() || it == ':' }) return trimmed

        val parts = if (trimmed.contains(":")) trimmed.split(":") else emptyList()
        if (parts.isNotEmpty()) {
            if (parts.size > 3) return trimmed
            val hourRaw = parts[0]
            val minuteRaw = parts.getOrNull(1).orEmpty()
            val secondRaw = parts.getOrNull(2).orEmpty()
            if (hourRaw.length > 2 || minuteRaw.length > 2 || secondRaw.length > 2) return trimmed
            val hour = hourRaw.padStart(2, '0').ifEmpty { "00" }
            val minute = minuteRaw.padStart(2, '0').ifEmpty { "00" }
            val second = secondRaw.padStart(2, '0').ifEmpty { "00" }
            return if (parts.size >= 3) "$hour:$minute:$second" else "$hour:$minute"
        }

        val digits = trimmed
        if (digits.length > 6) return trimmed
        val (hourRaw, minuteRaw, secondRaw) = when (digits.length) {
            1, 2 -> Triple(digits, "", "")
            3, 4 -> Triple(digits.dropLast(2), digits.takeLast(2), "")
            5, 6 -> Triple(digits.dropLast(4), digits.dropLast(2).takeLast(2), digits.takeLast(2))
            else -> Triple(digits, "", "")
        }
        val hour = hourRaw.padStart(2, '0').ifEmpty { "00" }
        val minute = minuteRaw.padStart(2, '0').ifEmpty { "00" }
        val second = secondRaw.padStart(2, '0').ifEmpty { "00" }
        return if (secondRaw.isNotEmpty()) "$hour:$minute:$second" else "$hour:$minute"
    }

    fun closeDeleteDialog() {
        pendingHardDelete = false
        showDeleteDialog = false
    }

    fun markPendingHardDelete(enabled: Boolean) {
        pendingHardDelete = enabled
    }

    fun scanFromStart() {
        if (hasInvalidTimeTravelInput()) return
        scanResults = emptyList()
        scanCursor = ScanPageCursor()
        invalidateScanRequests()
        loadNextPage(reset = true)
    }

    fun loadMoreScanResults() {
        loadNextPage(reset = false)
    }

    fun canLoadMoreScanResults(): Boolean {
        return !scanCursor.endReached && !isScanning
    }

    fun hasMoreScanResults(): Boolean {
        return !scanCursor.endReached
    }

    fun openRecord(row: ScanRow) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val dataModel = resolveSelectedModel(connection.dataStore) ?: return
        val toVersion = if (timeTravelEnabled) timeTravelVersion else null
        val requestGeneration = ++recordLoadGeneration
        isWorking = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    val response = connection.dataStore.execute(
                        dataModel.get(
                            row.key,
                            toVersion = toVersion,
                            filterSoftDeleted = false,
                        )
                    )
                    response.values.firstOrNull()
                }
            }
            if (requestGeneration != recordLoadGeneration) {
                isWorking = false
                return@launch
            }
            if (result.isFailure) {
                recordDetails = null
                selectedModelField = null
                historyChanges = emptyList()
                lastActionMessage = "Record load failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
                isWorking = false
                return@launch
            }
            val loaded = result.getOrNull()
            if (loaded == null) {
                recordDetails = null
                historyChanges = emptyList()
                lastActionMessage = "Record not found."
                isWorking = false
                return@launch
            }
            val yaml = runCatching {
                serializeRecordToYaml(dataModel, loaded)
            }.getOrElse { error ->
                error.rethrowIfFatal()
                recordDetails = null
                selectedModelField = null
                historyChanges = emptyList()
                lastActionMessage = "Record render failed: ${error.message ?: error::class.simpleName}"
                isWorking = false
                return@launch
            }
            recordDetails = RecordDetails(
                model = dataModel,
                key = row.key,
                keyText = row.key.toString(),
                firstVersion = loaded.firstVersion,
                lastVersion = loaded.lastVersion,
                isDeleted = loaded.isDeleted,
                values = loaded.values,
                yaml = yaml,
                editedYaml = yaml,
            )
            historyChanges = emptyList()
            loadHistory()
            isWorking = false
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
            lastActionMessage = "Time travel mode active."
            return
        }
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        isWorking = true
        scope.launch {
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
                    e.rethrowIfFatal()
                    ApplyResult("Update failed: ${e.message ?: e::class.simpleName}", success = false)
                }
            }
            lastActionMessage = result.message
            isWorking = false
            if (result.success) {
                refreshRecord()
                scanFromStart()
            }
        }
    }

    fun applyRecordChanges(changes: List<IsChange>, useVersionGuard: Boolean = true) {
        if (timeTravelEnabled) {
            lastActionMessage = "Time travel mode active."
            return
        }
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        isWorking = true
        scope.launch {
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
            lastActionMessage = result.message
            isWorking = false
            if (result.success) {
                refreshRecord()
                scanFromStart()
            }
        }
    }

    fun addRecord(values: Values<IsRootDataModel>, key: Key<IsRootDataModel>?) {
        if (timeTravelEnabled) {
            lastActionMessage = "Time travel mode active."
            return
        }
        val connection = activeConnection ?: return
        val dataModel = currentDataModel() ?: return
        isWorking = true
        scope.launch {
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
            lastActionMessage = result.message
            isWorking = false
            if (result.success) {
                result.targetKey?.let { newKey ->
                    pendingHighlightKey = newKey
                    pendingHighlightModelId = selectedModelId
                }
                scanFromStart()
            }
        }
    }

    fun deleteRecord(hardDelete: Boolean) {
        if (timeTravelEnabled) {
            lastActionMessage = "Time travel mode active."
            return
        }
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        if (!deleteSubmissionGuard.tryStart()) return
        isWorking = true
        closeDeleteDialog()
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val request = details.model.delete(details.key, hardDelete = hardDelete)
                        val response = connection.dataStore.execute(request)
                        formatDeleteStatus(
                            label = "${details.model.Meta.name} ${details.keyText}",
                            hardDelete = hardDelete,
                            status = response.statuses.firstOrNull(),
                        )
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        ApplyResult("Delete failed: ${e.message ?: e::class.simpleName}", success = false)
                    }
                }
                lastActionMessage = result.message
                isWorking = false
                if (result.success) {
                    if (hardDelete) {
                        recordDetails = null
                    } else {
                        refreshRecord()
                    }
                    scanFromStart()
                }
            } finally {
                deleteSubmissionGuard.complete()
            }
        }
    }

    fun deleteRow(row: ScanRow, hardDelete: Boolean = false) {
        if (timeTravelEnabled) {
            lastActionMessage = "Time travel mode active."
            return
        }
        val connection = activeConnection ?: return
        val dataModel = currentDataModel() ?: return
        if (!deleteSubmissionGuard.tryStart()) return
        isWorking = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val response = connection.dataStore.execute(dataModel.delete(row.key, hardDelete = hardDelete))
                        formatDeleteStatus(
                            label = "${dataModel.Meta.name} ${row.keyText}",
                            hardDelete = hardDelete,
                            status = response.statuses.firstOrNull(),
                        )
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        ApplyResult("Delete failed: ${e.message ?: e::class.simpleName}", success = false)
                    }
                }
                lastActionMessage = result.message
                isWorking = false
                if (result.success) {
                    if (recordDetails?.keyText == row.keyText) {
                        refreshRecord()
                    }
                    scanFromStart()
                }
            } finally {
                deleteSubmissionGuard.complete()
            }
        }
    }

    private fun refreshRecord() {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        val toVersion = if (timeTravelEnabled) timeTravelVersion else null
        val requestGeneration = recordLoadGeneration
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    val response = connection.dataStore.execute(
                        details.model.get(details.key, toVersion = toVersion, filterSoftDeleted = false)
                    )
                    response.values.firstOrNull()
                }
            }
            if (requestGeneration != recordLoadGeneration) return@launch
            if (result.isFailure) {
                lastActionMessage = "Record refresh failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
                return@launch
            }
            val refreshed = result.getOrNull()
            if (refreshed == null) {
                recordDetails = null
                selectedModelField = null
                historyChanges = emptyList()
                lastActionMessage = "Record not found."
                return@launch
            }
            val yaml = runCatching {
                serializeRecordToYaml(details.model, refreshed)
            }.getOrElse { error ->
                error.rethrowIfFatal()
                recordDetails = null
                selectedModelField = null
                historyChanges = emptyList()
                lastActionMessage = "Record render failed: ${error.message ?: error::class.simpleName}"
                return@launch
            }
            recordDetails = details.copy(
                firstVersion = refreshed.firstVersion,
                lastVersion = refreshed.lastVersion,
                isDeleted = refreshed.isDeleted,
                values = refreshed.values,
                yaml = yaml,
                editedYaml = yaml,
                dirty = false,
            )
            loadHistory()
        }
    }

    private fun loadHistory() {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val details = recordDetails ?: return
        val requestGeneration = recordLoadGeneration
        val toVersion = currentTimeTravelVersion()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    loadAllChanges(connection.dataStore, details.model, details.key, toVersion)
                }
            }
            if (requestGeneration != recordLoadGeneration) return@launch
            if (result.isSuccess) {
                historyChanges = result.getOrNull().orEmpty()
            } else {
                lastActionMessage = "History load failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
        }
    }

    private fun loadNextPage(reset: Boolean) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val dataModel = resolveSelectedModel(connection.dataStore) ?: return
        if (scanCursor.endReached && !reset) return
        val requestGeneration = scanGeneration
        val scanRequest = scanBusyState.start()
        isWorking = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                buildScanPage(connection.dataStore, dataModel, reset)
            }
            val completedRequest = scanBusyState.complete(scanRequest)
            if (requestGeneration != scanGeneration) {
                if (completedRequest) isWorking = false
                return@launch
            }
            when (result) {
                is ScanPageResult.Error -> {
                    scanStatus = result.message
                    if (completedRequest) {
                        isWorking = false
                    }
                }
                is ScanPageResult.Success -> {
                    scanStatus = result.message
                    scanCursor = result.cursor
                    scanResults = if (reset) result.rows else scanResults + result.rows
                    if (completedRequest) {
                        isWorking = false
                    }
                }
            }
        }
    }

    private fun buildScanPage(
        dataStore: IsDataStore,
        dataModel: IsRootDataModel,
        reset: Boolean,
    ): ScanPageResult {
        val requestContext = ScanQueryParser.createRequestContext(dataModel)
        val showPaths = ScanQueryParser.parseReferencePaths(listOf(scanConfig.showFields))
        val selectPaths = ScanQueryParser.parseReferencePaths(listOf(scanConfig.selectFields))
        val displayFields = resolveDisplayFields(dataModel, showPaths, requestContext)
        val selectGraph = try {
            val merged = (showPaths + selectPaths).distinct()
            ScanQueryParser.parseSelectGraph(dataModel, merged)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return ScanPageResult.Error("Select error: ${e.message ?: e::class.simpleName}")
        }

        val where = scanConfig.filterText.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseFilter(dataModel, raw)
            } catch (e: Throwable) {
                e.rethrowIfFatal()
                return ScanPageResult.Error("Filter error: ${e.message ?: e::class.simpleName}")
            }
        }

        val order = scanConfig.orderFields.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                ScanQueryParser.parseOrder(dataModel, listOf(raw))
            } catch (e: Throwable) {
                e.rethrowIfFatal()
                return ScanPageResult.Error("Order error: ${e.message ?: e::class.simpleName}")
            }
        }

        val limit = scanConfig.limit.coerceIn(1, 500)
        val startKey = if (reset) {
            scanConfig.startKey.trim().takeIf { it.isNotBlank() }?.let { token ->
                try {
                    dataModel.key(token)
                } catch (e: Throwable) {
                    e.rethrowIfFatal()
                    return ScanPageResult.Error("Start key error: ${e.message ?: e::class.simpleName}")
                }
            }
        } else null

        val includeStart = if (reset) scanConfig.includeStart else scanCursor.includeStart
        val cursor = if (reset) null else scanCursor.nextCursor
        val toVersion = try {
            parseScanToVersion(scanConfig.toVersion)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return ScanPageResult.Error(e.message ?: e::class.simpleName ?: "Invalid to version.")
        }

        return try {
            val response = runBlocking {
                dataStore.execute(
                    dataModel.scan(
                        startKey = startKey,
                        select = selectGraph,
                        where = where,
                        order = order,
                        limit = limit.toUInt(),
                        includeStart = includeStart,
                        toVersion = toVersion,
                        filterSoftDeleted = !scanConfig.includeDeleted,
                        allowTableScan = true,
                        cursor = cursor,
                    )
                )
            }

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
            val filteredRows = if (scanConfig.includeDeleted) rows else rows.filterNot { it.isDeleted }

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

    fun refreshMigrationAdmin() {
        val admin = activeConnection?.dataStore as? MigrationAdmin
        if (admin == null) {
            migrationSnapshot = null
            migrationStatusMessage = "This store does not expose migration administration."
            return
        }
        isMigrationAdminWorking = true
        migrationStatusMessage = null
        scope.launch {
            runCatchingNonFatal {
                admin.getMigrationSnapshot()
            }.onSuccess {
                migrationSnapshot = it
            }.onFailure {
                migrationStatusMessage = it.message ?: "Could not load migration state."
            }
            isMigrationAdminWorking = false
        }
    }

    fun controlMigration(modelId: UInt, operation: String) {
        val admin = activeConnection?.dataStore as? MigrationAdmin ?: return
        isMigrationAdminWorking = true
        migrationStatusMessage = null
        scope.launch {
            val result = runCatchingNonFatal {
                when (operation) {
                    "pause" -> admin.requestMigrationPause(modelId)
                    "resume" -> admin.requestMigrationResume(modelId)
                    "cancel" -> admin.requestMigrationCancel(modelId)
                    else -> false
                }
            }
            migrationStatusMessage = result.fold(
                onSuccess = { accepted -> formatMigrationControlMessage(operation, accepted) },
                onFailure = { it.message ?: "Migration control failed." },
            )
            isMigrationAdminWorking = false
            if (result.getOrNull() == true) refreshMigrationAdmin()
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
        dataImportDialog = ImportDataDialogRequest(defaultModelId = selectedModelId)
    }

    fun requestExportRowDialog(row: ScanRow) {
        val modelId = selectedModelId ?: return
        dataExportFormatDialog = DataExportFormatDialogRequest(
            scope = DataExportScope.ROW,
            modelId = modelId,
            rowKey = row.key,
            rowKeyText = row.keyText,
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
        dataImportModelDialog = null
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
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val allModels = buildAllModelsByName(connection)
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    exportModelToFolder(model, format, folder, allModels)
                }
            }
            if (result.isSuccess) {
                exportToastMessage = "Exported ${model.Meta.name} as ${format.label}."
            } else {
                lastActionMessage = "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    fun exportAllModels(format: ModelExportFormat) {
        val connection = activeConnection ?: return
        val folder = pickDirectory("Export all models") ?: return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val allModels = buildAllModelsByName(connection)
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    publishManagedRevision(folder) {
                        if (format == ModelExportFormat.PROTO) {
                            serializeProtoModels(allModels.values).forEach { (fileName, content) ->
                                writeText(fileName, content)
                            }
                        } else {
                            val fileNames = modelExportFileNames(allModels.keys, format)
                            serializeModels(allModels.values, format, allModels).forEach { (model, content) ->
                                writeText(fileNames.getValue(model.Meta.name), content)
                            }
                        }
                    }
                }
            }
            if (result.isSuccess) {
                exportToastMessage = "Exported ${allModels.size} models as ${format.label}; read .maryk-export/current in $folder."
            } else {
                lastActionMessage = "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    fun exportRowDataByKey(
        modelId: UInt,
        key: Key<IsRootDataModel>,
        keyText: String,
        format: DataExportFormat,
        includeVersionHistory: Boolean = false,
    ) {
        if (hasInvalidTimeTravelInput()) return
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val toVersion = currentTimeTravelVersion()
        val folder = pickDirectory("Export ${model.Meta.name} row") ?: return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    exportRowDataToFolder(
                        dataStore = connection.dataStore,
                        model = model,
                        key = key,
                        keyText = keyText,
                        format = format,
                        folder = folder,
                        includeVersionHistory = includeVersionHistory,
                        toVersion = toVersion,
                    )
                }
            }
            if (result.isSuccess) {
                exportToastMessage = "Exported ${model.Meta.name} row as ${format.label}."
            } else {
                lastActionMessage = "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    fun exportModelData(
        modelId: UInt,
        format: DataExportFormat,
        folder: String? = null,
        includeVersionHistory: Boolean = false,
    ) {
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val exportFolder = folder ?: pickDirectory("Export ${model.Meta.name} data") ?: return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    exportModelDataToFolder(
                        dataStore = connection.dataStore,
                        model = model,
                        format = format,
                        folder = exportFolder,
                        includeVersionHistory = includeVersionHistory,
                    )
                }
            }
            if (result.isSuccess) {
                exportToastMessage = "Exported ${model.Meta.name} data as ${format.label}."
            } else {
                lastActionMessage = "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    fun exportAllData(
        format: DataExportFormat,
        folder: String? = null,
        includeVersionHistory: Boolean = false,
    ) {
        val connection = activeConnection ?: return
        val exportFolder = folder ?: pickDirectory("Export all data") ?: return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    exportAllDataToManagedRevision(
                        dataStore = connection.dataStore,
                        models = connection.dataStore.dataModelsById.values,
                        format = format,
                        folder = exportFolder,
                        includeVersionHistory = includeVersionHistory,
                    )
                }
            }
            if (result.isSuccess) {
                exportToastMessage = "Exported all data as ${format.label}; read .maryk-export/current in $exportFolder."
            } else {
                lastActionMessage = "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    fun importData(
        modelId: UInt,
        format: DataExportFormat,
        importScope: DataImportScope,
        path: String? = null,
        allowRetryOnModelMismatch: Boolean = false,
    ) {
        if (rejectImportDuringTimeTravel()) return
        val connection = activeConnection ?: return
        val model = connection.dataStore.dataModelsById[modelId] ?: return
        val extensions = format.extensionsForImport()
        val filePath = path?.trim().takeIf { !it.isNullOrEmpty() }
            ?: pickFile("Import ${model.Meta.name} data", extensions) ?: return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    val context = model.createRequestContext()
                    val snapshot = ImportSnapshot.read(filePath)
                    val versioned = detectVersionedImport(snapshot, format, context)
                    if (versioned) {
                        importVersionedDataFromSnapshot(
                            dataStore = connection.dataStore,
                            model = model,
                            format = format,
                            scope = importScope,
                            snapshot = snapshot,
                            beforeWrite = { check(!timeTravelEnabled) { "Time travel mode active." } },
                        )
                    } else {
                        importDataFromSnapshot(
                            dataStore = connection.dataStore,
                            model = model,
                            format = format,
                            scope = importScope,
                            snapshot = snapshot,
                            beforeWrite = { check(!timeTravelEnabled) { "Time travel mode active." } },
                        )
                    }
                }
            }
            if (result.isSuccess) {
                val summary = result.getOrNull()
                exportToastMessage = "Imported ${summary?.imported ?: 0} records."
                if (summary != null && summary.failed > 0) {
                    lastActionMessage = "Import finished with ${summary.failed} failures."
                }
                scanFromStart()
            } else {
                val error = result.exceptionOrNull()
                val partial = error as? ImportPartialFailure
                if (partial != null) {
                    reportPartialImport(partial)
                    isWorking = false
                    return@launch
                }
                if (allowRetryOnModelMismatch && (error is ProtoDataSchemaMismatch || error.hasDefNotFound())) {
                    dataImportModelDialog = ImportModelDialogRequest(
                        path = filePath,
                        format = format,
                        scope = importScope,
                    )
                    lastActionMessage = "Import failed for detected model. Select correct model."
                    isWorking = false
                    return@launch
                }
                lastActionMessage = "Import failed: ${error?.message ?: "Unknown error"}"
            }
            isWorking = false
        }
    }

    internal fun reportPartialImport(partial: ImportPartialFailure) {
        exportToastMessage = if (partial.outcomeUncertain) {
            "Confirmed imports: ${partial.outcome.imported}. The last write is unconfirmed."
        } else "Imported ${partial.outcome.imported} records."
        lastActionMessage = partial.message
        scanFromStart()
    }

    fun startImportFromPath(path: String) {
        if (rejectImportDuringTimeTravel()) return
        val cleanPath = path.trim()
        if (cleanPath.isEmpty()) return
        isWorking = true
        exportToastMessage = null
        scope.launch {
            val detection = withContext(Dispatchers.IO) {
                runCatchingNonFatal {
                    val snapshot = ImportSnapshot.read(cleanPath)
                    val format = detectImportFormat(cleanPath, snapshot)
                    val scopeDetected = format?.let { detectImportScope(snapshot, it) }
                    format to scopeDetected
                }
            }.getOrElse { error ->
                lastActionMessage = "Import failed: ${error.message ?: error::class.simpleName}"
                isWorking = false
                return@launch
            }
            val format = detection.first
            val scopeDetected = detection.second
            if (format == null || scopeDetected == null) {
                lastActionMessage = "Import failed: unsupported or unreadable file."
                isWorking = false
                return@launch
            }
            val modelId = detectModelIdFromPath(cleanPath)
            if (modelId == null) {
                dataImportModelDialog = ImportModelDialogRequest(
                    path = cleanPath,
                    format = format,
                    scope = scopeDetected,
                )
                isWorking = false
                return@launch
            }
            isWorking = false
            importData(modelId, format, scopeDetected, cleanPath, allowRetryOnModelMismatch = true)
        }
    }

    private fun rejectImportDuringTimeTravel(): Boolean {
        if (!timeTravelEnabled) return false
        lastActionMessage = "Time travel mode active."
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

    private fun refreshModelCounts(dataStore: IsDataStore) {
        if (timeTravelInputError != null) return
        val modelsSnapshot = models.toList()
        modelRowCounts.clear()
        val requestGeneration = ++modelCountGeneration
        val toVersion = currentTimeTravelVersion()
        modelCountJob?.cancel()
        modelCountJob = scope.launch {
            modelsSnapshot.forEach { entry ->
                val count = withContext(Dispatchers.IO) {
                    fetchModelRowCount(dataStore, entry.id, toVersion)
                }
                if (requestGeneration == modelCountGeneration && count != null) {
                    modelRowCounts[entry.id] = count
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
        aggregationResult = null
        aggregationStatus = status
        if (isAggregating) isWorking = false
        isAggregating = false
    }

    private fun invalidateRecordLoadRequests() {
        recordLoadGeneration += 1
    }

    private fun invalidateScanRequests() {
        scanGeneration += 1
        if (scanBusyState.cancel()) isWorking = false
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

internal suspend fun loadAllChanges(
    dataStore: IsDataStore,
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong? = null,
): List<VersionedChanges> =
    loadCompleteChangesForKey(dataStore, model, key, toVersion)?.changes.orEmpty()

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

private sealed class ScanPageResult {
    data class Success(
        val rows: List<ScanRow>,
        val cursor: ScanPageCursor,
        val message: String,
    ) : ScanPageResult()

    data class Error(
        val message: String,
    ) : ScanPageResult()
}
