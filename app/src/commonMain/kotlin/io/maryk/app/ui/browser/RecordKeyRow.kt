package io.maryk.app.ui.browser

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.maryk.app.ui.DesktopTooltip
import io.maryk.app.ui.copyToClipboard
import io.maryk.app.ui.handPointer

@Composable
internal fun RecordKeyRow(keyText: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Key", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
            Text(keyText, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
        DesktopTooltip("Copy key") {
            IconButton(onClick = { copyToClipboard(keyText) }, modifier = Modifier.size(26.dp).handPointer()) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy key", modifier = Modifier.size(15.dp))
            }
        }
    }
}
