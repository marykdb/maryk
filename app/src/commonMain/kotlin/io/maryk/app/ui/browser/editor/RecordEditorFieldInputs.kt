package io.maryk.app.ui.browser.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.maryk.app.state.BrowserState
import io.maryk.app.ui.CalendarPickerDialog
import io.maryk.app.ui.DesktopCalendar
import io.maryk.app.ui.DesktopClockFields
import io.maryk.app.ui.DesktopClockState
import io.maryk.app.ui.DesktopPickerDialog
import io.maryk.app.ui.DesktopSelectButton
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.rememberCalendarPickerState
import io.maryk.app.ui.selectedCalendarDate
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.ValueObjectDefinition
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition

@Composable
internal fun EditorValueField(
    label: String,
    path: String,
    definition: IsPropertyDefinition<*>,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    state: BrowserState,
    error: String?,
    autoFocus: Boolean = false,
    errorProvider: (String) -> String?,
    onPathError: FieldErrorController,
    onValueChange: (Any?) -> Unit,
    onError: (String?) -> Unit,
) {
    when (definition) {
        is EnumDefinition<*> -> {
            EnumEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                onValueChange = {
                    onValueChange(it)
                    onError(validateValue(definition, it, required))
                },
            )
        }
        is BooleanDefinition -> {
            BooleanEditor(
                label = label,
                path = path,
                value = value as? Boolean,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                onValueChange = {
                    onValueChange(it)
                    onError(validateValue(definition, it, required))
                },
            )
        }
        is DateDefinition -> {
            DateEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                autoFocus = autoFocus,
                onValueChange = onValueChange,
                onError = onError,
            )
        }
        is TimeDefinition -> {
            SimpleTextEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                placeholder = "HH:MM:SS",
                onValueChange = onValueChange,
                onError = onError,
            )
        }
        is DateTimeDefinition -> {
            DateTimeEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                autoFocus = autoFocus,
                onValueChange = onValueChange,
                onError = onError,
            )
        }
        is ValueObjectDefinition<*, *> -> {
            EditorValueObjectField(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                state = state,
                error = error,
                onValueChange = onValueChange,
                allowFinalEdit = true,
                errorProvider = errorProvider,
                onError = onPathError,
            )
        }
        is NumberDefinition<*> -> {
            SimpleTextEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                placeholder = "Number",
                autoFocus = autoFocus,
                onValueChange = onValueChange,
                onError = onError,
            )
        }
        else -> {
            SimpleTextEditor(
                label = label,
                path = path,
                definition = definition,
                value = value,
                enabled = enabled,
                required = required,
                indent = indent,
                error = error,
                placeholder = null,
                autoFocus = autoFocus,
                onValueChange = onValueChange,
                onError = onError,
            )
        }
    }
}

private const val longStringMaxSizeThreshold = 500

internal fun shouldUseMultilineTextEditor(
    label: String,
    definition: IsPropertyDefinition<*>,
): Boolean {
    return (definition as? StringDefinition)?.let { stringDefinition ->
        val isKeyLabel = label.startsWith("Key", ignoreCase = true)
        val maxSize = stringDefinition.maxSize
        !isKeyLabel && maxSize != null && maxSize >= longStringMaxSizeThreshold.toUInt()
    } ?: false
}

@Composable
private fun SimpleTextEditor(
    label: String,
    path: String,
    definition: IsPropertyDefinition<*>,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    placeholder: String?,
    autoFocus: Boolean = false,
    onValueChange: (Any?) -> Unit,
    onError: (String?) -> Unit,
) {
    val isLongText = shouldUseMultilineTextEditor(label, definition)
    val displayValue = value?.let { formatValue(definition, it) }.orEmpty()
    var text by remember(path, definition) { mutableStateOf(displayValue) }
    var submittedValue by remember(path, definition) { mutableStateOf(value) }
    LaunchedEffect(path, definition, value) {
        if (value != submittedValue) {
            submittedValue = value
            text = displayValue
        }
    }

    fun submit(value: Any?) {
        submittedValue = value
        onValueChange(value)
    }

    EditorTextRow(
        label = label,
        required = required,
        value = text,
        onValueChange = { next ->
            text = next
            if (definition !is StringDefinition && next.isBlank()) {
                submit(null)
                onError(if (required) "Required." else null)
                return@EditorTextRow
            }
            val parsed = parseValue(definition, next)
            if (parsed is ParseResult.Error) {
                onError(parsed.message)
            } else if (parsed is ParseResult.Value) {
                submit(parsed.value)
                onError(validateValue(definition, parsed.value, required))
            }
        },
        enabled = enabled,
        indent = indent,
        placeholder = when {
            definition !is StringDefinition -> placeholder
            value == "" -> "Empty string"
            !required && value == null -> "Not set"
            else -> placeholder
        },
        error = error,
        autoFocus = autoFocus,
        isMultiline = isLongText,
        allowUnset = !required && enabled && (value != null || text.isNotEmpty()),
        onUnset = {
            text = ""
            submit(null)
            onError(null)
        },
    )
}

@Composable
private fun DateEditor(
    label: String,
    path: String,
    definition: DateDefinition,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    autoFocus: Boolean = false,
    onValueChange: (Any?) -> Unit,
    onError: (String?) -> Unit,
) {
    val displayValue = value?.let { formatValue(definition, it) }.orEmpty()
    var text by remember(path, displayValue) { mutableStateOf(displayValue) }
    var showPicker by remember(path) { mutableStateOf(false) }

    EditorTextRow(
        label = label,
        required = required,
        value = text,
        onValueChange = { next ->
            text = next
            if (next.isBlank()) {
                onValueChange(null)
                onError(if (required) "Required." else null)
                return@EditorTextRow
            }
            val parsed = parseValue(definition, next)
            if (parsed is ParseResult.Error) {
                onError(parsed.message)
            } else if (parsed is ParseResult.Value) {
                onValueChange(parsed.value)
                onError(validateValue(definition, parsed.value, required))
            }
        },
        enabled = enabled,
        indent = indent,
        placeholder = "YYYY-MM-DD",
        error = error,
        autoFocus = autoFocus,
        allowUnset = !required && enabled,
        onUnset = {
            text = ""
            onValueChange(null)
            onError(null)
        },
        trailingContent = {
            IconButton(
                onClick = { showPicker = true },
                enabled = enabled,
                modifier = Modifier.size(24.dp).handPointer(),
            ) {
                Icon(Icons.Default.DateRange, contentDescription = "Pick date", modifier = Modifier.size(16.dp))
            }
        },
    )
    if (showPicker) {
        CalendarPickerDialog(
            initialDate = value as? LocalDate,
            onDismiss = { showPicker = false },
            onConfirm = { date ->
                text = formatValue(definition, date)
                onValueChange(date)
                onError(validateValue(definition, date, required))
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateTimeEditor(
    label: String,
    path: String,
    definition: DateTimeDefinition,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    autoFocus: Boolean = false,
    onValueChange: (Any?) -> Unit,
    onError: (String?) -> Unit,
) {
    val displayValue = value?.let { formatValue(definition, it) }.orEmpty()
    var text by remember(path, displayValue) { mutableStateOf(displayValue) }
    var showPicker by remember(path) { mutableStateOf(false) }

    EditorTextRow(
        label = label,
        required = required,
        value = text,
        onValueChange = { next ->
            text = next
            if (next.isBlank()) {
                onValueChange(null)
                onError(if (required) "Required." else null)
                return@EditorTextRow
            }
            val parsed = parseValue(definition, next)
            if (parsed is ParseResult.Error) {
                onError(parsed.message)
            } else if (parsed is ParseResult.Value) {
                onValueChange(parsed.value)
                onError(validateValue(definition, parsed.value, required))
            }
        },
        enabled = enabled,
        indent = indent,
        placeholder = "YYYY-MM-DDTHH:MM:SS",
        error = error,
        autoFocus = autoFocus,
        allowUnset = !required && enabled,
        onUnset = {
            text = ""
            onValueChange(null)
            onError(null)
        },
        trailingContent = {
            IconButton(
                onClick = { showPicker = true },
                enabled = enabled,
                modifier = Modifier.size(24.dp).handPointer(),
            ) {
                Icon(Icons.Default.DateRange, contentDescription = "Pick date/time", modifier = Modifier.size(16.dp))
            }
        },
    )

    if (showPicker) {
        val existing = value as? LocalDateTime
        val datePicker = rememberCalendarPickerState(existing?.date)
        val clock = remember { DesktopClockState(existing?.time ?: LocalTime(0, 0)) }
        DesktopPickerDialog(
            title = "Select date and time",
            onDismiss = { showPicker = false },
            canConfirm = datePicker.selectedDateMillis != null && clock.time != null,
            onConfirm = {
                val date = datePicker.selectedCalendarDate ?: return@DesktopPickerDialog
                val time = clock.time ?: return@DesktopPickerDialog
                val dateTime = mergeDateTimeSelection(
                    existing = existing,
                    selectedDate = date,
                    selectedHour = time.hour,
                    selectedMinute = time.minute,
                )
                text = formatValue(definition, dateTime)
                onValueChange(dateTime)
                onError(validateValue(definition, dateTime, required))
            },
        ) {
            DesktopCalendar(datePicker)
            DesktopClockFields(clock)
        }
    }
}

@Composable
private fun EnumEditor(
    label: String,
    path: String,
    definition: EnumDefinition<*>,
    value: Any?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    onValueChange: (Any?) -> Unit,
) {
    var expanded by remember(path) { mutableStateOf(false) }
    @Suppress("UNCHECKED_CAST")
    val enumDefinition = definition.enum as IndexedEnumDefinition<IndexedEnumComparable<Any>>
    val cases = enumDefinition.cases()
    val currentLabel = cases.firstOrNull { it == value }?.let { enumDefinition.asString(it) }.orEmpty()
    EditorRowShell(label = label, required = required, indent = indent, error = error) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box {
                DesktopSelectButton(
                    text = currentLabel.ifBlank { "Select…" },
                    description = label,
                    expanded = expanded,
                    onClick = { expanded = true },
                    modifier = Modifier.width(188.dp),
                    enabled = enabled,
                )
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    cases.forEach { case ->
                        DropdownMenuItem(
                            text = { Text(enumDefinition.asString(case), style = MaterialTheme.typography.bodySmall) },
                            onClick = {
                                expanded = false
                                onValueChange(case)
                            },
                            enabled = enabled,
                        )
                    }
                }
            }
            if (!required && enabled) {
                IconButton(onClick = { onValueChange(null) }, modifier = Modifier.size(24.dp).handPointer()) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove", modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

@Composable
private fun BooleanEditor(
    label: String,
    path: String,
    value: Boolean?,
    enabled: Boolean,
    required: Boolean,
    indent: Int,
    error: String?,
    onValueChange: (Boolean?) -> Unit,
) {
    var expanded by remember(path) { mutableStateOf(false) }
    val labelText = when (value) {
        null -> if (required) "Select…" else "Unset"
        true -> "True"
        false -> "False"
    }
    EditorRowShell(label = label, required = required, indent = indent, error = error) {
        Box {
            DesktopSelectButton(
                text = labelText,
                description = label,
                expanded = expanded,
                onClick = { expanded = true },
                modifier = Modifier.width(120.dp),
                enabled = enabled,
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("True") }, onClick = { expanded = false; onValueChange(true) }, enabled = enabled)
                DropdownMenuItem(text = { Text("False") }, onClick = { expanded = false; onValueChange(false) }, enabled = enabled)
                if (!required) {
                    DropdownMenuItem(text = { Text("Unset") }, onClick = { expanded = false; onValueChange(null) }, enabled = enabled)
                }
            }
        }
    }
}
