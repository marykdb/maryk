package io.maryk.app.ui.browser.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.maryk.app.data.ApplyResult
import io.maryk.app.state.BrowserState
import io.maryk.app.state.RecordEditTarget
import io.maryk.app.ui.DiscardChangesDialog
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.ModalSurface
import io.maryk.app.ui.browser.RecordKeyRow
import io.maryk.app.ui.dismissEditorOnEscape
import io.maryk.app.ui.handPointer
import kotlinx.coroutines.launch
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.references.IsPropertyReference
import maryk.core.values.Values
import maryk.datastore.shared.runCatchingNonFatal

internal enum class RecordEditorMode {
    ADD,
    EDIT,
}

internal fun keyPlaceholder(dataModel: IsRootDataModel): String = when (val key = dataModel.Meta.keyDefinition) {
    UUIDv4Key -> "Leave blank to generate a UUIDv4 key"
    UUIDv7Key -> "Leave blank to generate a UUIDv7 key"
    is IsPropertyReference<*, *, *> -> "Leave blank to use ${key.completeName}"
    else -> "Leave blank to use the model’s key definition"
}

@Composable
internal fun RecordEditorDialog(
    state: BrowserState,
    mode: RecordEditorMode,
    dataModel: IsRootDataModel,
    initialValues: Values<IsRootDataModel>,
    initialKeyText: String?,
    onDismiss: () -> Unit,
    editTarget: RecordEditTarget? = null,
) {
    val connection = remember { state.activeConnection }
    val editorState = remember(initialValues, dataModel, mode) {
        RecordEditState(dataModel, initialValues, allowFinalEdit = mode == RecordEditorMode.ADD)
    }
    var keyText by remember(initialKeyText, mode) { mutableStateOf(initialKeyText.orEmpty()) }
    var keyError by remember(mode, initialKeyText) { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var awaitingSave by remember { mutableStateOf(false) }
    var saveResult by remember { mutableStateOf<ApplyResult?>(null) }
    var discardChanges by remember { mutableStateOf<(() -> Unit)?>(null) }
    val canSave = !state.isClosing && !state.timeTravelEnabled && !awaitingSave
    val scope = rememberCoroutineScope()
    val fieldPositions = remember(dataModel) {
        buildMap { dataModel.forEach { put(it.name, BringIntoViewRequester()) } }
    }
    val invalidFields by remember(editorState) { derivedStateOf { editorState.invalidFields } }
    val hasErrors = editorState.hasErrors || keyError != null
    val hasChanges = mode == RecordEditorMode.ADD || editorState.hasChanges
    fun confirmDismiss(proceed: () -> Unit): Boolean {
        if (awaitingSave) return true
        if (!editorState.hasUnsubmittedChanges && keyText == initialKeyText.orEmpty()) return false
        discardChanges = proceed
        return true
    }
    fun dismissEditor() {
        if (!confirmDismiss(onDismiss)) onDismiss()
    }
    val confirmWindowClose by rememberUpdatedState<(proceed: () -> Unit) -> Boolean> { closeWindow ->
        confirmDismiss {
            onDismiss()
            closeWindow()
        }
    }
    DisposableEffect(state) {
        val handler: ((() -> Unit) -> Boolean) = { confirmWindowClose(it) }
        state.confirmWindowClose = handler
        onDispose {
            if (state.confirmWindowClose === handler) state.confirmWindowClose = null
        }
    }

    LaunchedEffect(saveResult) {
        val result = saveResult ?: return@LaunchedEffect
        saveResult = null
        awaitingSave = false
        if (result.success) onDismiss() else saveError = result.message
    }

    ModalSurface(onDismiss = ::dismissEditor) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dismissEditorOnEscape(::dismissEditor)
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (mode == RecordEditorMode.ADD) "Add ${dataModel.Meta.name} record" else "Edit ${dataModel.Meta.name} record",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = ::dismissEditor, enabled = !awaitingSave, modifier = Modifier.size(28.dp).handPointer(!awaitingSave)) {
                    Icon(Icons.Default.Close, contentDescription = "Close editor", modifier = Modifier.size(16.dp))
                }
            }

            if (mode == RecordEditorMode.ADD) {
                EditorTextRow(
                    label = "Key (optional)",
                    value = keyText,
                    onValueChange = {
                        keyText = it
                        keyError = null
                    },
                    placeholder = keyPlaceholder(dataModel),
                    enabled = !awaitingSave,
                    error = keyError,
                )
            } else if (!initialKeyText.isNullOrBlank()) {
                RecordKeyRow(initialKeyText)
            }

            saveError?.let { message ->
                Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            val scrollState = rememberScrollState()
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        dataModel.forEach { wrapper ->
                            Box(Modifier.bringIntoViewRequester(fieldPositions.getValue(wrapper.name))) {
                                EditorField(
                                    editorState = editorState,
                                    state = state,
                                    label = wrapper.name,
                                    wrapper = wrapper,
                                    parentRef = null,
                                    indent = 0,
                                    errorProvider = editorState::errorFor,
                                    onError = editorState,
                                    editable = !awaitingSave,
                                )
                            }
                        }
                    }
                    Box(Modifier.matchParentSize()) {
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(scrollState),
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val firstInvalid = invalidFields.firstOrNull()
                if (firstInvalid == null) {
                    Text(
                        "* Required",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Box(Modifier.weight(1f)) {
                        TextButton(
                            onClick = { scope.launch { fieldPositions.getValue(firstInvalid).bringIntoView() } },
                            modifier = Modifier.handPointer(),
                        ) {
                            val count = if (invalidFields.size == 1) "1 field" else "${invalidFields.size} fields"
                            Text(
                                "$count to check · Go to $firstInvalid",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                ModalSecondaryButton(
                    label = "Cancel",
                    onClick = ::dismissEditor,
                    enabled = !awaitingSave,
                )
                ModalPrimaryButton(
                    label = if (awaitingSave) "Saving…" else "Save",
                    onClick = {
                        saveError = null
                        if (!editorState.validateAll()) {
                            val first = editorState.invalidFields.firstOrNull()
                            if (first == null) saveError = "Check the record before saving."
                            else scope.launch { fieldPositions.getValue(first).bringIntoView() }
                            return@ModalPrimaryButton
                        }
                        if (state.timeTravelEnabled) {
                            saveError = "Time travel mode active."
                            return@ModalPrimaryButton
                        }
                        if (mode == RecordEditorMode.ADD) {
                            val key = keyText.trim().takeIf { it.isNotBlank() }?.let {
                                runCatchingNonFatal { dataModel.key(it) }
                                    .getOrNull()
                            }
                            if (keyText.isNotBlank() && key == null) {
                                keyError = "Enter a Base64 key for ${dataModel.Meta.keyByteSize} bytes or leave this blank."
                                return@ModalPrimaryButton
                            }
                            awaitingSave = true
                            state.addRecord(connection, dataModel, editorState.serializableValues(), key) { saveResult = it }
                        } else {
                            if (!editorState.hasChanges) {
                                saveError = "No changes to save."
                                return@ModalPrimaryButton
                            }
                            val changes = editorState.buildChanges()
                            if (changes.isEmpty()) {
                                saveError = "No changes to save."
                                return@ModalPrimaryButton
                            }
                            awaitingSave = true
                            state.applyRecordChanges(checkNotNull(editTarget), changes) { saveResult = it }
                        }
                    },
                    enabled = canSave && hasChanges && !hasErrors,
                )
            }
        }
    }
    discardChanges?.let { discard ->
        DiscardChangesDialog(
            message = "Your edits to this record have not been saved.",
            onKeepEditing = { discardChanges = null },
            onDiscard = {
                discardChanges = null
                discard()
            },
        )
    }
}
