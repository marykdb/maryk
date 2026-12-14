package io.maryk.app.ui.browser

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// SelectionContainer already takes keyboard focus. Show that focus without
// adding a second tab stop or changing the text's position when focus moves.
@Composable
internal fun SelectableTextBlock(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var hasFocus by remember { mutableStateOf(false) }
    val selection = rememberSelectionState()
    val color = MaterialTheme.colorScheme.primary
    SelectionContainer(
        state = selection,
        modifier = modifier
            .onFocusChanged { hasFocus = it.isFocused }
            .semantics(mergeDescendants = true) { focused = hasFocus }
            .onPreviewKeyEvent { event ->
                if (!hasFocus || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.A && (event.isCtrlPressed || event.isMetaPressed) -> selection.selectAll()
                    event.key == Key.Escape && selection.selectedTexts.isNotEmpty() -> selection.clear()
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
            .drawBehind {
                if (hasFocus) {
                    val gap = 2.dp.toPx()
                    val origin = Offset(-gap, -gap)
                    val bounds = Size(size.width + gap * 2, size.height + gap * 2)
                    val radius = CornerRadius(4.dp.toPx())
                    drawRoundRect(color.copy(alpha = 0.1f), origin, bounds, radius)
                    drawRoundRect(color, origin, bounds, radius, style = Stroke(1.5.dp.toPx()))
                }
            },
        content = content,
    )
}
