package io.maryk.app.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

expect fun copyToClipboard(text: String)

@Composable
internal fun CopyButton(label: String, text: String) {
    DesktopTooltip(label) {
        IconButton(onClick = { copyToClipboard(text) }, modifier = Modifier.size(26.dp).handPointer()) {
            Icon(
                Icons.Default.ContentCopy,
                contentDescription = label,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
