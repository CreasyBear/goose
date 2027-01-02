package com.noop.ui.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class Signal { Neutral, Recovery, Sleep, Strain, Warning, Danger, Caffeine, Sema, Oxygen, Melatonin }

/**
 * A plot's scrub feel. [slots] cuts the domain into that many even slots (a day of the week, a 5-minute grid point);
 * every other field counts in slots and does nothing without them.
 */
@Immutable
data class ScrubFeel(
    /** The domain as this many even slots; 0 (the default) is none. */
    val slots: Int = 0,
    /**
     * A tick on each new slot that holds a reading, a firm tap on a pin and on reaching the first or last slot, behind
     * the user's live-session haptics setting (the old chart's haptic policy). False (the default) is silent.
     */
    val haptics: Boolean = false,
    /**
     * The old chart's engage rule: a finger held still for the hold delay starts the scrub where it rests, and a move
     * starts it once it is half the touch slop sideways and more sideways than upright. False (the
     * default) keeps GoosePlot's: no hold, and the full slop.
     */
    val holdToScrub: Boolean = false,
    /** A tap on the pinned slot again unpins it (the old chart's rule). False (the default) pins it again. */
    val tapAgainUnpins: Boolean = false,
    /**
     * TalkBack's Previous / Next time step one slot (a day, a grid point), and on a plot that pins, the needle after a
     * step is the screen's pin (a step the screen refuses leaves none). False (the default) steps 5 % of the domain.
     */
    val slotSteps: Boolean = false,
)

@Immutable
data class MeterSpec(
    val mode: Mode,
    val samples: List<Double?>,
    val domain: ClosedFloatingPointRange<Double>,
    val signal: Signal,
    val spoken: String,
    val pips: Int = 32,
    val height: Dp = when (mode) {
        Mode.Led, Mode.Track -> 9.dp
        Mode.Spark, Mode.Wave -> 32.dp
    },
    /** An exact hue (a compound's `GooseCompoundColors` slot) that replaces [signal]'s ink; the legend prints the same. */
    val colorOverride: Color? = null,
    val span: ClosedFloatingPointRange<Double>? = null,
    val nowFraction: Double? = null,
    val highlightIndex: Int? = null,
) {
    enum class Mode { Led, Track, Spark, Wave }
}

@Immutable
data class PlotSpec(
    val mode: Mode,
    val domain: LongRange,
    val lanes: List<Lane>,
    val quartiles: ClosedFloatingPointRange<Double>? = null,
    val gaps: List<LongRange> = emptyList(),
    val cursor: Long? = null,
    val spoken: String,
    val id: String = "plot",
    val values: ClosedFloatingPointRange<Double> = 0.0..1.0,
    val height: Dp = 144.dp,
    val scrubEnabled: Boolean = true,
    val axisLabels: Boolean = true,
    val eventEpochMs: List<Long> = emptyList(),
    val maskedWindows: List<LongRange> = emptyList(),
    val markers: List<VerticalMarker> = emptyList(),
    val bands: List<EnvelopeBand> = emptyList(),
    val axisFormat: AxisFormat = AxisFormat.Clock24h,
    val dialConfig: CircularDialConfig? = null,
    val pinCursorOnRelease: Boolean = false,
    /** How a scrub feels (haptics and the rest, counted in slots of the domain); the default changes nothing. */
    val scrubFeel: ScrubFeel = ScrubFeel(),
    /**
     * A second lane under the plot's own, on its own scale and caption, sharing the time axis, needle and ruler: it
     * draws the lanes marked [Lane.lower]. Null (the default) draws every lane in the plot's one lane.
     */
    val lowerLane: LowerLane? = null,
    val focusedSeriesId: String? = null,
    val phaseBands: List<PhaseBand> = emptyList(),
) {
    enum class Mode { Line, Stage, StackedBars, Distribution, Scatter, Circular24h }
    data class Lane(
        val id: String,
        val signal: Signal,
        val samples: List<Sample>,
        val dashed: Boolean = false,
        val endpoint: Boolean = false,
        val ramp: List<Signal> = emptyList(),
        val highMarkerFloor: Double? = null,
        /** An exact ink that replaces [signal]'s (the screen's own role colour); null keeps the signal's ink. */
        val colorOverride: Color? = null,
        /** True draws this lane in the plot's [PlotSpec.lowerLane] when it has one; false (the default) in its own lane. */
        val lower: Boolean = false,
        val rawSamples: List<Sample>? = null,
        val seriesId: String? = null,
        val envelope: EnvelopeBand? = null,
        val compoundSlot: Int? = null,
    )
    /**
     * The plot's lower lane: [label] and [unit] name its readings in the callout, [caption] heads the lane (null: the
     * label), [values] is its own scale and [height] its height.
     */
    data class LowerLane(
        val label: String,
        val values: ClosedFloatingPointRange<Double>,
        val height: Dp,
        val unit: String = "",
        val caption: String? = null,
    )
    data class Sample(val epochMs: Long, val value: Double?, val source: String = "", val unit: String = "")
    data class VerticalMarker(
        val epochMs: Long,
        val label: String? = null,
        val signal: Signal = Signal.Neutral,
        val dashed: Boolean = true,
        val pillAtTop: Boolean = false,
    )
    data class BandPoint(val epochMs: Long, val low: Double, val high: Double)
    data class EnvelopeBand(
        val points: List<BandPoint>,
        val signal: Signal,
        val alpha: Float = 0.16f,
    )
    @Immutable
    data class PhaseBand(
        val epochMsRange: LongRange,
        val label: String,
        val isCycleOff: Boolean,
    )
    sealed interface AxisFormat {
        data object Clock24h : AxisFormat
        data class RelativeHours(val originEpochMs: Long) : AxisFormat
        data object CalendarDays : AxisFormat
        data object MinutesSeconds : AxisFormat
        data class Exposure(val unit: String, val scale: Double) : AxisFormat
    }
    data class CircularDialConfig(
        val ticks: Int = 96,
        val majorEvery: Int = 4,
        val ambientGlowSignal: Signal? = null,
        val ambientGlowAlpha: Float = 0.20f,
        val clockLabel: String? = null,
    )
}

@Immutable
data class WidgetSpec(
    val family: Family,
    val snapshot: Snapshot?,
    val rendering: Rendering,
    val locked: Boolean,
    val hideCompounds: Boolean,
    val numeralStyle: GooseNumeralStyle,
    val intentIds: List<String> = emptyList(),
    val pureOled: Boolean = false,
    val highContrast: Boolean = false,
    val privateLabel: String = "Private",
    val emptyLabel: String = "No reading",
) {
    enum class Family { Small, Medium, LockRect, LockCirc, Gallery, LiveActivity, Expanded, Compact, Minimal }
    enum class Rendering { FullColor, Accented, Vibrant }
    enum class BitmapLayer { Combined, Foreground, Accent }
    data class Snapshot(
        val title: String,
        val value: String,
        val unit: String? = null,
        val spoken: String,
        val signal: Signal = Signal.Neutral,
        val meter: MeterSpec? = null,
        val plot: PlotSpec? = null,
    )
}
