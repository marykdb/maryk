package io.maryk.app.ui.sql

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.maryk.app.state.SqlConsoleState
import io.maryk.app.ui.DesktopAlertDialog
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.copyToClipboard
import maryk.sql.SqlAccessPath
import maryk.sql.SqlAccessSummary
import maryk.sql.SqlPlanOperator

@Composable
internal fun SqlOutput(state: SqlConsoleState, modifier: Modifier, results: @Composable (Modifier) -> Unit) {
    val plan = state.queryPlan
    val accesses = state.summary?.accesses.orEmpty()
    var showAccesses by remember(state.summary) { mutableStateOf(false) }
    var showText by remember(plan) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val context = buildString {
        if (state.transactionActive) append("Transaction active. ")
        if (state.showingEarlierExecution) append(if (plan == null) "Previous execution. " else "Previous statement. ")
        append(if (plan != null) "Query plan · Statement not executed" else state.message)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f).heightIn(max = 100.dp).verticalScroll(rememberScrollState())) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(context, style = MaterialTheme.typography.labelMedium)
                state.summary?.let { summary ->
                    Text(sqlExecutionDetails(summary), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (plan != null) {
            OutputButton(if (showText) "Operators" else "Plan text") { showText = !showText }
            OutputButton("Copy plan") { copyToClipboard(state.message) }
        } else if (state.columns.isNotEmpty()) {
            if (accesses.isNotEmpty()) {
                OutputButton(if (showAccesses) "Hide details" else "Store access") { showAccesses = !showAccesses }
            }
            OutputButton("Copy TSV") { copyToClipboard(sqlResultsTsv(state.columns.map { it.name }, state.rows)) }
        }
    }

    when {
        plan != null && showText -> OutputList(modifier) {
            item {
                SelectionContainer {
                    Text(
                        state.message, Modifier.padding(12.dp),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        plan != null -> OutputList(modifier) { operators(plan.operators) }
        else -> Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showAccesses && accesses.isNotEmpty()) {
                OutputList(Modifier.fillMaxWidth().heightIn(max = 96.dp)) {
                    items(accesses) { access ->
                        OutputLine(access.path.displayName(), access.table, access.details())
                    }
                }
            }
            results(Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
private fun OutputButton(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.height(32.dp),
        shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = 10.dp),
    ) { Text(label, style = MaterialTheme.typography.labelMedium) }
}

@Composable
internal fun InspectValueButton(column: String, row: Int, value: String) {
    var open by remember(value) { mutableStateOf(false) }
    OutputButton("View value") { open = true }
    if (!open) return
    DesktopAlertDialog(
        onDismissRequest = { open = false },
        title = { Text("$column · Row $row", style = MaterialTheme.typography.titleMedium) },
        text = {
            val blocks = remember(value) { sqlValueBlocks(value) }
            OutputList(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                items(blocks) { block ->
                    SelectionContainer {
                        Text(
                            block, Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = { ModalPrimaryButton("Close", { open = false }) },
        dismissButton = { ModalSecondaryButton("Copy value", { copyToClipboard(value) }) },
    )
}

/** Bound the size of each text layout even for a single multi-megabyte SQL value. */
internal fun sqlValueBlocks(value: String): List<String> = buildList {
    var start = 0
    while (start < value.length) {
        var end = (start + 2048).coerceAtMost(value.length)
        if (end < value.length && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
        add(value.substring(start, end))
        start = end
    }
}

@Composable
private fun OutputList(modifier: Modifier, content: LazyListScope.() -> Unit) {
    val list = rememberLazyListState()
    Surface(modifier, shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Box {
            LazyColumn(Modifier.fillMaxWidth().padding(end = 10.dp), state = list, content = content)
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

private fun LazyListScope.operators(nodes: List<SqlPlanOperator>, depth: Int = 0) {
    for (node in nodes) {
        item {
            val inputs = node.columns.takeIf { it.isNotEmpty() }?.joinToString(", ")
            OutputLine(node.operation, node.table, listOfNotNull(inputs, node.strategy).joinToString(" · "), depth)
        }
        operators(node.children, depth + 1)
    }
}

@Composable
private fun OutputLine(operation: String, table: String?, detail: String, depth: Int = 0) {
    val colors = MaterialTheme.colorScheme
    SelectionContainer {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp + 14.dp * depth.coerceAtMost(6), end = 8.dp, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = MaterialTheme.shapes.small, color = colors.primaryContainer) {
                Text(operation, Modifier.padding(horizontal = 7.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium)
            }
            if (table != null) Text(table, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            if (detail.isNotEmpty()) Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
}

private fun SqlAccessPath.displayName(): String = when (this) {
    SqlAccessPath.GET -> "Key lookup"
    SqlAccessPath.TABLE_SCAN -> "Table scan"
    SqlAccessPath.INDEX_SCAN -> "Index scan"
    SqlAccessPath.UNKNOWN_SCAN -> "Scan"
}

internal fun SqlAccessSummary.details() = buildString {
    index?.let { append("Index $it · ") }
    append(if (requests == 1) "1 request" else "$requests requests")
    append(if (fetchedRows == 1L) " · 1 row fetched" else " · $fetchedRows rows fetched")
}
