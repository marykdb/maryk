package io.maryk.app.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.maryk.app.state.BrowserState
import io.maryk.app.ui.DesktopScrollColumn
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.StoreChrome

@Composable
internal fun BrowserConnectionStatus(
    state: BrowserState,
    onClose: () -> Unit,
    onEditStore: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val error = state.connectionError
    Surface(color = colors.surface, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.padding(20.dp), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                StoreChrome(state)
                HorizontalDivider(color = colors.outlineVariant)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.semantics(mergeDescendants = true) {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                ) {
                    if (state.isConnecting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else if (error != null) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = colors.error)
                    }
                    Text(
                        when {
                            state.isConnecting -> "Connecting to store…"
                            error != null -> "Could not open this store"
                            else -> "No store connected"
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (error != null) {
                    // A long driver message must not push the recovery actions out of reach.
                    DesktopScrollColumn(
                        scrollDescription = "Scroll connection error",
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        SelectableTextBlock {
                            Text(
                                error,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (error != null) {
                        ModalPrimaryButton("Retry connection", state::retryConnection, icon = Icons.Default.Refresh)
                        if (onEditStore != null) ModalSecondaryButton("Edit store", onEditStore)
                    }
                    ModalSecondaryButton("Close window", onClose)
                }
            }
        }
    }
}
