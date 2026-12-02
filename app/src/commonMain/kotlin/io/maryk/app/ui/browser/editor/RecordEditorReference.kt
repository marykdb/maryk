package io.maryk.app.ui.browser.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import io.maryk.app.data.ScanQueryParser
import io.maryk.app.data.browserSortOptions
import io.maryk.app.data.buildRequestContext
import io.maryk.app.data.buildSummary
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.state.ScanRow
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.ModalSurface
import io.maryk.app.ui.browser.InspectorData
import io.maryk.app.ui.browser.ReferenceLookup
import io.maryk.app.ui.browser.rememberReferenceLookup
import io.maryk.app.ui.browser.tooltipText
import io.maryk.app.ui.handPointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.query.requests.scan
import maryk.core.query.requests.ScanCursor
import maryk.datastore.shared.runCatchingNonFatal

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ReferenceEditor(
    label: String,
    path: String,
    definition: IsReferenceDefinition<*, *>,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    state: BrowserState,
    onValueChange: (Any?) -> Unit,
    onError: (String?) -> Unit,
) {
    val displayValue = value?.let { formatValue(definition, it) }.orEmpty()
    var text by remember(path, displayValue) { mutableStateOf(displayValue) }
    var showPicker by remember(path) { mutableStateOf(false) }
    var showInfoDialog by remember(path) { mutableStateOf(false) }
    val dataModel = definition.dataModel
    EditorTextRow(
        label = label,
        required = required,
        value = text,
        onValueChange = { next ->
            text = next
            if (next.isBlank()) {
                onValueChange(null)
                onError(if (required) "Required." else null)
                return@EditorTextRow
            }
            val parsed = parseValue(definition, next)
            if (parsed is ParseResult.Error) {
                onError(parsed.message)
            } else if (parsed is ParseResult.Value) {
                onValueChange(parsed.value)
                onError(validateValue(definition, parsed.value, required))
            }
        },
        enabled = enabled,
        indent = indent,
        placeholder = "Reference key",
        error = error,
        allowUnset = !required && enabled,
        onUnset = {
            text = ""
            onValueChange(null)
            onError(null)
        },
        trailingContent = {
            InlineActionIcon(
                onClick = { showPicker = true },
                enabled = enabled,
                icon = Icons.Default.Search,
                contentDescription = "Pick reference",
                tooltip = { EditorTooltipCard("Search reference") },
            )
            InlineActionIcon(
                onClick = { showInfoDialog = true },
                enabled = true,
                icon = Icons.Default.Info,
                contentDescription = "Reference info",
                tooltip = {
                    val lookup = rememberReferenceLookup(state, dataModel, text)
                    EditorTooltipCard(lookup.tooltipText())
                },
            )
        },
    )

    if (showPicker) {
        ReferencePickerDialog(
            state = state,
            dataModel = dataModel,
            onDismiss = { showPicker = false },
            onPick = { keyText ->
                text = keyText
                val parsed = parseValue(definition, keyText)
                if (parsed is ParseResult.Value) {
                    onValueChange(parsed.value)
                    onError(validateValue(definition, parsed.value, required))
                } else if (parsed is ParseResult.Error) {
                    onError(parsed.message)
                }
                showPicker = false
            },
        )
    }

    if (showInfoDialog) {
        ReferenceInfoDialog(
            state = state,
            lookup = rememberReferenceLookup(state, dataModel, text),
            onDismiss = { showInfoDialog = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InlineActionIcon(
    onClick: () -> Unit,
    enabled: Boolean,
    icon: ImageVector,
    contentDescription: String,
    tooltip: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .handPointer(enabled)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        TooltipArea(
            tooltip = tooltip,
            delayMillis = 500,
            tooltipPlacement = TooltipPlacement.CursorPoint(
                alignment = Alignment.BottomEnd,
                offset = DpOffset(12.dp, 8.dp),
            ),
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                Icon(
                    icon,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(14.dp),
                    tint = if (enabled) color else color.copy(alpha = 0.38f),
                )
            }
        }
    }
}

@Composable
private fun EditorTooltipCard(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(6.dp),
        shadowElevation = 4.dp,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp).widthIn(max = 320.dp),
        )
    }
}

@Composable
private fun ReferenceInfoDialog(
    state: BrowserState,
    lookup: ReferenceLookup,
    onDismiss: () -> Unit,
) {
    val uiState = remember { BrowserUiState() }
    ModalSurface(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Reference data", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp).handPointer()) {
                    Icon(Icons.Default.Close, contentDescription = "Close reference info", modifier = Modifier.size(14.dp))
                }
            }
            val details = lookup.details
            if (details != null) {
                Box(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 480.dp)) {
                    InspectorData(state, uiState, details, showEdit = false)
                }
            } else {
                Text(
                    lookup.tooltipText(),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (lookup.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ReferencePickerDialog(
    state: BrowserState,
    dataModel: IsRootDataModel,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val rows = remember { mutableStateListOf<ScanRow>() }
    val listState = rememberLazyListState()
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var waitingForScroll by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    val sortOptions = remember(dataModel) { browserSortOptions(dataModel) }
    var selectedSort by remember(dataModel) { mutableStateOf(sortOptions.firstOrNull()) }
    var sortDescending by remember(dataModel) { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    val requestContext = remember(dataModel) { buildRequestContext(dataModel) }
    val sortStringRefs = remember(selectedSort, dataModel) {
        val option = selectedSort ?: return@remember emptyList()
        option.fieldPaths.mapNotNull { path ->
            val reference = runCatchingNonFatal {
                dataModel.getPropertyReferenceByName(path, requestContext)
            }.getOrNull() ?: return@mapNotNull null
            if (reference.propertyDefinition is StringDefinition) reference else null
        }
    }

    LaunchedEffect(
        dataModel,
        state.activeConnection,
        selectedSort,
        sortDescending,
        state.timeTravelEnabled,
        state.timeTravelVersion,
        state.timeTravelInputError,
        retry,
    ) {
        rows.clear()
        loadError = null
        waitingForScroll = false
        state.timeTravelInputError?.let { error ->
            loading = false
            loadError = error
            return@LaunchedEffect
        }
        val connection = state.activeConnection ?: run {
            loading = false
            loadError = "No connection."
            return@LaunchedEffect
        }
        loading = true
        val toVersion = state.currentTimeTravelVersion()
        val summaryContext = buildRequestContext(dataModel)
        runCatchingNonFatal {
            val tokens = selectedSort?.orderTokens(sortDescending).orEmpty()
            val order = ScanQueryParser.parseOrder(dataModel, tokens)
            loadReferencePickerPages<ScanCursor, ScanRow>(onPage = { rows.addAll(it) }) { cursor ->
                if (cursor != null) {
                    loading = false
                    waitingForScroll = true
                    snapshotFlow {
                        val layout = listState.layoutInfo
                        val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                        search.isNotBlank() || rows.isEmpty() ||
                            layout.totalItemsCount == rows.size && lastVisible >= rows.size - 8
                    }.first { it }
                    waitingForScroll = false
                    loading = true
                }
                withContext(Dispatchers.IO) {
                    val response = connection.dataStore.execute(
                        dataModel.scan(
                            cursor = cursor,
                            limit = REFERENCE_PICKER_PAGE_SIZE,
                            filterSoftDeleted = true,
                            order = order,
                            allowTableScan = true,
                            toVersion = toVersion,
                        ),
                    )
                    ReferencePickerPage(
                        values = response.values.map { entry ->
                            ScanRow(
                                key = entry.key,
                                keyText = entry.key.toString(),
                                values = entry.values,
                                isDeleted = entry.isDeleted,
                                lastVersion = entry.lastVersion,
                                summary = buildSummary(
                                    dataModel = dataModel,
                                    values = entry.values,
                                    displayFields = emptyList(),
                                    requestContext = summaryContext,
                                    maxChars = 160,
                                ),
                            )
                        },
                        nextCursor = response.nextCursor,
                    )
                }
            }
        }.onFailure { error ->
            loadError = "Load failed: ${error.message ?: error::class.simpleName ?: "Unknown error"}"
        }
        loading = false
    }

    val query = search.trim()
    val loadedRows = rows.toList()
    val filtered = remember(query, loadedRows, sortStringRefs) {
        if (query.isBlank()) loadedRows else loadedRows.filter { row ->
            row.keyText.contains(query, true) ||
                row.summary.contains(query, true) ||
                sortStringRefs.any { ref -> resolvePropertyValue(ref, row.values)?.toString()?.contains(query, true) == true }
        }
    }

    ModalSurface(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Pick reference", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp).handPointer()) {
                    Icon(Icons.Default.Close, contentDescription = "Close reference picker")
                }
            }
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            EditorTextField(
                value = search,
                onValueChange = { search = it },
                enabled = true,
                placeholder = "Search key, summary, or sort field",
                isError = false,
                focusRequester = focus,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Sort by", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(modifier = Modifier.weight(1f, fill = false)) {
                    OutlinedButton(onClick = { sortExpanded = true }, modifier = Modifier.height(32.dp)) {
                        Text(
                            selectedSort?.label ?: "Key",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Open reference sort options")
                    }
                    DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                        sortOptions.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label, style = MaterialTheme.typography.bodySmall) },
                                onClick = {
                                    selectedSort = option
                                    sortExpanded = false
                                },
                            )
                        }
                    }
                }
                IconButton(
                    onClick = { sortDescending = !sortDescending },
                    modifier = Modifier.size(28.dp).handPointer(),
                    enabled = selectedSort != null,
                ) {
                    Icon(
                        if (sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                        contentDescription = if (sortDescending) "Sort references ascending" else "Sort references descending",
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            if (filtered.isNotEmpty()) {
                LaunchedEffect(query, selectedSort, sortDescending) { listState.scrollToItem(0) }
                Box(modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 360.dp)) {
                    LazyColumn(state = listState) {
                        items(filtered) { row ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .handPointer().clickable { onPick(row.keyText) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    row.keyText,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (row.summary.isNotBlank()) {
                                    Text(
                                        row.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Box(Modifier.matchParentSize()) {
                        VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }
            val status = when {
                loadError != null -> loadError
                loading && query.isNotBlank() -> "Searching more records…"
                loading && rows.isNotEmpty() -> "Loading more records…"
                loading -> "Loading records…"
                waitingForScroll && query.isBlank() -> "Scroll to load more records."
                filtered.isEmpty() -> "No matching records."
                else -> null
            }
            status?.let { message ->
                Text(
                    message,
                    color = if (loadError == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (loadError != null && state.timeTravelInputError == null) {
                    ModalSecondaryButton(label = "Retry", onClick = { retry++ })
                }
                ModalSecondaryButton(label = "Close", onClick = onDismiss)
            }
        }
    }
}

private const val REFERENCE_PICKER_PAGE_SIZE = 250u

internal data class ReferencePickerPage<Cursor, Value>(
    val values: List<Value>,
    val nextCursor: Cursor?,
)

internal suspend fun <Cursor, Value> loadReferencePickerPages(
    onPage: (List<Value>) -> Unit,
    loadPage: suspend (Cursor?) -> ReferencePickerPage<Cursor, Value>,
) {
    var cursor: Cursor? = null
    do {
        val page = loadPage(cursor)
        check(page.nextCursor == null || page.nextCursor != cursor) { "Reference scan cursor did not advance." }
        onPage(page.values)
        cursor = page.nextCursor
    } while (cursor != null)
}
