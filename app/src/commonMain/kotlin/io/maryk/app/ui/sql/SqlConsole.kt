package io.maryk.app.ui.sql

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.maryk.app.state.BrowserState
import io.maryk.app.state.SqlConsoleState
import io.maryk.app.state.SqlParameterInput
import io.maryk.app.state.SqlParameterKind
import io.maryk.app.state.sqlCellText
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.DesktopSelectButton
import io.maryk.app.ui.DesktopTextField
import io.maryk.app.ui.TableColumnResizeHandle
import io.maryk.app.ui.copyToClipboard
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.tableColumnResizeWidth
import io.maryk.app.ui.tableHeaderBand
import maryk.sql.SqlRow
import maryk.sql.SqlType

private val sqlToolbarButtonHeight = 32.dp
private val sqlToolbarButtonPadding = PaddingValues(horizontal = 10.dp)
private val sqlColumnHeaderHeight = 42.dp
private val parameterNumberWidth = 68.dp
private val parameterTypeWidth = 106.dp
private const val sqlEditorCharacterLimit = 65_536

@Composable
fun SqlConsoleDialog(browser: BrowserState, onDismiss: () -> Unit) {
    val size = LocalWindowInfo.current.containerDpSize
    val margin = if (size.width < 390.dp) 24.dp else 48.dp
    val width = (size.width - margin).coerceIn(0.dp, 1180.dp)
    val height = (size.height - 64.dp).coerceIn(480.dp, 860.dp)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false, dismissOnBackPress = false,
    )) {
        SqlConsoleModalContent(browser, onDismiss, Modifier.width(width).height(height))
    }
}

@Composable
internal fun SqlConsoleModalContent(browser: BrowserState, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 12.dp,
    ) {
        Column(Modifier.onKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || event.key != Key.Escape || browser.sqlConsole.running) {
                return@onKeyEvent false
            }
            onDismiss()
            true
        }) {
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SQL · ${browser.activeConnection?.definition?.name ?: "Store"}", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Close SQL") }
            }
            HorizontalDivider()
            SqlConsole(browser, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
fun SqlConsole(browser: BrowserState, modifier: Modifier = Modifier) {
    val state = browser.sqlConsole
    val editor = state.editor
    val text = editor.text
    val selection = editor.selection
    val tokens = remember(text) { sqlEditorTokens(text) }
    val parameterCount = tokens.count { it.style == SqlTokenStyle.PARAMETER }
    var showParameters by remember(text) { mutableStateOf(false) }
    var explicitCompletion by remember(text, selection) { mutableStateOf(false) }
    var dismissedCompletion by remember { mutableStateOf<Pair<String, TextRange>?>(null) }
    var selectedCompletion by remember(text, selection) { mutableStateOf(0) }
    val completionLocation = text to selection
    val suggestions = remember(text, selection, state.catalog, state.running, explicitCompletion, dismissedCompletion) {
        if (state.running || dismissedCompletion == completionLocation || !selection.collapsed) emptyList()
        else sqlCompletions(text, selection.start, state.catalog, explicitCompletion)
    }
    val suggestionScroll = rememberLazyListState()
    LaunchedEffect(text, selection) {
        if (dismissedCompletion != completionLocation) dismissedCompletion = null
    }
    LaunchedEffect(selectedCompletion, suggestions) {
        if (suggestions.isNotEmpty()) suggestionScroll.animateScrollToItem(selectedCompletion.coerceAtMost(suggestions.lastIndex))
    }
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    // The value callback invalidates write bindings synchronously with accepted text edits.
    @Suppress("DEPRECATION")
    val highlighting = remember(colors) {
        VisualTransformation { input ->
            val annotated = buildAnnotatedString {
                append(input)
                sqlEditorTokens(input.text).forEach { token ->
                    val color = when (token.style) {
                        SqlTokenStyle.KEYWORD -> colors.primary
                        SqlTokenStyle.FUNCTION -> colors.tertiary
                        SqlTokenStyle.STRING, SqlTokenStyle.NUMBER -> colors.secondary
                        SqlTokenStyle.COMMENT -> colors.onSurfaceVariant.copy(alpha = 0.65f)
                        SqlTokenStyle.PARAMETER -> colors.error
                        else -> colors.onSurface
                    }
                    addStyle(SpanStyle(color = color), token.start, token.end)
                }
            }
            TransformedText(annotated, OffsetMapping.Identity)
        }
    }
    fun complete(index: Int) {
        suggestions.getOrNull(index)?.let { completion ->
            val (completedText, caret) = applySqlCompletion(text, completion)
            val caretSelection = TextRange(caret)
            state.updateEditor(completedText, caretSelection)
            explicitCompletion = false
            dismissedCompletion = completedText to caretSelection
            focus.requestFocus()
        }
    }
    val canRun = !state.running && !browser.isClosing && state.catalog != null && editor.text.isNotBlank() &&
        (!state.writeMode || state.pendingCommit == null) &&
        (!browser.timeTravelEnabled || browser.timeTravelInputError == null)
    fun runStatement() {
        if (!state.hasParameterValues(parameterCount)) {
            state.initializeParameters(parameterCount)
            showParameters = true
        }
        browser.runSql(parameterCount)
    }
    SqlConsolePane(modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isAltPressed ||
            !(event.isCtrlPressed || event.isMetaPressed) || event.key !in setOf(Key.Enter, Key.NumPadEnter)
        ) return@onPreviewKeyEvent false
        if (canRun) runStatement()
        true
    }) { compact ->
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides sqlToolbarButtonHeight) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                val control = Modifier.height(sqlToolbarButtonHeight)
                Button(
                    onClick = ::runStatement,
                    enabled = canRun,
                    modifier = control,
                    contentPadding = sqlToolbarButtonPadding,
                    shape = MaterialTheme.shapes.small,
                ) { Text(if (state.writeMode) "Run write" else "Run query") }
                if (state.running) {
                    OutlinedButton(onClick = state::cancel, modifier = control, contentPadding = sqlToolbarButtonPadding, shape = MaterialTheme.shapes.small) {
                        Text("Cancel")
                    }
                }
                if (state.pendingCommit != null) {
                    OutlinedButton(
                        onClick = state::resolveCommit,
                        enabled = !state.running,
                        modifier = control,
                        contentPadding = sqlToolbarButtonPadding,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) { Text("Resolve commit") }
                }
                if (!state.writeMode) {
                    OutlinedButton(
                        onClick = { browser.runSql(parameterCount, explain = true) },
                        enabled = canRun,
                        modifier = control,
                        contentPadding = sqlToolbarButtonPadding,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) { Text("Explain") }
                }
                TextButton(
                    onClick = {
                        if (!showParameters) state.initializeParameters(parameterCount)
                        showParameters = !showParameters
                    },
                    enabled = parameterCount > 0,
                    modifier = control,
                    contentPadding = sqlToolbarButtonPadding,
                ) { Text("Parameters ($parameterCount)") }
                val selectedModel = browser.activeConnection?.dataStore?.dataModelsById?.get(browser.selectedModelId)
                val selectedTable = state.catalog?.tables?.firstOrNull { it.model === selectedModel }
                TextButton(
                    onClick = {
                        selectedTable?.let { table ->
                            val columns = table.columns.filter { it.type != SqlType.ANY }.joinToString(", ") { column ->
                                column.name.split('.').joinToString(".", transform = ::sqlIdentifier)
                            }
                            state.updateEditor("SELECT $columns\nFROM ${sqlTableName(table)}\nLIMIT 100")
                        }
                    },
                    enabled = !state.running && selectedTable != null,
                    modifier = control,
                    contentPadding = sqlToolbarButtonPadding,
                ) { Text("Use selected model") }
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            SqlCheckbox(
                label = if (browser.timeTravelEnabled) "Using time travel" else "Snapshot",
                checked = browser.timeTravelEnabled || state.snapshot,
                onCheckedChange = { state.snapshot = it },
                enabled = !state.running && !state.writeMode && state.supportsSnapshot && !browser.timeTravelEnabled,
            )
            SqlCheckbox(
                label = "Include deleted",
                checked = state.includeDeleted,
                onCheckedChange = { state.includeDeleted = it },
                enabled = !state.running && !state.writeMode,
            )
            SqlCheckbox(
                label = "Enable writes",
                checked = state.writeMode,
                onCheckedChange = {
                    state.writeMode = it
                    if (it) {
                        state.snapshot = false
                        state.includeDeleted = false
                    }
                },
                enabled = !state.running && !browser.timeTravelEnabled,
            )
            Text(
                "Ctrl/⌘+Enter: run · Ctrl+Space: complete",
                modifier = Modifier.padding(horizontal = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (state.writeMode) {
            val writeHelp = if (state.transactionActive) "Writes are staged until you run COMMIT or ROLLBACK."
            else "Each write commits all affected rows together. Resolve an uncertain commit before retrying."
            Text(writeHelp, color = colors.error, style = MaterialTheme.typography.bodySmall)
        }
        if (!compact && showParameters && parameterCount > 0) {
            SqlParameters(state, parameterCount)
        }
        Column(
            if (compact) Modifier.fillMaxWidth() else Modifier.weight(0.45f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val hasSuggestions = suggestions.isNotEmpty()
            val editorHeight = if (compact) Modifier.height(132.dp) else Modifier.weight(if (hasSuggestions) 0.65f else 1f)
            OutlinedTextField(
                value = editor,
                onValueChange = { value ->
                    if (value.text.length <= sqlEditorCharacterLimit) state.updateEditor(value)
                },
                shape = MaterialTheme.shapes.small,
                readOnly = state.running,
                modifier = Modifier.fillMaxWidth().then(editorHeight).focusRequester(focus).onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isAltPressed) {
                        return@onPreviewKeyEvent false
                    }
                    when {
                        event.isCtrlPressed && event.key == Key.Spacebar -> { explicitCompletion = true; dismissedCompletion = null; true }
                        event.isCtrlPressed || event.isMetaPressed -> false
                        event.key == Key.Escape && suggestions.isNotEmpty() -> { dismissedCompletion = completionLocation; explicitCompletion = false; true }
                        event.key == Key.DirectionDown && suggestions.isNotEmpty() -> { selectedCompletion = (selectedCompletion + 1) % suggestions.size; true }
                        event.key == Key.DirectionUp && suggestions.isNotEmpty() -> { selectedCompletion = (selectedCompletion + suggestions.size - 1) % suggestions.size; true }
                        event.key in setOf(Key.Tab, Key.Enter, Key.NumPadEnter) && suggestions.isNotEmpty() -> { complete(selectedCompletion); true }
                        else -> false
                    }
                },
                label = { Text("SQL") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                visualTransformation = highlighting,
                isError = state.errorPosition != null,
            )
            if (hasSuggestions) {
                val completionHeight = if (compact) Modifier else Modifier.weight(0.35f, fill = false)
                Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().then(completionHeight).heightIn(max = 112.dp)) {
                    LazyColumn(state = suggestionScroll) {
                        itemsIndexed(suggestions) { index, completion ->
                            Row(Modifier.fillMaxWidth().background(if (index == selectedCompletion) colors.secondaryContainer else colors.surface)
                                .clickable { complete(index) }.padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(completion.label, fontFamily = FontFamily.Monospace, maxLines = 1)
                                Text(completion.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
        if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { error ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) { Text(error, color = colors.error, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                state.errorPosition?.let { position ->
                    val preceding = editor.text.take(position)
                    TextButton(onClick = { state.selectError(); focus.requestFocus() }) {
                        Text("Line ${preceding.count { it == '\n' } + 1}, column ${position - preceding.lastIndexOf('\n')}")
                    }
                }
            }
        }
        if (compact && showParameters && parameterCount > 0) {
            SqlParameters(state, parameterCount)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer(Modifier.weight(1f).heightIn(max = 100.dp).verticalScroll(rememberScrollState())) {
                val context = buildString {
                    if (state.transactionActive) append("Transaction active. ")
                    if (state.showingEarlierExecution) append("Previous execution. ")
                    append(state.message)
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(context, style = MaterialTheme.typography.labelMedium)
                    state.summary?.let { summary ->
                        val execution = buildString {
                            append("${summary.status} · ${summary.storeRequests} requests · ${summary.fetchedRows} fetched")
                            append(" · ${summary.expressionSteps} steps · ${summary.peakBufferedBytes / 1024} KiB buffer")
                            summary.snapshotVersion?.let { append(" · version $it") }
                        }
                        Text(execution, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
            }
            TextButton(
                onClick = { copyToClipboard(sqlResultsTsv(state.columns.map { it.name }, state.rows)) },
                enabled = state.columns.isNotEmpty(),
                modifier = Modifier.height(sqlToolbarButtonHeight),
                shape = MaterialTheme.shapes.small,
                contentPadding = sqlToolbarButtonPadding,
            ) { Text("Copy TSV", style = MaterialTheme.typography.labelMedium) }
        }
        val resultsHeight = if (compact) Modifier.height(216.dp) else Modifier.weight(0.55f)
        SqlResults(state, resultsHeight.fillMaxWidth())
    }
}

@Composable
private fun SqlConsolePane(modifier: Modifier, content: @Composable ColumnScope.(compact: Boolean) -> Unit) {
    BoxWithConstraints(modifier) {
        val compact = maxWidth < 680.dp || maxHeight < 620.dp
        val scroll = rememberScrollState()
        val scrollModifier = if (compact) Modifier.verticalScroll(scroll) else Modifier
        Column(
            Modifier.fillMaxSize().then(scrollModifier)
                .padding(start = 12.dp, end = if (compact) 20.dp else 12.dp, top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content(compact)
        }
        if (compact && (scroll.canScrollForward || scroll.canScrollBackward)) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    .semantics { contentDescription = "Scroll SQL console" },
            )
        }
    }
}

@Composable
private fun SqlCheckbox(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean) {
    DesktopCheckboxOption(
        label = label,
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = Modifier.heightIn(min = sqlToolbarButtonHeight),
        textStyle = MaterialTheme.typography.labelMedium,
    )
}

@Composable
private fun SqlParameters(state: SqlConsoleState, count: Int) {
    val listState = rememberLazyListState()
    val headerStyle = MaterialTheme.typography.labelMedium
    val rowDivider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 430.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Column {
            if (!stacked) {
                Row(
                    Modifier.fillMaxWidth().height(29.dp).tableHeaderBand().padding(start = 8.dp, end = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Parameter", Modifier.width(parameterNumberWidth), style = headerStyle)
                    Text("Type", Modifier.width(parameterTypeWidth), style = headerStyle)
                    Text("Value", style = headerStyle)
                }
            }
            Box(Modifier.fillMaxWidth().heightIn(max = if (stacked) 234.dp else 134.dp)) {
                LazyColumn(state = listState) {
                    items(count) { index ->
                        ParameterEditor(state, index, stacked)
                        HorizontalDivider(color = rowDivider)
                    }
                }
                if (listState.canScrollForward || listState.canScrollBackward) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                            .semantics { contentDescription = "Scroll SQL parameters" },
                    )
                }
            }
        }
    }
}

@Composable
private fun ParameterEditor(state: SqlConsoleState, index: Int, stacked: Boolean) {
    val padding = Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)
    if (stacked) {
        Column(padding, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ParameterType(state, index)
            }
            ParameterValue(state, index, stacked = true, Modifier.fillMaxWidth())
        }
    } else {
        Row(padding, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ParameterType(state, index)
            ParameterValue(state, index, stacked = false, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ParameterType(state: SqlConsoleState, index: Int) {
    val input = state.parameters.getOrElse(index) { SqlParameterInput() }
    var expanded by remember { mutableStateOf(false) }
    Text("?${index + 1}", Modifier.width(parameterNumberWidth), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    Box(Modifier.width(parameterTypeWidth)) {
        DesktopSelectButton(
            text = input.kind.label(),
            description = "Parameter ${index + 1} type",
            expanded = expanded,
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.running,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SqlParameterKind.entries.forEach { kind ->
                DropdownMenuItem(
                    text = { Text(kind.label(), style = MaterialTheme.typography.bodySmall) },
                    onClick = {
                        state.updateParameterType(index, kind)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ParameterValue(state: SqlConsoleState, index: Int, stacked: Boolean, modifier: Modifier) {
    val input = state.parameters.getOrElse(index) { SqlParameterInput() }
    val hasValue = state.hasParameterValue(index)
    val focus = remember { FocusRequester() }
    val useEmptyText: (@Composable () -> Unit)? = if (input.kind == SqlParameterKind.TEXT && input.text.isEmpty() && !hasValue) {
        {
            TextButton(
                onClick = {
                    state.updateParameter(index, input.copy(text = ""))
                    focus.requestFocus()
                },
                enabled = !state.running,
                modifier = Modifier.heightIn(min = 28.dp).handPointer(!state.running),
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Text("Use empty text", style = MaterialTheme.typography.labelSmall)
            }
        }
    } else null
    Column(modifier) {
        DesktopTextField(
            value = input.text,
            onValueChange = { state.updateParameter(index, input.copy(text = it)) },
            description = "Parameter ${index + 1} value",
            enabled = !state.running && input.kind != SqlParameterKind.NULL,
            placeholder = when (input.kind) {
                SqlParameterKind.TEXT -> if (hasValue) "Empty string" else "Text, encoded key, or enum name"
                SqlParameterKind.NULL -> "SQL NULL"
                else -> null
            },
            modifier = Modifier.fillMaxWidth(),
            trailing = if (stacked) null else useEmptyText,
            inputModifier = Modifier.focusRequester(focus),
        )
        if (stacked) useEmptyText?.invoke()
    }
}

private fun SqlParameterKind.label(): String = if (this == SqlParameterKind.NULL) name else name.lowercase().replaceFirstChar { it.uppercase() }

@Composable
private fun SqlResults(state: SqlConsoleState, modifier: Modifier) {
    val columns = state.columns
    val rows = state.rows
    if (columns.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("Results appear here", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    val horizontalScroll = rememberScrollState()
    val listState = rememberLazyListState()
    val baseWidths = remember(columns) {
        columns.map { column ->
            when (column.type) {
                SqlType.BOOLEAN, SqlType.INT64, SqlType.UINT64, SqlType.DECIMAL, SqlType.FLOAT64 -> 116.dp
                SqlType.TEXT, SqlType.KEY, SqlType.BINARY, SqlType.COLLECTION -> 208.dp
                else -> 152.dp
            }
        }
    }
    var resizedWidths by remember(columns) { mutableStateOf<List<Dp>?>(null) }
    val handleWidths = tableColumnResizeWidth * columns.size
    val minimumWidth = baseWidths.fold(handleWidths) { total, width -> total + width }
    val rowDivider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val viewportWidth = maxWidth - 8.dp
            val extraWidth = (viewportWidth - minimumWidth).coerceAtLeast(0.dp) / columns.size
            val columnWidths = resizedWidths ?: baseWidths.map { it + extraWidth }
            val tableWidth = columnWidths.fold(handleWidths) { total, width -> total + width }.coerceAtLeast(viewportWidth)
            Box(Modifier.fillMaxSize().horizontalScroll(horizontalScroll)) {
                Column(Modifier.width(tableWidth).fillMaxHeight()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(sqlColumnHeaderHeight).tableHeaderBand(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        columns.forEachIndexed { index, column ->
                            val alignment = if (column.type.alignsSqlValueToEnd()) Alignment.End else Alignment.Start
                            Column(
                                Modifier.width(columnWidths[index]).fillMaxHeight().padding(horizontal = 10.dp),
                                horizontalAlignment = alignment,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(column.name, maxLines = 1, style = MaterialTheme.typography.labelMedium, overflow = TextOverflow.Ellipsis)
                                Text(column.type.name, maxLines = 1, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TableColumnResizeHandle(column.name) { delta ->
                                val current = resizedWidths ?: columnWidths
                                resizedWidths = current.toMutableList().apply {
                                    this[index] = (this[index] + delta).coerceIn(80.dp, 1200.dp)
                                }
                            }
                        }
                    }
                    LazyColumn(Modifier.fillMaxSize(), state = listState) {
                        itemsIndexed(rows) { _, row ->
                            SelectionContainer {
                                Row {
                                    columns.forEachIndexed { index, column ->
                                        val displayText = remember(row, index) {
                                            row.values.getOrNull(index)?.let(::sqlCellText).orEmpty()
                                        }
                                        Text(
                                            displayText,
                                            Modifier.width(columnWidths[index] + tableColumnResizeWidth)
                                                .padding(start = 10.dp, end = 10.dp + tableColumnResizeWidth, top = 6.dp, bottom = 6.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                            fontFamily = FontFamily.Monospace,
                                            textAlign = if (column.type.alignsSqlValueToEnd()) TextAlign.End else TextAlign.Start,
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(color = rowDivider)
                        }
                    }
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(top = sqlColumnHeaderHeight),
            )
        }
        if (horizontalScroll.maxValue in 1 until Int.MAX_VALUE) {
            HorizontalScrollbar(
                adapter = rememberScrollbarAdapter(horizontalScroll),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Scroll SQL result columns" },
            )
        }
    }
}

private fun SqlType.alignsSqlValueToEnd(): Boolean = when (this) {
    SqlType.INT64, SqlType.UINT64, SqlType.DECIMAL, SqlType.FLOAT64 -> true
    else -> false
}

internal fun sqlResultsTsv(columns: List<String>, rows: List<SqlRow>): String {
    fun escape(value: String) = value.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")
    return (listOf(columns.joinToString("\t", transform = ::escape)) + rows.map { row -> row.values.joinToString("\t") { escape(sqlCellText(it)) } }).joinToString("\n")
}
