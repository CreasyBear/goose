package com.noop.ui.presenter

import com.noop.biohack.captureWindowSec
import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp
import com.noop.core.CoreReaderState
import com.noop.prefs.NoopPrefs
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Root Undo sink provided by [com.noop.ui.GooseRoot] so M4 sheets (like `SleepNight` delete) trigger the single
 * root snackbar / receipt undo host rather than a duplicate screen-local banner.
 */
val LocalGooseShowUndo = staticCompositionLocalOf<((UndoableCommitReceipt) -> Unit)?> { null }

/** Pure monotonic-clock math for BreatheScreen session timer preservation across configuration changes / rotation. */
data class BreatheSessionTimerState(
    val running: Boolean = false,
    val startedAtElapsedRealtimeMs: Long? = null,
    val accumulatedElapsedMs: Long = 0L,
) {
    fun currentElapsedMs(nowElapsedRealtimeMs: Long): Long =
        if (running && startedAtElapsedRealtimeMs != null && nowElapsedRealtimeMs >= startedAtElapsedRealtimeMs) {
            accumulatedElapsedMs + (nowElapsedRealtimeMs - startedAtElapsedRealtimeMs)
        } else {
            accumulatedElapsedMs
        }

    fun startOrResume(nowElapsedRealtimeMs: Long): BreatheSessionTimerState =
        if (running) this else copy(running = true, startedAtElapsedRealtimeMs = nowElapsedRealtimeMs)

    fun pause(nowElapsedRealtimeMs: Long): BreatheSessionTimerState =
        if (!running) this else BreatheSessionTimerState(
            running = false,
            startedAtElapsedRealtimeMs = null,
            accumulatedElapsedMs = currentElapsedMs(nowElapsedRealtimeMs),
        )

    fun reset(): BreatheSessionTimerState = BreatheSessionTimerState()
}

/**
 * Shared state/logic and Core-14 plot/meter builders for M4 Physiology screens
 * (`Recovery`, `Health`, `Stress`, `Breathe`, `Sleep`, `Strain`, `WorkoutDetail`, `PreviousHistory`, `LiveWorkout`).
 */
object PhysiologyPresenter {

    private const val KEY_BREATH_HAPTICS_ENABLED = "biofeedback.breathHapticsEnabled"

    fun breathHapticsEnabled(context: Context): Boolean =
        NoopPrefs.of(context).getBoolean(KEY_BREATH_HAPTICS_ENABLED, true)

    fun setBreathHapticsEnabled(context: Context, enabled: Boolean) {
        NoopPrefs.of(context).edit().putBoolean(KEY_BREATH_HAPTICS_ENABLED, enabled).apply()
    }

    /**
     * Unified `04:00` logical-day UTC epoch bounds `[startSec, endSec)` so Stress curves, workout pins, and meal
     * markers stay aligned after midnight (`00:00..03:59`).
     */
    fun logicalDayEpochBounds(day: LocalDate, zone: ZoneId): Pair<Long, Long> {
        // `captureWindowSec` owns the rollover hour; the presenter asks for the window, it does not restate it.
        val window = captureWindowSec(day, zone)
        return window.first to (window.last + 1L)
    }

    fun buildSleepDeleteUndoReceipt(
        dayKey: String,
        summaryLabel: String,
        receiptId: String,
        /** Null once it is all back, else why not. */
        rollback: suspend () -> String?,
    ): UndoableCommitReceipt {
        val receipt = UndoableCommitReceipt(
            receiptId = receiptId,
            dayKey = dayKey,
            committedAtEpochMs = System.currentTimeMillis(),
            undoWindowMs = 6_000L,
            summaryLabel = summaryLabel,
            insertedDoseIds = emptyList(),
            insertedFoodIds = emptyList(),
        )
        receipt.boundRollback = { _, _ ->
            val refusal = rollback()
            if (refusal == null) {
                CoreReaderState.noteDataChanged()
                IntakeUndoResult.Undone(deletedDoseCount = 0, deletedFoodCount = 0, restoredInventoryCount = 0)
            } else {
                IntakeUndoResult.Failed(refusal)
            }
        }
        return receipt
    }

    fun buildLinePlotSpec(
        id: String,
        spoken: String,
        signal: Signal,
        points: List<Pair<Long, Double?>>,
        valueRange: ClosedFloatingPointRange<Double>,
        axisFormat: PlotSpec.AxisFormat = PlotSpec.AxisFormat.CalendarDays,
        heightDp: Int = 144,
        cursorEpochMs: Long? = null,
        baselineLow: Double? = null,
        baselineHigh: Double? = null,
        markers: List<PlotSpec.VerticalMarker> = emptyList(),
        axisLabels: Boolean = true,
        domainOverride: LongRange? = null,
    ): PlotSpec {
        val domain = domainOverride ?: run {
            val first = points.firstOrNull()?.first ?: System.currentTimeMillis()
            val last = points.lastOrNull()?.first?.coerceAtLeast(first + 60_000L) ?: (first + 60_000L)
            first..last
        }
        val samples = points.map { (ms, v) -> PlotSpec.Sample(ms, v?.takeIf { it.isFinite() }) }
        val bands = if (baselineLow != null && baselineHigh != null && baselineLow.isFinite() && baselineHigh.isFinite()) {
            listOf(
                PlotSpec.EnvelopeBand(
                    points = listOf(
                        PlotSpec.BandPoint(domain.first, baselineLow, baselineHigh),
                        PlotSpec.BandPoint(domain.last, baselineLow, baselineHigh),
                    ),
                    signal = signal,
                    alpha = 0.14f,
                ),
            )
        } else {
            emptyList()
        }
        return PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = domain,
            lanes = listOf(PlotSpec.Lane(id = id, signal = signal, samples = samples, endpoint = true)),
            cursor = cursorEpochMs,
            spoken = spoken,
            id = id,
            values = valueRange,
            height = heightDp.dp,
            axisLabels = axisLabels,
            markers = markers,
            bands = bands,
            axisFormat = axisFormat,
            pinCursorOnRelease = true,
        )
    }

    fun buildStageHypnogramPlotSpec(
        id: String = "sleep_stages",
        spoken: String = "Sleep stages timeline",
        domainMs: LongRange,
        stageSamples: List<PlotSpec.Sample>,
        markers: List<PlotSpec.VerticalMarker> = emptyList(),
        gaps: List<LongRange> = emptyList(),
        cursorEpochMs: Long? = null,
        heightDp: Int = 144,
    ): PlotSpec = PlotSpec(
        mode = PlotSpec.Mode.Stage,
        domain = domainMs,
        lanes = listOf(PlotSpec.Lane(id = id, signal = Signal.Sleep, samples = stageSamples)),
        gaps = gaps,
        cursor = cursorEpochMs,
        spoken = spoken,
        id = id,
        values = 0.0..3.5,
        height = heightDp.dp,
        markers = markers,
        axisFormat = PlotSpec.AxisFormat.Clock24h,
        pinCursorOnRelease = true,
    )

    fun buildProgressMeterSpec(
        fraction: Float,
        signal: Signal,
        spoken: String,
        mode: MeterSpec.Mode = MeterSpec.Mode.Track,
    ): MeterSpec = MeterSpec(
        mode = mode,
        samples = listOf((fraction.coerceIn(0f, 1f) * 100.0)),
        domain = 0.0..100.0,
        signal = signal,
        spoken = spoken,
    )

    fun buildSparkMeterSpec(
        values: List<Double?>,
        signal: Signal,
        spoken: String,
    ): MeterSpec {
        val finite = values.filterNotNull().filter { it.isFinite() }
        val lo = finite.minOrNull() ?: 0.0
        val hi = (finite.maxOrNull() ?: 1.0).coerceAtLeast(lo + 1.0)
        return MeterSpec(
            mode = MeterSpec.Mode.Spark,
            samples = values.map { it?.takeIf { v -> v.isFinite() } },
            domain = lo..hi,
            signal = signal,
            spoken = spoken,
        )
    }

    fun formatDurationHm(minutes: Int): String {
        val clamped = minutes.coerceAtLeast(0)
        val h = clamped / 60
        val m = clamped % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    fun stressLevelLabel(score: Double?): String = when {
        score == null || !score.isFinite() -> "No reading"
        score >= 2.0 -> "High (${String.format(java.util.Locale.US, "%.1f", score)})"
        score >= 1.0 -> "Moderate (${String.format(java.util.Locale.US, "%.1f", score)})"
        else -> "Low (${String.format(java.util.Locale.US, "%.1f", score)})"
    }

    fun clampHrRange(bpms: List<Double>, padLow: Double = 45.0, padHigh: Double = 140.0): ClosedFloatingPointRange<Double> {
        val finite = bpms.filter { it.isFinite() && it > 0.0 }
        val lo = (finite.minOrNull() ?: padLow).coerceAtLeast(30.0)
        val hi = (finite.maxOrNull() ?: padHigh).coerceAtLeast(lo + 15.0)
        val head = ((hi - lo) * 0.14).coerceAtLeast(5.0)
        return (lo - head * 0.4)..(hi + head)
    }

    fun normalizedZoneShare(minutes: Double, totalMinutes: Double): Int {
        if (totalMinutes <= 0.0 || !minutes.isFinite()) return 0
        return ((minutes / totalMinutes) * 100.0).roundToInt().coerceIn(0, 100)
    }
}
