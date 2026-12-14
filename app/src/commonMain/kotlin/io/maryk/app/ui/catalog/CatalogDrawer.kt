package io.maryk.app.ui.catalog

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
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
    val query = search.text.toString().trim()
    val filtered = remember(models, query) { models.filter { model -> fuzzyMatch(model.name, query) } }
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = modifier.fillMaxHeight().background(colors.surfaceContainerLow),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Catalog", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).semantics { heading() })
            Text(
                if (query.isBlank()) models.size.toString() else "${filtered.size} of ${models.size}",
                modifier = Modifier.clearAndSetSemantics {
                    val total = if (models.size == 1) "1 model" else "${models.size} models"
                    contentDescription = if (query.isBlank()) total else "${filtered.size} of $total"
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
            )
        }
        QuerySearchField(
            state = search,
            placeholder = "Search models",
            modifier = Modifier.padding(horizontal = 10.dp),
            onSubmit = filtered.singleOrNull()?.takeIf { query.isNotBlank() }?.let { model ->
                { if (state.selectedModelId != model.id) state.selectModel(model.id) }
            },
        )
        if (filtered.isEmpty()) {
            Text(
                if (query.isBlank()) "No models" else "No matching models",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        } else {
            key(query) {
                DesktopLazyList(
                    scrollDescription = "Scroll models",
                    modifier = Modifier.weight(1f).selectableGroup(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(filtered, key = { it.id }) { model -> CatalogRow(state, model) }
                }
            }
        }
    }
}

@Composable
private fun CatalogRow(state: BrowserState, model: ModelEntry) {
    val selected = state.selectedModelId == model.id
    val version = state.activeConnection?.dataStore?.dataModelsById?.get(model.id)?.Meta?.version
    val count = state.modelRowCount(model.id)
    val colors = MaterialTheme.colorScheme
    val countLabel = when {
        count == null -> "…"
        count.capped -> "${count.count}+"
        else -> count.count.toString()
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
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
                modifier = Modifier.fillMaxWidth().handPointer()
                    .selectable(selected = selected, onClick = { if (!selected) state.selectModel(model.id) })
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        model.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (selected) colors.primary else colors.onSurface,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (version == null) "ID ${model.id}" else "ID ${model.id}  ·  v$version",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    countLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                    modifier = Modifier
                        .background(if (selected) colors.primary else colors.surfaceContainerHigh, MaterialTheme.shapes.small)
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                        .clearAndSetSemantics {
                            contentDescription = when {
                                count == null -> "Record count unavailable"
                                count.capped -> "More than ${count.count} active records"
                                count.count == 1 -> "1 active record"
                                else -> "${count.count} active records"
                            }
                        },
                )
            }
        }
    }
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
