package io.maryk.app.ui.browser

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.DataImportScope
import io.maryk.app.data.ModelExportFormat
import io.maryk.app.data.pickDirectory
import io.maryk.app.data.pickFile
import io.maryk.app.data.travelLabel
import io.maryk.app.state.BrowserState
import io.maryk.app.state.DataExportFormatDialogRequest
import io.maryk.app.state.DataExportScope
import io.maryk.app.state.ImportModelDialogRequest
import io.maryk.app.state.ImportReview
import io.maryk.app.state.ModelEntry
import io.maryk.app.ui.DesktopAlertDialog
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.DesktopRadioOption
import io.maryk.app.ui.DesktopSelectButton
import io.maryk.app.ui.DesktopTextField
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.handPointer
import maryk.datastore.shared.migration.hasLegacyIncrementingMapStorage

@Composable
internal fun DataTransferDialogs(state: BrowserState) {
    state.exportDialog?.let { ExportSchemaDialog(state, it.modelId) }
    state.dataExportFormatDialog?.let { ExportDataDialog(state, it.modelId, it, state::clearDataExportFormatDialog) }
    state.dataExportDialog?.let { ExportDataDialog(state, it.defaultModelId, null, state::clearDataExportDialog) }
    if (state.dataImportDialog != null) ImportDataDialog(state)
    state.dataImportModelDialog?.let { ImportReviewDialog(state, it) }
}

@Composable
private fun TransferContent(content: @Composable () -> Unit) {
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) { content() }
        if (scroll.canScrollForward || scroll.canScrollBackward) {
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun TransferTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TransferLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun TransferHint(text: String, isError: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun <T> FormatOptions(formats: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column {
        TransferLabel("Format")
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            formats.forEach { option ->
                DesktopRadioOption(label(option), selected == option) { onSelect(option) }
            }
        }
    }
}

@Composable
private fun ModelPicker(models: List<ModelEntry>, selectedModel: ModelEntry?, label: String, onSelect: (UInt) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        DesktopSelectButton(
            text = selectedModel?.name ?: if (models.isEmpty()) "No models in this store" else "Select model",
            description = label,
            expanded = expanded,
            onClick = { expanded = true },
            enabled = models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            models.forEach { model ->
                DropdownMenuItem(
                    text = { Text(model.name, style = MaterialTheme.typography.bodySmall) },
                    onClick = {
                        onSelect(model.id)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun TransferPath(value: String, destination: Boolean, onChange: (String) -> Unit) {
    val label = if (destination) "Destination folder" else "Source file"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TransferLabel(label)
        DesktopTextField(
            value = value,
            onValueChange = onChange,
            description = label,
            placeholder = if (destination) "Choose a folder or enter a path" else "Choose a file or enter a path",
            modifier = Modifier.fillMaxWidth(),
            trailing = {
                IconButton(
                    onClick = {
                        val path = if (destination) pickDirectory("Select export folder") else pickFile("Select import file")
                        path?.let(onChange)
                    },
                    modifier = Modifier.size(28.dp).handPointer(),
                ) {
                    Icon(
                        if (destination) Icons.Filled.FolderOpen else Icons.Filled.FileOpen,
                        contentDescription = if (destination) "Browse folder" else "Browse file",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            },
        )
    }
}

@Composable
private fun ExportSchemaDialog(state: BrowserState, modelId: UInt?) {
    val model = state.models.firstOrNull { it.id == modelId }
    var selected by remember(modelId) { mutableStateOf(ModelExportFormat.JSON) }
    DesktopAlertDialog(
        onDismissRequest = state::clearExportDialog,
        title = { TransferTitle(if (model == null) "Export all schemas" else "Export ${model.name} schema") },
        text = {
            TransferContent {
                TransferHint("Export model definitions only. To include records, use Export data.")
                FormatOptions(ModelExportFormat.entries, selected, ModelExportFormat::label) { selected = it }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = "Choose folder…",
                enabled = modelId == null || model != null,
                onClick = {
                    state.clearExportDialog()
                    if (modelId == null) state.exportAllModels(selected) else state.exportModelById(modelId, selected)
                },
            )
        },
        dismissButton = { ModalSecondaryButton("Cancel", state::clearExportDialog) },
    )
}

@Composable
private fun ExportDataDialog(
    state: BrowserState,
    defaultModelId: UInt?,
    fixed: DataExportFormatDialogRequest?,
    onDismiss: () -> Unit,
) {
    val models = state.models
    var exportAll by remember(defaultModelId) { mutableStateOf(defaultModelId == null) }
    var modelId by remember(defaultModelId, models) { mutableStateOf(defaultModelId ?: models.firstOrNull()?.id) }
    var format by remember { mutableStateOf(DataExportFormat.JSON) }
    var history by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf("") }
    val model = models.firstOrNull { it.id == modelId }
    val row = fixed?.takeIf { it.scope == DataExportScope.ROW }
    val source = state.activeConnection?.dataStore
    val needsPortableBackup = remember(source, exportAll, modelId) {
        source?.dataModelsById?.any { (id, definition) ->
            (exportAll || id == modelId) && definition.hasLegacyIncrementingMapStorage()
        } == true
    }
    val includeHistory = state.canExportHistory && history
    val title = when {
        row != null -> "Export ${model?.name.orEmpty()} record"
        fixed != null -> "Export ${model?.name.orEmpty()} data"
        else -> "Export data"
    }
    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = { TransferTitle(title) },
        text = {
            TransferContent {
                if (fixed == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        TransferLabel("Scope")
                        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DesktopRadioOption("All data", exportAll) { exportAll = true }
                            DesktopRadioOption("Specific model", !exportAll, enabled = models.isNotEmpty()) { exportAll = false }
                        }
                        if (!exportAll) ModelPicker(models, model, "Model to export") { modelId = it }
                    }
                }
                row?.rowKeyText?.let { RecordKeyRow(it) }
                FormatOptions(DataExportFormat.entries, format, DataExportFormat::label) { format = it }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (state.canExportHistory) {
                        DesktopCheckboxOption(
                            "Include version history", history, { history = it }, Modifier.fillMaxWidth(),
                            enabled = !needsPortableBackup || history,
                        )
                    }
                    val contents = when {
                        row != null && includeHistory -> "Includes retained revisions and any deletion of this record."
                        row != null -> "Exports this record only. Importing a deleted record requires its history."
                        includeHistory -> "Includes retained revisions and soft-deleted records. Grid filters do not apply."
                        else -> "Includes all active records. Grid filters do not apply."
                    }
                    TransferHint(contents)
                    if (exportAll) TransferHint("One file per model. The latest export is listed in .maryk-export/current.")
                    when {
                        needsPortableBackup && state.hasRetainedHistory -> TransferHint(
                            "Use a portable history backup for models with incrementing maps.", isError = history,
                        )
                        state.hasRetainedHistory && !state.canExportHistory -> TransferHint("Select a time in Time travel to export history.")
                    }
                    if (state.timeTravelEnabled) {
                        val error = state.timeTravelInputError
                        val offset = state.timeTravelOffset?.let { " ${it.travelLabel()}" }.orEmpty()
                        TransferHint(error ?: "Export at ${state.timeTravelDate} ${state.timeTravelTime}$offset", error != null)
                    }
                }
                TransferPath(folder, destination = true) { folder = it }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = if (folder.isBlank()) "Choose folder…" else "Export",
                enabled = models.isNotEmpty() && (exportAll || model != null) && state.timeTravelInputError == null &&
                    !(includeHistory && needsPortableBackup),
                onClick = {
                    val path = folder.takeIf(String::isNotBlank) ?: pickDirectory("Select export folder") ?: return@ModalPrimaryButton
                    when {
                        row != null -> state.exportRowDataByKey(
                            row.modelId, requireNotNull(row.rowKey), requireNotNull(row.rowKeyText), format, includeHistory, path,
                        )
                        exportAll -> state.exportAllData(format, path, includeHistory)
                        model != null -> state.exportModelData(model.id, format, path, includeHistory)
                    }
                    onDismiss()
                },
            )
        },
        dismissButton = { ModalSecondaryButton("Cancel", onDismiss) },
    )
}

@Composable
private fun ImportDataDialog(state: BrowserState) {
    var filePath by remember { mutableStateOf("") }
    DesktopAlertDialog(
        onDismissRequest = state::clearDataImportDialog,
        title = { TransferTitle("Import data") },
        text = {
            TransferContent {
                TransferHint("Choose a Maryk data export in JSON, YAML or Protobuf. You can review it before writing any records.")
                TransferPath(filePath, destination = false) { filePath = it }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = if (filePath.isBlank()) "Choose file…" else "Review import",
                onClick = {
                    val path = filePath.takeIf(String::isNotBlank) ?: pickFile("Select import file") ?: return@ModalPrimaryButton
                    state.clearDataImportDialog()
                    state.startImportFromPath(path)
                },
            )
        },
        dismissButton = { ModalSecondaryButton("Cancel", state::clearDataImportDialog) },
    )
}

@Composable
private fun ImportReviewDialog(state: BrowserState, request: ImportModelDialogRequest) {
    val models = state.models
    val suggestion = state.suggestedImportModelId
    var modelId by remember(request, models, suggestion) { mutableStateOf(suggestion) }
    val selected = models.firstOrNull { it.id == modelId }
    val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
    val scope = if (request.scope == DataImportScope.SINGLE) "Single record" else "Record collection"
    var result by remember(request, selected) { mutableStateOf<Result<ImportReview>?>(null) }
    LaunchedEffect(request, selected) {
        if (selected != null) result = state.reviewPreparedImport(selected.id)
    }
    val review = result?.getOrNull()
    val preview = review?.preview
    val records = preview?.records?.let { if (it == 1) "1 record" else "$it records" }
    val revisions = preview?.revisions?.let { if (it == 1) "1 revision" else "$it revisions" }

    DesktopAlertDialog(
        onDismissRequest = state::clearDataImportModelDialog,
        title = { TransferTitle("Review import") },
        text = {
            TransferContent {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectionContainer { Text(fileName, style = MaterialTheme.typography.bodyMedium) }
                    TransferHint("${request.format.label} · $scope")
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TransferLabel("Destination model in ${state.activeConnection?.definition?.name.orEmpty()}")
                    ModelPicker(models, selected, "Destination model") { modelId = it }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        when {
                            selected == null -> TransferHint("Choose a model to check the file before importing.")
                            result == null -> TransferHint("Checking file and destination…")
                            review == null -> {
                                TransferLabel("Cannot import into ${selected.name}")
                                TransferHint(result?.exceptionOrNull()?.message ?: "Check the file and destination model.", isError = true)
                            }
                            else -> {
                                TransferLabel(if (revisions == null) "$records · Current values" else "$records · $revisions")
                                preview?.verifiedRevision?.let { TransferHint("Checksum matches export revision $it.") }
                                when {
                                    review.problem != null -> TransferHint(review.problem, isError = true)
                                    revisions != null -> TransferHint("Restore history in the empty model, including any deletion changes.")
                                    else -> TransferHint("Add records with their original keys. Existing keys will be rejected.")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = if (revisions == null) "Import" else "Import history",
                enabled = selected != null && review != null && review.problem == null,
                onClick = { selected?.let { state.importPreparedData(it.id) } },
            )
        },
        dismissButton = { ModalSecondaryButton("Cancel", state::clearDataImportModelDialog) },
    )
}
