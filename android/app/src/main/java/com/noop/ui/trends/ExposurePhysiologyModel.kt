package com.noop.ui.trends

import com.noop.ui.designsystem.CartesianProjection
import com.noop.ui.designsystem.CompositeLayout
import com.noop.ui.designsystem.hatchSpans
import com.noop.ui.designsystem.laneY
import kotlin.math.ceil
import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendLane
import com.noop.data.TrendMetric
import com.noop.data.TrendsDto
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RulerScale
import com.noop.ui.designsystem.Signal
import com.noop.ui.glossary.GooseGlossary
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One physiology lane of the unified instrument: daily raw values plus 7-day rolling mean, `null` where unscored. */
internal data class PhysioSeries(
    val key: String,
    val title: String,
    val unit: String,
    val signal: Signal,
    val values: List<Double?>,
    val rolling7: List<Double?> = emptyList(),
) {
    val scoredDays: Int get() = values.count { it?.isFinite() == true }
    val hasData: Boolean get() = scoredDays > 0

    fun text(index: Int): String? = values.getOrNull(index)?.takeIf { it.isFinite() }?.let { TrendsWords.value(key, it) }

    /**
     * The lane caption's number: the latest scored day of the window in the lane's words (`47 ms`, `7h 9m`, `81%`,
     * `14.0/21`), or `—` when no day in the window is scored (iOS `PhysioLane.headerValue`: strain, which has no
     * word unit of its own, carries its scale).
     */
    val headerValue: String
        get() {
            val text = text(values.indexOfLast { it?.isFinite() == true }) ?: return TrendsWords.MISSING
            return if (key == TrendMetric.STRAIN.name) "$text$unit" else text
        }

    /** The lane caption: `HRV · 47 ms`. The plot's callout keeps the plain [title], so it never prints the value twice. */
    val caption: String get() = "$title · $headerValue"

    /** The window's high and low, for the scale beside the lane (iOS `PhysioLane.scale`); null when no day is scored. */
    fun scale(): LaneScale? {
        val finite = values.filterNotNull().filter { it.isFinite() }
        val high = finite.maxOrNull() ?: return null
        val low = finite.min()
        return LaneScale(high, low, scaleText(key, high), scaleText(key, low))
    }

    companion object {
        /** A bound as the narrow scale column prints it: `7.2h` (sleep is stored in minutes), `14.3` (strain), else `56`. */
        fun scaleText(key: String, value: Double): String = when (key) {
            TrendLane.SLEEP.name -> String.format(Locale.US, "%.1fh", value / 60.0)
            TrendMetric.STRAIN.name -> String.format(Locale.US, "%.1f", value)
            else -> value.roundToInt().toString()
        }
    }
}

/** One lane's scale: the window's high and low, as values (to place them) and as words (iOS `LaneScale`). */
internal data class LaneScale(val high: Double, val low: Double, val highText: String, val lowText: String)

/** One compound on the exposure ribbon: mean, trough-to-peak envelope (% of window peak), dose days, and real phase bands. */
internal data class ExposureSeries(
    val compoundId: String,
    val percent: List<Double?>,
    val doseDays: Set<Int>,
    val peakPercent: List<Double?> = emptyList(),
    val troughPercent: List<Double?> = emptyList(),
    val phaseBands: List<PlotSpec.PhaseBand> = emptyList(),
)

/** A compound named on the exposure lane, over the day of its window peak (iOS `ExposureLeader`). */
internal data class ExposureLeader(val compoundId: String, val name: String, val peakMs: Long)

/** A `Shift detected` marker on one lane: the day index and its signed change (`+8 ms`). */
internal data class TrendsShiftMarker(val dayIndex: Int, val deltaLabel: String)

/** The scrub readout above the instrument: the day, then every lane and every drawn compound. */
internal data class TrendsReadout(val day: String, val values: String)

/** How Door 3 words a value: one place, so the plot callout, the readout and the tables agree. */
internal object TrendsWords {
    const val NO_DATA = "No data"
    const val MISSING = "—"

    fun value(key: String, v: Double): String = when (key) {
        TrendLane.HRV.name, "hrv" -> "${v.roundToInt()} ms"
        TrendLane.RESTING_HR.name, "rhr" -> "${v.roundToInt()} bpm"
        TrendLane.SLEEP.name, "sleep", "deep", "rem" -> hoursMinutes(v)
        TrendLane.RECOVERY.name, "recovery" -> "${v.roundToInt()}%"
        TrendLane.SPO2.name -> "${v.roundToInt()}%"
        TrendMetric.STRAIN.name -> String.format(Locale.US, "%.1f", v)
        else -> number(v)
    }

    /** Minutes as `7h 9m`: hours and minutes, no zero padding (iOS `GooseFormat.hoursMinutes`). */
    fun hoursMinutes(minutes: Double): String {
        val m = minutes.roundToInt()
        val a = abs(m)
        return (if (m < 0) "−" else "") + "${a / 60}h ${a % 60}m"
    }

    fun number(v: Double, digits: Int = if (abs(v) >= 10) 0 else 1): String = String.format(Locale.US, "%.${digits}f", v)

    /**
     * `+4 ms`, `−2 bpm`, `+18m` (sleep in whole minutes), and `±0m` for any change that rounds to zero, never a signed
     * zero (iOS `GooseTrendLaneWords.delta` through `GooseFormat.signed`); `—` when there is no change to print.
     */
    fun delta(key: String, d: Double?): String {
        if (d == null || !d.isFinite()) return MISSING
        val mag = abs(d)
        val body = when (key) {
            TrendLane.HRV.name, "hrv" -> "${mag.roundToInt()} ms"
            TrendLane.RESTING_HR.name, "rhr" -> "${mag.roundToInt()} bpm"
            TrendLane.SLEEP.name, "sleep", "deep", "rem" -> "${mag.roundToInt()}m"
            TrendLane.RECOVERY.name, "recovery" -> "${mag.roundToInt()}%"
            else -> number(mag, 1)
        }
        val zero = body.takeWhile { it.isDigit() || it == '.' }.all { it == '0' || it == '.' }
        return (if (zero) "±" else if (d < 0) "−" else "+") + body
    }

    /** `+1.2` with a true minus sign, `digits` decimals. */
    fun signed(v: Double?, digits: Int): String? {
        if (v == null || !v.isFinite()) return null
        val text = String.format(Locale.US, "%.${digits}f", abs(v))
        val zero = text.all { it == '0' || it == '.' }
        return (if (v < 0 && !zero) "-" else if (zero) "" else "+") + text
    }
}

/**
 * The unified `Exposure × Physiology` instrument as pure values: one shared day axis, a top exposure ribbon (each
 * compound's daily level as a share of its own peak in the window) and one lane per scored physiology metric.
 *
 * Three honesty rules hold here and are pinned by `TrendsContractTest`:
 *  1. A lane with no scored day in the window (SpO₂ on a strap that never reported it) collapses out of the plot and
 *     is named in a footnote; it never draws an empty box or a flat zero line.
 *  2. A missing day is a `null` sample, so the engine splits the line and hatches the hole; never `0`, never bridged.
 *  3. A personal band is drawn only once the baseline is calibrated; before that, no band is invented.
 */
internal class ExposurePhysiologyModel(
    val days: Int,
    val startDay: LocalDate,
    val physiology: List<PhysioSeries>,
    val exposure: List<ExposureSeries>,
    compounds: List<String>,
    val showsBands: Boolean,
    val shifts: List<TrendsShiftMarker> = emptyList(),
    val openNights: Set<LocalDate> = emptySet(),
    val openStrain: Set<LocalDate> = emptySet(),
) {
    /** Every compound the selector lists: the history's, then any drawn one it did not know. All of them. */
    val compounds: List<String> = TrendsCompounds.unique(compounds + exposure.map { it.compoundId })

    val count: Int get() = physiology.firstOrNull()?.values?.size ?: days
    val activeLanes: List<PhysioSeries> get() = physiology.filter { it.hasData }
    val collapsedLanes: List<PhysioSeries> get() = physiology.filter { !it.hasData }

    /** Every drawn physiology lane's scale, by its composite lane id (the physiology key). The exposure lane has none. */
    val laneScales: Map<String, LaneScale> get() = activeLanes.mapNotNull { lane -> lane.scale()?.let { lane.key to it } }.toMap()

    fun day(index: Int): LocalDate = startDay.plusDays(index.toLong())
    fun ms(index: Int): Long = day(index).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val domain: LongRange get() = ms(0)..ms(maxOf(1, count - 1))

    /** `SpO₂ — not recorded in this 21-day window`: the one line that replaces a collapsed lane, its header dash included. */
    val collapseNote: String?
        get() = collapsedLanes.map { "${it.title} ${it.headerValue}" }.takeIf { it.isNotEmpty() }
            ?.let { "${it.joinToString(", ")} not recorded in this $days-day window" }

    fun series(compoundId: String): ExposureSeries? = exposure.firstOrNull { it.compoundId == TrendsCompounds.key(compoundId) }

    private fun samples(values: List<Double?>, source: String, unit: String): List<PlotSpec.Sample> =
        values.mapIndexed { i, v -> PlotSpec.Sample(ms(i), v?.takeIf { it.isFinite() }, source, unit) }

    /** The value span a lane is drawn over: its own finite range, padded, never stretched from a single point. */
    private fun span(values: List<Double?>): ClosedFloatingPointRange<Double> {
        val finite = values.filterNotNull().filter { it.isFinite() }
        if (finite.isEmpty()) return 0.0..1.0
        val lo = finite.min()
        val hi = finite.max()
        val pad = maxOf((hi - lo) * 0.12, maxOf(abs(hi), 1.0) * 0.02)
        return (lo - pad)..(hi + pad)
    }

    /** The personal interquartile band; empty until the baseline is calibrated and at least four days are scored. */
    fun band(lane: PhysioSeries): List<PlotSpec.BandPoint> {
        if (!showsBands) return emptyList()
        val finite = lane.values.filterNotNull().filter { it.isFinite() }.sorted()
        if (finite.size < 4) return emptyList()
        fun q(p: Double): Double {
            val pos = p * (finite.size - 1)
            val lo = finite[pos.toInt()]
            val hi = finite[minOf(finite.lastIndex, pos.toInt() + 1)]
            return lo + (hi - lo) * (pos - pos.toInt())
        }
        val low = q(0.25)
        val high = q(0.75)
        return listOf(PlotSpec.BandPoint(domain.first, low, high), PlotSpec.BandPoint(domain.last, low, high))
    }

    /**
     * The physiology lane as the plot draws it: L1 draws 7d rolling mean as the primary curve and raw daily
     * samples as semantic [Signal] ink dots behind it (`null` missing, band once calibrated).
     */
    fun lane(lane: PhysioSeries): CompositeLaneSpec {
        val hasRolling = lane.rolling7.any { it?.isFinite() == true }
        val rawSamples = samples(lane.values, lane.key, lane.unit)
        val smooth = if (hasRolling) samples(lane.rolling7, lane.key, lane.unit) else null
        return CompositeLaneSpec(
            id = lane.key,
            kind = CompositeLaneSpec.Kind.PkEnvelope,
            label = lane.title,
            caption = lane.caption,
            series = listOf(CompositeLaneSpec.Series(lane.key, lane.signal, rawSamples, smoothSamples = smooth)),
            unit = lane.unit,
            values = span(lane.values + lane.rolling7),
            height = 48.dp,
            band = band(lane),
        )
    }

    /**
     * The L2 exposure lane: line + trough-to-peak envelope (`0…100%` of compound window peak), keyed by `seriesId`
     * so `focusedSeriesId` highlights the focused compound + envelope + real `programPhaseBands` while peers dim.
     */
    fun exposureLane(
        hidden: Set<String>,
        tokens: GooseTokens? = null,
        focusedCompoundId: String? = null,
    ): CompositeLaneSpec? {
        val drawn = exposure.filter { it.compoundId !in hidden }
        if (drawn.isEmpty()) return null
        val focusedKey = focusedCompoundId?.let(TrendsCompounds::key)
        return CompositeLaneSpec(
            id = EXPOSURE_ID,
            kind = CompositeLaneSpec.Kind.Line,
            label = "Exposure",
            series = drawn.map { series ->
                val envPoints = series.troughPercent.indices.mapNotNull { i ->
                    val lo = series.troughPercent.getOrNull(i)?.takeIf { it.isFinite() } ?: return@mapNotNull null
                    val hi = series.peakPercent.getOrNull(i)?.takeIf { it.isFinite() } ?: return@mapNotNull null
                    PlotSpec.BandPoint(ms(i), minOf(lo, hi), maxOf(lo, hi))
                }
                val envelope = if ((focusedKey == null || series.compoundId == focusedKey) && envPoints.size >= 2) PlotSpec.EnvelopeBand(envPoints, Signal.Neutral, alpha = 0.20f) else null
                CompositeLaneSpec.Series(series.compoundId, Signal.Neutral, samples(series.percent, series.compoundId, "%"), colorOverride = tokens?.let { GooseCompoundColors.forCompound(series.compoundId, it) }, seriesId = series.compoundId, envelope = envelope)
            },
            unit = "%",
            values = 0.0..exposureTop(drawn),
            height = 64.dp,
        )
    }

    /** The tallest plotted share across curves & envelopes; falls back to 100 so an unlogged span stays bounded. */
    private fun exposureTop(drawn: List<ExposureSeries>): Double = drawn.maxOfOrNull { s ->
        maxOf(
            s.percent.filterNotNull().filter { it.isFinite() }.maxOrNull() ?: 0.0,
            s.peakPercent.filterNotNull().filter { it.isFinite() }.maxOrNull() ?: 0.0,
        )
    }?.coerceAtLeast(100.0) ?: 100.0

    /**
     * The drawn compounds with the most exposure in the window, largest first (iOS `exposureLeaders`): the sum of their
     * daily shares, the one measure the lane draws that compares across compounds. Ties go by id, so the pick is
     * stable. A compound with no exposure in the window is never named.
     */
    fun exposureLeaders(hidden: Set<String>, limit: Int = 3): List<ExposureLeader> {
        class Ranked(val series: ExposureSeries, val total: Double, val peak: Int)
        return exposure.filter { it.compoundId !in hidden }
            .mapNotNull { s ->
                val shares = s.percent.map { v -> v?.takeIf { it.isFinite() } }
                val total = shares.sumOf { it ?: 0.0 }
                if (total <= 0.0) return@mapNotNull null
                val peak = shares.indices.maxByOrNull { shares[it] ?: -1.0 } ?: return@mapNotNull null
                Ranked(s, total, peak)
            }
            .sortedWith(compareByDescending<Ranked> { it.total }.thenBy { it.series.compoundId })
            .take(maxOf(0, limit))
            .map { ExposureLeader(it.series.compoundId, TrendsCompounds.name(it.series.compoundId), ms(it.peak)) }
    }

    fun spec(
        hidden: Set<String> = emptySet(),
        cursor: Long? = null,
        tokens: GooseTokens? = null,
        focusedCompoundId: String? = null,
    ): CompositePlotSpec {
        val focusedKey = focusedCompoundId?.let(TrendsCompounds::key)
            ?.takeIf { id -> exposure.any { it.compoundId == id && it.compoundId !in hidden } }
        val lanes = listOfNotNull(exposureLane(hidden, tokens, focusedKey)) + activeLanes.map(::lane)
        val markers = shifts.filter { it.dayIndex in 0 until count }.map {
            PlotSpec.VerticalMarker(ms(it.dayIndex), "Shift ${it.deltaLabel}", Signal.Warning, dashed = true, pillAtTop = true)
        }
        val drawnExposure = exposure.filter { it.compoundId !in hidden }
        val phaseBands = (focusedKey?.let { id -> drawnExposure.firstOrNull { it.compoundId == id } }
            ?: drawnExposure.singleOrNull())?.phaseBands.orEmpty()
        return CompositePlotSpec(
            id = PLOT_ID,
            domain = domain,
            lanes = lanes,
            spoken = "Exposure and physiology, last $days days",
            scale = if (days <= 21) RulerScale.Days21 else RulerScale.Days90,
            markers = markers,
            cursor = cursor,
            snapMs = DAY_MS,
            zone = ZoneOffset.UTC,
            focusedSeriesId = focusedKey,
            phaseBands = phaseBands,
        )
    }

    /** The day under a scrub instant. */
    fun index(cursorMs: Long): Int? {
        if (count <= 0) return null
        val raw = (cursorMs - ms(0)).toDouble() / DAY_MS
        return raw.roundToInt().coerceIn(0, count - 1)
    }

    /**
     * The scrub readout: every scored lane's value, `No data` where the day is missing, and every drawn compound's
     * exposure kept even when the physiology is missing.
     */
    fun readout(index: Int, dates: GooseDateFormats, hidden: Set<String> = emptySet()): TrendsReadout? {
        if (index !in 0 until count) return null
        var dayText = dates.dayMonth(day(index))
        val physio = activeLanes.map { "${it.title} ${it.text(index) ?: TrendsWords.NO_DATA}" }
        if (activeLanes.all { it.text(index) == null }) dayText += " · ${TrendsWords.NO_DATA}"
        val doses = exposure.filter { it.compoundId !in hidden }.mapNotNull { s ->
            val value = s.percent.getOrNull(index)?.takeIf { it.isFinite() }
            val dosed = index in s.doseDays
            if (value == null && !dosed) return@mapNotNull null
            val level = value?.let { "${it.roundToInt()}%" } ?: TrendsWords.NO_DATA
            "${TrendsCompounds.name(s.compoundId)} $level${if (dosed) " · dose" else ""}"
        }
        return TrendsReadout(dayText, (physio + doses).joinToString(" · "))
    }

    companion object {
        const val DAY_MS = 86_400_000L
        const val PLOT_ID = "door3_exposure_physiology"
        const val EXPOSURE_ID = "exposure"
        val windows = listOf(21, 90)

        fun physioSignal(key: String): Signal = when (key) {
            TrendLane.RECOVERY.name -> Signal.Recovery
            TrendLane.SLEEP.name -> Signal.Sleep
            TrendMetric.STRAIN.name -> Signal.Strain
            else -> Signal.Neutral
        }

        fun physioTitle(key: String): String = when (key) {
            TrendLane.HRV.name -> GooseGlossary.HRV_SHORT
            TrendLane.RESTING_HR.name -> GooseGlossary.RESTING_HR_SHORT
            TrendLane.SLEEP.name -> GooseGlossary.SLEEP
            TrendLane.RECOVERY.name -> GooseGlossary.RECOVERY
            TrendLane.SPO2.name -> GooseGlossary.SPO2_SHORT
            else -> GooseGlossary.STRAIN
        }

        fun physioUnit(key: String): String = when (key) {
            TrendLane.HRV.name -> "ms"
            TrendLane.RESTING_HR.name -> "bpm"
            TrendLane.SLEEP.name -> "min"
            TrendLane.RECOVERY.name, TrendLane.SPO2.name -> "%"
            else -> "/21"
        }

        /** The lane order of the instrument: HRV, RHR, Sleep, Recovery, Strain, SpO₂. */
        val laneKeys = listOf(
            TrendLane.HRV.name, TrendLane.RESTING_HR.name, TrendLane.SLEEP.name, TrendLane.RECOVERY.name,
            TrendMetric.STRAIN.name, TrendLane.SPO2.name,
        )

        private fun decode(base64: String): List<Double?> =
            GoldenSnapshotContract.samples(base64).map { f -> f.toDouble().takeIf { it.isFinite() } }

        /** A fixture's or live `TrendsDto`'s window, read straight from Core's series: NaN days stay `null`. */
        fun fromGolden(
            trends: TrendsDto,
            days: Int,
            compounds: List<String>,
            calibrated: Boolean,
            shifts: List<TrendsShiftMarker> = emptyList(),
            openNights: Set<LocalDate> = emptySet(),
            openStrain: Set<LocalDate> = emptySet(),
        ): ExposurePhysiologyModel {
            val series = trends.series.filter { it.days == days }
            val start = series.firstOrNull()?.startDayIso?.let(LocalDate::parse)
                ?: LocalDate.parse(trends.endDayIso).minusDays((days - 1).toLong())
            fun ms(index: Int): Long = start.plusDays(index.toLong()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            fun values(key: String): Pair<List<Double?>, List<Double?>> {
                if (key == TrendLane.SPO2.name) {
                    val lane = trends.spo2Lanes?.firstOrNull { it.days == days }
                    val raw = lane?.let { decode(it.values) } ?: List(days) { null }
                    val r7 = lane?.rolling7?.let(::decode).orEmpty()
                    return raw to r7
                }
                val metric = TrendMetric.entries.firstOrNull { it.name == key } ?: return List(days) { null } to emptyList()
                val dto = series.firstOrNull { it.metric == metric }
                val raw = dto?.let { decode(it.values) } ?: List(days) { null }
                val r7 = dto?.rolling7?.let(::decode).orEmpty()
                return raw to r7
            }
            // As iOS reads a snapshot: the five trend lanes are always there (all NaN when unmeasured, so SpO₂ with no
            // reading collapses into the note); strain is a lane only when the snapshot carries its series.
            val physiology = laneKeys.mapNotNull { key ->
                if (key == TrendMetric.STRAIN.name && series.none { it.metric == TrendMetric.STRAIN }) return@mapNotNull null
                val (raw, r7) = values(key)
                PhysioSeries(key, physioTitle(key), physioUnit(key), physioSignal(key), raw, r7)
            }
            val exposure = trends.overlays.filter { it.days == days }.map { overlay ->
                val raw = decode(overlay.pkMeanCanonical)
                val peakRaw = overlay.pkPeakCanonical?.let(::decode)
                val troughRaw = overlay.pkTroughCanonical?.let(::decode)
                val denom = maxOf(
                    raw.filterNotNull().maxOrNull() ?: 0.0,
                    peakRaw?.filterNotNull()?.maxOrNull() ?: 0.0,
                )
                fun pct(xs: List<Double?>?): List<Double?> =
                    xs.orEmpty().map { v -> v?.let { if (denom > 0) it / denom * 100.0 else 0.0 } }
                val bands = overlay.programPhaseBands.orEmpty().mapNotNull { b ->
                    val lo = b.startDayIdx.coerceIn(0, maxOf(0, days - 1))
                    val hi = b.endDayIdx.coerceIn(0, maxOf(0, days - 1))
                    if (hi < lo) null else PlotSpec.PhaseBand(ms(lo)..(ms(hi) + DAY_MS - 1L), b.label, b.isCycleOff)
                }
                ExposureSeries(TrendsCompounds.key(overlay.compoundId), pct(raw), overlay.doseDays.orEmpty().toSet(), pct(peakRaw), pct(troughRaw), bands)
            }
            return ExposurePhysiologyModel(days, start, physiology, exposure, compounds, calibrated, shifts, openNights, openStrain)
        }
    }
}

/** The pure geometry of the Trends plot labels. Every distance is in pixels; the composable converts its tokens. */
internal object CompositeLabelLayout {
    /** The narrowest the scale column ever is. */
    val MinimumGutter = 40.dp

    /** One scale label, right-aligned in the gutter: its text, its left edge and the y of its centre. */
    data class ScaleMark(val laneId: String, val text: String, val left: Float, val y: Float)

    /**
     * The scale column's width: the widest high or low any lane shows, plus [gap]; never under [minimum]. Whole
     * pixels, so the plot's end padding and this column meet exactly. A sleep high of `10.5h` widens it, uncut.
     */
    fun gutterPx(labelWidths: List<Float>, gap: Float, minimum: Float): Float =
        ceil(maxOf(minimum, ceil(labelWidths.maxOrNull() ?: 0f) + gap))

    /**
     * Where each lane's high and low sit: at the y the plot draws that value, kept inside the lane's curve rect and
     * at least [spacing] apart, so two labels never touch and never cross into the next lane; a flat lane, or a rect
     * too short for two, prints the high alone. Each label's right edge is [fullWidth], so it starts at least the
     * gutter's gap right of the plot. A lane with no entry in [scales] (the exposure lane) has no scale.
     */
    fun scaleMarks(
        spec: CompositePlotSpec,
        layout: CompositeLayout,
        scales: Map<String, LaneScale>,
        fullWidth: Float,
        lineHeight: Float,
        spacing: Float,
        width: (String) -> Float,
    ): List<ScaleMark> {
        val half = lineHeight / 2
        val marks = ArrayList<ScaleMark>()
        for (frame in layout.lanes) {
            val lane = spec.lanes.getOrNull(frame.index) ?: continue
            val scale = scales[lane.id] ?: continue
            val top = frame.top + half
            val high = minOf(maxOf(laneY(scale.high, lane.values, frame), top), maxOf(top, frame.bottom - half - spacing))
            marks.add(ScaleMark(lane.id, scale.highText, fullWidth - width(scale.highText), high))
            if (scale.lowText == scale.highText) continue
            val low = minOf(maxOf(laneY(scale.low, lane.values, frame), high + spacing), frame.bottom - half)
            if (low - high < spacing) continue
            marks.add(ScaleMark(lane.id, scale.lowText, fullWidth - width(scale.lowText), low))
        }
        return marks
    }

    /**
     * The clear space the names keep, in pixels: [pillHeight] is one name line (it fits the 16 dp caption strip at
     * font scale 1), [inset] the room each side of a name, [spacing] the space between two names in a row and after
     * the lane's own caption, [clearance] the space either side of a marker line.
     */
    data class NameMetrics(val pillHeight: Float, val inset: Float, val spacing: Float, val clearance: Float)

    /** A compound name on the exposure lane: the box it sits in (its text centred), and the leader it names. */
    data class NameMark(val leader: ExposureLeader, val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** The names to draw: all of them at rest, none while a scrub is live (the needle and callout own the plot). */
    fun shownLeaders(leaders: List<ExposureLeader>, scrubbing: Boolean): List<ExposureLeader> = if (scrubbing) emptyList() else leaders

    /** True when in-lane placement cannot name every leader clear of bars, hatches and markers (e.g. >= 1.3x scale). */
    fun usesHeaderLegend(leaders: List<ExposureLeader>, placed: List<NameMark>): Boolean =
        leaders.isNotEmpty() && placed.size < leaders.size

    /**
     * Where the compound names sit on the exposure lane, largest compound first (iOS `nameMarks`). A name is placed
     * whenever a free span wide enough exists anywhere in the lane, and it never covers a bar or another name:
     *  1. the lane's caption strip (no data is drawn there), right of its own caption ending at [captionEnd], at the
     *     free spot nearest the day of its peak;
     *  2. else the rows down the bar area, at the free span nearest its peak day (an upper row wins a tie). A row is
     *     blocked over every day whose stack rises into it, over every gap hatch ([hatchSpans]), and around every
     *     name already there;
     *  3. else nowhere: the chip row below stays the legend.
     * A marker line crosses the strip and every row, so no name sits on one; the strip is also blocked under every
     * marker's pill in the rail above it ([markerBoxes]).
     */
    fun nameMarks(
        spec: CompositePlotSpec,
        layout: CompositeLayout,
        leaders: List<ExposureLeader>,
        metrics: NameMetrics,
        captionEnd: Float,
        markerBoxes: List<ClosedFloatingPointRange<Float>> = emptyList(),
        width: (String) -> Float,
    ): List<NameMark> {
        if (leaders.isEmpty()) return emptyList()
        val index = spec.lanes.indexOfFirst { it.id == ExposurePhysiologyModel.EXPOSURE_ID }
        val frame = layout.lanes.firstOrNull { it.index == index } ?: return emptyList()
        val lane = spec.lanes[index]
        val projection = CartesianProjection(spec.domain, 0f, layout.width)
        val right = layout.width
        val pill = metrics.pillHeight
        val tops = stackTops(lane, spec.domain)
        // Half the distance between two day centres: wider than any bar the engine draws on a day.
        val dayCount = lane.series.maxOfOrNull { it.samples.size } ?: 1
        val halfDay = right / maxOf(1, dayCount - 1) / 2
        fun bars(below: Float): List<ClosedFloatingPointRange<Float>> = tops.mapNotNull { (epochMs, total) ->
            if (laneY(total, lane.values, frame) >= below + 1) return@mapNotNull null
            val x = projection.x(epochMs)
            (x - halfDay)..(x + halfDay)
        }
        fun spaced(taken: List<ClosedFloatingPointRange<Float>>) = taken.map { (it.start - metrics.spacing)..(it.endInclusive + metrics.spacing) }
        val hatches = hatchSpans(lane, spec.domain, spec.gaps).mapNotNull { span ->
            val left = maxOf(0f, projection.x(span.first))
            val end = minOf(right, projection.x(span.last))
            if (end > left) left..end else null
        }
        val lines = spec.markers.filter { it.epochMs in spec.domain }.map { marker ->
            val x = projection.x(marker.epochMs).coerceIn(0f, right)
            (x - metrics.clearance)..(x + metrics.clearance)
        }

        class NameLine(val midY: Float, val blocked: List<ClosedFloatingPointRange<Float>>) {
            val taken = ArrayList<ClosedFloatingPointRange<Float>>()
        }
        // The strip holds a name when it is as tall as one name line, give or take one device pixel: at font scale 1
        // both are 16 dp, and a pixel of the text measurer's rounding must not drop every name out of it.
        val strip = if (lane.label.isNotBlank() && frame.top - frame.labelTop + 1f >= pill) {
            NameLine((frame.labelTop + frame.top) / 2, lines + markerBoxes).also { it.taken.add(0f..captionEnd) }
        } else null
        val rows = ArrayList<NameLine>()
        var y = frame.top + pill / 2
        while (y + pill / 2 <= frame.bottom + 0.5f) {
            rows.add(NameLine(y, bars(y + pill / 2) + hatches + lines))
            y += pill
        }

        val marks = ArrayList<NameMark>()
        fun place(leader: ExposureLeader, span: ClosedFloatingPointRange<Float>, row: NameLine) {
            row.taken.add(span)
            marks.add(NameMark(leader, span.start, row.midY - pill / 2, span.endInclusive, row.midY + pill / 2))
        }
        for (leader in leaders) {
            val w = width(leader.name) + metrics.inset * 2
            if (w > right) continue
            val ideal = projection.x(leader.peakMs)
            val inStrip = strip?.let { nearestFree(w, ideal, 0f, right, spaced(it.taken) + it.blocked) }
            if (strip != null && inStrip != null) {
                place(leader, inStrip, strip)
                continue
            }
            var best: NameLine? = null
            var bestSpan: ClosedFloatingPointRange<Float>? = null
            var bestDistance = Float.MAX_VALUE
            for (row in rows) {
                val free = nearestFree(w, ideal, 0f, right, spaced(row.taken) + row.blocked) ?: continue
                val distance = kotlin.math.abs((free.start + free.endInclusive) / 2 - ideal)
                if (distance < bestDistance) { best = row; bestSpan = free; bestDistance = distance }
            }
            if (best != null && bestSpan != null) place(leader, bestSpan, best)
        }
        return marks
    }

    /**
     * The span [width] wide inside `[low, high]`, clear of every [blocked] interval, whose centre is nearest [ideal];
     * null when no gap is wide enough. Touching a blocked interval's edge is clear.
     */
    fun nearestFree(width: Float, ideal: Float, low: Float, high: Float, blocked: List<ClosedFloatingPointRange<Float>>): ClosedFloatingPointRange<Float>? {
        if (width <= 0f || high - low < width) return null
        val gaps = ArrayList<ClosedFloatingPointRange<Float>>()
        var cursor = low
        for (block in blocked.sortedBy { it.start }) {
            if (cursor >= high) break
            if (block.start > cursor) gaps.add(cursor..minOf(block.start, high))
            cursor = maxOf(cursor, block.endInclusive)
        }
        if (cursor < high) gaps.add(cursor..high)
        var best: ClosedFloatingPointRange<Float>? = null
        var bestDistance = Float.MAX_VALUE
        for (gap in gaps) {
            if (gap.endInclusive - gap.start < width) continue
            val centre = minOf(maxOf(ideal, gap.start + width / 2), gap.endInclusive - width / 2)
            val distance = kotlin.math.abs(centre - ideal)
            if (distance < bestDistance) { best = (centre - width / 2)..(centre + width / 2); bestDistance = distance }
        }
        return best
    }

    /** The top value drawn on the exposure lane on each day (sums stacked bars; max over line series). */
    fun stackTops(lane: CompositeLaneSpec, domain: LongRange): Map<Long, Double> {
        val tops = HashMap<Long, Double>()
        for (series in lane.series) for (sample in series.samples) {
            val value = sample.value?.takeIf { it.isFinite() && it > 0 } ?: continue
            if (sample.epochMs in domain) {
                tops[sample.epochMs] = if (lane.kind == CompositeLaneSpec.Kind.StackedBars) {
                    (tops[sample.epochMs] ?: 0.0) + value
                } else {
                    maxOf(tops[sample.epochMs] ?: 0.0, value)
                }
            }
        }
        return tops
    }
}
