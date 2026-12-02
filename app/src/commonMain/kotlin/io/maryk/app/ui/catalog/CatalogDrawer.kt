package io.maryk.app.ui.catalog

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.maryk.app.data.QuerySearchField
import io.maryk.app.state.BrowserState
import io.maryk.app.state.ModelEntry
import io.maryk.app.ui.DesktopLazyList
import io.maryk.app.ui.handPointer

@Composable
fun CatalogDrawer(
    state: BrowserState,
    modifier: Modifier = Modifier,
) {
    val search = rememberTextFieldState()
    val models = state.models
    val query = search.text.toString()
    val filtered = remember(models, query) { models.filter { model -> fuzzyMatch(model.name, query) } }

    Column(
        modifier = modifier.fillMaxHeight().background(MaterialTheme.colorScheme.background),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Catalog", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 16.dp, top = 10.dp))
        QuerySearchField(
            state = search,
            placeholder = "Search models",
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        if (filtered.isEmpty()) {
            Text(
                if (query.isBlank()) "No models" else "No matching models",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        } else {
            DesktopLazyList(
                scrollDescription = "Scroll models",
                modifier = Modifier.weight(1f).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filtered, key = { it.id }) { model -> CatalogRow(state, model) }
            }
        }
    }
}

@Composable
private fun CatalogRow(
    state: BrowserState,
    model: ModelEntry,
) {
    val selected = state.selectedModelId == model.id
    val version = state.activeConnection?.dataStore?.dataModelsById?.get(model.id)?.Meta?.version
    val count = state.modelRowCount(model.id)
    val countLabel = when {
        count == null -> "…"
        count.capped -> "100+"
        else -> count.count.toString()
    }
    Surface(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth(),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        tonalElevation = if (selected) 1.dp else 0.dp,
    ) {
        ContextMenuArea(
            items = {
                listOf(
                    ContextMenuItem("Export model…") { state.requestExportModelDialog(model.id) },
                    ContextMenuItem("Export model data…") { state.requestExportModelDataDialog(model.id) },
                )
            },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .handPointer().selectable(selected = selected, onClick = {
                        if (!selected) state.selectModel(model.id)
                    })
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(model.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "ID ${model.id}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                        version?.let { Badge("v$it") }
                        Badge(countLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(
    label: String,
) {
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

private fun fuzzyMatch(text: String, query: String): Boolean {
    if (query.isBlank()) return true
    var index = 0
    val lowerText = text.lowercase()
    val lowerQuery = query.lowercase()
    lowerQuery.forEach { char ->
        index = lowerText.indexOf(char, startIndex = index)
        if (index == -1) return false
        index += 1
    }
    return true
}
