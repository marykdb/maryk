package io.maryk.app.ui.aggregate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.patrykandpatrick.vico.multiplatform.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.multiplatform.cartesian.Zoom
import com.patrykandpatrick.vico.multiplatform.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.multiplatform.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.multiplatform.cartesian.data.CartesianChartModel
import com.patrykandpatrick.vico.multiplatform.cartesian.data.CartesianLayerRangeProvider
import com.patrykandpatrick.vico.multiplatform.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.multiplatform.cartesian.data.ColumnCartesianLayerModel
import com.patrykandpatrick.vico.multiplatform.cartesian.decoration.HorizontalLine
import com.patrykandpatrick.vico.multiplatform.cartesian.layer.ColumnCartesianLayer
import com.patrykandpatrick.vico.multiplatform.cartesian.layer.rememberColumnCartesianLayer
import com.patrykandpatrick.vico.multiplatform.cartesian.marker.CartesianMarker
import com.patrykandpatrick.vico.multiplatform.cartesian.marker.CartesianMarkerController
import com.patrykandpatrick.vico.multiplatform.cartesian.marker.DefaultCartesianMarker
import com.patrykandpatrick.vico.multiplatform.cartesian.marker.Interaction
import com.patrykandpatrick.vico.multiplatform.cartesian.marker.rememberDefaultCartesianMarker
import com.patrykandpatrick.vico.multiplatform.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.multiplatform.cartesian.rememberFadingEdges
import com.patrykandpatrick.vico.multiplatform.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.multiplatform.common.DrawingContext
import com.patrykandpatrick.vico.multiplatform.common.Fill
import com.patrykandpatrick.vico.multiplatform.common.Insets
import com.patrykandpatrick.vico.multiplatform.common.component.LineComponent
import com.patrykandpatrick.vico.multiplatform.common.component.rememberLineComponent
import com.patrykandpatrick.vico.multiplatform.common.component.rememberShapeComponent
import com.patrykandpatrick.vico.multiplatform.common.component.rememberTextComponent
import com.patrykandpatrick.vico.multiplatform.common.data.ExtraStore
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

internal data class BucketPoint(val label: String, val value: Double, val exactValue: String)

private val isoDayLabel = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

@Composable
internal fun BucketChart(points: List<BucketPoint>, metricLabel: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, shape = RoundedCornerShape(6.dp), color = colors.surfaceContainerLow) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            val compact = maxWidth < 440.dp
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(metricLabel, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                BucketPlot(
                    points,
                    metricLabel,
                    compact,
                    Modifier.fillMaxWidth().height(if (compact) 160.dp else 184.dp)
                        .semantics {
                            contentDescription = "Aggregation chart"
                            stateDescription = "$metricLabel, ${points.size} groups"
                        },
                )
            }
        }
    }
}

@Composable
private fun BucketPlot(points: List<BucketPoint>, metricLabel: String, compact: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val labels = remember(points) {
        val year = points.first().label.take(4)
        val shareYear = points.all { it.label.startsWith(year) && isoDayLabel.matches(it.label) }
        points.map { point ->
            when {
                shareYear -> point.label.drop(5)
                point.label.length > 15 -> "${point.label.take(10)}…${point.label.takeLast(4)}"
                else -> point.label
            }
        }
    }
    val scale = remember(points) { BucketPlotScale(points) }
    val model = remember(points, scale) {
        CartesianChartModel(ColumnCartesianLayerModel.build { series(points.map { it.value / scale.factor }) })
    }
    val range = remember(scale) { CartesianLayerRangeProvider.fixed(minY = scale.min, maxY = scale.max) }
    val grid = rememberLineComponent(Fill(colors.outlineVariant.copy(alpha = 0.66f)))
    val baseline = rememberLineComponent(Fill(colors.outline.copy(alpha = 0.7f)))
    val zero = remember(baseline) { HorizontalLine(y = { 0.0 }, line = baseline) }
    val labelStyle = typography.labelSmall.copy(color = colors.onSurfaceVariant, fontWeight = FontWeight.Normal)
    val xLabel = rememberTextComponent(labelStyle, padding = Insets(horizontal = 5.dp, vertical = 5.dp))
    val yLabel = rememberTextComponent(labelStyle, padding = Insets(end = 8.dp))
    val axisNumber = remember(scale) {
        val decimal = CartesianValueFormatter.decimal(decimalCount = 3)
        CartesianValueFormatter { context, value, position ->
            if (scale.exponent == 0) decimal.format(context, value, position)
            else scale.formatAxis(value)
        }
    }
    val xFormatter = remember(labels) {
        CartesianValueFormatter { _, value, _ -> labels.getOrNull(value.toInt()) ?: "—" }
    }
    val yItems = remember(scale) { VerticalAxis.ItemPlacer.step(step = { scale.step }) }
    val columns = remember(colors.primary, colors.surfaceContainerLow) {
        val tip = colors.primary
        val base = lerp(tip, colors.surfaceContainerLow, 0.27f)
        val positive = BucketColumn(
            Fill(Brush.verticalGradient(listOf(tip, base))),
            RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp),
        )
        val negative = BucketColumn(
            Fill(Brush.verticalGradient(listOf(base, tip))),
            RoundedCornerShape(bottomStart = 3.dp, bottomEnd = 3.dp),
        )
        object : ColumnCartesianLayer.ColumnProvider {
            override fun getColumn(entry: ColumnCartesianLayerModel.Entry, seriesIndex: Int, extraStore: ExtraStore) =
                if (entry.y < 0) negative else positive

            override fun getWidestSeriesColumn(seriesIndex: Int, extraStore: ExtraStore) = positive
        }
    }
    val marker = rememberBucketMarker(points, metricLabel)
    val markerController = remember { BucketMarkerController() }
    val initialZoom = remember(compact) {
        // Fit typical results on a narrow panel while keeping dense results scrollable.
        Zoom.max(Zoom.fixed(if (compact) 0.42f else 1f), Zoom.Content)
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberColumnCartesianLayer(columnProvider = columns, columnCollectionSpacing = 18.dp, rangeProvider = range),
            startAxis = VerticalAxis.rememberStart(
                line = null, tick = null, label = yLabel, guideline = grid,
                itemPlacer = yItems, valueFormatter = axisNumber,
            ),
            bottomAxis = HorizontalAxis.rememberBottom(
                line = null, tick = null, label = xLabel, guideline = null, valueFormatter = xFormatter,
            ),
            decorations = listOf(zero),
            fadingEdges = rememberFadingEdges(width = 12.dp),
            marker = marker,
            markerController = markerController,
        ),
        model = model,
        modifier = modifier,
        zoomState = rememberVicoZoomState(initialZoom = initialZoom),
    )
}

@Composable
private fun rememberBucketMarker(points: List<BucketPoint>, metricLabel: String): DefaultCartesianMarker {
    val colors = MaterialTheme.colorScheme
    val hint = lerp(colors.surface, colors.onSurface, 0.22f)
    val formatter = remember(points, metricLabel, hint) {
        DefaultCartesianMarker.ValueFormatter { _, targets ->
            val point = targets.firstOrNull()?.let { points.getOrNull(it.x.toInt()) }
            if (point == null) "" else buildAnnotatedString {
                withStyle(SpanStyle(color = hint, fontWeight = FontWeight.Normal)) { append(point.label) }
                append('\n')
                append(metricLabel)
                append("  ")
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(point.exactValue) }
            }
        }
    }
    val dot = rememberShapeComponent(
        fill = Fill(colors.surfaceContainerLow), shape = CircleShape,
        strokeFill = Fill(colors.primary), strokeThickness = 2.dp,
    )
    return rememberDefaultCartesianMarker(
        label = rememberTextComponent(
            style = MaterialTheme.typography.labelMedium.copy(color = colors.surface, fontWeight = FontWeight.SemiBold),
            lineCount = 3,
            padding = Insets(horizontal = 10.dp, vertical = 6.dp),
            margins = Insets(vertical = 5.dp),
            background = rememberShapeComponent(Fill(colors.onSurface), RoundedCornerShape(5.dp)),
        ),
        valueFormatter = formatter,
        labelPosition = DefaultCartesianMarker.LabelPosition.AroundPoint,
        guideline = rememberLineComponent(Fill(colors.primary.copy(alpha = 0.4f))),
        indicator = remember(dot) { { dot } },
        indicatorSize = 8.dp,
    )
}

private class BucketMarkerController : CartesianMarkerController {
    private var hovering = false
    override val acceptsLongPress = false
    override val lock = CartesianMarkerController.Lock.Position

    override fun shouldShowMarker(interaction: Interaction, targets: List<CartesianMarker.Target>): Boolean =
        when (interaction) {
            is Interaction.Enter -> true.also { hovering = true }
            is Interaction.Exit -> interaction.isInBounds.also { hovering = it }
            is Interaction.Release, is Interaction.Tap -> hovering
            else -> true
        }
}

private class BucketColumn(fill: Fill, shape: RoundedCornerShape) : LineComponent(fill, 18.dp, shape) {
    override fun drawVertical(context: DrawingContext, x: Float, top: Float, bottom: Float, thicknessFactor: Float) {
        // Vico scales slot and bar widths together. Cap the bars so sparse results retain breathing room.
        super.drawVertical(context, x, top, bottom, thicknessFactor.coerceAtMost(2f))
    }
}

private class BucketPlotScale(points: List<BucketPoint>) {
    private val magnitude = points.maxOf { abs(it.value) }
    val exponent = if (magnitude in 0.01..1e9 || magnitude == 0.0) 0 else
        floor(log10(magnitude)).toInt().coerceAtLeast(-308)
    val factor = 10.0.pow(exponent)
    private val low = minOf(0.0, points.minOf { it.value / factor })
    private val high = maxOf(0.0, points.maxOf { it.value / factor })
    private val rawStep = if (low == high) 0.25 else (high - low) / 4
    private val stepMagnitude = 10.0.pow(floor(log10(rawStep)))
    val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it * stepMagnitude >= rawStep } * stepMagnitude
    val min = floor(low / step) * step
    val max = if (low == high) 1.0 else ceil(high / step) * step

    fun formatAxis(value: Double): String {
        if (value == 0.0) return "0"
        val shift = floor(log10(abs(value))).toInt()
        val mantissa = round(value / 10.0.pow(shift) * 1000) / 1000
        return "${mantissa.toString().removeSuffix(".0")}e${exponent + shift}"
    }
}
