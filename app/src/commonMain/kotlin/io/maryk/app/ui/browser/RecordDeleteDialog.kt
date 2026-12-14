package io.maryk.app.ui.browser

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.maryk.app.ui.DesktopAlertDialog
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton

@Composable
internal fun RecordDeleteDialog(
    modelName: String,
    keyText: String,
    isDeleted: Boolean,
    hardDelete: Boolean,
    onHardDeleteChange: (Boolean) -> Unit,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    preview: String? = null,
) {
    DesktopAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "Delete $modelName record?",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RecordKeyRow(keyText)
                if (!preview.isNullOrEmpty()) {
                    val scroll = rememberScrollState()
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Box(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
                            SelectionContainer(Modifier.fillMaxWidth().verticalScroll(scroll).padding(10.dp)) {
                                Text(preview, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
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
                }
                DesktopCheckboxOption("Hard delete", hardDelete, onHardDeleteChange, enabled = enabled)
                val message = when {
                    hardDelete -> "This permanently removes the record from the store. You cannot undo this action."
                    isDeleted -> "This record is already marked deleted. Only a hard delete is available."
                    else -> "Marking this record deleted hides it from results. Choose Show deleted to see it again."
                }
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hardDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            ModalPrimaryButton(
                label = if (hardDelete) "Delete permanently" else "Mark deleted",
                onClick = onConfirm,
                enabled = enabled && (!isDeleted || hardDelete),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            )
        },
        dismissButton = { ModalSecondaryButton(label = "Cancel", onClick = onDismiss) },
    )
}
