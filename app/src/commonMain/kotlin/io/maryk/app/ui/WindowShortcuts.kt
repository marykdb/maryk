package io.maryk.app.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged

@Composable
internal fun Modifier.windowShortcuts(onCommand: (Key) -> Boolean): Modifier {
    // A window needs a focused descendant to receive shortcuts, both on launch
    // and after the pane containing the last focused control was removed.
    val entry = remember { FocusRequester() }
    var placed by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(placed, hasFocus) {
        if (placed && !hasFocus) entry.requestFocus()
    }
    return onSizeChanged { placed = true }
        .onPreviewKeyEvent { event ->
            event.type == KeyEventType.KeyDown && (event.isCtrlPressed || event.isMetaPressed) && onCommand(event.key)
        }
        .focusRequester(entry)
        .onFocusChanged { hasFocus = it.hasFocus }
        .focusGroup()
}
