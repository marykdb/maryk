package io.maryk.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewSidebar
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.maryk.app.data.parseTimeTravelDate
import io.maryk.app.data.parseTimeTravelTime
import io.maryk.app.data.travelLabel
import io.maryk.app.state.BrowserState
import io.maryk.app.state.BrowserUiState
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private val topBarHeight = 56.dp

@Composable
fun AppScaffold(
    state: BrowserState,
    uiState: BrowserUiState,
    onToggleCatalog: () -> Unit,
    onToggleInspector: () -> Unit,
    onOpenSql: () -> Unit,
    content: @Composable () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().height(topBarHeight).padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconButton(onClick = onToggleCatalog, modifier = Modifier.size(32.dp).handPointer()) {
                        val icon = if (uiState.showCatalog) {
                            Icons.AutoMirrored.Filled.ViewSidebar
                        } else {
                            Icons.AutoMirrored.Outlined.ViewSidebar
                        }
                        Icon(
                            icon,
                            contentDescription = "Toggle catalog",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.scale(scaleX = -1f, scaleY = 1f),
                        )
                    }
                    StoreChrome(state = state, modifier = Modifier.weight(1f))
                    OutlinedButton(
                        onClick = onOpenSql,
                        enabled = state.activeConnection != null,
                        modifier = Modifier.height(30.dp).handPointer(),
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                    ) {
                        Text("SQL", style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = state::toggleTimeTravel,
                        enabled = state.hasRetainedHistory,
                        modifier = Modifier.size(32.dp).handPointer(state.hasRetainedHistory),
                    ) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = "Toggle time travel",
                            tint = when {
                                !state.hasRetainedHistory -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                state.timeTravelEnabled -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    IconButton(onClick = onToggleInspector, modifier = Modifier.size(32.dp).handPointer()) {
                        val icon = if (uiState.showInspector) {
                            Icons.AutoMirrored.Filled.ViewSidebar
                        } else {
                            Icons.AutoMirrored.Outlined.ViewSidebar
                        }
                        Icon(
                            icon,
                            contentDescription = "Toggle inspector",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (state.timeTravelEnabled) {
                    TimeTravelBar(
                        dateValue = state.timeTravelDate,
                        timeValue = state.timeTravelTime,
                        errorMessage = state.timeTravelInputError,
                        offsets = state.timeTravelOffsets,
                        selectedOffset = state.timeTravelOffset,
                        onDateChange = state::updateTimeTravelDate,
                        onTimeChange = state::updateTimeTravelTime,
                        onOffsetChange = state::chooseTimeTravelOffset,
                        onClose = { state.updateTimeTravelEnabled(false) },
                    )
                }
            }
        }
        Box(modifier = Modifier.weight(1f)) {
            content()
            Column(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                state.actionNotice?.let { (message, isError) ->
                    if (isError) {
                        ErrorBanner(message = message, onDismiss = state::clearLastActionMessage)
                    } else {
                        SuccessToast(message = message, onDismiss = state::clearLastActionMessage)
                    }
                }
                state.exportToastMessage?.let { message ->
                    LaunchedEffect(message) {
                        delay(2800.milliseconds)
                        state.clearExportToast()
                    }
                    ExportToast(
                        message = message,
                        onDismiss = state::clearExportToast,
                    )
                }
            }
        }
        bottomBar()
    }

}

@Composable
private fun StoreChrome(
    state: BrowserState,
    modifier: Modifier = Modifier,
) {
    val connection = state.activeConnection
    val definition = connection?.definition ?: state.requestedStore
    val storeName = definition?.name ?: "No store"
    val location = definition?.displayLocation() ?: "Not connected"
    val envLabel = definition?.type?.label ?: "Env"
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            storeName,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.extraSmall,
            ) {
                Text(
                    envLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Text(
                location,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontFamily = FontFamily.SansSerif,
                modifier = Modifier.weight(1f, fill = false),
            )
            IconButton(
                onClick = { copyToClipboard(location) },
                enabled = definition != null,
                modifier = Modifier.size(20.dp).handPointer(),
            ) {
                Icon(
                    Icons.Default.ContentCopy,
                    contentDescription = "Copy store location",
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun TimeTravelBar(
    dateValue: String,
    timeValue: String,
    errorMessage: String?,
    offsets: List<UtcOffset>,
    selectedOffset: UtcOffset?,
    onDateChange: (String) -> Unit,
    onTimeChange: (String) -> Unit,
    onOffsetChange: (UtcOffset) -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            val compact = maxWidth < 420.dp
            val dateAndTime: @Composable () -> Unit = {
                TimeTravelDateField(
                    value = dateValue,
                    onValueChange = onDateChange,
                    modifier = Modifier.width(140.dp),
                )
                TimeTravelTimeField(
                    value = timeValue,
                    onValueChange = onTimeChange,
                    modifier = Modifier.width(90.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        "Time travel",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = (if (compact) Modifier.weight(1f) else Modifier).offset(y = (-1.5).dp),
                        maxLines = 1,
                    )
                    if (!compact) {
                        dateAndTime()
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(28.dp).handPointer()) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close time travel",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (compact) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        dateAndTime()
                    }
                }
                if (errorMessage != null) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (offsets.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        offsets.forEachIndexed { index, offset ->
                            val occurrence = if (index == 0) "first" else "second"
                            FilterChip(
                                selected = offset == selectedOffset,
                                onClick = { onOffsetChange(offset) },
                                label = { Text("${offset.travelLabel()} ($occurrence)") },
                                modifier = Modifier.handPointer(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("DEPRECATION") // Update the historical read boundary synchronously with the edit.
private fun TimeTravelField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    trailingContent: @Composable (() -> Unit)?,
    isValid: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(6.dp)
    val colors = MaterialTheme.colorScheme
    val textColor = if (isValid || value.isBlank()) colors.onSurface else colors.error
    val hintColor = if (isValid || value.isBlank()) colors.onSurfaceVariant else colors.error
    val borderColor = if (isValid || value.isBlank()) colors.outline.copy(alpha = 0.35f) else colors.error
    Surface(
        shape = shape,
        color = colors.surface,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.height(28.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelSmall.copy(color = textColor),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                )
                if (value.isBlank()) {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.labelSmall,
                        color = hintColor,
                    )
                }
            }
            trailingContent?.invoke()
        }
    }
}

@Composable
private fun TimeTravelDateField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val parsedDate = remember(value) { parseTimeTravelDate(value) }
    val isValid = remember(value, parsedDate) { value.isBlank() || parsedDate != null }
    var showPicker by remember { mutableStateOf(false) }

    TimeTravelField(
        value = value,
        onValueChange = onValueChange,
        label = "Time travel date",
        placeholder = "YYYY-MM-DD",
        trailingContent = {
            IconButton(onClick = { showPicker = true }, modifier = Modifier.size(22.dp).handPointer()) {
                Icon(
                    imageVector = Icons.Default.DateRange,
                    contentDescription = "Pick date",
                    modifier = Modifier.size(14.dp),
                )
            }
        },
        isValid = isValid,
        modifier = modifier,
    )

    if (showPicker) {
        CalendarPickerDialog(
            initialDate = parsedDate,
            onDismiss = { showPicker = false },
            onConfirm = { onValueChange(formatTimeTravelDate(it)) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeTravelTimeField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val parsedTime = remember(value) { parseTimeTravelTime(value) }
    val isValid = remember(value, parsedTime) { value.isBlank() || parsedTime != null }
    var showPicker by remember { mutableStateOf(false) }

    TimeTravelField(
        value = value,
        onValueChange = onValueChange,
        label = "Time travel time",
        placeholder = "HH:MM",
        trailingContent = {
            IconButton(onClick = { showPicker = true }, modifier = Modifier.size(22.dp).handPointer()) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = "Pick time",
                    modifier = Modifier.size(14.dp),
                )
            }
        },
        isValid = isValid,
        modifier = modifier,
    )

    if (showPicker) {
        val initialTime = remember { parsedTime?.time ?: Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).time }
        val clock = remember { DesktopClockState(initialTime) }
        DesktopPickerDialog(
            title = "Select time",
            onDismiss = { showPicker = false },
            canConfirm = clock.time != null,
            onConfirm = {
                val time = clock.time ?: return@DesktopPickerDialog
                val seconds = parsedTime?.takeIf { it.includesSeconds }?.time?.second
                onValueChange(formatTimeTravelTime(time.hour, time.minute, seconds))
            },
        ) {
            DesktopClockFields(clock)
        }
    }
}

private fun formatTimeTravelDate(date: LocalDate): String {
    return "%04d-%02d-%02d".format(date.year, date.month.ordinal + 1, date.day)
}

private fun formatTimeTravelTime(hour: Int, minute: Int, second: Int?): String {
    return if (second == null) "%02d:%02d".format(hour, minute) else "%02d:%02d:%02d".format(hour, minute, second)
}

@Composable
private fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
            IconButton(modifier = Modifier.handPointer(), onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss error",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun SuccessToast(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(message) {
        delay(3000.milliseconds)
        onDismiss()
    }
    Surface(
        color = Color(0xFF2E7D32),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(message, style = MaterialTheme.typography.labelSmall, color = Color.White)
            IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp).handPointer()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun ExportToast(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primaryContainer),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                message,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(20.dp).handPointer()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
}
