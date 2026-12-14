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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.config.sharedPinnedColumns
import io.maryk.app.state.ModelEntry
import io.maryk.app.ui.AppScaffold
import io.maryk.app.ui.DesktopAlertDialog
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.catalog.CatalogDrawer
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.horizontalResize
import io.maryk.app.ui.sql.SqlConsoleDialog
import io.maryk.app.ui.windowShortcuts
import maryk.core.models.migration.MigrationRuntimeState

@Composable
fun Browser(
    state: BrowserState,
    onClose: () -> Unit,
) = Browser(state, onClose, onEditStore = null)

@Composable
internal fun Browser(
    state: BrowserState,
    onClose: () -> Unit,
    onEditStore: (() -> Unit)?,
) {
    if (state.activeConnection == null) {
        BrowserConnectionStatus(state, onClose, onEditStore)
        return
    }
    val uiState = remember(state) { BrowserUiState(sharedPinnedColumns, state::reportColumnPinError) }
    val scopeKey = state.activeConnection?.definition?.id
    var appliedLastModel by remember(scopeKey) { mutableStateOf(false) }
    var leftPanelWidth by remember { mutableStateOf(226.dp) }
    var rightPanelWidth by remember { mutableStateOf(316.dp) }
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
            last == null || last == state.selectedModelId -> appliedLastModel = true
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

    LaunchedEffect(state.recordOpenRequest) {
        if (state.recordOpenRequest != 0 && !uiState.showInspector) {
            uiState.setInspectorOpen(true)
        }
    }

    var focusSearch by remember { mutableStateOf(false) }

    Box(
        Modifier.fillMaxSize()
            .windowShortcuts { key ->
                when (key) {
                    Key.R -> {
                        state.refreshBrowser()
                        uiState.markRefreshed("Just now")
                    }
                    Key.B -> uiState.toggleCatalog()
                    Key.I -> uiState.toggleInspector()
                    Key.F, Key.One -> {
                        if (!uiState.showCatalog) uiState.toggleCatalog()
                        focusSearch = true
                    }
                    Key.O -> if (!uiState.showInspector) uiState.toggleInspector()
                    else -> return@windowShortcuts false
                }
                true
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
        AppScaffold(
            state = state,
            uiState = uiState,
            onToggleCatalog = { uiState.toggleCatalog() },
            onToggleInspector = { uiState.toggleInspector() },
            onOpenSql = { showSql = true },
            content = {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val narrow = maxWidth < 700.dp
                    SideEffect { uiState.setNarrowLayout(narrow, state.recordDetails != null) }
                    val limits = browserPaneLimits(maxWidth, uiState.showCatalog, uiState.showInspector)
                    val catalogWidth = leftPanelWidth.coerceAtMost(limits.catalog)
                    val inspectorWidth = rightPanelWidth.coerceAtMost(limits.inspector)
                    Row(modifier = Modifier.fillMaxSize()) {
                        if (uiState.showCatalog) {
                            val catalogSearch = remember { FocusRequester() }
                            CatalogDrawer(state, modifier = Modifier.width(catalogWidth).focusRequester(catalogSearch))
                            if (focusSearch) {
                                LaunchedEffect(Unit) {
                                    catalogSearch.requestFocus()
                                    focusSearch = false
                                }
                            }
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
            },
            bottomBar = {},
        )
    }

    if (showSql) {
        SqlConsoleDialog(state, onDismiss = { state.sqlConsole.cancel(); showSql = false })
    }

    DataTransferDialogs(state)

    if (state.showDeleteDialog) {
        DeleteDialog(state)
    }

    if (state.migrationDialogVisible) {
        MigrationAdminDialog(state)
    }
}

internal fun shouldRestoreLastModel(
    lastSelectedModelId: UInt,
    models: List<ModelEntry>,
): Boolean {
    return models.any { it.id == lastSelectedModelId }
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
