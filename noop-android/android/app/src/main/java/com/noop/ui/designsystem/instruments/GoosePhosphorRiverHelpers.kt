package com.noop.ui.designsystem.instruments

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Display mode for [GoosePhosphorRiver]. */
enum class PhosphorRiverMode { Overlay, StackedLanes }

/** One PK curve inside [GoosePhosphorRiver]. `x` is logical day hour (`0..24`), `y` is raw level; `null` breaks curve. */
@Immutable
data class PhosphorCurveSpec(
    val id: String,
    val label: String,
    val readout: String,
    val color: Color,
    val samples: List<Pair<Float, Float?>>,
    val peakCeilingFraction: Float = 0.90f,
    val isSteadyBackground: Boolean = false,
)

/** Immutable spec for Core-21 Instrument 2 — **GoosePhosphorRiver**. */
@Immutable
data class PhosphorRiverSpec(
    val id: String,
    val spoken: String,
    val mode: PhosphorRiverMode = PhosphorRiverMode.Overlay,
    val curves: List<PhosphorCurveSpec>,
    val domainEndHour: Float = 24f,
    val nowHour: Float? = 22.5f,
    val nowLabel: String = "NOW",
    val nowAxisLabel: String = "",
    val bedHour: Float? = null,
    val bedLabel: String = "",
    val bedAxisLabel: String = "",
    val gapStartHour: Float? = null,
    val gapEndHour: Float? = null,
    val gapTag: String = "",
    val showLegend: Boolean = true,
    val axisTicks: List<Pair<Float, String>> = listOf(2f to "06:00", 8f to "12:00", 14f to "18:00"),
    val height: Dp = 196.dp,
    val fullBleed: Boolean = false,
    val maxFocusedCurves: Int = 4,
    val omittedSummary: String? = null,
    val whisperOmittedCurves: Boolean = false,
)

/** Breaks zero-level ghost baselines (and <=0.5% floor traces) so zero phantom line rides the floor. */
internal fun suppressZeroGhostBaseline(curve: PhosphorCurveSpec, epsilon: Float = 1e-6f): List<Pair<Float, Float?>> {
    if (curve.isSteadyBackground) return curve.samples
    val maxVal = curve.samples.mapNotNull { it.second }.filter { it.isFinite() && it > 0f }.maxOrNull() ?: 0f
    val floor = maxOf(epsilon, maxVal * 0.005f)
    return curve.samples.map { (h, v) -> h to v?.takeIf { it > floor && it.isFinite() } }
}

private fun focusPriorityScore(curve: PhosphorCurveSpec): Int {
    val key = "${curve.id} ${curve.label}".lowercase()
    return when {
        "caffeine" in key -> 0
        "bpc" in key -> 1
        "sema" in key && "oral" !in key -> 2
        "melatonin" in key || "meler" in key -> 3
        "sema" in key -> 4
        else -> 10
    }
}

/**
 * Selects up to [maxFocusedCurves] luminous curves for clean focus (prioritizing Doop's canonical quartet:
 * Caffeine, BPC-157, Sema, Melatonin ER) and returns `(focused, omitted)` preserving caller order among omitted.
 */
internal fun selectFocusedPhosphorCurves(
    curves: List<PhosphorCurveSpec>,
    maxFocusedCurves: Int,
): Pair<List<PhosphorCurveSpec>, List<PhosphorCurveSpec>> {
    if (maxFocusedCurves <= 0 || curves.size <= maxFocusedCurves) return curves to emptyList()
    val focusedIds = curves
        .withIndex()
        .sortedWith(
            compareBy<IndexedValue<PhosphorCurveSpec>> { focusPriorityScore(it.value) }
                .thenByDescending { iv -> iv.value.samples.count { it.second != null && it.second!! > 0f } }
                .thenBy { iv -> iv.index },
        )
        .take(maxFocusedCurves)
        .map { it.index }
        .toSet()
    val focused = curves.filterIndexed { index, _ -> index in focusedIds }
    val omitted = curves.filterIndexed { index, _ -> index !in focusedIds }
    return focused to omitted
}
