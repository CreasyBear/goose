package com.noop.ui.designsystem

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.domain.GooseChartColorRole

internal const val LIVE_WAVEFORM_TAG = "goose_live_waveform"
internal const val GOOSE_SPARKLINE_TAG = "goose_sparkline"

/** A chart colour role's ink in [tokens]; a recovery role takes the band colour of [recoveryValue] when it has one. */
internal fun chartRoleColor(role: GooseChartColorRole, tokens: GooseTokens, recoveryValue: Double? = null): Color = when (role) {
    GooseChartColorRole.PRIMARY -> tokens.contentPrimary
    GooseChartColorRole.SECONDARY -> tokens.contentSecondary
    GooseChartColorRole.RECOVERY -> if (recoveryValue != null) tokens.forRecovery(recoveryValue) else tokens.signalRecoveryHigh
    GooseChartColorRole.RECOVERY_MID -> tokens.signalRecoveryMid
    GooseChartColorRole.STRAIN -> tokens.signalStrain
    GooseChartColorRole.SLEEP -> tokens.signalSleep
    GooseChartColorRole.LAB -> tokens.signalLabActive
    GooseChartColorRole.WARNING -> tokens.signalWarning
    GooseChartColorRole.DEEP -> tokens.stageDeep
    GooseChartColorRole.REM -> tokens.stageRem
    GooseChartColorRole.LIGHT -> tokens.stageLight
    GooseChartColorRole.AWAKE -> tokens.stageAwake
    GooseChartColorRole.UNSCORED -> tokens.stageUnscored
    GooseChartColorRole.NEUTRAL -> tokens.trackTrace
}

/**
 * A live trace drawn by GoosePlot: the last [capacity] samples on a rolling domain, the newest always at the right edge,
 * on [range] or, without one, the shown samples' own extent.
 *
 * Energy: [samples] is read here, during this trace's own composition, so the caller hands a lambda that reads its state
 * (`{ trace.value }`) instead of reading it itself. A new batch then recomposes this trace and nothing above it; with no
 * new batch nothing recomposes and nothing is drawn again. There is no frame clock, no timer and no animation.
 */
@Composable
fun GooseLiveWaveform(
    samples: () -> List<Float>,
    color: Color,
    spoken: String,
    capacity: Int,
    modifier: Modifier = Modifier,
    range: ClosedFloatingPointRange<Float>? = null,
    height: Dp = 96.dp,
) {
    val shown = samples()
    val spec = remember(shown, color, spoken, capacity, range, height) { liveWaveformPlotSpec(shown, capacity, range, color, height, spoken) }
    GoosePlot(spec, twin = {}, modifier = modifier.fillMaxWidth().testTag(LIVE_WAVEFORM_TAG), send = {})
}

/**
 * A live trace as a GoosePlot line: the window holds the last [capacity] samples, sample k of the window at instant k
 * (the domain is the window, `0 .. capacity − 1`), so the newest reading is always at the right edge and the trace rolls
 * left as samples arrive; a short history sits right-aligned. A non-finite sample is a break. The scale is [range], or
 * the window's own extent (a flat window spans one unit). No scrub, no ruler: it is read, not inspected.
 */
internal fun liveWaveformPlotSpec(
    samples: List<Float>,
    capacity: Int,
    range: ClosedFloatingPointRange<Float>?,
    color: Color,
    height: Dp,
    spoken: String,
): PlotSpec {
    val window = capacity.coerceAtLeast(2)
    val shown = samples.takeLast(window)
    val first = (window - shown.size).toLong()
    val finite = shown.filter { it.isFinite() }
    val low = (range?.start ?: finite.minOrNull() ?: 0f).toDouble()
    val high = (range?.endInclusive ?: finite.maxOrNull() ?: 1f).toDouble()
    return PlotSpec(
        mode = PlotSpec.Mode.Line,
        domain = 0L..(window - 1).toLong(),
        lanes = listOf(
            PlotSpec.Lane(
                id = "trace",
                signal = Signal.Neutral,
                samples = shown.mapIndexed { i, v -> PlotSpec.Sample(first + i, v.takeIf { it.isFinite() }?.toDouble()) },
                colorOverride = color,
            ),
        ),
        spoken = spoken,
        id = LIVE_WAVEFORM_TAG,
        values = if (high > low) low..high else low..(low + 1.0),
        height = height,
        scrubEnabled = false,
        axisLabels = false,
    )
}
