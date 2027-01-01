package com.noop.ui.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.ZoneId

/*
 * The composite plot's model: its lanes ([CompositeLaneSpec]) and the plot ([CompositePlotSpec]), data only. The
 * engine that draws them is `GooseCartesianPlot.kt`.
 */

/** One lane of a composite plot. A lane without a finite reading collapses out of the stack (`hasData == false`). */
@Immutable
data class CompositeLaneSpec(
    val id: String,
    val kind: Kind,
    val label: String,
    val series: List<Series>,
    val unit: String = "",
    val values: ClosedFloatingPointRange<Double> = 0.0..1.0,
    val height: Dp = 64.dp,
    /** The [Kind.PkEnvelope] band, pre-computed upstream. This module never derives it. */
    val band: List<PlotSpec.BandPoint> = emptyList(),
    /** The label's ink (iOS `captionColor`). Null keeps the plot's rule: the lone series' hue, else the meta grey. */
    val captionColor: Color? = null,
    /** Envelope bands under the series in every kind, each in its own signal and alpha, split at every gap. */
    val bands: List<PlotSpec.EnvelopeBand> = emptyList(),
    /** A quartile band across the lane in the first series' ink at 12 % (iOS `quartiles`). */
    val quartiles: ClosedFloatingPointRange<Double>? = null,
    /** A scrub reticle on every series, as iOS rings them; false rings the first series only. */
    val reticleEverySeries: Boolean = false,
    /** Android widget only: spans marked by a 3 dp meta bar along the lane floor (moving, so no reading). */
    val maskedWindows: List<LongRange> = emptyList(),
    /** True hatches the first series' null runs as missing time; false hatches the gaps only (a null is a break). */
    val hatchesMissingReadings: Boolean = true,
    /** The series the reading and callout read (0, the first, by default). */
    val readSeries: Int = 0,
    /** The text in the lane's header strip (its name and scale); null (the default) prints [label]. */
    val caption: String? = null,
    /**
     * How the plot's reading (the callout and TalkBack) prints this lane's value: null keeps the plot's own number
     * (none to one decimal, [compositeReading]), right for a heart rate, a share or any other lane. A lane that carries
     * a PK level in its compound's own unit passes [GooseLevelFormat.reading], so the reading prints the level as every
     * other surface does (`0.016`, never `0.0`); the iPhone's `CompositePlotSpec.Lane.valueFormat`. Pass a value that
     * lives as long as the process (a function reference held in a `val`), never a fresh lambda, so the lane keeps its
     * equality from one build to the next.
     */
    val valueFormat: ((Double) -> String)? = null,
    /** Which value the reading reads at the needle ([ScrubReading]); the iPhone's `CompositePlotSpec.Lane.scrubReading`. */
    val scrubReading: ScrubReading = ScrubReading.NearerSample,
    /**
     * True reads every series of the lane, each in its own sample's unit, joined by the plot's separator (`Oral &
     * buccal · 3 62.46 % · 40 %`), as the iPhone's readout reads a lane; false, the default, reads [readSeries] alone
     * in the lane's [unit].
     */
    val readsEverySeries: Boolean = false,
) {
    /**
     * [NearerSample]: the sample under the needle, or the nearer of the two around it ([sampleAtCursor]), the rule every
     * plot has always read. [Linear]: the value at the needle's own instant, linear between those two samples under the
     * same guards (one source and unit, no gap or missing reading between them); an exact hit is the sample. A reading
     * that names a time and prints a PK level reads [Linear], as Today and the Doses header do on both phones.
     */
    enum class ScrubReading { NearerSample, Linear }

    /**
     * [StageSteps] is the 5 dp plateau trace a one-lane `GoosePlot` draws for `Mode.Stage` (Android only); [Bars] are
     * unstacked bars, each on its own baseline (`Mode.Distribution`, as iOS draws it).
     */
    enum class Kind { Line, PkEnvelope, StageBlocks, StackedBars, StageSteps, Bars, Scatter }
    /**
     * One drawn series. [colorOverride] is an exact hue (a `GooseCompoundColors` slot) for surfaces that plot more
     * compounds than [Signal] has roles; the legend that names the series must print the same colour. [endpoint]
     * rings the last finite reading in the domain (iOS `showsEndpoint`). Android widget only: [ramp] strokes the line in
     * a vertical gradient through those signals with a dot at each run's start, and [highMarkerFloor] puts a dot over
     * every reading at or above it.
     */
    data class Series(
        val id: String,
        val signal: Signal,
        val samples: List<PlotSpec.Sample>,
        val dashed: Boolean = false,
        val colorOverride: Color? = null,
        val endpoint: Boolean = false,
        val ramp: List<Signal> = emptyList(),
        val highMarkerFloor: Double? = null,
        val rawSamples: List<PlotSpec.Sample>? = null,
        val smoothSamples: List<PlotSpec.Sample>? = null,
        val seriesId: String? = null,
        val envelope: PlotSpec.EnvelopeBand? = null,
        val compoundSlot: Int? = null,
    )

    val hasData: Boolean
        get() = series.any { s ->
            s.samples.any { it.value?.isFinite() == true } ||
                s.rawSamples?.any { it.value?.isFinite() == true } == true ||
                s.smoothSamples?.any { it.value?.isFinite() == true } == true ||
                s.envelope?.points?.any { it.low.isFinite() && it.high.isFinite() } == true
        } ||
            band.any { it.low.isFinite() && it.high.isFinite() } ||
            bands.any { b -> b.points.any { it.low.isFinite() && it.high.isFinite() } }
}

/** The ink a series is drawn in: its explicit compound hue when it carries one, else its signal role. */
internal fun CompositeLaneSpec.Series.ink(colors: GooseTokens): Color =
    colorOverride
        ?: compoundSlot?.let { slot ->
            if (colors.compoundPalette.isNotEmpty()) {
                colors.compoundPalette[Math.floorMod(slot, colors.compoundPalette.size)]
            } else null
        }
        ?: colors.signal(signal)

/** N synchronized lanes over one time domain, one bottom ruler and one top `Now` / `Cutoff` pill rail. */
@Immutable
data class CompositePlotSpec(
    val id: String,
    val domain: LongRange,
    val lanes: List<CompositeLaneSpec>,
    val spoken: String,
    val scale: RulerScale = RulerScale.Hours36,
    val markers: List<PlotSpec.VerticalMarker> = emptyList(),
    val gaps: List<LongRange> = emptyList(),
    val cursor: Long? = null,
    val scrubEnabled: Boolean = true,
    /** Detent pitch for the scrub needle; null snaps to the ruler's minor tick, 0 neither snaps nor ticks. */
    val snapMs: Long? = null,
    val zone: ZoneId = ZoneId.systemDefault(),
    /** Ruler and reading time in this format, the ruler laid out per format as iOS lays it; null follows [scale]. */
    val axisFormat: PlotSpec.AxisFormat? = null,
    /** False draws no ruler and keeps no room for one (iOS `showsRuler`). */
    val showsRuler: Boolean = true,
    /** True keeps the top rail (the callout's place) with no pill in it; false keeps it only for a labelled pill. */
    val reservesRail: Boolean = true,
    /** True keeps a lane without data as blank room of its height, the ruler still under it; false collapses it. */
    val keepsEmptyHeight: Boolean = false,
    /** A released needle stays where the finger left it, and no `Scrub(null)` is sent. */
    val pinCursorOnRelease: Boolean = false,
    /** Drawn room each side of the plot (GoosePlot's 4 dp); the scrub still answers across it, at the plot's edges. */
    val sideInset: Dp = 0.dp,
    /** How a scrub feels under the finger ([ScrubFeel]); the default changes nothing. */
    val scrubFeel: ScrubFeel = ScrubFeel(),
/**
     * What joins the reading's clauses (the time, then each lane): ` · ` by default, as every plot has read. A chart
     * whose card prints the same reading in its header passes that header's separator, so the two read alike (the
     * iPhone's `CompositePlotSpec.readoutSeparator`).
     */
    val readoutSeparator: String = DEFAULT_READOUT_SEPARATOR,
    /**
     * True leaves out of the reading a lane whose printed value is zero (`0`), or that has no value at the needle (never
     * `—`): a chart of levels lists only what is on
     * board at the needle, as its header does (the iPhone's `CompositePlotSpec.omitsZeroReadings`). False, the default,
     * reads every charted lane, as every plot has.
     */
    val omitsZeroReadings: Boolean = false,
    /**
     * True joins a clause's name, number and unit with no-break spaces (`Alcohol 0.016 g/dL` never wraps inside), the
     * rule Today's lines and the Doses header follow (the iPhone's `CompositePlotSpec.keepsClausesWhole`). False, the
     * default, joins them with plain spaces, as every plot has.
     */
    val keepsClausesWhole: Boolean = false,
    /**
     * True prints the reading's time (the callout and TalkBack) in the phone's 12 or 24 hour setting
     * ([rememberGooseDateFormats]), as a card header beside it does (the Doses chart); false, the default, keeps the
     * plot's own `HH:mm`.
     */
    val readingClockFollowsPhone: Boolean = false,
    val focusedSeriesId: String? = null,
    val phaseBands: List<PlotSpec.PhaseBand> = emptyList(),
) {
    /** The top rail is drawn when reserved, or for a labelled pill marker inside the domain (iOS `showsRail`). */
    val showsRail: Boolean
        get() = reservesRail || markers.any { it.pillAtTop && !it.label.isNullOrEmpty() && it.epochMs in domain }

    companion object {
        /** The reading's clause separator every plot has used ([readoutSeparator]). */
        const val DEFAULT_READOUT_SEPARATOR = " · "
    }
}
