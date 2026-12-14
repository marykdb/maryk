@file:OptIn(ExperimentalMaterial3Api::class)

package io.maryk.app.ui.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import io.maryk.app.data.QuerySearchField
import io.maryk.app.data.browserIndexColumns
import io.maryk.app.data.formatHlcTimestamp
import io.maryk.app.data.quoteRecordText
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import io.maryk.app.state.RecordDetails
import io.maryk.app.state.RecordEditTarget
import io.maryk.app.state.ResultsTab
import io.maryk.app.ui.CopyButton
import io.maryk.app.ui.DesktopScrollColumn
import io.maryk.app.ui.DesktopTooltip
import io.maryk.app.ui.TooltipCard
import io.maryk.app.ui.browser.editor.RecordEditorDialog
import io.maryk.app.ui.browser.editor.RecordEditorMode
import io.maryk.app.ui.catalog.ModelDetailsPanel
import io.maryk.app.ui.catalog.ModelRawPanel
import io.maryk.app.ui.handPointer
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.ValueDataObjectWithValues
import maryk.core.values.AbstractValues
import maryk.datastore.shared.runCatchingNonFatal

@Composable
fun InspectorDrawer(
    state: BrowserState,
    uiState: BrowserUiState,
    modifier: Modifier = Modifier,
) {
    val details = state.recordDetails
    val readNotice = state.recordReadNotice
    var tab by remember { mutableStateOf(InspectorTab.DATA) }
    val inModelMode = uiState.resultsTab == ResultsTab.MODEL
    val tabs = remember(inModelMode) {
        if (inModelMode) listOf(InspectorTab.DATA, InspectorTab.RAW) else InspectorTab.entries.toList()
    }
    LaunchedEffect(inModelMode) {
        if (tab !in tabs) {
            tab = InspectorTab.DATA
        }
    }
    DisposableEffect(state, tab, inModelMode) {
        val showHistory = tab == InspectorTab.HISTORY && !inModelMode
        state.setRecordHistoryVisible(showHistory)
        onDispose { if (showHistory) state.setRecordHistoryVisible(false) }
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (inModelMode) {
                ModelDetailsHeader(state)
            } else {
                if (details == null) {
                    when {
                        state.timeTravelInputError != null && state.timeTravelRevision != null ->
                            EmptyStateCard("Viewing a revision", state.timeTravelInputError.orEmpty())
                        state.timeTravelInputError != null && state.timeTravelOffsets.isNotEmpty() ->
                            EmptyStateCard("Select a time travel offset", "Choose which occurrence to inspect.")
                        state.timeTravelInputError != null ->
                            EmptyStateCard("Invalid time travel date or time", "Correct the date and time to inspect records.")
                        state.isLoadingRecord ->
                            EmptyStateCard("Loading record…", "Fetching the selected record.")
                        readNotice != null ->
                            EmptyStateCard(
                                title = if (readNotice.retryable) "Could not load record" else "Record unavailable",
                                message = readNotice.message,
                                onRetry = if (readNotice.retryable) state::refreshRecord else null,
                            )
                        else ->
                            EmptyStateCard("No record selected", "Select a row to inspect details.")
                    }
                    return
                }
                InspectorHeader(state, details)
                val inGrid = details.model === state.currentDataModel() &&
                    remember(state.scanResults, details.key) { state.scanResults.any { it.key == details.key } }
                if (!inGrid && uiState.resultsTab == ResultsTab.DATA && readNotice == null && !state.isScanning) {
                    Text(
                        "This record is outside the loaded results.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (readNotice?.retryable == true) {
                    EmptyStateCard("Could not refresh record", readNotice.message, state::refreshRecord)
                }
            }
            SecondaryTabRow(selectedTabIndex = tabs.indexOf(tab).coerceAtLeast(0)) {
                tabs.forEach { item ->
                    Tab(
                        selected = tab == item,
                        onClick = { tab = item },
                        modifier = Modifier.height(34.dp),
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Box(Modifier.fillMaxWidth().fillMaxHeight(), contentAlignment = Alignment.Center) {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 2.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            when (tab) {
                InspectorTab.DATA -> {
                    if (inModelMode) {
                        ModelDetailsPanel(state, modifier = Modifier.fillMaxHeight())
                    } else if (details != null) {
                        InspectorData(
                            state,
                            uiState,
                            details,
                            showEdit = !state.timeTravelEnabled && !details.isDeleted && !state.isLoadingRecord && readNotice == null,
                        )
                    }
                }
                InspectorTab.RAW -> {
                    if (inModelMode) {
                        ModelRawPanel(state, modifier = Modifier.fillMaxHeight())
                    } else if (details != null) {
                        InspectorRaw(details)
                    }
                }
                InspectorTab.HISTORY -> {
                    if (!inModelMode) {
                        when {
                            state.isLoadingHistory -> Text(
                                "Loading history…", modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            state.historyLoadError != null -> Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(state.historyLoadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                                OutlinedButton(onClick = state::requestRecordHistory) { Text("Retry history") }
                            }
                            else -> HistoryTimeline(
                                versions = state.historyChanges,
                                onViewRevision = if (state.canViewRevision) { version ->
                                    state.viewRevision(version)
                                    tab = InspectorTab.DATA
                                } else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelDetailsHeader(
    state: BrowserState,
) {
    val dataModel = state.currentDataModel()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.63f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                dataModel?.Meta?.name ?: "No model",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun InspectorHeader(state: BrowserState, details: RecordDetails) {
    var showActions by remember(details.key) { mutableStateOf(false) }
    val recordReady = !state.isLoadingRecord && state.recordReadNotice == null
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.63f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                "${details.model.Meta.name} key",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    SelectableTextBlock(Modifier.fillMaxWidth().semantics {
                        contentDescription = "${details.model.Meta.name} key ${details.keyText}"
                    }) {
                        Text(
                            details.keyText,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                CopyButton("Copy record key", details.keyText)
                Box {
                    IconButton(onClick = { showActions = true }, modifier = Modifier.size(26.dp).handPointer()) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Record actions", modifier = Modifier.size(16.dp))
                    }
                    DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                        DropdownMenuItem(
                            text = { Text("Export record…") },
                            enabled = recordReady,
                            onClick = {
                                showActions = false
                                state.requestExportRecordDialog(details)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete record…") },
                            enabled = recordReady && !state.timeTravelEnabled && !state.isDeleting,
                            onClick = {
                                showActions = false
                                state.requestRecordDeletion(details)
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TimestampRow("Created", details.firstVersion)
                TimestampRow("Updated", details.lastVersion)
                if (details.isDeleted) {
                    InfoChip("Deleted", tone = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun TimestampRow(label: String, version: ULong) {
    val timestamp = formatHlcTimestamp(version)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 215.dp
        val title: @Composable () -> Unit = {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val value: @Composable (Modifier) -> Unit = { modifier ->
            SelectableTextBlock(modifier.semantics { contentDescription = "$label $timestamp" }) {
                Text(
                    timestamp,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    textAlign = if (compact) TextAlign.Start else TextAlign.End,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (compact) {
            Column {
                title()
                value(Modifier)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                title()
                value(Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun InspectorData(
    state: BrowserState,
    uiState: BrowserUiState,
    details: RecordDetails,
    showEdit: Boolean = true,
) {
    val fieldSearch = rememberTextFieldState()
    var showSearch by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<RecordEditTarget?>(null) }
    val searchFocusRequester = remember { FocusRequester() }
    val searchButton = remember { FocusRequester() }
    val values = details.values
    val indexPaths = remember(details.model) { browserIndexColumns(details.model).mapTo(hashSetOf()) { it.path } }
    val modelId = state.resolveModelByName(details.model.Meta.name)?.first
    val savedPins = uiState.pinnedPaths(state.activeConnection?.definition?.id, modelId)
    val pinnedPaths = remember(savedPins, indexPaths) { savedPins - indexPaths }
    val nodes = remember(values) {
        buildFieldNodes(values)
    }
    val expandedFields = remember(details.model, details.key) { mutableStateMapOf<String, Boolean>() }
    val query = fieldSearch.text.toString().trim()
    val filtered = remember(nodes, query) {
        if (query.isBlank()) {
            nodes
        } else {
            filterFieldNodes(nodes, query)
        }
    }
    BoxWithConstraints(Modifier.fillMaxHeight()) {
        val compact = maxWidth < 220.dp
        DesktopScrollColumn(
            scrollDescription = "Scroll record fields",
            modifier = Modifier.fillMaxHeight(),
            contentModifier = Modifier.padding(12.dp),
            scrollbarGutter = 0.dp,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (filtered.size == 1) "1 field" else "${filtered.size} fields",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showEdit) {
                    OutlinedButton(
                        onClick = {
                            state.activeConnection?.let { editTarget = RecordEditTarget(it, details) }
                        },
                        modifier = Modifier.height(30.dp).handPointer(),
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("Edit", style = MaterialTheme.typography.labelMedium)
                    }
                }
                IconButton(
                    onClick = {
                        showSearch = !showSearch
                        if (!showSearch) {
                            fieldSearch.clearText()
                        }
                    },
                    modifier = Modifier.size(28.dp).focusRequester(searchButton).handPointer(),
                ) {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = "Search data fields",
                        tint = if (showSearch) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (showSearch) {
                LaunchedEffect(Unit) {
                    searchFocusRequester.requestFocus()
                }
                QuerySearchField(
                    state = fieldSearch,
                    placeholder = "Search fields",
                    modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
                    onDismiss = {
                        showSearch = false
                        searchButton.requestFocus()
                    },
                )
            }
            if (filtered.isEmpty()) {
                Text("No matching fields.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                filtered.forEach { node ->
                    key(node.path) { FieldNodeView(state, pinnedPaths, node, compact, query, expandedFields) }
                }
            }
        }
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
}

@Composable
private fun InspectorRaw(details: RecordDetails) {
    val search = rememberTextFieldState()
    var showSearch by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    val searchButton = remember { FocusRequester() }
    val query = search.text.trim().toString()
    val lines = remember(details.yaml) { details.yaml.removeSuffix("\n").lines() }
    val filteredLines = remember(query, lines) {
        if (query.isBlank()) {
            lines
        } else {
            lines.filter { it.contains(query, ignoreCase = true) }
        }
    }
    val highlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
    val baseStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val highlightedLines = remember(filteredLines, query, highlightColor) {
        if (query.isBlank()) {
            emptyList()
        } else {
            filteredLines.map { line ->
                buildHighlightedLine(line, query, highlightColor)
            }
        }
    }
    DesktopScrollColumn(
        scrollDescription = "Scroll raw record",
        modifier = Modifier.fillMaxHeight(),
        contentModifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        scrollbarGutter = 0.dp,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("YAML", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            CopyButton("Copy complete YAML", details.yaml)
            IconButton(
                onClick = {
                    showSearch = !showSearch
                    if (!showSearch) {
                        search.clearText()
                    }
                },
                modifier = Modifier.size(28.dp).focusRequester(searchButton).handPointer(),
            ) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = "Search raw data",
                    tint = if (showSearch) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (showSearch) {
            LaunchedEffect(Unit) {
                searchFocusRequester.requestFocus()
            }
            QuerySearchField(
                state = search,
                placeholder = "Search data",
                modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
                onDismiss = {
                    showSearch = false
                    searchButton.requestFocus()
                },
            )
        }
        if (query.isNotBlank()) {
            Text(
                if (filteredLines.isEmpty()) "No matching lines." else "${filteredLines.size} of ${lines.size} lines",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (filteredLines.isEmpty()) return@DesktopScrollColumn
        SelectableTextBlock {
            if (query.isBlank()) {
                Text(text = details.yaml, style = baseStyle)
            } else {
                Column(modifier = Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    highlightedLines.forEach { line ->
                        Surface(
                            color = highlightColor.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(4.dp),
                        ) {
                            Text(
                                text = line,
                                style = baseStyle,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun buildHighlightedLine(
    line: String,
    query: String,
    highlightColor: Color,
): AnnotatedString {
    if (query.isBlank()) return AnnotatedString(line)
    return buildAnnotatedString {
        val lowerLine = line.lowercase()
        val lowerQuery = query.lowercase()
        var startIndex = 0
        while (true) {
            val index = lowerLine.indexOf(lowerQuery, startIndex)
            if (index == -1) {
                append(line.substring(startIndex))
                break
            }
            if (index > startIndex) {
                append(line.substring(startIndex, index))
            }
            withStyle(SpanStyle(background = highlightColor, fontWeight = FontWeight.SemiBold)) {
                append(line.substring(index, index + query.length))
            }
            startIndex = index + query.length
        }
    }
}

@Composable
private fun DataField(
    field: FieldNode,
    indent: Dp,
    state: BrowserState,
    pinned: Boolean,
    compact: Boolean,
) {
    val label: @Composable (Modifier) -> Unit = { modifier ->
        Text(
            field.label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
    }
    val value: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.weight(1f, fill = false)) {
                if (field.reference != null) {
                    ReferenceValue(state, field.reference)
                } else {
                    Text(field.value.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold))
                }
            }
            if (pinned) {
                Icon(
                    Icons.Filled.PushPin,
                    contentDescription = "Pinned",
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.85f),
                )
            }
        }
    }
    val content: @Composable (Modifier) -> Unit = { modifier ->
        val fieldModifier = modifier.fillMaxWidth().padding(start = indent)
        if (compact) {
            Column(fieldModifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                label(Modifier)
                value(Modifier.fillMaxWidth())
            }
        } else {
            Row(fieldModifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                label(Modifier.weight(0.38f))
                value(Modifier.weight(0.62f))
            }
        }
    }
    if (field.reference == null) {
        DesktopTooltip(field.type.ifBlank { "Unknown" }) {
            SelectableTextBlock { content(Modifier) }
        }
    } else {
        content(Modifier)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReferenceValue(
    state: BrowserState,
    reference: ReferenceMeta,
) {
    TooltipArea(
        tooltip = {
            val model = state.resolveModelByName(reference.modelName)?.second
            val lookup = rememberReferenceLookup(state, model, reference.keyText)
            TooltipCard(lookup.tooltipText(), monospace = true)
        },
        delayMillis = 600,
        tooltipPlacement = TooltipPlacement.CursorPoint(
            alignment = Alignment.BottomEnd,
            offset = DpOffset(12.dp, 8.dp),
        ),
    ) {
        SelectableTextBlock {
            Text(
                reference.keyText,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.tertiary,
                    textDecoration = TextDecoration.Underline,
                ),
                modifier = Modifier.handPointer().clickable {
                    state.openReference(reference.modelName, reference.key)
                },
            )
        }
    }
}

@Composable
private fun InfoChip(label: String, tone: Color = MaterialTheme.colorScheme.primary) {
    Surface(color = tone.copy(alpha = 0.15f), shape = RoundedCornerShape(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = tone, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

enum class InspectorTab(val label: String) {
    DATA("Data"),
    RAW("Raw"),
    HISTORY("History"),
}

private data class FieldNode(
    val path: String,
    val label: String,
    val value: String,
    val type: String,
    val children: List<FieldNode> = emptyList(),
    val count: Int? = null,
    val defaultExpanded: Boolean = true,
    val reference: ReferenceMeta? = null,
    val revealForSearch: Boolean = false,
)

private data class ReferenceMeta(
    val modelName: String,
    val key: Key<IsRootDataModel>,
    val keyText: String,
)

@Composable
private fun EmptyStateCard(title: String, message: String, onRetry: (() -> Unit)? = null) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onRetry != null) {
            OutlinedButton(onClick = onRetry) { Text("Retry record") }
        }
    }
}

private fun buildFieldNodes(values: AbstractValues<*, *>, prefix: String = ""): List<FieldNode> {
    val dataModel = values.dataModel
    val nodes = mutableListOf<FieldNode>()
    for (item in values) {
        val wrapper = dataModel[item.index] as? IsDefinitionWrapper<*, *, *, *>
        val label = wrapper?.name ?: item.index.toString()
        val path = if (prefix.isBlank()) label else "$prefix.$label"
        val type = wrapper?.definition?.let { definitionTypeHint(it) }.orEmpty()
        val reference = buildReferenceMeta(wrapper, item.value)
        when (val value = item.value) {
            is AbstractValues<*, *> -> {
                FieldNode(
                    path = path,
                    label = label,
                    value = "",
                    type = type,
                    children = buildFieldNodes(value, path),
                    defaultExpanded = true,
                )
            }
            is ValueDataObjectWithValues -> {
                FieldNode(
                    path = path,
                    label = label,
                    value = "",
                    type = type.ifBlank { "ValueObject" },
                    children = buildFieldNodes(value.values, path),
                    defaultExpanded = true,
                )
            }
            is TypedValue<*, *> -> {
                buildNodeForTypedValue(
                    label = label,
                    path = path,
                    typedValue = value,
                    fallbackType = type,
                )
            }
            is Map<*, *> -> {
                FieldNode(
                    path = path,
                    label = label,
                    value = "",
                    type = type.ifBlank { "Map" },
                    children = value.entries.map { entry ->
                        buildNodeForValue(
                            label = formatFieldValue(entry.key),
                            value = entry.value,
                            fallbackType = "Entry",
                            path = "$path.${formatFieldValue(entry.key)}",
                        )
                    },
                    count = value.size,
                    defaultExpanded = false,
                )
            }
            is Collection<*> -> {
                FieldNode(
                    path = path,
                    label = label,
                    value = "",
                    type = type.ifBlank { "List" },
                    children = value.mapIndexed { index, itemValue ->
                        buildNodeForValue(
                            label = "Item ${index + 1}",
                            value = itemValue,
                            fallbackType = "Item",
                            path = "$path[$index]",
                        )
                    },
                    count = value.size,
                    defaultExpanded = false,
                )
            }
            else -> {
                FieldNode(
                    path = path,
                    label = label,
                    value = formatFieldValue(value),
                    type = type,
                    reference = reference,
                )
            }
        }.also(nodes::add)
    }
    return nodes
}

private fun buildNodeForValue(
    label: String,
    value: Any?,
    fallbackType: String,
    path: String,
): FieldNode = when (value) {
    is AbstractValues<*, *> -> FieldNode(
        path = path,
        label = label,
        value = "",
        type = fallbackType,
        children = buildFieldNodes(value, path),
        defaultExpanded = true,
    )
    is ValueDataObjectWithValues -> FieldNode(
        path = path,
        label = label,
        value = "",
        type = fallbackType,
        children = buildFieldNodes(value.values, path),
        defaultExpanded = true,
    )
    is TypedValue<*, *> -> buildNodeForTypedValue(label, path, value, fallbackType)
    is Map<*, *> -> FieldNode(
        path = path,
        label = label,
        value = "",
        type = fallbackType,
        children = value.entries.map { entry ->
            buildNodeForValue(
                label = formatFieldValue(entry.key),
                value = entry.value,
                fallbackType = "Entry",
                path = "$path.${formatFieldValue(entry.key)}",
            )
        },
        count = value.size,
        defaultExpanded = false,
    )
    is Collection<*> -> FieldNode(
        path = path,
        label = label,
        value = "",
        type = fallbackType,
        children = value.mapIndexed { index, itemValue ->
            buildNodeForValue(
                label = "Item ${index + 1}",
                value = itemValue,
                fallbackType = "Item",
                path = "$path[$index]",
            )
        },
        count = value.size,
        defaultExpanded = false,
    )
    else -> FieldNode(
        path = path,
        label = label,
        value = formatFieldValue(value),
        type = fallbackType,
    )
}

private fun filterFieldNodes(nodes: List<FieldNode>, query: String): List<FieldNode> {
    return nodes.mapNotNull { node ->
        val childMatches = filterFieldNodes(node.children, query)
        val matchesSelf = node.label.contains(query, ignoreCase = true) || node.value.contains(query, ignoreCase = true)
        when {
            childMatches.isNotEmpty() -> node.copy(
                children = childMatches,
                count = node.count?.let { childMatches.size },
                revealForSearch = true,
            )
            matchesSelf -> node
            else -> null
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FieldNodeView(
    state: BrowserState,
    pinnedPaths: Set<String>,
    node: FieldNode,
    compact: Boolean,
    query: String,
    expandedFields: MutableMap<String, Boolean>,
    indent: Int = 0,
) {
    val indentation = (if (compact) (indent * 8).coerceAtMost(24) else indent * 12).dp
    if (node.children.isEmpty()) {
        DataField(
            node,
            indentation,
            state,
            pinned = node.path in pinnedPaths,
            compact = compact,
        )
        return
    }
    val expanded = expandedFields[node.path] ?: node.defaultExpanded
    var searchExpanded by remember(node.path, query) { mutableStateOf(true) }
    val visible = if (node.revealForSearch) searchExpanded else expanded
    val headerLabel = if (node.count != null) "${node.label} (${node.count})" else node.label
    DesktopTooltip(node.type.ifBlank { "Embedded" }) {
        Surface(
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = indentation, top = 2.dp)
                .offset(x = (-6).dp)
                .handPointer().clickable {
                    if (node.revealForSearch) searchExpanded = !searchExpanded else expandedFields[node.path] = !expanded
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    headerLabel,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    if (visible) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (visible) "Collapse" else "Expand",
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
    if (visible) {
        node.children.forEach { child ->
            key(child.path) { FieldNodeView(state, pinnedPaths, child, compact, query, expandedFields, indent + 1) }
        }
    }
}

private fun buildReferenceMeta(
    wrapper: IsDefinitionWrapper<*, *, *, *>?,
    value: Any?,
): ReferenceMeta? {
    val dataModel = when (val definition = wrapper?.definition) {
        is IsReferenceDefinition<*, *> -> definition.dataModel
        else -> null
    } ?: return null
    val resolvedKey = when (value) {
        is Key<*> -> value
        null -> null
        else -> runCatchingNonFatal { dataModel.key(value.toString()) }.getOrNull()
    } ?: return null
    @Suppress("UNCHECKED_CAST")
    val castKey = resolvedKey as Key<IsRootDataModel>
    val modelName = dataModel.Meta.name
    return ReferenceMeta(modelName = modelName, key = castKey, keyText = resolvedKey.toString())
}

private fun formatFieldValue(value: Any?): String = when (value) {
    null -> "—"
    is String -> if (value.isBlank() || value != value.trim()) quoteRecordText(value) else value
    is Collection<*> -> value.joinToString(prefix = "[", postfix = "]") { formatFieldValue(it) }
    is Map<*, *> -> value.entries.joinToString(prefix = "{", postfix = "}") { "${formatFieldValue(it.key)}: ${formatFieldValue(it.value)}" }
    is AbstractValues<*, *> -> value.toString()
    is TypedValue<*, *> -> "${value.type.name}: ${formatFieldValue(value.value)}"
    else -> value.toString()
}

private fun definitionTypeHint(definition: IsPropertyDefinition<*>): String {
    return when (definition) {
        is NumberDefinition<*> -> "Number (${definition.type.type.name})"
        else -> definition::class.simpleName.orEmpty()
    }
}

private fun buildNodeForTypedValue(
    label: String,
    path: String,
    typedValue: TypedValue<*, *>,
    fallbackType: String,
): FieldNode {
    val typeLabel = typedValue.type.name
    val inner = typedValue.value
    return when (inner) {
        is AbstractValues<*, *> -> FieldNode(
            path = path,
            label = "$label ($typeLabel)",
            value = "",
            type = fallbackType,
            children = buildFieldNodes(inner, path),
            defaultExpanded = true,
        )
        is ValueDataObjectWithValues -> FieldNode(
            path = path,
            label = "$label ($typeLabel)",
            value = "",
            type = fallbackType,
            children = buildFieldNodes(inner.values, path),
            defaultExpanded = true,
        )
        is Map<*, *> -> FieldNode(
            path = path,
            label = "$label ($typeLabel)",
            value = "",
            type = fallbackType,
            children = inner.entries.map { entry ->
                buildNodeForValue(
                    label = formatFieldValue(entry.key),
                    value = entry.value,
                    fallbackType = "Entry",
                    path = "$path.${formatFieldValue(entry.key)}",
                )
            },
            count = inner.size,
            defaultExpanded = false,
        )
        is Collection<*> -> FieldNode(
            path = path,
            label = "$label ($typeLabel)",
            value = "",
            type = fallbackType,
            children = inner.mapIndexed { index, itemValue ->
                buildNodeForValue(
                    label = "Item ${index + 1}",
                    value = itemValue,
                    fallbackType = "Item",
                    path = "$path[$index]",
                )
            },
            count = inner.size,
            defaultExpanded = false,
        )
        else -> FieldNode(
            path = path,
            label = "$label ($typeLabel)",
            value = formatFieldValue(inner),
            type = fallbackType,
        )
    }
}
