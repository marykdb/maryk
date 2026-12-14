package io.maryk.app.ui.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.onClick
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import io.maryk.app.data.BrowserSortOption
import io.maryk.app.data.DisplayField
import io.maryk.app.data.ScanQueryParser
import io.maryk.app.data.browserIndexColumns
import io.maryk.app.data.browserSortOptions
import io.maryk.app.data.buildRequestContext
import io.maryk.app.data.formatValue
import io.maryk.app.data.quoteRecordText
import io.maryk.app.data.serializeValuesToJson
import io.maryk.app.data.serializeValuesToYaml
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.state.GridDensity
import io.maryk.app.state.RecordEditTarget
import io.maryk.app.state.ResultsTab
import io.maryk.app.state.ScanRecovery
import io.maryk.app.state.ScanRow
import io.maryk.app.ui.DesktopCheckboxMark
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.DesktopScrollColumn
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.aggregate.AggregateTabPanel
import io.maryk.app.ui.browser.editor.RecordEditorDialog
import io.maryk.app.ui.browser.editor.RecordEditorMode
import io.maryk.app.ui.catalog.ModelTabPanel
import io.maryk.app.ui.catalog.collectPinnableColumnPaths
import io.maryk.app.ui.catalog.defaultPinnedPaths
import io.maryk.app.ui.copyToClipboard
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.TableColumnResizeHandle
import io.maryk.app.ui.tableColumnResizeWidth
import io.maryk.app.ui.tableHeaderBand
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import maryk.core.models.IsRootDataModel
import maryk.core.models.TypedValuesDataModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.ValueDataObjectWithValues
import maryk.core.values.AbstractValues
import maryk.core.values.Values
import maryk.datastore.shared.runCatchingNonFatal
import maryk.core.properties.types.Key as MarykKey

private val headerHeight = 34.dp
private val indexColumnWidth = 96.dp
private val minimumValuesColumnWidth = 132.dp
private val pinnedColumnWidth = 160.dp

private data class GridNavigation(val rowIndex: Int, val toggle: Boolean, val extend: Boolean)

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ResultsDataGrid(
    state: BrowserState,
    uiState: BrowserUiState,
    modifier: Modifier = Modifier,
) {
    val rows = state.scanResults
    val listState = rememberLazyListState()
    val listScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dataModel = state.currentDataModel()
    val inspectedKey = state.recordDetails?.takeIf { uiState.showInspector && it.model === dataModel }?.key
    var anchorKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    var leadKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    var focusedKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    var requestFocusKey by remember(state.scanGeneration, uiState.resultsTab) { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    // Keep one tab stop across pages, including when returning from the inspector.
    val tabStop by remember(listState, inspectedKey) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val visible = layout.visibleItemsInfo
            focusedKey ?: visible.firstOrNull { it.key == (leadKey ?: inspectedKey) }?.key
                ?: visible.firstOrNull { it.offset >= layout.viewportStartOffset }?.key
                ?: visible.firstOrNull()?.key
        }
    }
    var pendingNavigation by remember(state.scanGeneration, uiState.resultsTab) { mutableStateOf<GridNavigation?>(null) }
    var deleteRow by remember(state.activeConnection, state.selectedModelId) { mutableStateOf<ScanRow?>(null) }
    var hardDelete by remember { mutableStateOf(false) }
    var showAddDialog by remember(state.activeConnection, state.selectedModelId) { mutableStateOf(false) }
    var editTarget by remember(state.activeConnection) { mutableStateOf<RecordEditTarget?>(null) }
    var showFilterDialog by remember(state.activeConnection, state.selectedModelId) { mutableStateOf(false) }
    var hoveredRowKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    val scopeKey = state.activeConnection?.definition?.id
    val modelId = state.selectedModelId
    val indexColumns = remember(dataModel) { dataModel?.let(::browserIndexColumns).orEmpty() }
    val indexPaths = remember(indexColumns) { indexColumns.mapTo(hashSetOf()) { it.path } }
    val availableColumns = remember(dataModel, indexPaths) {
        dataModel?.let { collectPinnableColumnPaths(it) }.orEmpty().filterNot(indexPaths::contains)
    }
    LaunchedEffect(scopeKey, modelId, availableColumns) {
        uiState.ensureAutoPins(scopeKey, modelId, defaultPinnedPaths(availableColumns))
    }
    val savedPins = uiState.pinnedPaths(scopeKey, modelId)
    val pinnedPaths = remember(savedPins, indexPaths) { savedPins - indexPaths }
    val pinnedColumns = remember(dataModel, pinnedPaths) {
        if (dataModel == null || pinnedPaths.isEmpty()) {
            emptyList()
        } else {
            val context = buildRequestContext(dataModel)
            pinnedPaths.mapNotNull { path ->
                runCatchingNonFatal {
                    val reference = dataModel.getPropertyReferenceByName(path, context)
                    DisplayField(path, reference)
                }.getOrNull()
            }
        }
    }
    val sortOptions = remember(dataModel) { dataModel?.let(::browserSortOptions).orEmpty() }
    val displayedPaths = remember(pinnedColumns, indexPaths) {
        pinnedColumns.mapTo(indexPaths.toMutableSet()) { it.path }
    }
    val showSummary = remember(dataModel, displayedPaths) {
        displayedPaths.isEmpty() || dataModel?.any { it.name !in displayedPaths } == true
    }
    val horizontalScroll = key(dataModel) { rememberScrollState() }
    val columnWidths = remember(dataModel) { mutableStateMapOf<String, Dp>() }
    val densityHeight = when (uiState.gridDensity) {
        GridDensity.COMPACT -> 37.dp
        GridDensity.STANDARD -> 58.dp
        GridDensity.COMFY -> 70.dp
    }
    val estimatedItemSizePx = with(density) { densityHeight.roundToPx() }

    LaunchedEffect(state.scanGeneration) {
        uiState.selectedRowKeys.clear()
        anchorKey = null
        leadKey = null
    }

    fun selectRow(index: Int, toggle: Boolean, extend: Boolean) {
        val row = rows.getOrNull(index) ?: return
        pendingNavigation = null
        val anchor = if (extend) rows.indexOfFirst { it.key == anchorKey } else -1
        if (anchor >= 0) {
            uiState.selectedRowKeys.clear()
            val start = minOf(anchor, index)
            val end = maxOf(anchor, index)
            for (position in start..end) uiState.selectedRowKeys[rows[position].key] = true
        } else {
            if (!toggle) uiState.selectedRowKeys.clear()
            if (uiState.selectedRowKeys.remove(row.key) == null) uiState.selectedRowKeys[row.key] = true
            anchorKey = row.key
        }
        leadKey = row.key
        requestFocusKey = row.key.takeUnless { focusedKey == it }
        state.openRecord(row)
    }

    fun navigateTo(request: GridNavigation, movingDown: Boolean) {
        val index = request.rowIndex.coerceIn(0, rows.lastIndex)
        selectRow(index, request.toggle, request.extend)
        if (movingDown && index == rows.lastIndex && state.canLoadMoreScanResults()) {
            state.loadMoreScanResults()
        }
        listScope.launch { keepGridRowVisible(listState, index, movingDown, estimatedItemSizePx) }
    }

    val navigation = pendingNavigation
    val hasMore = state.hasMoreScanResults()
    LaunchedEffect(navigation, rows.size, hasMore, state.isScanning, state.scanError) {
        if (navigation == null || rows.isEmpty()) return@LaunchedEffect
        if (navigation.rowIndex <= rows.lastIndex || !hasMore || state.scanError != null) {
            navigateTo(navigation, movingDown = true)
        } else if (state.canLoadMoreScanResults()) {
            state.loadMoreScanResults()
        }
    }

    LaunchedEffect(listState, uiState.resultsTab) {
        if (uiState.resultsTab != ResultsTab.DATA) return@LaunchedEffect
        snapshotFlow {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible to listState.layoutInfo.totalItemsCount
        }
            .distinctUntilChanged()
            .collect { (lastVisible, total) ->
                if (total > 0 && lastVisible >= total - 10 && state.canLoadMoreScanResults()) {
                    state.loadMoreScanResults()
                }
            }
    }

    val pendingKey = state.pendingHighlightKey
    val pendingModelId = state.pendingHighlightModelId
    LaunchedEffect(rows, pendingKey, pendingModelId, state.selectedModelId) {
        if (pendingKey != null && pendingModelId != null && pendingModelId == state.selectedModelId) {
            val index = rows.indexOfFirst { it.key == pendingKey }
            if (index >= 0) {
                pendingNavigation = null
                uiState.selectedRowKeys.clear()
                uiState.selectedRowKeys[pendingKey] = true
                anchorKey = pendingKey
                leadKey = pendingKey
                state.clearPendingHighlight()
                keepGridRowVisible(listState, index, movingDown = true, estimatedItemSizePx)
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxHeight()) {
        val maxKeyWidth = (maxWidth - 160.dp).coerceAtLeast(160.dp)
        var keyColumnWidth by remember(dataModel) {
            mutableStateOf(if ((dataModel?.Meta?.keyByteSize ?: 0) >= 16) 190.dp else 120.dp)
        }
        val clampedKeyWidth = keyColumnWidth.coerceIn(108.dp, maxKeyWidth)
        val indexWidth = indexColumns.fold(0.dp) { total, field ->
            total + (columnWidths[field.path] ?: indexColumnWidth)
        }
        val pinnedWidth = pinnedColumns.fold(0.dp) { total, field ->
            total + (columnWidths[field.path] ?: pinnedColumnWidth)
        }
        val separatorCount = 1 + indexColumns.size + pinnedColumns.size
        val occupiedWidth = clampedKeyWidth + indexWidth + pinnedWidth +
            tableColumnResizeWidth * separatorCount + 16.dp
        val valuesColumnWidth = if (showSummary) (maxWidth - occupiedWidth).coerceAtLeast(minimumValuesColumnWidth) else 0.dp
        val rowDivider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
        val selectionAccent = MaterialTheme.colorScheme.primary

        Column(modifier = Modifier.fillMaxHeight()) {
            state.referenceBackTarget?.let { target ->
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .handPointer().clickable { state.backToReferenceTarget() }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(16.dp))
                        Text(
                            "Back to ${target.modelName} ${target.keyText}",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { state.clearReferenceBackTarget() },
                            modifier = Modifier.size(24.dp).handPointer(),
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Close back bar", modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }
            val onData = uiState.resultsTab == ResultsTab.DATA
            val showCount = onData && dataModel != null && state.timeTravelInputError == null &&
                (rows.isNotEmpty() || !state.isScanning && state.scanError == null)
            val count = if (showCount) gridCountLabel(rows.size, hasMore, uiState.selectedRowKeys.size) else null
            val tabsWidth = if (uiState.selectedRowKeys.size > 1) 580.dp else 500.dp
            val narrow = this@BoxWithConstraints.maxWidth < tabsWidth
            ResultsTabs(
                uiState = uiState,
                count = count.takeUnless { narrow },
                compact = this@BoxWithConstraints.maxWidth < 400.dp,
                showAdd = onData && dataModel != null && !state.timeTravelEnabled,
                onAdd = { showAddDialog = true },
            )
            if (onData && dataModel != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val hasFilter = state.scanConfig.filterText.isNotBlank()
                    OutlinedButton(
                        onClick = { showFilterDialog = true },
                        contentPadding = PaddingValues(horizontal = 9.dp),
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(
                            1.dp,
                            if (hasFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.height(30.dp).handPointer(),
                    ) {
                        Icon(Icons.Default.FilterAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Filter", style = MaterialTheme.typography.labelMedium)
                    }
                    if (availableColumns.isNotEmpty()) {
                        key(scopeKey, modelId) {
                            ColumnsMenu(availableColumns, pinnedPaths) { path ->
                                uiState.togglePinned(scopeKey, modelId, path)
                            }
                        }
                    }
                    DesktopCheckboxOption(
                        label = "Show deleted",
                        checked = state.scanConfig.includeDeleted,
                        onCheckedChange = state::updateIncludeDeleted,
                        textStyle = MaterialTheme.typography.labelMedium,
                    )
                    if (sortOptions.isNotEmpty()) {
                        GridSortMenu(sortOptions, state.scanConfig.orderFields, state::updateOrderFields)
                    }
                    GridDensityMenu(uiState.gridDensity, uiState::updateGridDensity)
                    if (narrow && count != null) GridCount(count)
                }
            }

            if (onData && state.scanError != null) {
                GridScanError(
                    state = state,
                    onEditFilter = { showFilterDialog = true },
                    modifier = if (rows.isEmpty()) Modifier.weight(1f) else Modifier.heightIn(max = 112.dp),
                )
                if (rows.isEmpty()) return@Column
            }

            // A sticky LazyColumn item scrolls back to item zero when its controls gain
            // keyboard focus. Keep headers pinned without moving the result viewport.
            if (onData) {
                if (state.scanConfig.filterText.isNotBlank()) {
                    FilterStatusBar(
                        dataModel = state.currentDataModel(),
                        filterText = state.scanConfig.filterText,
                        onEdit = { showFilterDialog = true },
                        onClear = { state.updateFilterText("") },
                    )
                }
                GridHeaderRow(
                    keyWidth = clampedKeyWidth,
                    indexColumns = indexColumns,
                    columnWidths = columnWidths,
                    pinnedColumns = pinnedColumns,
                    valuesWidth = valuesColumnWidth,
                    horizontalScroll = horizontalScroll,
                    onResizeKey = { delta ->
                        keyColumnWidth = (keyColumnWidth.coerceIn(108.dp, maxKeyWidth) + delta)
                            .coerceIn(108.dp, maxKeyWidth)
                    },
                    onResizeColumn = { path, delta ->
                        val indexed = path in indexPaths
                        val defaultWidth = if (indexed) indexColumnWidth else pinnedColumnWidth
                        val maxWidth = if (indexed) 260.dp else 480.dp
                        val current = columnWidths[path] ?: defaultWidth
                        columnWidths[path] = (current + delta).coerceIn(80.dp, maxWidth)
                    },
                    onUnpin = { path ->
                        uiState.togglePinned(scopeKey, state.selectedModelId, path)
                    },
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (uiState.resultsTab) {
                    ResultsTab.DATA -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onFocusChanged { if (!it.hasFocus) pendingNavigation = null }
                            .focusGroup()
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                val current = rows.indexOfFirst { it.key == (requestFocusKey ?: focusedKey ?: leadKey) }
                                if (current < 0) return@onPreviewKeyEvent false
                                val target = when (event.key) {
                                    Key.DirectionDown -> current + 1
                                    Key.DirectionUp -> current - 1
                                    Key.PageDown -> current + listState.gridPageSize()
                                    Key.PageUp -> current - listState.gridPageSize()
                                    Key.MoveHome -> 0
                                    Key.MoveEnd -> rows.lastIndex
                                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                                        pendingNavigation = null
                                        val row = rows[current]
                                        if (uiState.selectedRowKeys[row.key] == true) {
                                            state.openRecord(row)
                                        } else {
                                            selectRow(current, toggle = false, extend = false)
                                        }
                                        return@onPreviewKeyEvent true
                                    }
                                    Key.Escape -> {
                                        if (uiState.selectedRowKeys.isEmpty()) return@onPreviewKeyEvent false
                                        pendingNavigation = null
                                        uiState.selectedRowKeys.clear()
                                        anchorKey = null
                                        leadKey = null
                                        return@onPreviewKeyEvent true
                                    }
                                    else -> return@onPreviewKeyEvent false
                                }
                                val request = GridNavigation(target, event.isCtrlPressed || event.isMetaPressed, event.isShiftPressed)
                                if (request.rowIndex > rows.lastIndex && hasMore && state.scanError == null) {
                                    pendingNavigation = request
                                } else {
                                    navigateTo(request, movingDown = target > current)
                                }
                                true
                            },
                    ) {
                        if (rows.isEmpty() && state.scanError == null && state.timeTravelInputError == null) {
                            item {
                                Column(
                                    modifier = Modifier.fillParentMaxWidth().padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    val filtered = state.scanConfig.filterText.isNotBlank()
                                    val emptyMessage = when {
                                        state.isScanning -> "Loading records…"
                                        dataModel == null -> "This store has no models."
                                        filtered -> "No records match the filter."
                                        state.timeTravelEnabled -> "No records at the selected time."
                                        else -> "No records in ${dataModel.Meta.name}."
                                    }
                                    Text(
                                        emptyMessage,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!state.isScanning && dataModel != null) {
                                        when {
                                            filtered -> FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                ModalSecondaryButton("Edit filter", { showFilterDialog = true })
                                                ModalSecondaryButton("Clear filter", { state.updateFilterText("") })
                                            }
                                            state.timeTravelEnabled -> OutlinedButton(onClick = { state.updateTimeTravelEnabled(false) }) {
                                                Text("Return to current data")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                            val selected = uiState.selectedRowKeys[row.key] == true
                            val inspected = row.key == inspectedKey
                            val hovered = hoveredRowKey == row.key
                            val rowFocus = remember { FocusRequester() }
                            val shouldFocus = requestFocusKey == row.key
                            if (shouldFocus) {
                                LaunchedEffect(row.key) {
                                    rowFocus.requestFocus()
                                    if (requestFocusKey == row.key) requestFocusKey = null
                                }
                            }
                            ContextMenuArea(
                                items = {
                                    resultRowContextItems(
                                        allowEdits = !state.timeTravelEnabled && !row.isDeleted,
                                        allowDeletion = !state.timeTravelEnabled,
                                        onEdit = { state.openRecordForEditing(row) { editTarget = it } },
                                        onCopyRowJson = {
                                            val model = state.currentDataModel() ?: return@resultRowContextItems
                                            val json = serializeValuesToJson(model, row.values, buildRequestContext(model))
                                            copyToClipboard(json)
                                        },
                                        onCopyRowYaml = {
                                            val model = state.currentDataModel() ?: return@resultRowContextItems
                                            val yaml = serializeValuesToYaml(model, row.values, buildRequestContext(model))
                                            copyToClipboard(yaml)
                                        },
                                        onCopyKey = { copyToClipboard(row.keyText) },
                                        onExportRow = {
                                            state.requestExportRowDialog(row)
                                        },
                                        onDelete = {
                                            deleteRow = row
                                            hardDelete = false
                                        },
                                    )
                                },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = densityHeight)
                                        .background(
                                            when {
                                                selected -> MaterialTheme.colorScheme.primaryContainer
                                                hovered -> MaterialTheme.colorScheme.surfaceVariant
                                                row.isDeleted -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.08f)
                                                else -> Color.Transparent
                                            },
                                        )
                                        .drawBehind {
                                            drawLine(rowDivider, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f))
                                            if (selected || inspected) drawRect(selectionAccent, size = Size(2.dp.toPx(), size.height))
                                            if (focusedKey == row.key) {
                                                val inset = 1.dp.toPx()
                                                drawRect(
                                                    selectionAccent,
                                                    topLeft = Offset(inset, inset),
                                                    size = Size(size.width - 2 * inset, size.height - 2 * inset),
                                                    style = Stroke(2 * inset),
                                                )
                                            }
                                        }
                                        .onPointerEvent(PointerEventType.Enter) {
                                            hoveredRowKey = row.key
                                        }
                                        .onPointerEvent(PointerEventType.Exit) {
                                            if (hoveredRowKey == row.key) {
                                                hoveredRowKey = null
                                            }
                                        }
                                        .semantics {
                                            this.selected = selected
                                            if (inspected) stateDescription = "Open in inspector"
                                        }
                                        .focusRequester(rowFocus)
                                        .focusProperties {
                                            // Tab enters and leaves the grid. Arrows move between records.
                                            canFocus = shouldFocus || tabStop == row.key
                                        }
                                        .onFocusChanged {
                                            if (it.isFocused) focusedKey = row.key
                                            else if (focusedKey == row.key) focusedKey = null
                                        }
                                        .handPointer().clickable(onClickLabel = "Open record") {
                                            selectRow(index, toggle = false, extend = false)
                                        }
                                        .onClick(keyboardModifiers = { isShiftPressed }) {
                                            selectRow(index, toggle = false, extend = true)
                                        }
                                        .onClick(keyboardModifiers = { !isShiftPressed && (isCtrlPressed || isMetaPressed) }) {
                                            selectRow(index, toggle = true, extend = false)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                        .horizontalScroll(horizontalScroll),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Start,
                                ) {
                                    Column(Modifier.width(clampedKeyWidth)) {
                                        Text(
                                            row.keyText,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (row.isDeleted) {
                                            Text(
                                                "Deleted",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                    ColumnSeparator()
                                    pinnedColumns.forEach { column ->
                                        val value = remember(row.values, column) { formatValueForColumn(row.values, column) }
                                        Text(
                                            value,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.width(columnWidths[column.path] ?: pinnedColumnWidth),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        ColumnSeparator()
                                    }
                                    indexColumns.forEach { column ->
                                        val value = remember(row.values, column) { formatValueForColumn(row.values, column) }
                                        val width = columnWidths[column.path] ?: indexColumnWidth
                                        Text(
                                            value,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.width(width),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        ColumnSeparator()
                                    }
                                    if (showSummary) {
                                        val preview = remember(row, displayedPaths) {
                                            if (displayedPaths.isEmpty()) row.summary
                                            else otherFieldPreview(row.values, displayedPaths)
                                        }
                                        Text(
                                            preview,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.width(valuesColumnWidth),
                                            maxLines = if (uiState.gridDensity == GridDensity.COMPACT) 1 else 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    )
                    }
                    ResultsTab.AGGREGATE -> {
                        AggregateTabPanel(state, modifier = Modifier.fillMaxHeight().fillMaxWidth())
                    }
                    ResultsTab.MODEL -> {
                        ModelTabPanel(state, uiState, modifier = Modifier.fillMaxHeight().fillMaxWidth())
                    }
                }
            }
            if (uiState.resultsTab == ResultsTab.DATA && horizontalScroll.maxValue in 1 until Int.MAX_VALUE) {
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(horizontalScroll),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Scroll record columns" },
                )
            }
        }
    }
    val rowToDelete = deleteRow
    if (rowToDelete != null && dataModel != null) {
        val yaml = remember(rowToDelete, dataModel) {
            serializeValuesToYaml(dataModel, rowToDelete.values, buildRequestContext(dataModel))
        }
        RecordDeleteDialog(
            modelName = dataModel.Meta.name,
            keyText = rowToDelete.keyText,
            isDeleted = rowToDelete.isDeleted,
            hardDelete = hardDelete,
            onHardDeleteChange = { hardDelete = it },
            enabled = !state.isDeleting && !state.timeTravelEnabled,
            onDismiss = { deleteRow = null },
            onConfirm = {
                state.deleteRow(rowToDelete, hardDelete)
                deleteRow = null
            },
            preview = yaml,
        )
    }
    if (showAddDialog && dataModel != null) {
        val initialValues = remember(dataModel) {
            @Suppress("UNCHECKED_CAST")
            (dataModel as TypedValuesDataModel<IsRootDataModel>).create(setDefaults = true) {}
        }
        RecordEditorDialog(
            state = state,
            mode = RecordEditorMode.ADD,
            dataModel = dataModel,
            initialValues = initialValues,
            initialKeyText = null,
            onDismiss = { showAddDialog = false },
        )
    }
    editTarget?.let { target ->
        RecordEditorDialog(
            state = state,
            mode = RecordEditorMode.EDIT,
            dataModel = target.details.model,
            initialValues = target.details.values,
            initialKeyText = target.details.keyText,
            onDismiss = { editTarget = null },
            editTarget = target,
        )
    }
    if (showFilterDialog && dataModel != null) {
        FilterDialog(
            dataModel = dataModel,
            initialFilterText = state.scanConfig.filterText,
            onApply = { yaml ->
                state.updateFilterText(yaml)
                showFilterDialog = false
            },
            onDismiss = { showFilterDialog = false },
        )
    } else if (showFilterDialog) {
        showFilterDialog = false
    }
}

@Composable
private fun GridHeaderRow(
    keyWidth: Dp,
    indexColumns: List<DisplayField>,
    columnWidths: Map<String, Dp>,
    pinnedColumns: List<DisplayField>,
    valuesWidth: Dp,
    horizontalScroll: ScrollState,
    onResizeKey: (Dp) -> Unit,
    onResizeColumn: (String, Dp) -> Unit,
    onUnpin: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(headerHeight)
            .tableHeaderBand()
            .padding(horizontal = 8.dp)
            .horizontalScroll(horizontalScroll),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderCell("Key", Modifier.width(keyWidth))
        TableColumnResizeHandle("Key", onResize = onResizeKey)
        pinnedColumns.forEach { column ->
            PinnedHeaderCell(
                label = column.path,
                width = columnWidths[column.path] ?: pinnedColumnWidth,
                onUnpin = { onUnpin(column.path) },
            )
            TableColumnResizeHandle(column.path, onResize = { delta -> onResizeColumn(column.path, delta) })
        }
        indexColumns.forEach { column ->
            val width = columnWidths[column.path] ?: indexColumnWidth
            HeaderCell(column.path, Modifier.width(width))
            TableColumnResizeHandle(column.path, onResize = { delta -> onResizeColumn(column.path, delta) })
        }
        if (valuesWidth > 0.dp) {
            val label = if (indexColumns.isEmpty() && pinnedColumns.isEmpty()) "Values" else "Other fields"
            HeaderCell(label, Modifier.width(valuesWidth))
        }
    }
}

@Composable
private fun HeaderCell(label: String, modifier: Modifier) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun PinnedHeaderCell(
    label: String,
    width: Dp,
    onUnpin: () -> Unit,
) {
    Row(
        modifier = Modifier.width(width),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HeaderCell(label, Modifier.weight(1f))
        IconButton(onClick = onUnpin, modifier = Modifier.size(24.dp).handPointer()) {
            Icon(
                Icons.Filled.PushPin,
                contentDescription = "Unpin $label column",
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ColumnSeparator() {
    val outline = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Box(
        modifier = Modifier
            .width(tableColumnResizeWidth)
            .fillMaxHeight(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(outline),
        )
    }
}

private fun resultRowContextItems(
    allowEdits: Boolean,
    allowDeletion: Boolean,
    onEdit: () -> Unit,
    onCopyRowJson: () -> Unit,
    onCopyRowYaml: () -> Unit,
    onCopyKey: () -> Unit,
    onExportRow: () -> Unit,
    onDelete: () -> Unit,
): List<ContextMenuItem> {
    val items = mutableListOf<ContextMenuItem>()
    if (allowEdits) {
        items += ContextMenuItem("Edit", onEdit)
    }
    items += ContextMenuItem("Copy key", onCopyKey)
    items += ContextMenuItem("Copy data as JSON", onCopyRowJson)
    items += ContextMenuItem("Copy data as YAML", onCopyRowYaml)
    items += ContextMenuItem("Export row…", onExportRow)
    if (allowDeletion) {
        items += ContextMenuItem("Delete", onDelete)
    }
    return items
}

@Composable
private fun GridScanError(
    state: BrowserState,
    onEditFilter: () -> Unit,
    modifier: Modifier,
) {
    val error = state.scanError ?: return
    val recovery = state.scanRecovery ?: return
    DesktopScrollColumn(
        scrollDescription = "Scroll scan error",
        modifier = modifier.padding(start = 12.dp, top = 6.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SelectableTextBlock {
            Text(
                text = error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (recovery) {
                ScanRecovery.EDIT_FILTER -> {
                    ModalPrimaryButton("Edit filter", onEditFilter)
                    ModalSecondaryButton("Clear filter", { state.updateFilterText("") })
                }
                ScanRecovery.RESET_ORDER -> ModalPrimaryButton("Sort by key", { state.updateOrderFields("") })
                ScanRecovery.RETRY -> ModalSecondaryButton("Retry scan", {
                    if (state.scanResults.isEmpty()) state.scanFromStart() else state.loadMoreScanResults()
                })
            }
        }
    }
}

internal fun gridCountLabel(count: Int, hasMore: Boolean, selected: Int): String {
    val total = when {
        hasMore -> "$count+ records"
        count == 1 -> "1 record"
        else -> "$count records"
    }
    return if (selected > 1) "$selected selected · $total" else total
}

@Composable
private fun GridCount(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ResultsTabs(
    uiState: BrowserUiState,
    count: String?,
    compact: Boolean,
    showAdd: Boolean,
    onAdd: () -> Unit,
) {
    val tabs = listOf(ResultsTab.DATA, ResultsTab.MODEL, ResultsTab.AGGREGATE)
    Row(
        modifier = Modifier.fillMaxWidth().height(42.dp).background(MaterialTheme.colorScheme.surface).padding(end = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SecondaryScrollableTabRow(
            selectedTabIndex = tabs.indexOf(uiState.resultsTab),
            modifier = Modifier.weight(1f).height(42.dp),
            edgePadding = 0.dp,
            minTabWidth = if (compact) 52.dp else 66.dp,
            divider = {},
        ) {
            tabs.forEach { tab ->
                Tab(
                    selected = uiState.resultsTab == tab,
                    onClick = { uiState.updateResultsTab(tab) },
                    modifier = Modifier.height(42.dp),
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Text(
                        tab.label,
                        modifier = Modifier.padding(horizontal = if (compact) 8.dp else 16.dp),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                }
            }
        }
        if (count != null) GridCount(count)
        if (showAdd) {
            Button(
                onClick = onAdd,
                contentPadding = PaddingValues(horizontal = 10.dp),
                modifier = Modifier.height(30.dp).handPointer(),
                shape = MaterialTheme.shapes.small,
            ) {
                Icon(Icons.Default.Add, contentDescription = if (compact) "Add record" else null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (compact) "Add" else "Add record", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun GridDensityMenu(density: GridDensity, onChange: (GridDensity) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        GridMenuButton("Row height") { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            GridDensity.entries.forEach { option ->
                val label = when (option) {
                    GridDensity.COMPACT -> "Compact"
                    GridDensity.STANDARD -> "Standard"
                    GridDensity.COMFY -> "Comfortable"
                }
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = {
                        if (option == density) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    },
                    modifier = Modifier.semantics { selected = option == density },
                    onClick = {
                        expanded = false
                        onChange(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun GridSortMenu(options: List<BrowserSortOption>, orderFields: String, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val order = remember(orderFields) { normalizedSortTokens(orderFields) }
    val current = options.firstOrNull { it.orderTokens(false) == order || it.orderTokens(true) == order } ?: options.first()
    val descending = current.orderTokens(true) == order
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.wrapContentSize(Alignment.TopStart)) {
            GridMenuButton("Sort by ${current.label}") { expanded = true }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, offset = DpOffset(0.dp, 4.dp)) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label, style = MaterialTheme.typography.bodySmall) },
                        modifier = Modifier.semantics { selected = current == option },
                        onClick = {
                            expanded = false
                            onChange(option.orderTokens(descending).joinToString(", "))
                        },
                    )
                }
            }
        }
        IconButton(
            onClick = { onChange(current.orderTokens(!descending).joinToString(", ")) },
            modifier = Modifier.size(30.dp).handPointer(),
        ) {
            Icon(
                if (descending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                contentDescription = if (descending) "Sort ascending" else "Sort descending",
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

@Composable
private fun GridMenuButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.height(30.dp).handPointer(),
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.widthIn(max = 162.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun ColumnsMenu(
    paths: List<String>,
    pinnedPaths: Set<String>,
    onToggle: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val menuFocus = remember { FocusRequester() }
    Box {
        GridMenuButton("Columns") {
            search = ""
            expanded = true
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(248.dp).heightIn(max = 360.dp).onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onPreviewKeyEvent false
                expanded = false
                true
            },
            properties = PopupProperties(focusable = true),
        ) {
            val searchable = paths.size > 8
            LaunchedEffect(Unit) {
                withFrameNanos { }
                menuFocus.requestFocus()
            }
            if (searchable) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Find a column") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).focusRequester(menuFocus),
                )
            }
            val matches = paths.filter { it.contains(search.trim(), ignoreCase = true) }
            if (matches.isEmpty()) {
                Text(
                    "No matching columns",
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            matches.forEachIndexed { index, path ->
                val pinned = path in pinnedPaths
                DropdownMenuItem(
                    onClick = { onToggle(path) },
                    text = { Text(path, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { DesktopCheckboxMark(checked = pinned) },
                    modifier = (if (!searchable && index == 0) Modifier.focusRequester(menuFocus) else Modifier)
                        .semantics {
                            role = Role.Checkbox
                            toggleableState = ToggleableState(pinned)
                        },
                )
            }
        }
    }
}

// Keep previews short without traversing nested records or serializing large collections on the UI thread.
internal fun otherFieldPreview(values: Values<*>, displayedPaths: Set<String>): String = buildString {
    for (item in values) {
        val name = values.dataModel[item.index]?.name ?: item.index.toString()
        if (name in displayedPaths) continue
        if (length >= 160) {
            append(" …")
            break
        }
        if (isNotEmpty()) append(" · ")
        append(name).append(": ")
        when (val value = item.value) {
            is AbstractValues<*, *>, is ValueDataObjectWithValues -> append("{…}")
            is TypedValue<*, *> -> append(value.type.name)
            is Collection<*> -> append(if (value.size == 1) "1 item" else "${value.size} items")
            is Map<*, *> -> append(if (value.size == 1) "1 entry" else "${value.size} entries")
            is Bytes -> append(if (value.size > 120) "${value.size} bytes" else value.toString())
            is String -> {
                val prefix = value.take(160).dropLastWhile { it.isHighSurrogate() }
                append(quoteRecordText(prefix))
                if (value.length > 160) append('…')
            }
            else -> append(value)
        }
    }
}.ifEmpty { "—" }

private fun formatValueForColumn(
    values: Values<IsRootDataModel>,
    column: DisplayField,
): String {
    @Suppress("UNCHECKED_CAST")
    val reference = column.reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
    val value = values[reference]
    val text = formatValue(reference, value)
    return text.ifBlank { "—" }
}

private fun normalizedSortTokens(raw: String): List<String> =
    runCatchingNonFatal { ScanQueryParser.parseReferencePaths(listOf(raw)) }.getOrNull().orEmpty().map { token ->
        val (path, descending) = parseOrderToken(token)
        if (descending) "-$path" else path
    }

private fun LazyListState.gridPageSize(): Int {
    val layout = layoutInfo
    return layout.visibleItemsInfo.count {
        it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset
    }.coerceAtLeast(1)
}

private suspend fun keepGridRowVisible(
    listState: LazyListState,
    rowIndex: Int,
    movingDown: Boolean,
    estimatedItemSizePx: Int,
) {
    val layout = listState.layoutInfo
    if (rowIndex !in 0 until layout.totalItemsCount) return
    val visible = layout.visibleItemsInfo
    val item = visible.firstOrNull { it.index == rowIndex }
    val padding = 12
    val visibleTop = layout.viewportStartOffset + padding
    val visibleBottom = layout.viewportEndOffset - padding
    if (item != null && item.offset >= visibleTop && item.offset + item.size <= visibleBottom) return

    val itemSize = item?.size ?: maxOf(estimatedItemSizePx, visible.maxOfOrNull { it.size } ?: 0)
    val offset = if (movingDown) {
        (visibleBottom - layout.viewportStartOffset - itemSize).coerceAtLeast(padding)
    } else {
        padding
    }
    listState.scrollToItem(rowIndex, -offset)
}

private fun parseOrderToken(token: String): Pair<String, Boolean> {
    val trimmed = token.trim()
    return when {
        trimmed.startsWith("-") -> trimmed.drop(1).trim() to true
        trimmed.startsWith("+") -> trimmed.drop(1).trim() to false
        trimmed.endsWith(":desc", ignoreCase = true) -> trimmed.dropLast(5).trim() to true
        trimmed.endsWith(":asc", ignoreCase = true) -> trimmed.dropLast(4).trim() to false
        else -> trimmed to false
    }
}
