package io.maryk.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberCalendarPickerState(initialDate: LocalDate?): DatePickerState {
    val selectedMillis = initialDate?.takeIf { it.year in DatePickerDefaults.YearRange }
        ?.atStartOfDayIn(TimeZone.UTC)?.toEpochMilliseconds()
    return rememberDatePickerState(initialSelectedDateMillis = selectedMillis)
}

@OptIn(ExperimentalMaterial3Api::class)
internal val DatePickerState.selectedCalendarDate: LocalDate?
    get() = selectedDateMillis?.let { Instant.fromEpochMilliseconds(it).toLocalDateTime(TimeZone.UTC).date }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalendarPickerDialog(
    initialDate: LocalDate?,
    onDismiss: () -> Unit,
    onConfirm: (LocalDate) -> Unit,
) {
    val picker = rememberCalendarPickerState(initialDate)
    DesktopPickerDialog(
        title = "Select date",
        onDismiss = onDismiss,
        canConfirm = picker.selectedDateMillis != null,
        onConfirm = { picker.selectedCalendarDate?.let(onConfirm) },
    ) {
        DesktopCalendar(picker)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopCalendar(state: DatePickerState) {
    DatePicker(
        state = state,
        title = null,
        headline = null,
        showModeToggle = false,
        colors = DatePickerDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopPickerDialog(
    title: String,
    onDismiss: () -> Unit,
    canConfirm: Boolean,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val bodyLimit = (LocalWindowInfo.current.containerDpSize.height - 132.dp).coerceAtLeast(160.dp)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.border(1.dp, colors.outlineVariant, shape),
        shape = shape,
        colors = DatePickerDefaults.colors(containerColor = colors.surface),
        tonalElevation = 0.dp,
        confirmButton = {
            ModalPrimaryButton(label = "Done", enabled = canConfirm, onClick = {
                onConfirm()
                onDismiss()
            })
        },
        dismissButton = { ModalSecondaryButton(label = "Cancel", onClick = onDismiss) },
    ) {
        Column {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
            )
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().heightIn(max = bodyLimit).verticalScroll(rememberScrollState())) {
                content()
            }
            HorizontalDivider()
        }
    }
}

internal class DesktopClockState(initial: LocalTime) {
    var hour by mutableStateOf(initial.hour.toString().padStart(2, '0'))
        private set
    var minute by mutableStateOf(initial.minute.toString().padStart(2, '0'))
        private set

    val time: LocalTime?
        get() {
            val hourValue = hour.toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minuteValue = minute.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            return LocalTime(hourValue, minuteValue)
        }

    fun updateHour(value: String) {
        if (value.isClockFieldText()) hour = value
    }

    fun updateMinute(value: String) {
        if (value.isClockFieldText()) minute = value
    }
}

private fun String.isClockFieldText(): Boolean = length <= 2 && all { it in '0'..'9' }

@Composable
internal fun DesktopClockFields(clock: DesktopClockState) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.width(90.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Hour", style = MaterialTheme.typography.labelSmall)
                DesktopTextField(clock.hour, clock::updateHour, "Hour", placeholder = "HH")
            }
            Column(Modifier.width(90.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Minute", style = MaterialTheme.typography.labelSmall)
                DesktopTextField(clock.minute, clock::updateMinute, "Minute", placeholder = "MM")
            }
        }
        val invalid = clock.time == null && clock.hour.isNotEmpty() && clock.minute.isNotEmpty()
        Text(
            if (invalid) "Enter a time from 00:00 to 23:59." else "24-hour time",
            style = MaterialTheme.typography.labelSmall,
            color = if (invalid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
