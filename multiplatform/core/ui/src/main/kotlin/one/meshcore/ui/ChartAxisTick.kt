package one.meshcore.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

data class ChartAxisTick(val fraction: Float, val label: String)

private const val AXIS_SPACING_DP = 8
private val GRID_STROKE_DP = 1.dp

const val CHART_GRID_ALPHA = 0.35f

@Composable
fun ChartAxisFrame(
    yLabelsTopToBottom: List<String>,
    xTicks: List<ChartAxisTick>,
    plotHeight: Dp,
    axisColor: Color,
    modifier: Modifier = Modifier,
    plot: @Composable () -> Unit,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(
            modifier = Modifier.height(plotHeight).padding(end = AXIS_SPACING_DP.dp),
            verticalArrangement = if (yLabelsTopToBottom.size <= 1) {
                Arrangement.Center
            } else {
                Arrangement.SpaceBetween
            },
            horizontalAlignment = Alignment.End,
        ) {
            yLabelsTopToBottom.forEach { label ->
                Text(text = label, style = MaterialTheme.typography.labelSmall, color = axisColor)
            }
        }
        Column(Modifier.weight(1f)) {
            Box(Modifier.fillMaxWidth().height(plotHeight)) {
                plot()
            }
            ChartXTickLabels(ticks = xTicks, axisColor = axisColor)
        }
    }
}

@Composable
private fun ChartXTickLabels(ticks: List<ChartAxisTick>, axisColor: Color) {
    Layout(
        content = {
            ticks.forEach { tick ->
                Text(
                    text = tick.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = axisColor,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        },
        modifier = Modifier.fillMaxWidth().padding(top = AXIS_SPACING_DP.dp),
    ) { measurables, constraints ->
        val labels = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val width = constraints.maxWidth
        val spacing = AXIS_SPACING_DP.dp.roundToPx()
        layout(width, labels.maxOfOrNull { it.height } ?: 0) {
            if (labels.isEmpty()) return@layout
            fun clampedLeft(index: Int): Int {
                val placeable = labels[index]
                val preferred = (ticks[index].fraction * width - placeable.width / 2f).roundToInt()
                return preferred.coerceIn(0, (width - placeable.width).coerceAtLeast(0))
            }
            val firstLeft = clampedLeft(0)
            labels[0].place(firstLeft, 0)
            var lastEnd = firstLeft + labels[0].width
            if (labels.size > 1) {
                val lastIndex = labels.lastIndex
                val endLeft = clampedLeft(lastIndex)
                for (index in 1 until lastIndex) {
                    val label = labels[index]
                    val left = clampedLeft(index)
                    if (left >= lastEnd + spacing && left + label.width + spacing <= endLeft) {
                        label.place(left, 0)
                        lastEnd = left + label.width
                    }
                }
                if (endLeft >= lastEnd + spacing) {
                    labels[lastIndex].place(endLeft, 0)
                }
            }
        }
    }
}

fun DrawScope.drawChartGrid(xFractions: List<Float>, yFractions: List<Float>, color: Color) {
    val strokePx = GRID_STROKE_DP.toPx()
    xFractions.forEach { fraction ->
        val x = fraction * size.width
        drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = strokePx)
    }
    yFractions.forEach { fraction ->
        val y = size.height - fraction * size.height
        drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = strokePx)
    }
}

private const val Y_MIDPOINT = 0.5
private const val X_TICK_COUNT = 4

fun metricChartYFraction(value: Double, domainMin: Double, domainMax: Double): Double {
    val span = domainMax - domainMin
    if (span <= 0.0) return Y_MIDPOINT
    return (value - domainMin) / span
}

fun metricChartXTicks(timeStart: Double, timeEnd: Double): List<Double> {
    if (timeEnd - timeStart <= 0.0) return listOf(0.0)
    val divisions = X_TICK_COUNT - 1
    return List(X_TICK_COUNT) { index -> index.toDouble() / divisions.toDouble() }
}

fun metricChartXTickInstants(timeStart: Double, timeEnd: Double): List<Double> {
    val span = timeEnd - timeStart
    return metricChartXTicks(timeStart, timeEnd).map { fraction ->
        if (span <= 0.0) timeStart else timeStart + fraction * span
    }
}

fun metricChartYTicks(domainMin: Double, domainMax: Double): List<Double> {
    if (domainMax - domainMin <= 0.0) return listOf(domainMin)
    return listOf(domainMin, (domainMin + domainMax) / 2.0, domainMax)
}
