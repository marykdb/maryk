package io.maryk.app.ui.aggregate

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import maryk.core.properties.types.Decimal
import kotlin.math.abs
import io.maryk.app.data.AggregationBucket
import io.maryk.app.data.AggregationDefinition
import io.maryk.app.data.AggregationField
import io.maryk.app.data.AggregationMetric
import io.maryk.app.data.aggregationLimitHint
import io.maryk.app.data.aggregationScanLimits
import io.maryk.app.data.collectAggregationFields
import io.maryk.app.data.dateHistogramUnits
import io.maryk.app.data.formatValue
import io.maryk.app.state.BrowserState
import io.maryk.app.ui.DesktopSelectButton
import io.maryk.app.ui.DesktopScrollColumn
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.ModalSurface
import io.maryk.app.ui.browser.FilterDialog
import io.maryk.app.ui.browser.FilterStatusBar
import io.maryk.app.ui.handPointer
import io.maryk.app.ui.tableHeaderBand
import maryk.core.aggregations.IsAggregationResponse
import maryk.core.aggregations.bucket.Bucket
import maryk.core.aggregations.bucket.DateHistogramResponse
import maryk.core.aggregations.bucket.EnumValuesResponse
import maryk.core.aggregations.bucket.TypesResponse
import maryk.core.aggregations.metric.AverageResponse
import maryk.core.aggregations.metric.MaxResponse
import maryk.core.aggregations.metric.MinResponse
import maryk.core.aggregations.metric.StatsResponse
import maryk.core.aggregations.metric.SumResponse
import maryk.core.aggregations.metric.ValueCountResponse
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.DateUnit
import kotlin.random.Random

private val panelPadding = 8.dp
private val sectionSpacing = 8.dp
private val rowSpacing = 6.dp
private val compactButtonPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
private val tightButtonPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
private val squaredButtonShape = RoundedCornerShape(4.dp)
private val inputMinHeight = 28.dp
private val minimumStatisticsTableWidth = 540.dp
private val minimumSingleResultLayoutHeight = 330.dp
private val singleResultSpace = 276.dp
private val resultToolbarButtonHeight = 32.dp
private const val averageMetricLabel = "Average"

@Composable
fun AggregateTabPanel(
    state: BrowserState,
    modifier: Modifier = Modifier,
) {
    val dataModel = state.currentDataModel()
    if (dataModel == null) {
        Column(modifier = modifier.fillMaxHeight().padding(16.dp)) {
            Text("No model selected.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val config = state.aggregationConfig
    val results = state.aggregationResult?.namedAggregations.orEmpty()
    val singleResult = results.size == 1
    val fields = remember(dataModel) { collectAggregationFields(dataModel) }
    var draft by remember(dataModel) { mutableStateOf(defaultDraft(fields)) }
    var showFilterDialog by remember { mutableStateOf(false) }
    var showCharts by remember { mutableStateOf(true) }
    val limitField = remember(dataModel) { TextFieldState(config.limit.toString()) }
    val limit = limitField.text.toString().toIntOrNull()?.takeIf { it in aggregationScanLimits }
    var showBuilder by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(limitField) {
        snapshotFlow { limitField.text.toString() }.collect { text ->
            val requested = text.toIntOrNull()?.takeIf { it in aggregationScanLimits }
            if (requested == null) state.clearAggregationResults()
            else if (requested != state.aggregationConfig.limit) state.updateAggregationLimit(requested)
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val scrollPage = !singleResult || maxHeight < minimumSingleResultLayoutHeight
        val configurationModifier = if (!scrollPage) {
            Modifier.heightIn(max = minOf(maxHeight * 0.45f, maxHeight - singleResultSpace))
        } else {
            Modifier
        }
        DesktopScrollColumn(
            scrollDescription = "Scroll aggregations",
            modifier = Modifier.fillMaxSize(),
            scrolling = scrollPage,
            scrollbarGutter = 0.dp,
            verticalArrangement = Arrangement.spacedBy(sectionSpacing),
        ) {
            DesktopScrollColumn(
                scrollDescription = "Scroll aggregation settings",
                modifier = configurationModifier,
                contentModifier = Modifier.padding(panelPadding),
                scrolling = !scrollPage,
                verticalArrangement = Arrangement.spacedBy(sectionSpacing),
            ) {
                AggregateTopBar(
                    limitField = limitField,
                    validLimit = limit != null,
                    hasFilter = config.filterText.isNotBlank(),
                    onFilterClick = { showFilterDialog = true },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                if (config.filterText.isNotBlank()) {
                    FilterStatusBar(
                        dataModel = dataModel,
                        filterText = config.filterText,
                        onEdit = { showFilterDialog = true },
                        onClear = { state.updateAggregationFilterText("") },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                }

                val addAggregation = {
                    editingId = null
                    draft = defaultDraft(fields)
                    showBuilder = true
                }
                if (config.definitions.isEmpty()) {
                    AggregationStart(
                        modelName = dataModel.Meta.name,
                        fields = fields,
                        onAdd = addAggregation,
                        onCount = state::addAggregationDefinition,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(rowSpacing)) {
                        Text("Aggregations", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        OutlinedButton(
                            onClick = addAggregation,
                            contentPadding = tightButtonPadding,
                            shape = squaredButtonShape,
                            modifier = Modifier.height(28.dp).handPointer(),
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add aggregation", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    config.definitions.forEach { definition ->
                        AggregationDefinitionRow(
                            definition = definition,
                            onEdit = {
                                editingId = definition.id
                                draft = draftFromDefinition(definition, fields)
                                showBuilder = true
                            },
                            onRemove = { state.removeAggregationDefinition(definition.id) },
                        )
                    }
                }
            }

            if (config.definitions.isEmpty()) return@DesktopScrollColumn
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                    .padding(horizontal = panelPadding, vertical = 6.dp),
            ) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides resultToolbarButtonHeight) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(rowSpacing, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.aggregationResult != null) {
                            OutlinedButton(
                                onClick = { state.clearAggregationResults() },
                                contentPadding = compactButtonPadding,
                                shape = squaredButtonShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                                modifier = Modifier.height(resultToolbarButtonHeight),
                            ) {
                                Text("Clear results", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Button(
                            onClick = {
                                val requested = limit ?: return@Button
                                if (requested != state.aggregationConfig.limit) {
                                    state.updateAggregationLimit(requested)
                                }
                                state.runAggregations()
                            },
                            enabled = !state.isAggregating &&
                                limit != null && state.timeTravelInputError == null,
                            contentPadding = compactButtonPadding,
                            shape = squaredButtonShape,
                            modifier = Modifier.height(resultToolbarButtonHeight),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "Run aggregations", modifier = Modifier.height(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (state.isAggregating) "Running" else "Run", style = MaterialTheme.typography.labelSmall)
                        }
                        if (state.isAggregating) {
                            OutlinedButton(
                                onClick = state::clearAggregationResults,
                                modifier = Modifier.height(resultToolbarButtonHeight),
                            ) { Text("Cancel aggregation") }
                        }
                    }
                }
            }

            val resultsModifier = when {
                !singleResult -> Modifier
                scrollPage -> Modifier.height(singleResultSpace)
                else -> Modifier.weight(1f)
            }
            AggregationResults(
                results = results,
                status = state.aggregationStatus,
                showEmptyPrompt = state.aggregationResult == null && state.aggregationStatus == null && limit != null,
                showCharts = showCharts,
                onToggleCharts = { showCharts = !showCharts },
                modifier = resultsModifier,
            )
        }
    }

    if (showFilterDialog) {
        FilterDialog(
            dataModel = dataModel,
            initialFilterText = config.filterText,
            onApply = { yaml ->
                state.updateAggregationFilterText(yaml)
                showFilterDialog = false
            },
            onDismiss = { showFilterDialog = false },
        )
    }

    if (showBuilder) {
        AggregateBuilderDialog(
            fields = fields,
            draft = draft,
            editingId = editingId,
            onDismiss = {
                showBuilder = false
                editingId = null
            },
            onSave = { definition ->
                if (editingId == null) {
                    state.addAggregationDefinition(definition)
                } else {
                    state.updateAggregationDefinition(definition)
                }
                showBuilder = false
                editingId = null
            },
        )
    }
}

@Composable
private fun AggregationStart(
    modelName: String,
    fields: List<AggregationField>,
    onAdd: () -> Unit,
    onCount: (AggregationDefinition) -> Unit,
) {
    // A required field on the root counts every record, even when optional fields are absent.
    val countField = fields.firstOrNull {
        it.definition is IsComparableDefinition<*, *> && it.definition.required && '.' !in it.path
    }
    Column(
        modifier = Modifier.padding(vertical = 14.dp, horizontal = 8.dp).widthIn(max = 480.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Summarize $modelName", style = MaterialTheme.typography.titleMedium)
        Text(
            if (fields.isEmpty()) "This model has no fields available for aggregation."
            else "Choose a field and a metric, then run the calculation. Only matching records up to the limit are included. This tab has its own filter.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (fields.isEmpty()) return@Column
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onAdd,
                contentPadding = compactButtonPadding,
                shape = squaredButtonShape,
                modifier = Modifier.height(resultToolbarButtonHeight).handPointer(),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Add aggregation", style = MaterialTheme.typography.labelMedium)
            }
            if (countField != null) {
                OutlinedButton(
                    onClick = {
                        onCount(AggregationDefinition(
                            id = newAggregationId(),
                            label = "Record count",
                            bucket = AggregationBucket.NONE,
                            bucketField = countField.path,
                            metric = AggregationMetric.VALUE_COUNT,
                            metricField = countField.path,
                        ))
                    },
                    contentPadding = compactButtonPadding,
                    shape = squaredButtonShape,
                    modifier = Modifier.height(resultToolbarButtonHeight).handPointer(),
                ) { Text("Count records", style = MaterialTheme.typography.labelMedium) }
            }
        }
    }
}

private class AggregationDraft(
    label: String,
    bucket: AggregationBucket,
    bucketField: String,
    metric: AggregationMetric,
    metricField: String,
    dateUnit: DateUnit,
) {
    val label = TextFieldState(label)
    var bucket by mutableStateOf(bucket)
    val bucketField = TextFieldState(bucketField)
    var metric by mutableStateOf(metric)
    val metricField = TextFieldState(metricField)
    var dateUnit by mutableStateOf(dateUnit)
}

private fun defaultDraft(fields: List<AggregationField>): AggregationDraft {
    val firstPath = fields.firstOrNull()?.path.orEmpty()
    return AggregationDraft(
        label = "",
        bucket = AggregationBucket.NONE,
        bucketField = firstPath,
        metric = AggregationMetric.VALUE_COUNT,
        metricField = firstPath,
        dateUnit = DateUnit.Days,
    )
}

private fun draftFromDefinition(
    definition: AggregationDefinition,
    fields: List<AggregationField>,
): AggregationDraft {
    val fieldPaths = fields.map { it.path }
    val fallback = fieldPaths.firstOrNull().orEmpty()
    val metricField = if (definition.metricField in fieldPaths) definition.metricField else fallback
    val bucketField = if (definition.bucketField in fieldPaths) definition.bucketField else fallback
    return AggregationDraft(
        label = definition.label,
        bucket = definition.bucket,
        bucketField = if (bucketField.isBlank()) metricField else bucketField,
        metric = definition.metric,
        metricField = if (metricField.isBlank()) bucketField else metricField,
        dateUnit = definition.dateUnit,
    )
}

@Composable
private fun AggregateTopBar(
    limitField: TextFieldState,
    validLimit: Boolean,
    hasFilter: Boolean,
    onFilterClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Record limit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            CompactTextField(
                state = limitField,
                placeholder = "500",
                accessibilityLabel = "Record limit",
                isError = !validLimit,
                modifier = Modifier.width(72.dp),
            )
            Spacer(modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = onFilterClick,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                shape = squaredButtonShape,
                border = BorderStroke(
                    1.dp,
                    if (hasFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = if (hasFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                modifier = Modifier.height(28.dp).handPointer(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Filled.FilterAlt, contentDescription = "Filter", modifier = Modifier.size(12.dp))
                    Text("Filter", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (!validLimit) {
            Text(aggregationLimitHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun AggregateBuilderDialog(
    fields: List<AggregationField>,
    draft: AggregationDraft,
    editingId: String?,
    onDismiss: () -> Unit,
    onSave: (AggregationDefinition) -> Unit,
) {
    val availableBuckets = remember(fields) {
        AggregationBucket.entries.filter { bucket ->
            bucket == AggregationBucket.NONE || fields.any { bucket.supports(it.definition) }
        }
    }
    val availableMetrics = remember(fields) {
        AggregationMetric.entries.filter { metric ->
            fields.any { metric.supports(it.definition) }
        }
    }
    val bucketFieldOptions = remember(draft.bucket, fields) {
        fields.filter { draft.bucket.supports(it.definition) }.map { it.path }
    }
    val metricFieldOptions = remember(draft.metric, fields) {
        fields.filter { draft.metric.supports(it.definition) }.map { it.path }
    }

    LaunchedEffect(availableBuckets, draft.bucket) {
        if (draft.bucket !in availableBuckets && availableBuckets.isNotEmpty()) {
            draft.bucket = availableBuckets.first()
        }
    }
    LaunchedEffect(availableMetrics, draft.metric) {
        if (draft.metric !in availableMetrics && availableMetrics.isNotEmpty()) {
            draft.metric = availableMetrics.first()
        }
    }
    val bucketPath = draft.bucketField.text.toString().trim()
    val metricPath = draft.metricField.text.toString().trim()
    LaunchedEffect(bucketFieldOptions, draft.bucket) {
        if (draft.bucket != AggregationBucket.NONE && bucketPath !in bucketFieldOptions && bucketFieldOptions.isNotEmpty()) {
            draft.bucketField.setTextAndPlaceCursorAtEnd(bucketFieldOptions.first())
        }
    }
    LaunchedEffect(metricFieldOptions) {
        if (metricPath !in metricFieldOptions && metricFieldOptions.isNotEmpty()) {
            draft.metricField.setTextAndPlaceCursorAtEnd(metricFieldOptions.first())
        }
    }
    val bucketUnits = remember(fields, bucketPath) {
        dateHistogramUnits(fields.firstOrNull { it.path == bucketPath }?.definition)
    }
    LaunchedEffect(bucketUnits, draft.bucket) {
        if (draft.bucket == AggregationBucket.DATE_HISTOGRAM && draft.dateUnit !in bucketUnits) {
            bucketUnits.lastOrNull()?.let { draft.dateUnit = it }
        }
    }

    val metricFieldValid = metricPath in metricFieldOptions
    val bucketFieldValid = draft.bucket == AggregationBucket.NONE || bucketPath in bucketFieldOptions
    val canSave = metricFieldValid && bucketFieldValid &&
        (draft.bucket != AggregationBucket.DATE_HISTOGRAM || draft.dateUnit in bucketUnits)

    ModalSurface(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .padding(14.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (editingId == null) "Build aggregation" else "Edit aggregation",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp).handPointer()) {
                    Icon(Icons.Filled.Close, contentDescription = "Close aggregation builder")
                }
            }
            if (fields.isEmpty()) {
                Text(
                    "No fields available for aggregation.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactTextField(
                        state = draft.label,
                        label = "Label",
                        placeholder = "Optional name",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val stacked = maxWidth < 450.dp
                        val typeWidth = if (stacked) maxWidth else 176.dp
                        val fieldWidth = if (stacked) maxWidth else maxWidth - typeWidth - 8.dp
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompactDropdown(
                                    label = "Bucket",
                                    selection = draft.bucket.label,
                                    options = availableBuckets.map { it.label },
                                    onSelect = { selected ->
                                        availableBuckets.firstOrNull { it.label == selected }?.let { draft.bucket = it }
                                    },
                                    modifier = Modifier.width(typeWidth),
                                )
                                if (draft.bucket != AggregationBucket.NONE) {
                                    PathPicker(
                                        label = "Bucket field",
                                        state = draft.bucketField,
                                        options = bucketFieldOptions,
                                        modifier = Modifier.width(fieldWidth),
                                        isError = !bucketFieldValid,
                                    )
                                }
                            }
                            if (draft.bucket == AggregationBucket.DATE_HISTOGRAM && bucketUnits.isNotEmpty()) {
                                CompactDropdown(
                                    label = "Unit",
                                    selection = formatDateUnit(draft.dateUnit),
                                    options = bucketUnits.map(::formatDateUnit),
                                    onSelect = { selected ->
                                        bucketUnits.firstOrNull { formatDateUnit(it) == selected }?.let { draft.dateUnit = it }
                                    },
                                    modifier = Modifier.width(typeWidth),
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompactDropdown(
                                    label = "Metric",
                                    selection = draft.metric.label,
                                    options = availableMetrics.map { it.label },
                                    onSelect = { selected ->
                                        availableMetrics.firstOrNull { it.label == selected }?.let { draft.metric = it }
                                    },
                                    modifier = Modifier.width(typeWidth),
                                )
                                PathPicker(
                                    label = "Metric field",
                                    state = draft.metricField,
                                    options = metricFieldOptions,
                                    modifier = Modifier.width(fieldWidth),
                                    isError = !metricFieldValid,
                                )
                            }
                            if (!metricFieldValid || !bucketFieldValid) {
                                Text(
                                    "Enter a field name or select one from the list.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(modifier = Modifier.weight(1f))
                ModalSecondaryButton(label = "Cancel", onClick = onDismiss)
                ModalPrimaryButton(
                    label = if (editingId == null) "Add" else "Update",
                    enabled = canSave,
                    onClick = {
                        val bucketText = draft.bucketField.text.toString()
                        val metricField = draft.metricField.text.toString().ifBlank { bucketText }.trim()
                        val bucketField = if (draft.bucket == AggregationBucket.NONE) metricField else bucketText.trim()
                        val definition = AggregationDefinition(
                            id = editingId ?: newAggregationId(),
                            label = draft.label.text.toString().trim(),
                            bucket = draft.bucket,
                            bucketField = bucketField,
                            metric = draft.metric,
                            metricField = metricField,
                            dateUnit = draft.dateUnit,
                        )
                        onSave(definition)
                    },
                )
            }
        }
    }
}

private fun formatDateUnit(unit: DateUnit): String {
    val lower = unit.name.lowercase()
    return lower.replaceFirstChar { it.uppercase() }
}

@Composable
private fun CompactDropdown(
    label: String,
    selection: String,
    options: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            DesktopSelectButton(
                text = selection.ifBlank { "Select…" },
                description = label,
                expanded = expanded,
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = options.isNotEmpty(),
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option, style = MaterialTheme.typography.bodySmall) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactTextField(
    state: TextFieldState,
    label: String? = null,
    placeholder: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    accessibilityLabel: String? = label,
    isError: Boolean = false,
) {
    val shape = MaterialTheme.shapes.small
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (label != null) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        Surface(
            shape = shape,
            color = colors.surface,
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .height(inputMinHeight)
                .border(1.dp, if (isError) colors.error else colors.outline.copy(alpha = 0.4f), shape),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(inputMinHeight)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    BasicTextField(
                        state = state,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.onSurface),
                        modifier = Modifier.fillMaxWidth().semantics { accessibilityLabel?.let { contentDescription = it } },
                    )
                    if (state.text.isBlank() && placeholder != null) {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (trailing != null) {
                    trailing()
                }
            }
        }
    }
}

@Composable
private fun PathPicker(
    label: String,
    state: TextFieldState,
    options: List<String>,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        CompactTextField(
            state = state,
            label = label,
            modifier = Modifier.fillMaxWidth(),
            isError = isError,
            trailing = {
                IconButton(
                    onClick = { expanded = true },
                    modifier = Modifier.size(22.dp).handPointer(),
                ) {
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = "Choose ${label.lowercase()}", modifier = Modifier.size(16.dp))
                }
            },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, offset = DpOffset(0.dp, 4.dp)) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option, style = MaterialTheme.typography.bodySmall) },
                    onClick = {
                        expanded = false
                        state.setTextAndPlaceCursorAtEnd(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun AggregationDefinitionRow(
    definition: AggregationDefinition,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val detail = formatDefinitionDetail(definition)
                Text(definition.label.ifBlank { detail }, style = MaterialTheme.typography.labelMedium)
                if (definition.label.isNotBlank()) Text(
                    detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(28.dp).handPointer()) {
                Icon(Icons.Filled.Edit, contentDescription = "Edit aggregation", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp).handPointer()) {
                Icon(Icons.Filled.Close, contentDescription = "Remove aggregation", modifier = Modifier.size(16.dp))
            }
        }
    }
}

private fun formatDefinitionDetail(definition: AggregationDefinition): String {
    val metricPart = "${definition.metric.label} ${definition.metricField}".trim()
    return when (definition.bucket) {
        AggregationBucket.NONE -> metricPart
        AggregationBucket.DATE_HISTOGRAM -> {
            val unit = definition.dateUnit.name.lowercase().replaceFirstChar { it.uppercase() }
            "Group ${definition.bucketField} by $unit | $metricPart"
        }
        AggregationBucket.ENUM_VALUES -> "Group ${definition.bucketField} | $metricPart"
        AggregationBucket.TYPES -> "Group ${definition.bucketField} types | $metricPart"
    }
}

@Composable
private fun AggregationResults(
    results: Map<String, IsAggregationResponse>,
    status: String?,
    showEmptyPrompt: Boolean,
    showCharts: Boolean,
    onToggleCharts: () -> Unit,
    modifier: Modifier,
) {
    val hasCharts = remember(results) {
        results.values.any { aggregation ->
            when (aggregation) {
                is DateHistogramResponse<*> -> aggregation.buckets.hasChartValues()
                is EnumValuesResponse<*> -> aggregation.buckets.hasChartValues()
                is TypesResponse<*> -> aggregation.buckets.hasChartValues()
                else -> false
            }
        }
    }
    val singleResult = results.entries.singleOrNull()
    Column(modifier.fillMaxWidth()) {
        Column(Modifier.padding(panelPadding), verticalArrangement = Arrangement.spacedBy(sectionSpacing)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(rowSpacing)) {
                Text(
                    status ?: "Results",
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (results.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                )
                if (hasCharts) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides resultToolbarButtonHeight) {
                        OutlinedButton(
                            onClick = onToggleCharts,
                            contentPadding = tightButtonPadding,
                            shape = squaredButtonShape,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                            modifier = Modifier.height(resultToolbarButtonHeight),
                        ) {
                            Text(if (showCharts) "Hide charts" else "Show charts", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            if (showEmptyPrompt) {
                Text("Run the aggregation to see results.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (singleResult != null) {
            AggregationResultCard(singleResult.key, singleResult.value, showCharts, fillAvailableHeight = true, modifier = Modifier.weight(1f))
        } else if (results.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(start = panelPadding, end = panelPadding, bottom = panelPadding),
                verticalArrangement = Arrangement.spacedBy(rowSpacing),
            ) {
                results.forEach { (name, aggregation) ->
                    key(name) { AggregationResultCard(name, aggregation, showCharts) }
                }
            }
        }
    }
}

@Composable
private fun AggregationResultCard(
    name: String,
    response: IsAggregationResponse,
    showCharts: Boolean,
    fillAvailableHeight: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val collapsible = !fillAvailableHeight && response.hasMultipleResultRows()
    var expanded by remember(name, collapsible) { mutableStateOf(true) }
    val disclosure = if (collapsible) {
        Modifier
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(
                role = Role.Button,
                onClickLabel = if (expanded) "Collapse result" else "Expand result",
                onClick = { expanded = !expanded },
            )
            .handPointer()
    } else {
        Modifier
    }
    Surface(
        shape = if (fillAvailableHeight) RectangleShape else MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).then(disclosure)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(name, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                if (collapsible) {
                    Icon(
                        if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded) {
                val contentModifier = if (fillAvailableHeight) Modifier.weight(1f) else Modifier
                when (response) {
                    is DateHistogramResponse<*> -> BucketResults(
                        response.reference, response.buckets, showCharts, fillAvailableHeight, contentModifier,
                    )
                    is EnumValuesResponse<*> -> BucketResults(
                        response.reference, response.buckets, showCharts, fillAvailableHeight, contentModifier,
                    )
                    is TypesResponse<*> -> BucketResults(
                        response.reference, response.buckets, showCharts, fillAvailableHeight, contentModifier,
                    )
                    else -> AggregationMetrics(response, fillAvailableHeight, contentModifier)
                }
            }
        }
    }
}

private fun IsAggregationResponse.hasMultipleResultRows(): Boolean = when (this) {
    is DateHistogramResponse<*> -> buckets.size > 1
    is EnumValuesResponse<*> -> buckets.size > 1
    is TypesResponse<*> -> buckets.size > 1
    is StatsResponse<*> -> true
    else -> false
}

@Composable
private fun AggregationMetrics(
    response: IsAggregationResponse,
    fillAvailableHeight: Boolean,
    modifier: Modifier,
) {
    val scrollModifier = if (fillAvailableHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(
        modifier.fillMaxWidth().then(scrollModifier).padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(rowSpacing),
    ) {
        val metrics = remember(response) { metricsForResponse(response) }
        if (metrics.isEmpty()) {
            Text("Unsupported aggregation type.", style = MaterialTheme.typography.bodySmall)
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                metrics.forEach { metric ->
                    Column(
                        modifier = Modifier.widthIn(min = 80.dp).semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(metric.label, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(metric.value.ifBlank { "—" }, style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BucketResults(
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    buckets: List<Bucket<*>>,
    showCharts: Boolean,
    fillAvailableHeight: Boolean,
    modifier: Modifier,
) {
    if (buckets.isEmpty()) {
        Text(
            "No buckets.",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val rows = remember(reference, buckets) {
        buckets.map { bucket -> formatBucketKey(reference, bucket.key) to selectBucketMetrics(bucket) }
    }
    val headings = rows.first().second.map { it.label }
    val statistics = headings.size > 1
    val outsideChartRange = remember(rows) { rows.any { (_, metrics) -> metrics.chartMetric().outsideChartRange } }
    val points = remember(rows, showCharts, outsideChartRange) {
        if (showCharts && !outsideChartRange) rows.mapNotNull { (key, metrics) ->
            val metric = metrics.chartMetric()
            metric.numeric?.let { BucketPoint(key, it, metric.value) }
        }
        else emptyList()
    }
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val listState = rememberLazyListState()
    val heightModifier = if (fillAvailableHeight) Modifier else Modifier.heightIn(max = if (points.size > 1) 412.dp else 232.dp)
    BoxWithConstraints(modifier.fillMaxWidth().then(heightModifier)) {
        val tableWidth = if (statistics) maxWidth.coerceAtLeast(minimumStatisticsTableWidth) else maxWidth
        val scrollTable = tableWidth > maxWidth
        val horizontalScroll = rememberScrollState()
        val tableScroll = horizontalScroll.takeIf { scrollTable }
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().weight(1f, fill = fillAvailableHeight)) {
                LazyColumn(Modifier.fillMaxWidth(), state = listState) {
                    if (outsideChartRange) {
                        item("chart-range") {
                            Text("The chart cannot display these magnitudes. Exact values are available in the table.",
                                Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (points.size > 1) {
                        item("chart") {
                            BucketChart(
                                points = points,
                                metricLabel = rows.first().second.chartMetric().label,
                                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp, bottom = 10.dp),
                            )
                        }
                    }
                    stickyHeader("columns") {
                        BucketResultRow(
                            reference.completeName, headings, tableWidth, tableScroll,
                            Modifier.tableHeaderBand(), header = true,
                        )
                    }
                    items(rows) { (key, metrics) ->
                        BucketResultRow(key, metrics.map { it.value }, tableWidth, tableScroll)
                        HorizontalDivider(color = divider)
                    }
                }
                if (listState.canScrollForward || listState.canScrollBackward) {
                    Box(Modifier.matchParentSize()) {
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(listState),
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                .semantics { contentDescription = "Scroll aggregation rows" },
                        )
                    }
                }
            }
            if (scrollTable && horizontalScroll.maxValue in 1 until Int.MAX_VALUE) {
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(horizontalScroll),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Scroll aggregation columns" },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BucketResultRow(
    key: String,
    values: List<String>,
    tableWidth: Dp,
    scroll: ScrollState?,
    modifier: Modifier = Modifier,
    header: Boolean = false,
) {
    val style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall
    val scrollModifier = if (scroll == null) Modifier else Modifier.horizontalScroll(scroll)
    Row(
        modifier = Modifier.fillMaxWidth().then(modifier).then(scrollModifier).width(tableWidth).heightIn(min = 30.dp)
            .padding(start = 10.dp, end = 16.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val keyWeight = if (values.size == 1) 0.65f else 1.65f
        val valueWeight = if (values.size == 1) 0.35f else 1f
        Text(key, style = style, modifier = Modifier.weight(keyWeight), maxLines = 2, overflow = TextOverflow.Ellipsis)
        values.forEach { value ->
            val cell: @Composable (Modifier) -> Unit = { width ->
                Text(value, style = style, fontFamily = if (header) null else FontFamily.Monospace,
                    textAlign = TextAlign.End, modifier = width, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (!header && value.length > 24) {
                TooltipArea(
                    tooltip = {
                        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                            Text(value, Modifier.widthIn(max = 400.dp).padding(8.dp), style = style, fontFamily = FontFamily.Monospace)
                        }
                    },
                    modifier = Modifier.weight(valueWeight),
                ) { cell(Modifier.fillMaxWidth()) }
            } else cell(Modifier.weight(valueWeight))
        }
    }
}

internal data class BucketMetric(val label: String, val value: String, val numeric: Double?, val outsideChartRange: Boolean = false)

internal fun selectBucketMetrics(bucket: Bucket<*>): List<BucketMetric> {
    val metric = bucket.aggregations.namedAggregations.values.firstOrNull()
        ?: return listOf(countMetric(bucket.count))
    return metricsForResponse(metric).ifEmpty { listOf(BucketMetric("Value", "—", null)) }
}

private fun metricsForResponse(metric: IsAggregationResponse): List<BucketMetric> =
    when (metric) {
        is ValueCountResponse<*> -> listOf(countMetric(metric.value))
        is SumResponse<*> -> listOf(bucketMetric("Sum", metric.reference, metric.value))
        is AverageResponse<*> -> listOf(bucketMetric(averageMetricLabel, metric.reference, metric.value))
        is MinResponse<*> -> listOf(bucketMetric("Min", metric.reference, metric.value))
        is MaxResponse<*> -> listOf(bucketMetric("Max", metric.reference, metric.value))
        is StatsResponse<*> -> listOf(
            countMetric(metric.valueCount),
            bucketMetric("Sum", metric.reference, metric.sum),
            bucketMetric(averageMetricLabel, metric.reference, metric.average),
            bucketMetric("Min", metric.reference, metric.min),
            bucketMetric("Max", metric.reference, metric.max),
        )
        else -> emptyList()
    }

private fun countMetric(count: ULong) = BucketMetric("Count", count.toString(), count.toDouble())

private fun List<BucketMetric>.chartMetric(): BucketMetric =
    firstOrNull { it.label == averageMetricLabel } ?: first()

private fun bucketMetric(
    label: String,
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    value: Any?,
): BucketMetric {
    if (value is Decimal) {
        val exact = value.toString()
        // Bar geometry uses an approximate Double. Keep enough range for an axis that spans both signs.
        val plotValue = exact.toDoubleOrNull()?.takeIf { it.isFinite() && abs(it) <= Double.MAX_VALUE / 2 }
        return BucketMetric(label, exact, plotValue, outsideChartRange = plotValue == null)
    }
    val numeric = when (value) {
        is Number -> value.toDouble()
        is UByte -> value.toDouble()
        is UShort -> value.toDouble()
        is UInt -> value.toDouble()
        is ULong -> value.toDouble()
        else -> null
    }?.takeIf { it.isFinite() }
    return BucketMetric(label, formatAggregationValue(reference, value), numeric)
}

private fun List<Bucket<*>>.hasChartValues(): Boolean {
    var plotted = 0
    for (bucket in this) {
        val metric = selectBucketMetrics(bucket).chartMetric()
        if (metric.outsideChartRange) return false
        if (metric.numeric != null) plotted++
    }
    return plotted >= 2
}

private fun formatAggregationValue(
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    value: Any?,
): String {
    return if (value == null) "-" else formatValue(toAnyReference(reference), value)
}

private fun formatBucketKey(
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    key: Any?,
): String {
    return if (key == null) "-" else formatValue(toAnyReference(reference), key)
}

private fun newAggregationId(): String {
    return "agg-${Random.nextInt().toUInt().toString(16)}"
}

@Suppress("UNCHECKED_CAST")
private fun toAnyReference(
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
): IsPropertyReference<Any, IsPropertyDefinition<Any>, *> {
    return reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
}
