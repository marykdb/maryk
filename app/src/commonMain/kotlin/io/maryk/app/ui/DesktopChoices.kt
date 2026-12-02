package io.maryk.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopCheckboxOption(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodySmall,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .heightIn(min = 28.dp)
            .choiceSurface(interactions)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                interactionSource = interactions,
                indication = null,
                onValueChange = onCheckedChange,
            )
            .handPointer(enabled)
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopCheckboxMark(checked = checked, enabled = enabled)
        Text(label, style = textStyle, color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.6f))
    }
}

@Composable
internal fun DesktopCheckboxMark(checked: Boolean, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val outline = if (enabled) colors.outline else colors.outline.copy(alpha = 0.48f)
    val fill = if (enabled) colors.primary else colors.surfaceContainerHighest
    val check = if (enabled) colors.onPrimary else colors.onSurfaceVariant.copy(alpha = 0.7f)
    Canvas(Modifier.size(16.dp)) {
        val corner = 4.dp.toPx()
        val stroke = 1.dp.toPx()
        val inset = stroke / 2f
        if (checked) {
            drawRoundRect(fill, cornerRadius = CornerRadius(corner))
            val path = Path().apply {
                moveTo(4.4.dp.toPx(), 8.2.dp.toPx())
                lineTo(6.8.dp.toPx(), 10.6.dp.toPx())
                lineTo(11.6.dp.toPx(), 5.7.dp.toPx())
            }
            drawPath(path, check, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else {
            drawRoundRect(
                outline,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                cornerRadius = CornerRadius(corner - inset),
                style = Stroke(stroke),
            )
        }
    }
}

@Composable
internal fun DesktopRadioOption(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .choiceSurface(interactions)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = interactions,
                indication = null,
                onClick = onClick,
            )
            .handPointer(enabled)
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopRadioMark(selected = selected, enabled = enabled)
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.6f),
        )
    }
}

@Composable
private fun Modifier.choiceSurface(interactions: MutableInteractionSource): Modifier {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    return background(if (hovered) colors.surfaceContainerHigh else Color.Transparent, shape)
        .border(1.dp, if (focused) colors.primary else Color.Transparent, shape)
}

@Composable
private fun DesktopRadioMark(selected: Boolean, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    val outline = when {
        !enabled -> colors.outline.copy(alpha = 0.48f)
        selected -> colors.primary
        else -> colors.outline
    }
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.dp.toPx()
        drawCircle(outline, radius = (size.minDimension - stroke) / 2f, style = Stroke(stroke))
        if (selected) drawCircle(outline, radius = 4.dp.toPx())
    }
}
