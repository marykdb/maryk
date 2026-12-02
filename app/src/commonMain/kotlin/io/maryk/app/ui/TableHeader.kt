package io.maryk.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val tableColumnResizeWidth = 12.dp
private val keyboardResizeStep = 12.dp

@Composable
internal fun Modifier.tableHeaderBand(): Modifier {
    val colors = MaterialTheme.colorScheme
    return drawBehind {
        drawRect(colors.surfaceContainer)
        val stroke = 1.dp.toPx()
        val y = size.height - stroke / 2f
        drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
    }
}

@Composable
internal fun TableColumnResizeHandle(
    label: String,
    onResize: (Dp) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val dragged by interactions.collectIsDraggedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val active = hovered || dragged || focused
    Box(
        modifier = Modifier
            .width(tableColumnResizeWidth)
            .fillMaxHeight()
            .background(
                if (active) colors.primary.copy(alpha = if (focused || dragged) 0.16f else 0.09f) else Color.Transparent,
                MaterialTheme.shapes.extraSmall,
            )
            .semantics {
                contentDescription = "Resize $label column"
                customActions = listOf(
                    CustomAccessibilityAction("Make column narrower") {
                        onResize(-keyboardResizeStep)
                        true
                    },
                    CustomAccessibilityAction("Make column wider") {
                        onResize(keyboardResizeStep)
                        true
                    },
                )
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val delta = when (event.key) {
                    Key.DirectionLeft -> -keyboardResizeStep
                    Key.DirectionRight -> keyboardResizeStep
                    else -> return@onKeyEvent false
                }
                onResize(delta)
                true
            }
            .focusable(interactionSource = interactions)
            .hoverable(interactions)
            .horizontalResize(onResize, interactions),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(if (active) 2.dp else 1.dp)
                .height(16.dp)
                .background(if (active) colors.primary else colors.outline.copy(alpha = 0.76f), MaterialTheme.shapes.extraSmall),
        )
    }
}
