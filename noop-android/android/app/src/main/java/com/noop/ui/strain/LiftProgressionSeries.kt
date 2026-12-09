package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.YAxisDomain

/** The lift trace as one shared series: dots on every session, the Theil-Sen trend as a dashed overlay on the same axes. */
internal fun liftProgressionSeries(model: ExerciseProgressionChartModel): GooseChartSeries {
    val pts = model.points
    // Sessions are spaced by date, not evenly: each point owns the span out to the midpoint of its neighbours so a tap finds the nearest one.
    val points = pts.mapIndexed { i, p ->
        val prev = pts.getOrNull(i - 1)?.xFraction
        val next = pts.getOrNull(i + 1)?.xFraction
        ChartPoint(
            xKey = p.day, xFraction = p.xFraction.toDouble(), epochS = p.startTs, value = p.value,
            startFraction = if (prev == null) 0.0 else (prev + p.xFraction) / 2.0,
            endFraction = if (next == null) 1.0 else (p.xFraction + next) / 2.0,
        )
    }
    val trend = if (model.trendUnclear || model.trendFirstValue == null || model.trendLastValue == null || pts.size < 2) emptyList()
    else listOf(ChartOverlaySeries(
        id = "trend", label = "Trend", colorRole = GooseChartColorRole.LAB, dashed = true,
        points = listOf(
            ChartPoint(xKey = "trend-first", xFraction = pts.first().xFraction.toDouble(), value = model.trendFirstValue),
            ChartPoint(xKey = "trend-last", xFraction = pts.last().xFraction.toDouble(), value = model.trendLastValue),
        ),
    ))
    return GooseChartSeries(
        datasetKey = DatasetKey("strength", "lift_progression", model.selectedExerciseId ?: "none", model.isVolume.toString(), pts.hashCode().toLong()),
        kicker = model.metricHeading,
        title = model.selectedTitle,
        unit = model.unitSuffix,
        markStyle = ChartMarkStyle.LINE_WITH_DOTS,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        overlaySeries = trend,
        explicitYDomain = YAxisDomain(model.minValue, maxOf(model.maxValue, model.minValue + 1.0)),
        explicitYTicks = listOf(model.maxValue, (model.minValue + model.maxValue) * 0.5, model.minValue),
        valueFormatter = { StrengthSessionHighlightResolver.formatKgValue(it) },
    )
}
