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
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import io.maryk.app.data.DisplayField
import io.maryk.app.data.ScanQueryParser
import io.maryk.app.data.browserIndexColumns
import io.maryk.app.data.browserSortOptions
import io.maryk.app.data.buildRequestContext
import io.maryk.app.data.formatValue
import io.maryk.app.data.serializeValuesToJson
import io.maryk.app.data.serializeValuesToYaml
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.state.GridDensity
import io.maryk.app.state.RecordEditTarget
import io.maryk.app.state.ResultsTab
import io.maryk.app.state.ScanRow
import io.maryk.app.ui.DesktopCheckboxMark
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.aggregate.AggregateTabPanel
import io.maryk.app.ui.browser.editor.RecordEditorDialog
import io.maryk.app.ui.browser.editor.RecordEditorMode
import io.maryk.app.ui.catalog.ModelTabPanel
import io.maryk.app.ui.catalog.collectPinnableColumnPaths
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
import maryk.core.values.Values
import maryk.datastore.shared.runCatchingNonFatal
import maryk.core.properties.types.Key as MarykKey

private val headerHeight = 34.dp
private val indexColumnWidth = 120.dp
private val minimumValuesColumnWidth = 260.dp
private val pinnedColumnWidth = 160.dp
private const val gridHeaderKey = "record-grid-header"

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
    var anchorKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    var leadKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    var pendingNavigation by remember(state.scanGeneration, uiState.resultsTab) { mutableStateOf<GridNavigation?>(null) }
    var headerHasFocus by remember(uiState.resultsTab) { mutableStateOf(false) }
    var deleteRow by remember(state.activeConnection, state.selectedModelId) { mutableStateOf<ScanRow?>(null) }
    var hardDelete by remember { mutableStateOf(false) }
    var showAddDialog by remember(state.activeConnection, state.selectedModelId) { mutableStateOf(false) }
    var editTarget by remember(state.activeConnection) { mutableStateOf<RecordEditTarget?>(null) }
    var showFilterDialog by remember(state.activeConnection, state.selectedModelId) { mutableStateOf(false) }
    var hoveredRowKey by remember { mutableStateOf<MarykKey<IsRootDataModel>?>(null) }
    val dataModel = state.currentDataModel()
    val scopeKey = state.activeConnection?.definition?.id
    val modelId = state.selectedModelId
    val indexColumns = remember(dataModel) { dataModel?.let(::browserIndexColumns).orEmpty() }
    val indexPaths = remember(indexColumns) { indexColumns.mapTo(hashSetOf()) { it.path } }
    val availableColumns = remember(dataModel, indexPaths) {
        dataModel?.let(::collectPinnableColumnPaths).orEmpty().filterNot(indexPaths::contains)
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
    var sortExpanded by remember { mutableStateOf(false) }
    val order = remember(state.scanConfig.orderFields) { normalizedSortTokens(state.scanConfig.orderFields) }
    val selectedSort = sortOptions.firstOrNull { it.orderTokens(false) == order || it.orderTokens(true) == order }
        ?: sortOptions.firstOrNull()
    val sortDescending = selectedSort?.orderTokens(true) == order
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
        var keyColumnWidth by remember { mutableStateOf(136.dp) }
        val clampedKeyWidth = keyColumnWidth.coerceIn(108.dp, maxKeyWidth)
        val indexWidth = indexColumns.fold(0.dp) { total, field ->
            total + (columnWidths[field.path] ?: indexColumnWidth)
        }
        val pinnedWidth = pinnedColumns.fold(0.dp) { total, field ->
            total + (columnWidths[field.path] ?: pinnedColumnWidth)
        }
        val separatorCount = 1 + indexColumns.size + pinnedColumns.size
        val occupiedWidth = clampedKeyWidth + indexWidth + pinnedWidth +
            tableColumnResizeWidth * separatorCount + 22.dp
        val valuesColumnWidth = (maxWidth - occupiedWidth).coerceAtLeast(minimumValuesColumnWidth)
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
            Column(modifier = Modifier.fillMaxWidth()) {
                val tabs = listOf(ResultsTab.DATA, ResultsTab.MODEL, ResultsTab.AGGREGATE)
                SecondaryScrollableTabRow(
                    selectedTabIndex = tabs.indexOf(uiState.resultsTab).coerceAtLeast(0),
                    modifier = Modifier.height(30.dp),
                    edgePadding = 0.dp,
                ) {
                    tabs.forEach { tab ->
                        Tab(
                            selected = uiState.resultsTab == tab,
                            onClick = { uiState.updateResultsTab(tab) },
                            modifier = Modifier.width(94.dp).height(29.dp),
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            text = {
                                Text(
                                    tab.label,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        )
                    }
                }
            }

            if (uiState.resultsTab == ResultsTab.DATA && sortOptions.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)),
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.timeTravelInputError == null && (rows.isNotEmpty() || !state.isScanning && state.scanError == null)) {
                            val countSuffix = if (rows.isNotEmpty() && state.hasMoreScanResults()) "+" else ""
                            Text(
                                "${rows.size}$countSuffix records",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DesktopCheckboxOption(
                            label = "Show deleted",
                            checked = state.scanConfig.includeDeleted,
                            onCheckedChange = state::updateIncludeDeleted,
                            textStyle = MaterialTheme.typography.labelSmall,
                        )
                        val hasFilter = state.scanConfig.filterText.isNotBlank()
                        OutlinedButton(
                            onClick = { showFilterDialog = true },
                            enabled = dataModel != null,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(
                                1.dp,
                                if (hasFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (hasFilter) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                            modifier = Modifier.height(28.dp).handPointer(),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Default.FilterAlt, contentDescription = "Filter records", modifier = Modifier.size(12.dp))
                                Text(
                                    "Filter",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.offset(y = (-1).dp),
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { showAddDialog = true },
                            enabled = dataModel != null && !state.timeTravelEnabled,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                            modifier = Modifier.height(28.dp).handPointer(),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Default.Add, contentDescription = "Add record", modifier = Modifier.size(12.dp))
                                Text(
                                    "Add",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.offset(y = (-1).dp),
                                )
                            }
                        }
                        if (availableColumns.isNotEmpty()) {
                            key(scopeKey, modelId) {
                                ColumnsMenu(availableColumns, pinnedPaths) { path ->
                                    uiState.togglePinned(scopeKey, modelId, path)
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("Sort by", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Box(modifier = Modifier.wrapContentSize(Alignment.TopStart)) {
                                OutlinedButton(
                                    onClick = { sortExpanded = true },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                                    shape = RoundedCornerShape(4.dp),
                                    modifier = Modifier.height(24.dp).handPointer(),
                                ) {
                                    Text(selectedSort?.label ?: "Key", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = "Open sort options", modifier = Modifier.size(14.dp))
                                }
                                DropdownMenu(
                                    expanded = sortExpanded,
                                    onDismissRequest = { sortExpanded = false },
                                    offset = DpOffset(0.dp, 4.dp),
                                ) {
                                    sortOptions.forEach { option ->
                                        DropdownMenuItem(
                                            text = { Text(option.label, style = MaterialTheme.typography.labelSmall) },
                                            onClick = {
                                                sortExpanded = false
                                                state.updateOrderFields(option.orderTokens(sortDescending).joinToString(", "))
                                            },
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = {
                                    selectedSort?.let { state.updateOrderFields(it.orderTokens(!sortDescending).joinToString(", ")) }
                                },
                                enabled = selectedSort != null,
                                modifier = Modifier.size(28.dp).handPointer(),
                            ) {
                                Icon(
                                    if (sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                                    contentDescription = if (sortDescending) "Sort ascending" else "Sort descending",
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (uiState.resultsTab == ResultsTab.DATA) {
                state.scanError?.let { error ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            error,
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(onClick = {
                            if (rows.isEmpty()) state.scanFromStart() else state.loadMoreScanResults()
                        }) { Text("Retry scan") }
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (uiState.resultsTab) {
                    ResultsTab.DATA -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || headerHasFocus) return@onPreviewKeyEvent false
                                val leadIndex = rows.indexOfFirst { it.key == leadKey }
                                val step = when (event.key) {
                                    Key.DirectionDown -> 1
                                    Key.DirectionUp -> -1
                                    Key.PageDown -> 10
                                    Key.PageUp -> -10
                                    Key.Enter, Key.Spacebar -> {
                                        pendingNavigation = null
                                        rows.getOrNull(leadIndex)?.let(state::openRecord)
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
                                if (rows.isEmpty()) return@onPreviewKeyEvent false
                                val request = GridNavigation(leadIndex + step, event.isCtrlPressed || event.isMetaPressed, event.isShiftPressed)
                                if (request.rowIndex > rows.lastIndex && hasMore && state.scanError == null) {
                                    pendingNavigation = request
                                } else {
                                    navigateTo(request, movingDown = step > 0)
                                }
                                true
                            },
                    ) {
                        stickyHeader(key = gridHeaderKey) {
                            Column(Modifier.onFocusChanged {
                                headerHasFocus = it.hasFocus
                                if (it.hasFocus) pendingNavigation = null
                            }.focusGroup()) {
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
                        }
                        itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                            val selected = uiState.selectedRowKeys[row.key] == true
                            val hovered = hoveredRowKey == row.key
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
                                            if (selected) drawRect(selectionAccent, size = Size(2.dp.toPx(), size.height))
                                        }
                                        .onPointerEvent(PointerEventType.Enter) {
                                            hoveredRowKey = row.key
                                        }
                                        .onPointerEvent(PointerEventType.Exit) {
                                            if (hoveredRowKey == row.key) {
                                                hoveredRowKey = null
                                            }
                                        }
                                        .semantics { this.selected = selected }
                                        .handPointer().clickable {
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
                                    Text(
                                        row.keyText,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.width(clampedKeyWidth),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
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
                                    Text(
                                        row.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.width(valuesColumnWidth),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    )
                    if (rows.isEmpty() && state.scanError == null && state.timeTravelInputError == null) {
                        val emptyMessage = when {
                            state.isScanning -> "Loading records…"
                            dataModel == null -> "This store has no models."
                            state.scanConfig.filterText.isNotBlank() -> "No records match the filter."
                            state.timeTravelEnabled -> "No records at the selected time."
                            else -> "This model has no records."
                        }
                        Text(
                            emptyMessage,
                            modifier = Modifier.align(Alignment.Center).padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
        HeaderCell("Values", Modifier.width(valuesWidth))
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
private fun ColumnsMenu(
    paths: List<String>,
    pinnedPaths: Set<String>,
    onToggle: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val menuFocus = remember { FocusRequester() }
    Box {
        OutlinedButton(
            onClick = {
                search = ""
                expanded = true
            },
            modifier = Modifier.height(28.dp).handPointer(),
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Text("Columns", style = MaterialTheme.typography.labelSmall)
            Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(14.dp))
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

private suspend fun keepGridRowVisible(
    listState: LazyListState,
    rowIndex: Int,
    movingDown: Boolean,
    estimatedItemSizePx: Int,
) {
    val layout = listState.layoutInfo
    // The pinned header occupies item zero even when the data has no active filter.
    val itemIndex = rowIndex + 1
    if (rowIndex < 0 || itemIndex >= layout.totalItemsCount) return
    val visible = layout.visibleItemsInfo
    val item = visible.firstOrNull { it.index == itemIndex }
    val padding = 12
    val topInset = (visible.firstOrNull { it.key == gridHeaderKey }?.size ?: 0) + padding
    val visibleTop = layout.viewportStartOffset + topInset
    val visibleBottom = layout.viewportEndOffset - padding
    if (item != null && item.offset >= visibleTop && item.offset + item.size <= visibleBottom) return

    val itemSize = item?.size ?: maxOf(estimatedItemSizePx, visible.filter { it.key != gridHeaderKey }.maxOfOrNull { it.size } ?: 0)
    val offset = if (movingDown) {
        (visibleBottom - layout.viewportStartOffset - itemSize).coerceAtLeast(topInset)
    } else {
        topInset
    }
    listState.scrollToItem(itemIndex, -offset)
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
