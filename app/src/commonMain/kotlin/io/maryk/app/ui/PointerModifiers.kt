package io.maryk.app.ui

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

fun Modifier.handPointer(enabled: Boolean = true): Modifier =
    if (enabled) this.pointerHoverIcon(PointerIcon.Hand) else this

@Composable
internal fun Modifier.horizontalResize(
    onResize: (Dp) -> Unit,
    interactionSource: MutableInteractionSource? = null,
): Modifier {
    val density = LocalDensity.current
    val dragState = rememberDraggableState { delta -> onResize(with(density) { delta.toDp() }) }
    return horizontalResizeCursor().draggable(dragState, Orientation.Horizontal, interactionSource = interactionSource)
}
