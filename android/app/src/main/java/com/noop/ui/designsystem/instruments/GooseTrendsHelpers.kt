package com.noop.ui.designsystem.instruments

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTokens

/** One per-compound exposure curve inside [TrendsExposureLaneSpec]. */
@Immutable
data class TrendsExposureSeries(
    val color: Color,
    val values: List<Float?>,
    val dimmed: Boolean = false,
)

/** Continuous PK exposure lane rendered uninterrupted across wearable strap gaps. */
@Immutable
data class TrendsExposureLaneSpec(
    val id: String,
    val label: String,
    val subtitle: String,
    val color: Color,
    val values: List<Float>,
    val missedIndex: Int? = null,
    val missedExpectedValues: List<Pair<Int, Float>>? = null,
    val series: List<TrendsExposureSeries> = emptyList(),
)

/** One biometric lane with explicit Y bounds, 30d IQR ribbon band, raw daily dots, and smooth ribbon. */
@Immutable
data class TrendsBiometricLaneSpec(
    val id: String,
    val label: String,
    val valueLabel: String,
    val color: Color,
    val minBound: Float,
    val maxBound: Float,
    val iqrLow: Float? = null,
    val iqrHigh: Float? = null,
    val rawPoints: List<Float?>,
    val smoothPoints: List<Float?>,
    val iqrLowPoints: List<Float?>? = null,
    val iqrHighPoints: List<Float?>? = null,
)

/** Vertical substance overlay bar behind biometric lanes. */
@Immutable
data class TrendsOverlayBarSpec(
    val dayIndex: Int,
    val color: Color,
    val alpha: Float = 0.09f,
)

/** Explicit labeled gap strip drawn across biometric lanes only (never interrupts Exposure lane). */
@Immutable
data class TrendsGapSpec(
    val startIndex: Int,
    val endIndex: Int = startIndex,
    val label: String = "",
)

/** Pure immutable spec for Core-21 Instrument 3 — **GooseTrendsCanvas**. */
@Immutable
data class TrendsCanvasSpec(
    val id: String,
    val spoken: String,
    val dayCount: Int,
    val exposure: TrendsExposureLaneSpec,
    val biometrics: List<TrendsBiometricLaneSpec>,
    val measuredMask: List<Boolean> = List(dayCount.coerceAtLeast(0)) { true },
    val gaps: List<TrendsGapSpec> = emptyList(),
    val overlayBars: List<TrendsOverlayBarSpec> = emptyList(),
    val playheadIndex: Int? = null,
    val startLabel: String = "",
    val playheadLabel: String = "",
    val endLabel: String = "",
    val height: Dp = 248.dp,
    val fullBleed: Boolean = false,
    val showLegendFooter: Boolean = true,
    val legendText: String = "Daily · Mean · 30d IQR",
    val gapFooterText: String? = null,
)

/** The colour of a vital's lane. A compound is never asked here: its colour is its place (`GooseCompoundColors`). */
fun GooseTokens.trendsSemanticColor(laneId: String): Color {
    val key = laneId.lowercase()
    return when {
        "hrv" in key -> sigOxygen
        "recovery" in key -> sigMint
        "sleep" in key -> sigSleep
        "rhr" in key || "resting" in key -> sigSilver
        "spo2" in key -> sigYellow
        else -> sigOxygen
    }
}

/** Applies explicit `measuredMask` so unmeasured days are NEVER bridged in biometric lanes. */
internal fun applyMeasuredMask(values: List<Float?>, measuredMask: List<Boolean>): List<Float?> =
    values.mapIndexed { idx, v -> if (measuredMask.getOrElse(idx) { true }) v else null }

/** Returns contiguous unmeasured index spans derived from `measuredMask`. */
internal fun unmeasuredMaskSpans(measuredMask: List<Boolean>): List<IntRange> {
    val spans = mutableListOf<IntRange>()
    var start: Int? = null
    measuredMask.forEachIndexed { idx, measured ->
        if (!measured && start == null) start = idx
        else if (measured && start != null) {
            spans.add(start!! until idx)
            start = null
        }
    }
    if (start != null) spans.add(start!!..measuredMask.lastIndex)
    return spans
}
