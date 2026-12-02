package io.maryk.app.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.DataImportScope
import io.maryk.app.data.ModelExportFormat
import io.maryk.app.data.pickDirectory
import io.maryk.app.data.pickFile
import io.maryk.app.data.travelLabel
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.config.sharedPinnedColumns
import io.maryk.app.state.DataExportFormatDialogRequest
import io.maryk.app.state.DataExportScope
import io.maryk.app.state.ExportDataDialogRequest
import io.maryk.app.state.ExportDialogRequest
import io.maryk.app.state.ImportModelDialogRequest
import io.maryk.app.state.ModelEntry
import io.maryk.app.ui.AppScaffold
import io.maryk.app.ui.DesktopAlertDialog
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.DesktopRadioOption
import io.maryk.app.ui.DesktopSelectButton
import io.maryk.app.ui.DesktopTextField
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.catalog.CatalogDrawer
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.horizontalResize
import io.maryk.app.ui.sql.SqlConsoleDialog
import maryk.core.models.migration.MigrationRuntimeState

@Composable
fun Browser(
    state: BrowserState,
    onClose: () -> Unit,
) {
    val uiState = remember(state) { BrowserUiState(sharedPinnedColumns, state::reportColumnPinError) }
    val scopeKey = state.activeConnection?.definition?.id
    var appliedLastModel by remember(scopeKey) { mutableStateOf(false) }
    var leftPanelWidth by remember { mutableStateOf(226.dp) }
    var rightPanelWidth by remember { mutableStateOf(288.dp) }
    var showSql by remember(scopeKey) { mutableStateOf(false) }
    DisposableEffect(state) {
        state.setRecordHistoryVisible(false)
        onDispose { state.setRecordHistoryVisible(false) }
    }

    LaunchedEffect(scopeKey, state.models) {
        if (scopeKey == null) {
            appliedLastModel = false
            return@LaunchedEffect
        }
        if (appliedLastModel) return@LaunchedEffect
        val last = uiState.lastSelectedModelId(scopeKey)
        when {
            last == null -> appliedLastModel = true
            shouldRestoreLastModel(last, state.models) -> {
                state.selectModel(last)
                appliedLastModel = true
            }
            state.models.isNotEmpty() -> appliedLastModel = true
        }
    }

    LaunchedEffect(scopeKey, state.selectedModelId, appliedLastModel) {
        if (appliedLastModel) {
            uiState.setLastModel(scopeKey, state.selectedModelId)
        }
    }

    LaunchedEffect(scopeKey, state.selectedModelId) {
        uiState.ensureAutoPins(scopeKey, state.selectedModelId, emptySet())
    }

    LaunchedEffect(state.recordOpenRequest) {
        if (state.recordOpenRequest != 0 && !uiState.showInspector) {
            uiState.setInspectorOpen(true)
        }
    }

    AppScaffold(
        state = state,
        uiState = uiState,
        onToggleCatalog = { uiState.toggleCatalog() },
        onToggleInspector = { uiState.toggleInspector() },
        onOpenSql = { showSql = true },
        content = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val meta = event.isMetaPressed || event.isCtrlPressed
                        when {
                            meta && event.key == Key.R -> {
                                state.refreshBrowser()
                                uiState.markRefreshed("Just now")
                                true
                            }
                            meta && event.key == Key.B -> {
                                uiState.toggleCatalog()
                                true
                            }
                            meta && event.key == Key.I -> {
                                uiState.toggleInspector()
                                true
                            }
                            meta && event.key == Key.One -> {
                                if (!uiState.showCatalog) {
                                    uiState.toggleCatalog()
                                }
                                true
                            }
                            meta && event.key == Key.O -> {
                                if (!uiState.showInspector) {
                                    uiState.toggleInspector()
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onKeyEvent false
                        when {
                            uiState.showCatalog -> uiState.toggleCatalog()
                            uiState.showInspector -> uiState.toggleInspector()
                            else -> return@onKeyEvent false
                        }
                        true
                    },
            ) {
                if (state.activeConnection == null) {
                    BrowserConnectionStatus(state, Modifier.align(Alignment.Center))
                } else BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val limits = browserPaneLimits(maxWidth, uiState.showCatalog, uiState.showInspector)
                    val catalogWidth = leftPanelWidth.coerceAtMost(limits.catalog)
                    val inspectorWidth = rightPanelWidth.coerceAtMost(limits.inspector)
                    Row(modifier = Modifier.fillMaxSize()) {
                        if (uiState.showCatalog) {
                            CatalogDrawer(state, modifier = Modifier.width(catalogWidth))
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .background(MaterialTheme.colorScheme.background)
                                .padding(0.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            ResultsDataGrid(
                                state = state,
                                uiState = uiState,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (uiState.showInspector) {
                            Spacer(Modifier.width(inspectorDividerWidth).fillMaxHeight().background(MaterialTheme.colorScheme.surface))
                            InspectorDrawer(state, uiState, modifier = Modifier.width(inspectorWidth))
                        }
                    }
                    if (uiState.showCatalog) {
                        // The hit area overlaps the pane edges so it takes no space from either pane.
                        ResizableDivider(
                            label = "Resize catalog",
                            modifier = Modifier.align(Alignment.CenterStart)
                                .offset(x = catalogWidth - paneResizeHitWidth / 2)
                                .width(paneResizeHitWidth),
                            onResize = { delta ->
                                val currentWidth = leftPanelWidth.coerceAtMost(limits.catalog)
                                leftPanelWidth = (currentWidth + delta).coerceIn(minOf(220.dp, limits.catalog), limits.catalog)
                            },
                        )
                    }
                    if (uiState.showInspector) {
                        ResizableDivider(
                            label = "Resize inspector",
                            modifier = Modifier.align(Alignment.CenterEnd)
                                .offset(x = -inspectorWidth - inspectorDividerWidth / 2 + paneResizeHitWidth / 2)
                                .width(paneResizeHitWidth),
                            widensToLeft = true,
                            onResize = { delta ->
                                rightPanelWidth = (inspectorWidth - delta).coerceIn(minOf(260.dp, limits.inspector), limits.inspector)
                            },
                        )
                    }
                }
            }
        },
        bottomBar = {},
    )

    if (showSql) {
        SqlConsoleDialog(state, onDismiss = { state.sqlConsole.cancel(); showSql = false })
    }

    state.exportDialog?.let { request ->
        ExportFormatDialog(
            state = state,
            request = request,
            onDismiss = { state.clearExportDialog() },
        )
    }

    state.dataExportFormatDialog?.let { request ->
        DataExportFormatDialog(
            state = state,
            request = request,
            onDismiss = { state.clearDataExportFormatDialog() },
        )
    }

    state.dataExportDialog?.let { request ->
        ExportDataDialog(
            state = state,
            request = request,
            onDismiss = { state.clearDataExportDialog() },
        )
    }

    if (state.dataImportDialog != null) {
        ImportDataDialog(
            state = state,
            onDismiss = { state.clearDataImportDialog() },
        )
    }

    state.dataImportModelDialog?.let { request ->
        ImportModelDialog(
            state = state,
            request = request,
            onDismiss = { state.clearDataImportModelDialog() },
        )
    }

    if (state.showDeleteDialog) {
        DeleteDialog(state)
    }

    if (state.migrationDialogVisible) {
        MigrationAdminDialog(state)
    }
}

@Composable
private fun BrowserConnectionStatus(state: BrowserState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.width(420.dp).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when {
            state.isConnecting -> {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Text("Connecting to store…", style = MaterialTheme.typography.bodyMedium)
            }
            state.connectionError != null -> {
                Text("Could not connect to store", style = MaterialTheme.typography.titleMedium)
                SelectionContainer {
                    Text(state.connectionError.orEmpty(), color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(onClick = state::retryConnection, modifier = Modifier.handPointer()) { Text("Retry connection") }
            }
            else -> Text("No store connected", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

internal fun shouldRestoreLastModel(
    lastSelectedModelId: UInt,
    models: List<ModelEntry>,
): Boolean {
    return models.any { it.id == lastSelectedModelId }
}

@Composable
private fun ExportFormatDialog(
    state: BrowserState,
    request: ExportDialogRequest,
    onDismiss: () -> Unit,
) {
    val modelName = request.modelId?.let { id ->
        state.models.firstOrNull { it.id == id }?.name
    }
    var selected by remember(request.modelId) { mutableStateOf(ModelExportFormat.JSON) }
    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (modelName == null) "Export all models" else "Export $modelName",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Format", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.selectableGroup()) {
                    ModelExportFormat.entries.forEach { format ->
                        DesktopRadioOption(format.label, selected = selected == format) { selected = format }
                    }
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Export",
                onClick = {
                    onDismiss()
                    val modelId = request.modelId
                    if (modelId == null) {
                        state.exportAllModels(selected)
                    } else {
                        state.exportModelById(modelId, selected)
                    }
                },
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
        },
    )
}

@Composable
private fun DataExportFormatDialog(
    state: BrowserState,
    request: DataExportFormatDialogRequest,
    onDismiss: () -> Unit,
) {
    val modelName = state.models.firstOrNull { it.id == request.modelId }?.name
    var selected by remember(request.modelId, request.scope) { mutableStateOf(DataExportFormat.JSON) }
    var includeVersionHistory by remember(request.modelId, request.scope) { mutableStateOf(false) }
    val title = when (request.scope) {
        DataExportScope.ROW -> "Export ${modelName ?: "row"}"
        DataExportScope.MODEL -> "Export ${modelName ?: "model"} data"
    }
    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ExportTimeContext(state)
                Text("Format", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.selectableGroup()) {
                    DataExportFormat.entries.forEach { format ->
                        DesktopRadioOption(format.label, selected = selected == format) { selected = format }
                    }
                }
                if (state.canExportHistory) {
                    IncludeHistoryOption(includeVersionHistory) { includeVersionHistory = it }
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Export",
                enabled = state.timeTravelInputError == null,
                onClick = {
                    onDismiss()
                    val includeHistory = state.canExportHistory && includeVersionHistory
                    when (request.scope) {
                        DataExportScope.ROW -> {
                            val key = request.rowKey ?: return@ModalPrimaryButton
                            val keyText = request.rowKeyText ?: return@ModalPrimaryButton
                            state.exportRowDataByKey(request.modelId, key, keyText, selected, includeHistory)
                        }
                        DataExportScope.MODEL -> {
                            state.exportModelData(request.modelId, selected, includeVersionHistory = includeHistory)
                        }
                    }
                },
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
        },
    )
}

@Composable
private fun ExportDataDialog(
    state: BrowserState,
    request: ExportDataDialogRequest,
    onDismiss: () -> Unit,
) {
    val models = state.models
    var exportAll by remember(request.defaultModelId) { mutableStateOf(request.defaultModelId == null) }
    var selectedModelId by remember(request.defaultModelId, models) {
        mutableStateOf(request.defaultModelId ?: models.firstOrNull()?.id)
    }
    var format by remember { mutableStateOf(DataExportFormat.JSON) }
    var includeVersionHistory by remember { mutableStateOf(false) }
    var folderPath by remember { mutableStateOf("") }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    val selectedModel = models.firstOrNull { it.id == selectedModelId }

    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export data", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Scope", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.selectableGroup()) {
                        DesktopRadioOption("All data", exportAll) { exportAll = true }
                        DesktopRadioOption("Specific model", !exportAll, enabled = models.isNotEmpty()) { exportAll = false }
                    }
                    if (!exportAll) {
                        Box {
                            DesktopSelectButton(
                                text = selectedModel?.name ?: "Select model",
                                description = "Model to export",
                                expanded = modelMenuExpanded,
                                onClick = { modelMenuExpanded = true },
                                enabled = models.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            DropdownMenu(
                                expanded = modelMenuExpanded,
                                onDismissRequest = { modelMenuExpanded = false },
                            ) {
                                models.forEach { model ->
                                    DropdownMenuItem(
                                        text = { Text(model.name, style = MaterialTheme.typography.bodySmall) },
                                        onClick = {
                                            selectedModelId = model.id
                                            modelMenuExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Format", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.selectableGroup()) {
                        DataExportFormat.entries.forEach { option ->
                            DesktopRadioOption(option.label, format == option) { format = option }
                        }
                    }
                    if (state.canExportHistory) {
                        IncludeHistoryOption(includeVersionHistory) { includeVersionHistory = it }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ExportTimeContext(state)
                    Text(
                        "Destination folder",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DesktopTextField(
                        value = folderPath,
                        onValueChange = { folderPath = it },
                        description = "Destination folder",
                        placeholder = "Select a folder",
                        modifier = Modifier.fillMaxWidth(),
                        trailing = {
                            IconButton(
                                onClick = {
                                    val picked = pickDirectory("Select export folder") ?: return@IconButton
                                    folderPath = picked
                                },
                                modifier = Modifier.size(28.dp).handPointer(),
                            ) {
                                Icon(
                                    Icons.Filled.FolderOpen,
                                    contentDescription = "Browse folder",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        },
                    )
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Export",
                enabled = (exportAll || selectedModel != null) && state.timeTravelInputError == null,
                onClick = {
                    val modelId = if (exportAll) null else selectedModel?.id ?: return@ModalPrimaryButton
                    val folder = folderPath.takeIf(String::isNotBlank)
                        ?: pickDirectory("Select export folder")
                        ?: return@ModalPrimaryButton
                    onDismiss()
                    val includeHistory = state.canExportHistory && includeVersionHistory
                    if (modelId == null) {
                        state.exportAllData(format, folder, includeHistory)
                    } else {
                        state.exportModelData(modelId, format, folder, includeHistory)
                    }
                },
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
        },
    )
}

@Composable
private fun IncludeHistoryOption(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    DesktopCheckboxOption("Include version history", checked, onCheckedChange, Modifier.fillMaxWidth())
}

@Composable
private fun ExportTimeContext(state: BrowserState) {
    if (!state.timeTravelEnabled) return
    val error = state.timeTravelInputError
    val offset = state.timeTravelOffset?.let { " ${it.travelLabel()}" }.orEmpty()
    Text(
        error ?: "Export at ${state.timeTravelDate} ${state.timeTravelTime}$offset",
        color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun ImportDataDialog(
    state: BrowserState,
    onDismiss: () -> Unit,
) {
    var filePath by remember { mutableStateOf("") }

    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import data", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Source file",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DesktopTextField(
                    value = filePath,
                    onValueChange = { filePath = it },
                    description = "Source file",
                    placeholder = "Choose or enter a file path",
                    modifier = Modifier.fillMaxWidth(),
                    trailing = {
                        IconButton(
                            onClick = { pickFile("Select import file")?.let { filePath = it } },
                            modifier = Modifier.size(28.dp).handPointer(),
                        ) {
                            Icon(
                                Icons.Filled.FileOpen,
                                contentDescription = "Browse file",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    },
                )
                Text(
                    "You'll review the detected format and choose a destination model before importing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Review import",
                onClick = {
                    val path = filePath.takeIf(String::isNotBlank)
                        ?: pickFile("Select import file")
                        ?: return@ModalPrimaryButton
                    onDismiss()
                    state.startImportFromPath(path)
                },
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
        },
    )
}

@Composable
private fun ImportModelDialog(
    state: BrowserState,
    request: ImportModelDialogRequest,
    onDismiss: () -> Unit,
) {
    val models = state.models
    val suggestedModelId = state.suggestedImportModelId
    var selectedModelId by remember(request.path, models, suggestedModelId) { mutableStateOf(suggestedModelId) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    val selectedModelName = models.firstOrNull { it.id == selectedModelId }?.name ?: "Select model"
    val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
    val scope = if (request.scope == DataImportScope.SINGLE) "Single record" else "Record collection"

    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import into model", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectionContainer { Text(fileName, style = MaterialTheme.typography.bodyMedium) }
                    Text("${request.format.label} · $scope", style = MaterialTheme.typography.bodySmall)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Destination model",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box {
                        DesktopSelectButton(
                            text = selectedModelName,
                            description = "Destination model",
                            expanded = modelMenuExpanded,
                            onClick = { modelMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = models.isNotEmpty(),
                        )
                        DropdownMenu(
                            expanded = modelMenuExpanded,
                            onDismissRequest = { modelMenuExpanded = false },
                        ) {
                            models.forEach { model ->
                                DropdownMenuItem(
                                    text = { Text(model.name, style = MaterialTheme.typography.bodySmall) },
                                    onClick = {
                                        selectedModelId = model.id
                                        modelMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Import",
                enabled = selectedModelId != null,
                onClick = {
                    val modelId = selectedModelId ?: return@ModalPrimaryButton
                    state.importPreparedData(modelId)
                },
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
        },
    )
}

@Composable
private fun ResizableDivider(
    label: String,
    modifier: Modifier,
    widensToLeft: Boolean = false,
    onResize: (Dp) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val dragged by interactions.collectIsDraggedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val highlighted = hovered || dragged || focused
    val widerDelta = if (widensToLeft) -paneResizeStep else paneResizeStep
    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics {
                contentDescription = label
                customActions = listOf(
                    CustomAccessibilityAction("Make pane narrower") { onResize(-widerDelta); true },
                    CustomAccessibilityAction("Make pane wider") { onResize(widerDelta); true },
                )
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val delta = when (event.key) {
                    Key.DirectionLeft -> -paneResizeStep
                    Key.DirectionRight -> paneResizeStep
                    else -> return@onKeyEvent false
                }
                onResize(delta)
                true
            }
            .focusable(interactionSource = interactions)
            .hoverable(interactions)
            .horizontalResize(onResize, interactions),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .width(if (highlighted) 2.dp else 1.dp)
                .fillMaxHeight()
                .background(if (highlighted) colors.primary else colors.onSurface.copy(alpha = 0.12f)),
        )
    }
}

private val paneResizeHitWidth = 12.dp
private val paneResizeStep = 12.dp
private val inspectorDividerWidth = 4.dp

internal data class BrowserPaneLimits(val catalog: Dp, val inspector: Dp)

internal fun browserPaneLimits(width: Dp, showCatalog: Boolean, showInspector: Boolean): BrowserPaneLimits {
    val resultsWidth = minOf(360.dp, width * 0.55f)
    val dividerWidth = if (showInspector) inspectorDividerWidth else 0.dp
    val paneWidth = (width - resultsWidth - dividerWidth).coerceAtLeast(0.dp)
    return if (showCatalog && showInspector) {
        val catalog = minOf(width * 0.45f, paneWidth * 0.45f)
        BrowserPaneLimits(catalog, minOf(width * 0.45f, paneWidth - catalog))
    } else {
        val limit = minOf(width * 0.45f, paneWidth)
        BrowserPaneLimits(if (showCatalog) limit else 0.dp, if (showInspector) limit else 0.dp)
    }
}

@Composable
private fun DeleteDialog(state: BrowserState) {
    val record = state.deleteTarget?.details ?: return
    RecordDeleteDialog(
        modelName = record.model.Meta.name,
        keyText = record.keyText,
        isDeleted = record.isDeleted,
        hardDelete = state.pendingHardDelete,
        onHardDeleteChange = state::markPendingHardDelete,
        enabled = !state.isDeleting && !state.timeTravelEnabled,
        onDismiss = state::closeDeleteDialog,
        onConfirm = { state.deleteRecord(state.pendingHardDelete) },
    )
}

@Composable
private fun MigrationAdminDialog(state: BrowserState) {
    val snapshot = state.migrationSnapshot
    val ids = snapshot?.let { (it.statuses.keys + it.metrics.keys).sorted() }.orEmpty()
    var pendingCancel by remember(state.activeConnection) { mutableStateOf<UInt?>(null) }
    DesktopAlertDialog(
        onDismissRequest = { state.closeMigrationDialog() },
        title = { Text("Migrations", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    state.isMigrationAdminWorking && snapshot == null ->
                        Text("Loading migration state…", style = MaterialTheme.typography.bodySmall)
                    snapshot != null && ids.isEmpty() ->
                        Text("No active or recorded migrations.", style = MaterialTheme.typography.bodySmall)
                    else -> ids.forEach { modelId ->
                        val modelName = state.models.firstOrNull { it.id == modelId }?.name ?: "model-$modelId"
                        val status = snapshot?.statuses?.get(modelId)
                        val metrics = snapshot?.metrics?.get(modelId)
                        Surface(tonalElevation = 1.dp) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("$modelName ($modelId)", style = MaterialTheme.typography.labelLarge)
                                Text(
                                    buildList {
                                        status?.let {
                                            add(it.state.name)
                                            it.phase?.let { phase -> add(phase.name) }
                                            it.attempt?.let { attempt -> add("attempt $attempt") }
                                        }
                                        metrics?.let {
                                            add("${it.completed} completed")
                                            if (it.failed > 0u) add("${it.failed} failed")
                                            if (it.retries > 0u) add("${it.retries} retries")
                                        }
                                    }.joinToString(" • "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                (status?.lastError ?: status?.message)?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                val canPause = status?.state == MigrationRuntimeState.Running
                                val canResume = status?.state == MigrationRuntimeState.Paused
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        onClick = { state.controlMigration(modelId, "pause") },
                                        enabled = canPause && !state.isMigrationAdminWorking,
                                    ) { Text("Pause") }
                                    OutlinedButton(
                                        onClick = { state.controlMigration(modelId, "resume") },
                                        enabled = canResume && !state.isMigrationAdminWorking,
                                    ) { Text("Resume") }
                                    OutlinedButton(
                                        onClick = { pendingCancel = modelId },
                                        enabled = (canPause || canResume) && !state.isMigrationAdminWorking,
                                    ) { Text("Cancel migration") }
                                }
                            }
                        }
                    }
                }
                state.migrationStatusMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Refresh",
                onClick = { state.refreshMigrationAdmin() },
                enabled = !state.isMigrationAdminWorking,
            )
        },
        dismissButton = {
            ModalSecondaryButton(label = "Close", onClick = { state.closeMigrationDialog() })
        },
    )
    pendingCancel?.let { modelId ->
        val name = state.models.firstOrNull { it.id == modelId }?.name ?: "model $modelId"
        DesktopAlertDialog(
            onDismissRequest = { pendingCancel = null },
            title = { Text("Cancel migration for $name?") },
            text = { Text("Reopen the store to resume this migration.") },
            confirmButton = {
                ModalPrimaryButton(label = "Cancel migration", onClick = {
                    pendingCancel = null
                    state.controlMigration(modelId, "cancel")
                })
            },
            dismissButton = { ModalSecondaryButton(label = "Back", onClick = { pendingCancel = null }) },
        )
    }
}
