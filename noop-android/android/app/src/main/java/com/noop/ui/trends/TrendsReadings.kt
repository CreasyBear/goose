package com.noop.ui.trends

import com.noop.domain.UnitFormatter
import com.noop.prefs.UnitSystem
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.BiomarkerVault
import com.noop.data.AlignedNightDto
import com.noop.data.AlignedNightsDto
import com.noop.data.BiomarkerDrawPointV4Dto
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.CalibrationDto
import com.noop.data.MetricDeltaDto
import com.noop.data.ProgramRollupDto
import com.noop.data.ProgramRollupSnapshotV4Dto
import com.noop.data.TrendLane
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ProgramCardSpec
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.instruments.BloodworkBulletSpec
import com.noop.ui.designsystem.instruments.BloodworkStatus
import com.noop.ui.glossary.GooseGlossary
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.roundToInt

/** One metric of a Door 3 table: values per column, and a change only where the sample earns one. */
internal data class TrendsMetric(
    val key: String,
    val title: String,
    val values: List<Double?>,
    val delta: Double?,
) {
    val deltaText: String get() = TrendsWords.delta(key, delta)
}

/**
 * Aligned Nights for one compound, any compound: the alignment read as `Night -2 … 0 … +2`, where Night 0 is the first
 * sleep that ended after a dose, with the sample count always printed and every delta withheld below the threshold. The trigger is a plain
 * compound id from the wearer's history; there is no list of "supported" compounds.
 */
internal class AlignedNightsReading(history: TrendsHistory, compoundId: String) {
    sealed interface Status {
        data object Ready : Status
        /** The rest and sick days could not be read. */
        data object NotLoaded : Status
        /** Fewer dose nights than required: nothing is drawn and no delta is printed. */
        data class Insufficient(val events: Int, val required: Int) : Status
        /** Enough dose nights, but the personal baseline is still seeding: values only, no deltas. */
        data class Calibrating(val nights: Int, val required: Int) : Status
    }

    val compoundId: String = TrendsCompounds.key(compoundId)
    val snapshot: AlignedNightsDto = history.aligned(compoundId)
    val latest: Pair<Long, LocalDate>? = history.latestNightZero(compoundId)
    private val lastLog = history.doseEpochs[this.compoundId]?.lastOrNull()
    val zone: ZoneId = history.zone
    private val notLoaded = history.nightDays(compoundId)?.notLoaded == true || snapshot.leftOut == null
    val status: Status = when {
        notLoaded -> Status.NotLoaded
        snapshot.isAbstained || snapshot.eventCount < snapshot.requiredEvents ->
            Status.Insufficient(snapshot.eventCount, snapshot.requiredEvents)
        !history.calibration.isCalibrated ->
            Status.Calibrating(history.calibration.currentNights, history.calibration.requiredNights)
        else -> Status.Ready
    }

    val name: String get() = TrendsCompounds.name(compoundId)

    /** `n = 40 dose nights · needs 3`: always printed, whatever the status. */
    val countText: String
        get() = if (notLoaded) {
            GooseMissing.NotLoaded.text
        } else {
            listOfNotNull(
                "n = ${snapshot.eventCount} dose ${if (snapshot.eventCount == 1) "night" else "nights"} · needs ${snapshot.requiredEvents}",
                snapshot.leftOut?.let(GooseFormatter::restOrSickLeftOut),
            ).joinToString(" · ")
        }

    val statusText: String
        get() = when (val s = status) {
            Status.Ready -> "Night 0 · first night after a dose"
            Status.NotLoaded -> GooseMissing.NotLoaded.text
            is Status.Insufficient -> "${s.events}/${s.required} dose nights"
            is Status.Calibrating -> "${s.nights}/${s.required} baseline nights"
        }

    /** A newer dose may be outside the comparison window or have no eligible morning yet. */
    fun nightZeroText(dates: GooseDateFormats): String? {
        fun timestamp(epoch: Long): String {
            val at = Instant.ofEpochSecond(epoch)
            return "${dates.dayMonth(at.atZone(zone).toLocalDate())} ${dates.time(at, zone)}"
        }
        val last = lastLog ?: return null
        val logged = "Last logged dose ${timestamp(last)}"
        val (epoch, wake) = latest?.takeUnless { notLoaded } ?: return logged
        val dose = if (epoch == last) logged else "$logged\nLatest eligible dose ${timestamp(epoch)}"
        return "$dose · Night 0 = ${dates.dayMonth(wake)}"
    }

    /** The table rows; empty while abstaining. Deltas only once the baseline is calibrated. */
    val rows: List<TrendsMetric>
        get() {
            if (status is Status.Insufficient || status == Status.NotLoaded || snapshot.nights.isEmpty()) return emptyList()
            val ready = status == Status.Ready
            fun values(pick: (AlignedNightDto) -> Double?) =
                TrendsNights.offsets.map { o -> snapshot.nights.firstOrNull { it.offset == o }?.let(pick) }
            return listOf(
                TrendsMetric("hrv", GooseGlossary.HRV_SHORT, values { it.hrvMs }, snapshot.hrvDeltaMs.takeIf { ready }),
                TrendsMetric("rhr", GooseGlossary.RESTING_HR_SHORT, values { it.restingHrBpm }, snapshot.rhrDeltaBpm.takeIf { ready }),
                TrendsMetric("sleep", GooseGlossary.SLEEP, values { it.sleepMinutes }, snapshot.sleepDeltaMinutes.takeIf { ready }),
                TrendsMetric("recovery", GooseGlossary.RECOVERY, values { it.recoveryPct }, null),
            )
        }

    val scoredText: String
        get() = "scored per night " + TrendsNights.offsets.joinToString(" · ") { o ->
            (snapshot.nights.firstOrNull { it.offset == o }?.scoredEvents ?: 0).toString()
        }

    /**
     * The aligned curves on one `Night -2 … +2` axis; null while abstaining, so no ribbon is ever drawn through too
     * few nights. Each metric is scaled to its own span (with a floor, so a ±0.1 ms wobble is never stretched to the
     * full height); the axis carries no calendar labels because the columns are nights relative to the dose.
     */
    fun plotSpec(): PlotSpec? {
        val rows = rows.filter { it.key != "recovery" }
        if (rows.isEmpty()) return null
        val lanes = rows.map { row ->
            val finite = row.values.filterNotNull()
            val centre = TrendsNights.mean(finite) ?: 0.0
            val half = maxOf(minimumSpan(row.key) / 2, ((finite.maxOrNull() ?: centre) - (finite.minOrNull() ?: centre)) / 2)
            PlotSpec.Lane(
                id = row.key,
                signal = if (row.key == "sleep") Signal.Sleep else if (row.key == "rhr") Signal.Strain else Signal.Neutral,
                samples = TrendsNights.offsets.zip(row.values).map { (o, v) ->
                    PlotSpec.Sample(ms(o), v?.let { ((it - (centre - half)) / (2 * half)).coerceIn(0.0, 1.0) }, row.title)
                },
                endpoint = true,
            )
        }
        return PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = ms(TrendsNights.offsets.first())..ms(TrendsNights.offsets.last()),
            lanes = lanes,
            spoken = "$name aligned nights, $countText",
            id = "door3_aligned_$compoundId",
            height = 96.dp,
            scrubEnabled = false,
            axisLabels = false,
            markers = listOf(PlotSpec.VerticalMarker(ms(0), "Night 0 · $name", Signal.Neutral, dashed = true, pillAtTop = true)),
        )
    }

    companion object {
        const val DAY_MS = 86_400_000L
        /** An arbitrary anchor for Night 0; the axis prints no dates. */
        val ORIGIN_MS: Long = LocalDate.of(2000, 1, 3).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        fun ms(offset: Int) = ORIGIN_MS + offset * DAY_MS

        /** The smallest vertical span a lane is drawn over: HRV 20 ms, RHR 10 bpm, sleep 90 min, recovery 20 %. */
        fun minimumSpan(key: String): Double = when (key) {
            "hrv" -> 20.0
            "rhr" -> 10.0
            "sleep" -> 90.0
            else -> 20.0
        }

        fun offsetLabel(offset: Int): String = when {
            offset == 0 -> "0"
            offset > 0 -> "+$offset"
            else -> "$offset"
        }

        fun cell(key: String, value: Double?): String = value?.takeIf { it.isFinite() }?.let { TrendsWords.value(key, it) } ?: TrendsWords.MISSING
    }
}

/**
 * Matched Nights: nights after a dose against nights in the same window with none before them (nor before the night
 * before, so a carry-over night never counts as a clean control), as the core splits them ([nights]). Cohort sizes are always printed; a change is
 * printed only when both cohorts reach the event threshold and the baseline is calibrated. Observational, not a trial.
 */
internal class MatchedNightsReading(
    model: ExposurePhysiologyModel, compoundId: String?, calibration: CalibrationDto, nights: TrendsNightDays?,
) {
    sealed interface Status {
        data object Ready : Status
        /** No dose-day series for this compound in this window. */
        data object NoSeries : Status
        /** The rest and sick days could not be read. */
        data object NotLoaded : Status
        data class Insufficient(val exposed: Int, val matched: Int, val required: Int) : Status
        data class Calibrating(val nights: Int, val required: Int) : Status
    }

    /** One metric's two cohorts: scored nights and means on each side. */
    data class Cohorts(
        val key: String,
        val title: String,
        val exposedCount: Int,
        val exposedMean: Double?,
        val matchedCount: Int,
        val matchedMean: Double?,
        val delta: Double?,
    ) {
        val deltaText: String get() = TrendsWords.delta(key, delta)
    }

    val compoundId: String? = compoundId?.let(TrendsCompounds::key)
    val days: Int = model.days
    val exposedNights: Int
    val matchedNights: Int
    val rows: List<Cohorts>
    val status: Status
    private val leftOut = nights?.leftOut ?: 0

    init {
        val series = compoundId?.let(model::series)
        if (series == null || nights == null) {
            exposedNights = 0
            matchedNights = 0
            rows = emptyList()
            status = Status.NoSeries
        } else {
            val exposedIdx = (0 until model.count).filter { model.day(it) in nights.exposed }
            val matchedIdx = (0 until model.count).filter { model.day(it) in nights.unexposed }
            exposedNights = exposedIdx.size
            matchedNights = matchedIdx.size
            val calibrated = calibration.isCalibrated
            rows = LANES.mapNotNull { (laneKey, key) ->
                val physio = model.physiology.firstOrNull { it.key == laneKey } ?: return@mapNotNull null
                fun side(idx: List<Int>) = idx.mapNotNull { physio.values.getOrNull(it)?.takeIf { v -> v.isFinite() } }
                val exposed = side(exposedIdx)
                val matched = side(matchedIdx)
                val enough = exposed.size >= REQUIRED && matched.size >= REQUIRED
                val eMean = TrendsNights.mean(exposed)
                val mMean = TrendsNights.mean(matched)
                val delta = if (calibrated && enough && eMean != null && mMean != null) eMean - mMean else null
                Cohorts(key, physio.title, exposed.size, eMean, matched.size, mMean, delta)
            }
            status = when {
                nights.notLoaded -> Status.NotLoaded
                rows.none { it.exposedCount >= REQUIRED && it.matchedCount >= REQUIRED } ->
                    Status.Insufficient(rows.maxOfOrNull { it.exposedCount } ?: 0, rows.maxOfOrNull { it.matchedCount } ?: 0, REQUIRED)
                !calibrated -> Status.Calibrating(calibration.currentNights, calibration.requiredNights)
                else -> Status.Ready
            }
        }
    }

    /** `N exposed = 12 · N matched = 7`, nights in the window before any metric is dropped. */
    val cohortText: String
        get() = if (status == Status.NotLoaded) {
            GooseMissing.NotLoaded.text
        } else {
            listOfNotNull("N exposed = $exposedNights · N matched = $matchedNights", GooseFormatter.restOrSickLeftOut(leftOut))
                .joinToString(" · ")
        }

    val statusText: String
        get() = when (val s = status) {
            Status.Ready -> "$days-day cohorts"
            Status.NoSeries -> "No series in last ${days}d"
            Status.NotLoaded -> GooseMissing.NotLoaded.text
            is Status.Insufficient -> "${s.exposed}/${s.required} exposed · ${s.matched}/${s.required} matched"
            is Status.Calibrating -> "${s.nights}/${s.required} baseline nights"
        }

    companion object {
        const val REQUIRED = TrendsNights.REQUIRED_EVENTS
        val LANES = listOf(
            TrendLane.HRV.name to "hrv", TrendLane.RESTING_HR.name to "rhr",
            TrendLane.SLEEP.name to "sleep", TrendLane.RECOVERY.name to "recovery",
        )
    }
}

/**
 * Program Rollups: each program's window against its own 14-day pre-program baseline (the Core rollup), mounted on
 * Slice 1's `ProgramCard`, then one tabular row per metric with both sides' sample counts. Body weight is always a
 * row: a measured `Δ kg (%)`, or `—` when either side has no weight log.
 */
internal class ProgramRollupReading(
    val rollup: ProgramRollupDto,
    val v4: ProgramRollupSnapshotV4Dto? = null,
    private val system: UnitSystem = UnitSystem.METRIC,
) {
    /** One metric of the rollup table. */
    data class Comparison(
        val key: String,
        val title: String,
        val baseline: String,
        val program: String,
        val delta: String,
        val counts: String,
        val abstained: Boolean,
        val deltaNote: String? = null,
    )

    val kind: ProgramCardSpec.Kind
        get() {
            if (rollup.trialStatusBadge != null) return ProgramCardSpec.Kind.NofOneTrial
            val banner = rollup.progressBanner.orEmpty().lowercase()
            return when {
                "step" in banner -> ProgramCardSpec.Kind.SteppedTitration
                "cycle" in banner || "off" in banner -> ProgramCardSpec.Kind.OnOffCycle
                else -> ProgramCardSpec.Kind.DailyStack
            }
        }

    /** The program card: adherence and the measured weight change, or an honest `Calibrating`. */
    val cardSpec: ProgramCardSpec
        get() = ProgramCardSpec(
            id = rollup.programId,
            kind = kind,
            title = rollup.title,
            phase = rollup.progressBanner ?: rollup.trialStatusBadge ?: "${rollup.onProgramMetricDays} program days scored",
            adherencePercent = rollup.adherencePct?.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(0, 100),
            baselineDelta = weightDelta,
            deltaUnit = UnitFormatter.massUnit(system),
            deltaLabel = "vs 14d Baseline",
        )

    /** `14 days before 27 Jan 2026 · 4 days scored`. */
    fun baselineText(dates: GooseDateFormats): String =
        "$BASELINE_DAYS days before ${dates.dayMonthYear(LocalDate.parse(rollup.startDayIso))} · ${rollup.preProgramBaselineDays} days scored"

    val adherenceText: String
        get() {
            val pct = rollup.adherencePct?.takeIf { it.isFinite() }?.let { "${it.roundToInt()}%" } ?: TrendsWords.MISSING
            return "Adherence $pct · ${rollup.dosesTaken}/${rollup.dosesPlanned} doses · ${rollup.onProgramMetricDays} program days scored"
        }

    /** The body-weight change in kg; `null` when either side has no logged weight. */
    val weightDeltaKg: Double? get() = if (rollup.bodyWeightDelta.isAbstained) null else rollup.bodyWeightDeltaKg

    /** `-0.6%` of the baseline weight; null without a measured change. */
    val weightPercentText: String?
        get() {
            val kg = weightDeltaKg ?: return null
            val base = rollup.bodyWeightDelta.baselineMean?.takeIf { it > 0 } ?: return null
            return TrendsWords.signed(kg / base * 100, 1)?.let { "$it%" }
        }

    private val weightDelta: Double? get() = weightDeltaKg?.let { UnitFormatter.massValue(it, system) }

    val weightDeltaText: String
        get() {
            val text = TrendsWords.signed(weightDelta, 1) ?: return TrendsWords.MISSING
            return "$text ${UnitFormatter.massUnit(system)}" + (weightPercentText?.let { " ($it)" } ?: "")
        }

    val peakVsTroughSummary: String?
        get() {
            val pvt = v4?.peakDaysVsTroughDays ?: return null
            return buildList {
                add("Peak ${pvt.peakDayCount}d vs Trough ${pvt.troughDayCount}d")
                if (pvt.peakHrvMean != null && pvt.troughHrvMean != null) {
                    add("HRV ${pvt.peakHrvMean.roundToInt()}/${pvt.troughHrvMean.roundToInt()} ms")
                }
                if (pvt.peakRhrMean != null && pvt.troughRhrMean != null) {
                    add("RHR ${pvt.peakRhrMean.roundToInt()}/${pvt.troughRhrMean.roundToInt()}")
                }
                if (pvt.peakRecoveryMean != null && pvt.troughRecoveryMean != null) {
                    add("Rec ${pvt.peakRecoveryMean.roundToInt()}/${pvt.troughRecoveryMean.roundToInt()}%")
                }
            }.joinToString(" · ")
        }

    val rows: List<Comparison>
        get() {
            fun row(key: String, title: String, m: MetricDeltaDto, deltaText: String? = null, value: (Double?) -> String?) =
                Comparison(
                    key = key, title = title,
                    baseline = value(m.baselineMean) ?: TrendsWords.MISSING,
                    program = value(m.onProgramMean) ?: TrendsWords.MISSING,
                    delta = if (m.isAbstained) TrendsWords.MISSING else deltaText ?: TrendsWords.delta(key, m.deltaMean),
                    counts = "${m.baselineSampleCount}/${m.onProgramSampleCount}",
                    abstained = m.isAbstained,
                )
            fun v(key: String): (Double?) -> String? = { it?.takeIf { d -> d.isFinite() }?.let { d -> TrendsWords.value(key, d) } }
            val kg: (Double?) -> String? = { it?.takeIf { d -> d.isFinite() }?.let { d -> UnitFormatter.massFromKilograms(d, system) } }
            val dec1: (Double?) -> String? = { it?.takeIf { d -> d.isFinite() }?.let { d -> TrendsWords.number(d, 1) } }
            val mins: (Double?) -> String? = { it?.takeIf { d -> d.isFinite() }?.let { d -> "${d.roundToInt()}m" } }
            return buildList {
                add(row("hrv", GooseGlossary.HRV_SHORT, rollup.hrvDelta, value = v("hrv")))
                add(row("rhr", GooseGlossary.RESTING_HR_SHORT, rollup.rhrDelta, value = v("rhr")))
                add(row("recovery", GooseGlossary.RECOVERY, rollup.recoveryDelta, value = v("recovery")))
                add(row("deep", "Deep", rollup.deepDelta, value = v("deep")))
                add(row("rem", "REM", rollup.remDelta, value = v("rem")))
                v4?.let { extra ->
                    add(row("stress", "Stress", extra.overallStressDelta, TrendsWords.signed(extra.overallStressDelta.deltaMean, 1), dec1))
                    add(row("lowest_hr_shift", GooseGlossary.HR_NADIR + " shift", extra.overallHrNadirShiftMinDelta, TrendsWords.signed(extra.overallHrNadirShiftMinDelta.deltaMean, 0)?.let { "${it}m" }, mins))
                }
                add(
                    row("weight", "Weight", rollup.bodyWeightDelta, TrendsWords.signed(weightDelta, 1)?.let { "$it ${UnitFormatter.massUnit(system)}" }, kg)
                        .copy(deltaNote = weightPercentText),
                )
            }
        }

    companion object {
        const val BASELINE_DAYS = 14
    }
}

/**
 * Bloodwork × Exposure: each biomarker across its last two draws, with the exact draw dates, the reference band, the
 * signed change, and the compound and program exposure that ran between the two draws. Read-only; the vault owns
 * the panels. Observational wording.
 */
internal class BloodworkReading(
    val summary: BiomarkerIntervalDto,
    history: TrendsHistory,
    val qualitativeValueText: String? = null,
) {
    val programs: List<ProgramRollupDto> = history.programs(summary.previousDate, summary.latestDate)
    val isQualitative: Boolean
        get() = summary.latestBand.equals("qualitative", ignoreCase = true) ||
            qualitativeValueText != null || !summary.latestValue.isFinite()
    val hasInterval: Boolean
        get() = !isQualitative && summary.previousDate != null && summary.absoluteDelta != null

    fun datesText(dates: GooseDateFormats): String {
        val latest = dates.dayMonthYear(LocalDate.parse(summary.latestDate))
        return summary.previousDate?.let { "${dates.dayMonthYear(LocalDate.parse(it))} → $latest" } ?: latest
    }

    val valuesText: String
        get() {
            if (isQualitative) return qualitativeValueText ?: "Qualitative"
            val latest = value(summary.latestValue) ?: TrendsWords.MISSING
            val prev = value(summary.previousValue) ?: return if (summary.unit.isBlank()) latest else "$latest ${summary.unit}"
            return "$prev → $latest ${summary.unit}"
        }

    val latestValueText: String
        get() {
            if (isQualitative) return qualitativeValueText ?: "Qualitative"
            val latest = value(summary.latestValue) ?: TrendsWords.MISSING
            return if (summary.unit.isBlank()) latest else "$latest ${summary.unit}"
        }

    /** `-0.30 % (-5.3%)`, or `—` with a single draw: a change needs two (never collapsed to `0`). */
    val deltaText: String
        get() {
            if (isQualitative) return qualitativeValueText ?: "Qualitative"
            val text = TrendsWords.signed(summary.absoluteDelta, 2) ?: return TrendsWords.MISSING
            val pct = TrendsWords.signed(summary.percentDelta, 1)?.let { " ($it%)" }.orEmpty()
            return "$text ${summary.unit}$pct"
        }

    val bandText: String
        get() = when (summary.latestBand.lowercase()) {
            "optimal" -> "Optimal"
            "standard" -> "In reference range"
            "out_of_range", "outofrange" -> "Out of range"
            "qualitative" -> "Qualitative"
            else -> summary.latestBand
        }

    val bulletStatus: BloodworkStatus
        get() = when (summary.latestBand.lowercase()) {
            "optimal" -> BloodworkStatus.OPTIMAL
            "standard" -> BloodworkStatus.STANDARD
            "out_of_range", "outofrange" -> BloodworkStatus.OUT_OF_RANGE
            "qualitative" -> BloodworkStatus.QUALITATIVE
            else -> if (isQualitative) BloodworkStatus.QUALITATIVE else BloodworkStatus.STANDARD
        }

    private val spec = BiomarkerVault.specFor(summary.markerKey)
    private val reference = spec?.standardBand

    val referenceText: String? get() = reference?.format(summary.unit)?.let { "Reference $it" }

    val bulletSpec: BloodworkBulletSpec
        get() {
            if (isQualitative) {
                return BloodworkBulletSpec(
                    id = "bw_${summary.markerKey}_${summary.latestDate}",
                    label = summary.displayName,
                    valueText = qualitativeValueText ?: "Qualitative",
                    status = BloodworkStatus.QUALITATIVE,
                    fraction = null,
                    qualitativePillText = qualitativeValueText ?: "QUALITATIVE",
                )
            }
            val ref = reference
            val lo = ref?.min ?: ref?.max?.let { it * 0.5 }
            val hi = ref?.max ?: ref?.min?.let { it * 1.5 }
            var frac: Float? = null
            var optStart = 0.32f
            var optEnd = 0.72f
            if (lo != null && hi != null && hi > lo && summary.latestValue.isFinite()) {
                val pad = (hi - lo) * 0.25
                val dMin = lo - pad
                val dSpan = (hi + pad) - dMin
                if (dSpan > 0.0) {
                    frac = ((summary.latestValue - dMin) / dSpan).toFloat().coerceIn(0f, 1f)
                    spec?.optimalBand?.let { opt ->
                        val oLo = maxOf(dMin, opt.min ?: lo)
                        val oHi = minOf(hi + pad, opt.max ?: hi)
                        if (oHi > oLo) {
                            optStart = ((oLo - dMin) / dSpan).toFloat().coerceIn(0f, 1f)
                            optEnd = ((oHi - dMin) / dSpan).toFloat().coerceIn(optStart, 1f)
                        }
                    }
                }
            }
            return BloodworkBulletSpec(
                id = "bw_${summary.markerKey}_${summary.latestDate}",
                label = summary.displayName,
                valueText = latestValueText,
                status = bulletStatus,
                fraction = frac,
                optimalStart = optStart,
                optimalEnd = optEnd,
            )
        }

    /** Exposure between the two draws: the linked compound with dose and adherence, then every overlapping program. */
    fun exposureBadges(dates: GooseDateFormats): List<String> = buildList {
        summary.linkedCompoundId?.let { cid ->
            val parts = mutableListOf(TrendsCompounds.name(cid))
            // The core adds up in the compound's own unit and says which unit that is. No amount prints nothing.
            val unit = summary.meanDailyDoseUnit?.let { DoseUnit.valueOf(it.name) }
            summary.meanDailyDoseCanonical?.takeIf { it.isFinite() }?.let {
                if (unit != null) parts.add("${GooseFormatter.level(it, unit, estimated = false).text}/day avg")
            }
            summary.dosesLeftOut?.let { parts.add(it.text) }
            summary.intervalAdherencePct?.takeIf { it.isFinite() }?.let { parts.add("${it.roundToInt()}% adherence") }
            add(parts.joinToString(" · "))
        }
        programs.forEach { add("${it.title} · from ${dates.dayMonth(LocalDate.parse(it.startDayIso))}") }
        summary.activeProgramIds.filter { id -> programs.none { it.programId == id } }.forEach { add(it) }
    }

    /** A read-only reference gauge: the band padded a quarter of its width each side, the latest value lit. */
    val scale: ScaleSpec?
        get() {
            val ref = reference ?: return null
            val lo = ref.min ?: ref.max?.let { it * 0.5 } ?: return null
            val hi = ref.max ?: ref.min?.let { it * 1.5 } ?: return null
            if (hi <= lo || !summary.latestValue.isFinite()) return null
            val pad = (hi - lo) * 0.25
            val min = ((lo - pad) * SCALE).roundToInt().toLong()
            val max = ((hi + pad) * SCALE).roundToInt().toLong()
            val value = (summary.latestValue * SCALE).roundToInt().toLong().coerceIn(min, max)
            return ScaleSpec(
                mode = ScaleSpec.Mode.VernierBar, axis = ScaleSpec.Axis.Horizontal, min = min, max = max, value = value,
                step = 1, unit = summary.unit, enabled = false, id = "bloodwork_${summary.markerKey}",
                label = "${summary.displayName} reference band", quantum = 1.0 / SCALE,
                display = "${value(summary.latestValue)} ${summary.unit}", steppers = false, hapticsEnabled = false,
            )
        }

    companion object {
        const val SCALE = 100.0

        fun value(v: Double?): String? {
            if (v == null || !v.isFinite()) return null
            return TrendsWords.number(v, if (abs(v) >= 100) 0 else if (abs(v) >= 10) 1 else 2)
        }
    }
}
