package com.noop.ui.today

import androidx.compose.runtime.Immutable
import com.noop.analytics.EffortScore
import com.noop.biohack.DoseEvent
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseNextDose
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseSays
import com.noop.biohack.format.againstLimit
import com.noop.biohack.format.almostGone
import com.noop.biohack.format.at
import com.noop.biohack.format.deleted
import com.noop.biohack.format.deletedProgram
import com.noop.biohack.format.doseLogged
import com.noop.biohack.format.dosesDue
import com.noop.biohack.format.dosesThatDay
import com.noop.biohack.format.dosesToday
import com.noop.biohack.format.efficient
import com.noop.biohack.format.gooseSays
import com.noop.biohack.format.savedNotice
import com.noop.biohack.format.skippedDoses
import com.noop.biohack.format.tookDoses
import com.noop.biohack.format.undoneAdded
import com.noop.biohack.format.undoneChanged
import com.noop.biohack.format.undoneDeleted
import com.noop.biohack.format.undoneDue
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinWearStatus
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreUsualRange
import com.noop.domain.GooseLogic
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalKind
import com.noop.domain.TimedDatum
import com.noop.domain.normJournalKey
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.components.GooseDialBand
import com.noop.ui.designsystem.components.GooseDialCompound
import com.noop.ui.designsystem.components.GooseDialDose
import com.noop.ui.designsystem.components.GooseLevelCurve
import com.noop.ui.designsystem.components.GooseLevelMath
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPoint
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseTrack
import com.noop.ui.designsystem.components.GooseUndoItem
import com.noop.ui.recovery.MonitorVitals
import com.noop.ui.recovery.RecoveryWords
import java.time.LocalDate
import java.time.ZoneId

// What Today shows, as data. The numbers are the core's. The words are GooseFormatter's. The page only puts them in their slots.
// The iPhone's twin is `TodayModels.swift`: same names, same order, same answers.

/** The ends of the range track of each measurement. They stay the same from day to day, so that two days can be compared by eye. */
internal object TodayScale {
    /** Minutes asleep. */
    val Sleep = 240.0..600.0
    val Strain = 0.0..21.0

    /** Milliseconds. */
    val Hrv = 50.0..120.0

    /** Milligrams at bedtime. */
    val CaffeineAtBed = 0.0..150.0

    fun track(
        scale: ClosedFloatingPointRange<Double>,
        marker: Double?,
        band: ClosedFloatingPointRange<Double>? = null,
        tone: GooseTone = GooseTone.None,
    ) = GooseTrack(
        scaleLow = scale.start, scaleHigh = scale.endInclusive,
        band = band?.let { GooseTrack.Band(it.start, it.endInclusive) }, marker = marker, tone = tone,
    )
}

internal enum class TodayMetricKind(val label: String, val scale: ClosedFloatingPointRange<Double>) {
    Sleep("Sleep", TodayScale.Sleep),
    Strain("Strain", TodayScale.Strain),
    Hrv("HRV", TodayScale.Hrv),
    CaffeineAtBed("Caffeine at bed", TodayScale.CaffeineAtBed),
}

/** One row under the dial. */
@Immutable
internal data class TodayMetric(
    val kind: TodayMetricKind,
    val shown: GooseShown,
    val note: String? = null,
    val noteTone: GooseTone = GooseTone.None,
    val track: GooseTrack,
    /** The mark of the compound whose level it is. The track has its colour. */
    val compound: GooseMark? = null,
)

/** The day the page is of, as it was read. [snapshot] is null while the day loads, and when it [failed] to. */
@Immutable
internal data class TodayFacts(
    val snapshot: GooseTodaySnapshot?,
    val failed: Boolean,
    val isToday: Boolean,
    val isPaired: Boolean = true,
    /** Days with a stored row. None at all means nobody has worn a strap yet. */
    val storedDays: Int = 0,
    val reads: TodayReads = TodayReads(),
) {
    val core: CoreGooseWire.CoreTodaySnapshot? get() = snapshot?.todayCore?.core

    /** A bar while something loads, a dash when it did not. */
    val waiting: GooseShown get() = if (failed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading

    /** The same for what comes from the journal. It is read after the day. */
    val journalWaiting: GooseShown
        get() = if (failed || snapshot?.doseRead == TodayRead.Failed || snapshot?.doseRead == TodayRead.Done) {
            GooseShown.Missing(GooseMissing.NotLoaded)
        } else {
            GooseShown.Loading
        }

    /** Last night is still arriving, so nothing read from it is final. */
    val isOpen: Boolean get() = isToday && snapshot?.day?.sleepSettled == false
}

/** The four rows, Recovery on the dial, and why any of them is missing. */
internal object TodayMetrics {
    fun rows(facts: TodayFacts): List<TodayMetric> {
        val snapshot = facts.snapshot
        if (snapshot == null || facts.failed) {
            return TodayMetricKind.entries.map { TodayMetric(it, facts.waiting, track = TodayScale.track(it.scale, marker = null)) }
        }
        return listOf(sleep(facts, snapshot), strain(facts, snapshot), hrv(facts, snapshot), caffeineAtBed(facts))
    }

    private fun sleep(facts: TodayFacts, snapshot: GooseTodaySnapshot): TodayMetric {
        val minutes = snapshot.day?.sleepMinutes.known(above = 0.0)
        val efficiency = snapshot.day?.efficiency?.takeIf { it > 0.0 && it <= 1.0 }
        return TodayMetric(
            TodayMetricKind.Sleep, minutes?.let { GooseShown.Value(GooseFormatter.duration(it)) } ?: GooseShown.Missing(whyNoNight(facts)),
            note = if (facts.isOpen) GooseMissing.Settling.text else efficiency?.let { GooseFormatter.efficient(it * 100) },
            track = TodayScale.track(TodayScale.Sleep, marker = minutes),
        )
    }

    private fun strain(facts: TodayFacts, snapshot: GooseTodaySnapshot): TodayMetric {
        val strain = GooseLogic.effortToWhoopStrain(snapshot.day?.effort).known()
        return TodayMetric(
            TodayMetricKind.Strain, strain?.let { GooseShown.Value(GooseFormatter.strain(it)) } ?: GooseShown.Missing(whyNoStrain(facts, snapshot)),
            note = against(strain, snapshot.typedBaselines.strain21?.value, facts, TodayWeek::strainDays, decimals = 1) { have, need ->
                GooseMissing.TooFewDays(have, need)
            },
            track = TodayScale.track(TodayScale.Strain, marker = strain),
        )
    }

    private fun hrv(facts: TodayFacts, snapshot: GooseTodaySnapshot): TodayMetric {
        val ms = snapshot.day?.hrv.known(above = 0.0)
        val usual = facts.reads.ranges.value?.byKey?.get("hrv") as? CoreUsualRange.Range.Own
        return TodayMetric(
            TodayMetricKind.Hrv, ms?.let { GooseShown.Value(GooseFormatter.hrv(it)) } ?: GooseShown.Missing(whyNoNight(facts, needsBeats = true)),
            note = if (facts.isOpen) GooseMissing.Settling.text
            else against(ms, snapshot.typedBaselines.hrvRmssdMs?.value, facts, TodayWeek::hrvDays, decimals = 0),
            track = TodayScale.track(TodayScale.Hrv, marker = ms, band = usual?.let { it.low..it.high }, tone = GooseTone.Good),
        )
    }

    /**
     * The core's one answer (`caffeineAtBedtimeMg` of `goose.todayCore`): what is left at the day's bedtime, meals and own half-life
     * counted. The Journal and the dial read the same field, and so does the iPhone.
     */
    private fun caffeineAtBed(facts: TodayFacts): TodayMetric {
        val id = ClinicalCatalog.CAFFEINE.id
        val limit = TodayLevels.limit(facts.snapshot?.todayCore.spec(id))
        val band = limit?.let { TodayScale.CaffeineAtBed.start..it }
        val mark = facts.core?.let { TodayLevels.mark(id, facts.snapshot?.todayCore.spec(id)) }
        fun without(shown: GooseShown) = TodayMetric(
            TodayMetricKind.CaffeineAtBed, shown, track = TodayScale.track(TodayScale.CaffeineAtBed, marker = null, band = band), compound = mark,
        )
        val core = facts.core ?: return without(facts.journalWaiting)
        val mg = core.caffeineAtBedtimeMg
        if (!mg.isFinite()) return without(GooseShown.Missing(GooseMissing.NotLoaded))
        if (mg <= 0.0 && core.caffeineActiveNowMg <= 0.0) return without(GooseShown.Missing(GooseMissing.NotLogged))
        val isAbove = limit != null && mg > limit
        // A level that some doses are missing from says so before anything else.
        val leftOut = core.channels.firstOrNull { TodayLevels.canonical(it.compoundId) == id }?.dosesLeftOut?.text
        return TodayMetric(
            TodayMetricKind.CaffeineAtBed, GooseShown.Value(GooseFormatter.level(mg, DoseUnit.MG)),
            note = leftOut ?: limit?.let { GooseFormatter.againstLimit(GooseFormatter.amount(it, DoseUnit.MG), isAbove) },
            noteTone = if (isAbove || leftOut != null) GooseTone.Middle else GooseTone.None,
            track = TodayScale.track(TodayScale.CaffeineAtBed, marker = mg, band = band), compound = mark,
        )
    }

    // ---- Recovery ----

    fun recovery(facts: TodayFacts): GooseShown {
        val snapshot = facts.snapshot
        if (snapshot == null || facts.failed) return facts.waiting
        return score(snapshot)?.let { GooseShown.Value(GooseFormatter.percent(it)) } ?: GooseShown.Missing(whyNoRecovery(snapshot))
    }

    /** The core's band of the score. Without a score, what the dash stands for. */
    fun band(snapshot: GooseTodaySnapshot): GooseDialBand = if (score(snapshot) == null) GooseDialBand.Words("Recovery") else {
        when (snapshot.day?.recoveryBand) {
            "green" -> GooseDialBand.High
            "yellow" -> GooseDialBand.Middle
            "red" -> GooseDialBand.Low
            else -> GooseDialBand.Words("Recovery")
        }
    }

    fun comparison(facts: TodayFacts): String? {
        val snapshot = facts.snapshot ?: return null
        return against(score(snapshot), snapshot.typedBaselines.chargePct?.value, facts, TodayWeek::recoveryDays, decimals = 0)
    }

    /** The newest finished score, while last night still arrives. It has its own date, so it is never read as this morning's. */
    fun lastScore(facts: TodayFacts): Pair<LocalDate, Double>? =
        facts.snapshot?.lastScored?.takeIf { facts.isOpen && score(facts.snapshot) == null }

    private fun score(snapshot: GooseTodaySnapshot): Double? =
        snapshot.day?.charge.known()?.takeIf { snapshot.calibrationStatus?.canShowRecoveryPct != false }

    /** Why the day has no score, in the order Recovery itself has. A night that can still change is never called too short. */
    fun whyNoRecovery(snapshot: GooseTodaySnapshot): GooseMissing {
        val known = why(snapshot)
        val calibration = snapshot.calibrationStatus
        return when {
            snapshot.dayReadFailed -> GooseMissing.NotLoaded
            // Neither changes with more nights: a watch's are not counted among them.
            known != null && (known == GooseMissing.NotWorn || known == GooseMissing.WatchOnly) -> known
            snapshot.day?.sleepSettled == false -> GooseMissing.Settling
            calibration?.stage == GooseCalibrationStage.DAY0_EMPTY -> GooseMissing.NoNights
            isBeingWorkedOut(snapshot) -> GooseMissing.BeingWorkedOut
            known != null -> known
            snapshot.day?.sleepMinutes == null -> GooseMissing.NoSleep
            calibration == null || calibration.canShowRecoveryPct -> GooseMissing.NotLoaded
            // After more than 14 days without a night the baseline is too old, and one night brings it back.
            calibration.stage == GooseCalibrationStage.STALE -> GooseMissing.TooFewNights(0, 1)
            else -> GooseMissing.TooFewNights(calibration.validNights, GooseCalibrationStage.SEED_NIGHTS)
        }
    }

    /** The core's own reason for a missing score, in Recovery's words. */
    private fun why(snapshot: GooseTodaySnapshot): GooseMissing? =
        snapshot.chargeProvenance?.let { RecoveryWords.why(it.reason, it.reasonDetail) }

    // ---- Why nothing is there ----

    /**
     * Which reason comes first is the skill's order: not worn, settling, being worked out, then what the night itself lacks.
     * [needsBeats]: HRV.
     */
    fun whyNoNight(facts: TodayFacts, needsBeats: Boolean = false): GooseMissing {
        val snapshot = facts.snapshot
        if (snapshot == null || facts.failed || snapshot.dayReadFailed) return GooseMissing.NotLoaded
        val known = why(snapshot)
        return when {
            known == GooseMissing.NotWorn -> GooseMissing.NotWorn
            facts.isOpen || known == GooseMissing.Settling -> GooseMissing.Settling
            isBeingWorkedOut(snapshot) -> GooseMissing.BeingWorkedOut
            facts.storedDays == 0 -> GooseMissing.NoNights
            known == GooseMissing.NoSleep || snapshot.day?.sleepMinutes.known(above = 0.0) == null -> GooseMissing.NoSleep
            needsBeats && known != null &&
                (known == GooseMissing.TooFewCleanBeats || known == GooseMissing.NotEnoughHeartRate || known == GooseMissing.WatchOnly) -> known
            else -> GooseMissing.NotMeasured
        }
    }

    private fun whyNoStrain(facts: TodayFacts, snapshot: GooseTodaySnapshot): GooseMissing = when {
        snapshot.dayReadFailed -> GooseMissing.NotLoaded
        isBeingWorkedOut(snapshot) -> GooseMissing.BeingWorkedOut
        !facts.isPaired && facts.storedDays == 0 -> GooseMissing.NoStrap
        else -> when (snapshot.day?.effortRefusal) {
            EffortScore.Refusal.NO_MAXIMUM_HEART_RATE, EffortScore.Refusal.NO_RESTING_HEART_RATE, EffortScore.Refusal.INVALID_RESERVE ->
                GooseMissing.NotMeasured
            else -> GooseMissing.NotEnoughHeartRate
        }
    }

    private fun isBeingWorkedOut(snapshot: GooseTodaySnapshot) = snapshot.scoresBeingWorkedOut || snapshot.day?.scoresBeingWorkedOut == true

    // ---- Against the days before ----

    /**
     * `+12 vs 7 days`: against the average of the seven days before this one. This day is not in it, and neither are rest and sick days.
     * The average and how many days it needs are the core's (`GooseBaselines.weekBefore`).
     */
    fun against(
        value: Double?,
        mean: Double?,
        facts: TodayFacts,
        days: (TodayWeek) -> Int,
        decimals: Int,
        tooFew: (Int, Int) -> GooseMissing = { have, need -> GooseMissing.TooFewNights(have, need) },
    ): String? {
        if (value == null) return null
        val against = "7 days"
        if (facts.snapshot?.sevenDayNotLoaded == true) return GooseFormatter.comparisonNotLoaded("vs $against")
        if (mean != null) return GooseFormatter.difference(value - mean, decimals, against).text
        // How many there are is counted beside the page. Until then there is nothing to say.
        val week = facts.reads.week.value ?: return null
        return tooFew(days(week), week.needed).text
    }
}

private fun Double?.known(above: Double? = null): Double? = this?.takeIf { it.isFinite() && (above == null || it > above) }

/** The compound as the user has it: one of their own, or the catalogue's. */
internal fun TodayCoreBase?.spec(id: String): PkCompoundSpec? =
    ClinicalCatalog.findByIdOrAlias(id) ?: this?.customCompounds?.firstOrNull { it.id == id }

/** The core's levels of a day, each in the unit its compound is dosed in. */
@Immutable
internal class TodayLevels(private val base: TodayCoreBase) {
    /** [limit]: what may be left at bed, in the same unit. Only some compounds have one. */
    class Level(val id: String, val curve: GooseLevelCurve, val limit: Double?)

    /** The compounds with a curve that day, in the core's order. */
    val all: List<Level> = base.core.channels.mapNotNull { channel ->
        val id = canonical(channel.compoundId)
        val spec = base.spec(channel.compoundId) ?: return@mapNotNull null
        val (measure, factor) = measure(spec) ?: return@mapNotNull null
        val count = channel.rawCanonicalSamples.size
        if (count < 2) return@mapNotNull null
        val start = base.core.windowStartEpochSec
        val moments = TodayDialSources.sampleEpochs(start, base.core.windowEndEpochSec - start, count)
        Level(
            id,
            GooseLevelCurve(
                mark = mark(id, spec), name = name(id, spec), measure = measure,
                points = List(count) { index ->
                    val level = channel.rawCanonicalSamples[index].toDouble()
                    GooseLevelPoint(moments[index], if (level.isFinite()) level * factor else null)
                },
                peak = channel.peakInHistoryCanonical * factor,
            ),
            limit(spec)?.let { it * factor },
        )
    }

    operator fun get(id: String): Level? = canonical(id).let { key -> all.firstOrNull { it.id == key } }

    /** The level at a moment, as every row writes it. Null outside the day. */
    fun shown(id: String, at: Long): GooseReadout? = this[id]?.curve?.let { curve ->
        GooseLevelMath.level(curve.points, at)?.let(curve.measure::readout)
    }

    fun name(id: String): String = name(id, base.spec(id))
    fun mark(id: String): GooseMark = mark(id, base.spec(id))

    /** Nobody can give this one a level. */
    fun hasNoCurve(id: String): Boolean = base.spec(id)?.let { !isDrawn(it) || measure(it) == null } ?: true

    companion object {
        fun canonical(id: String): String = GooseCompoundColors.canonicalKey(id)

        /** The catalogue's whole name, brackets and all: `Semaglutide (SC Weekly)`. */
        fun name(id: String, spec: PkCompoundSpec?): String = spec?.name ?: id

        /** The compound's place, as the store keeps it. One without a curve has the grey ring. */
        fun mark(id: String, spec: PkCompoundSpec?): GooseMark {
            val places = GooseCompoundColors.places
            val place = places[canonical(id)] ?: places[id]
            return when {
                spec != null && !isDrawn(spec) -> GooseMark.NoCurve
                place != null -> GooseMark.Place(place)
                else -> if (spec == null) GooseMark.NoCurve else GooseMark.NeverLogged
            }
        }

        /** What the core says may be left at bed, in the unit it solves in. */
        fun limit(spec: PkCompoundSpec?): Double? = spec?.let { it.clearanceThresholdCanonical ?: it.bedtimeCautionCanonicalMg }

        private fun isDrawn(spec: PkCompoundSpec): Boolean = when (spec.model) {
            is KineticModel.HomeostaticIntake, is KineticModel.TissueStore, is KineticModel.TissueSaturation -> false
            else -> true
        }

        /** A level starts in the unit of the doses. A curve that is no amount has none. */
        private fun measure(spec: PkCompoundSpec): Pair<GooseLevelMeasure, Double>? = when (spec.model) {
            is KineticModel.SaturableEthanol -> GooseLevelMeasure.BloodAlcohol to 1.0
            is KineticModel.PhaseEnvelope -> null
            else -> spec.defaultDose.unit.let { GooseLevelMeasure.Dose(it) to 1.0 / it.toCanonicalFactor }
        }
    }
}

/** The row of the Health monitor. */
internal object TodayVitals {
    /** A range from another date cannot judge this day's measurements. */
    fun row(facts: TodayFacts): GooseRowKind = when (val ranges = facts.reads.ranges) {
        TodayAnswer.Loading -> GooseRowKind.Value(GooseShown.Loading)
        TodayAnswer.Failed -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
        is TodayAnswer.Known -> {
            val snapshot = facts.snapshot
            val vitals = snapshot?.takeIf { facts.reads.date == null || facts.reads.date == it.date }?.let {
                MonitorVitals(it.date, it.day, ranges.found.byKey)
            }
            val summary = vitals?.summary(compact = true)
            val few = vitals?.items?.firstNotNullOfOrNull {
                if (it.evaluation.value == null) null else it.range as? CoreUsualRange.Range.TooFew
            }
            when {
                vitals == null -> GooseRowKind.Value(facts.waiting)
                summary != null -> GooseRowKind.Link(summary)
                few != null -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.TooFewNights(few.nights, few.needed)))
                else -> GooseRowKind.Value(GooseShown.Missing(TodayMetrics.whyNoNight(facts)))
            }
        }
    }
}

/** What stands on the dial. */
internal object TodayDialModel {
    /**
     * The compound of the inner ring. [chosen] is the user's. By itself it is the one with the largest share of its limit at bed.
     */
    fun compound(levels: TodayLevels, core: CoreGooseWire.CoreTodaySnapshot, chosen: String?, isToday: Boolean, now: Long): Pair<String, GooseDialCompound>? {
        fun shareAtBed(level: TodayLevels.Level): Double {
            val limit = level.limit?.takeIf { it > 0 } ?: return 0.0
            return (GooseLevelMath.level(level.curve.points, core.bedtimeEpochSec) ?: 0.0) / limit
        }
        val own = levels.all.filter { it.limit != null && ring(it, core, isToday, now) != null }.maxByOrNull(::shareAtBed)
        val level = chosen?.let { levels[it] } ?: own ?: return null
        return ring(level, core, isToday, now)?.let { level.id to it }
    }

    /**
     * From the dose until the curve falls below its limit, both read off the core's curve. Without a limit: until it is under 1% of the
     * day's highest.
     */
    private fun ring(level: TodayLevels.Level, core: CoreGooseWire.CoreTodaySnapshot, isToday: Boolean, now: Long): GooseDialCompound? {
        val points = level.curve.points
        val least = level.limit ?: (GooseLevelMath.highest(points) / 100)
        if (least <= 0) return null
        val last = points.indexOfLast { (it.level ?: 0.0) >= least }
        if (last < 0) return null
        val first = points.subList(0, last + 1).indexOfLast { (it.level ?: 0.0) < least } + 1
        val dose = core.doseMarks.lastOrNull { TodayLevels.canonical(it.compoundId) == level.id && it.takenAtEpochSec <= points[first].at }
        return GooseDialCompound(
            mark = level.curve.mark, name = level.curve.name, from = dose?.takenAtEpochSec ?: points[first].at, until = points[last].at,
            estimatedFrom = now.takeIf { isToday },
        )
    }

    /** Every dose that was taken that day, at its own moment, one from a program too. */
    fun doses(core: CoreGooseWire.CoreTodaySnapshot, levels: TodayLevels, stored: List<DoseEvent>, zone: ZoneId): List<GooseDialDose> =
        core.doseMarks.map { mark ->
            val id = TodayLevels.canonical(mark.compoundId)
            val name = levels.name(mark.compoundId)
            val dose = stored.firstOrNull { it.takenAtEpochSec == mark.takenAtEpochSec && TodayLevels.canonical(it.compoundId) == id }
            val amount = dose?.let { GooseFormatter.amount(if (it.doseUnknown) null else it.doseAmount, it.doseUnit) }
            // Read aloud only, one after the other: what, then when.
            val spoken = listOf(
                amount?.let { GooseFormatter.dose(it, name) } ?: name,
                GooseFormatter.doseTime(mark.takenAtEpochSec, zone, dose?.utcOffsetSeconds),
            )
            GooseDialDose(at = mark.takenAtEpochSec, mark = levels.mark(mark.compoundId), spoken = spoken.joinToString(", "))
        }

    /** What a finger on the dial reads: the heart rate, then the compound on the ring. */
    fun read(moment: Long, heart: List<TimedDatum>, levels: TodayLevels?, compound: String?): List<Pair<String, GooseShown>> = buildList {
        heartRate(moment, heart)?.let { add("Heart rate" to GooseShown.Value(GooseFormatter.heartRate(it))) }
        val name = compound?.let { levels?.get(it)?.curve?.name }
        val level = compound?.let { levels?.shown(it, moment) }
        if (name != null && level != null) add(name to GooseShown.Value(level))
    }

    /** The length of one heart-rate bucket, which is stamped with its start. */
    const val HEART_BUCKET_SEC = 300L

    /** The heart rate of the bucket a moment falls in, never a neighbour's across a gap. [heart] is in order of time. */
    fun heartRate(at: Long, heart: List<TimedDatum>): Double? {
        val found = heart.binarySearchBy(at) { it.ts }
        val bucket = heart.getOrNull(if (found >= 0) found else -found - 2) ?: return null
        return bucket.value?.takeIf { at - bucket.ts < HEART_BUCKET_SEC && it.isFinite() }
    }

    /**
     * What the goose says while its whisper stands. The twin decides how it is and which numbers go with that. A past day has only its
     * Recovery and its HRV.
     */
    fun says(state: TwinStateId?, signal: GooseTwinSignalSnapshot?, isCombo: Boolean, isToday: Boolean): String {
        if (!isCombo || state == null || signal == null) return GooseFormatter.gooseSays(GooseSays.Honk)
        val scores = GooseSays.Other(signal.chargePct, signal.hrvRmssdMs)
        val what = when {
            !isToday -> scores
            signal.wearStatus == TwinWearStatus.OFF_WRIST -> GooseSays.NotWorn
            else -> when (state) {
                TwinStateId.OFF_WRIST -> GooseSays.NotWorn
                TwinStateId.Z4_Z5_SPRINT -> GooseSays.RunningHard(signal.liveBpm?.toDouble(), signal.dayStrain)
                TwinStateId.BATEMAN_WIRED_EYE, TwinStateId.CAFFEINE_PEAK -> GooseSays.FullOfCaffeine(
                    signal.caffeineActiveNowMg.takeIf { it > 0 }?.let { GooseFormatter.level(it, DoseUnit.MG) },
                )
                TwinStateId.SLEEP_LOAF -> GooseSays.Asleep(signal.sleepMinutes, signal.restingHrBpm?.toDouble())
                TwinStateId.POST_MEAL_PECK_GULP -> GooseSays.Fed(signal.lastMealKcal?.toDouble())
                TwinStateId.BREATHWORK_FLOAT -> GooseSays.BreathingSlowly(signal.hrvRmssdMs)
                TwinStateId.IDLE_PERCH, TwinStateId.SAILING_REGATTA -> scores
            }
        }
        return GooseFormatter.gooseSays(what)
    }

    /** The goose's mood in the row under the Pond. */
    fun mood(state: TwinStateId?): String = when (state) {
        TwinStateId.OFF_WRIST -> "not worn"
        TwinStateId.Z4_Z5_SPRINT -> "running hard"
        TwinStateId.BREATHWORK_FLOAT -> "breathing slowly"
        TwinStateId.SAILING_REGATTA -> "sailing"
        TwinStateId.BATEMAN_WIRED_EYE, TwinStateId.CAFFEINE_PEAK -> "wide awake"
        TwinStateId.SLEEP_LOAF -> "asleep"
        TwinStateId.POST_MEAL_PECK_GULP -> "well fed"
        TwinStateId.IDLE_PERCH, null -> "resting"
    }
}

/**
 * The compounds on board and the plot over them. [figure] is the compound on the dial, and [choice] the core's choice of curves for this
 * moment, null while it is asked. For a day that is over the core's list is that of its bedtime.
 */
@Immutable
internal class TodayOnBoard(
    core: CoreGooseWire.CoreTodaySnapshot,
    levels: TodayLevels,
    choice: CoreBiohack.LevelChoice?,
    isToday: Boolean,
    now: Long,
    zone: ZoneId,
) {
    class Row(val id: String, val name: String, val mark: GooseMark, val shown: GooseShown, val detail: String? = null)

    val rows: List<Row>
    val curves: List<GooseLevelCurve> = choice?.drawn.orEmpty().mapNotNull { levels[it]?.curve }

    /** What is on board and not on the plot, in the core's order. Each has its row below. */
    val others: List<String>

    /** The compounds that are almost gone, in one line. */
    val almostGone: String? = GooseFormatter.almostGone(core.onBoard?.almostGoneIds.orEmpty().map(levels::name))

    init {
        val moment = if (isToday) now else core.bedtimeEpochSec
        // The rows stand in the plot's order: the drawn ones first.
        val place = (choice?.drawn.orEmpty() + choice?.notDrawn.orEmpty()).map(TodayLevels::canonical).withIndex().associate { it.value to it.index }
        val ids = core.onBoard?.compoundIds.orEmpty().map(TodayLevels::canonical).distinct()
        others = if (choice == null) emptyList() else (choice.notDrawn + core.moreChannelIds).map(TodayLevels::canonical).distinct().filter { it in ids }.map(levels::name)
        rows = ids.withIndex().sortedBy { place[it.value] ?: (place.size + it.index) }.map { (_, id) ->
            val leftOut = core.channels.firstOrNull { TodayLevels.canonical(it.compoundId) == id }?.dosesLeftOut?.text
            val assumed = core.weightAssumed.takeIf { id == ClinicalCatalog.ETHANOL.id }
            Row(
                id, levels.name(id), levels.mark(id),
                // The core sends twelve curves. What it names beyond them (`moreChannelIds`) has its row, and no level.
                shown = levels.shown(id, moment)?.let { GooseShown.Value(it) }
                    ?: GooseShown.Missing(if (levels.hasNoCurve(id)) GooseMissing.NoCurve else GooseMissing.NotLoaded),
                detail = leftOut ?: assumed ?: GooseFormatter.at(moment, zone).takeUnless { isToday },
            )
        }
    }

    companion object {
        /** How many rows stand before "Show 6 more". */
        const val FIRST = 8
    }
}

/** The Doses row, the check-in and the question from it. */
internal object TodayLogged {
    /** `4 taken, next at 21:30`. While something is due it says that, so the page never reads as if nothing were left. */
    fun doses(snapshot: GooseTodaySnapshot, core: CoreGooseWire.CoreTodaySnapshot, zone: ZoneId): String {
        val due = snapshot.dueCounts.due
        if (due > 0) return GooseFormatter.dosesDue(due)
        val next = snapshot.pendingSchedules.filter { it.phase == CoreBiohack.DueSlotPhase.COMING_UP }.minOfOrNull { it.scheduledEpochSec }
        val runs = snapshot.dayProfile?.pk24hSnap?.activeSchedules?.isNotEmpty() == true
        val after = next?.let { GooseNextDose.At(it) } ?: if (runs) GooseNextDose.None else GooseNextDose.NoSchedule
        return GooseFormatter.dosesToday(core.doseMarks.size, after, zone)
    }

    /** `4 taken, 1 missed`, by the core's calendar. Null on a day with no dose at all. */
    fun doses(day: TodayPastDoses): String? =
        GooseFormatter.dosesThatDay(taken = day.taken + day.unscheduled, skipped = day.skipped, missed = day.due - day.taken - day.skipped)

    private val hour = Regex("""\b([01]\d|2[0-3]):([0-5]\d)\b""")

    /**
     * The first question of the check-in that is not answered. One whose words name an hour waits for it, because an answer in the
     * morning would be wrong. One about a target is left to the check-in, which knows whether there is one.
     */
    fun question(items: List<JournalCatalogItem>, answers: Map<String, Boolean>, minuteOfDay: Int): JournalCatalogItem? = items.firstOrNull { item ->
        val words = item.display
        if (item.kind != JournalKind.Bool || normJournalKey(item.canonical) in answers || words.contains("target", ignoreCase = true)) {
            return@firstOrNull false
        }
        val at = hour.find(words)?.destructured?.let { (hours, minutes) -> hours.toInt() * 60 + minutes.toInt() } ?: return@firstOrNull true
        // The Goose day ends at 04:00, so 01:30 is late and not early.
        (if (minuteOfDay < 4 * 60) minuteOfDay + 1_440 else minuteOfDay) >= at
    }
}

/** One row of "Can be undone" for each tap, in the core's list. */
internal object TodayUndo {
    fun item(operation: UndoableOperation, nowMs: Long, zone: ZoneId): GooseUndoItem? {
        val left = operation.endsAtMs - nowMs
        if (left <= 0) return null
        return GooseUndoItem(
            id = operation.id, title = title(operation, zone), detail = GooseFormatter.time(operation.madeAtMs / 1_000, zone),
            minutesLeft = ((left + 59_999) / 60_000).toInt(),
        )
    }

    /** What the tap did. */
    fun title(operation: UndoableOperation, zone: ZoneId): String {
        val doses = operation.counts["doses"] ?: 1
        val moment = operation.madeAtMs / 1_000
        return when (operation.act) {
            "deleted" -> if (operation.kind.startsWith("program")) GooseFormatter.deletedProgram(operation.name) else GooseFormatter.deleted(operation.name)
            "skipped" -> GooseFormatter.skippedDoses(doses)
            "changed" -> GooseFormatter.savedNotice(operation.name)
            "logged", "taken" -> if (doses == 1 && operation.name.isNotEmpty()) GooseFormatter.doseLogged(operation.name)
            else GooseFormatter.tookDoses(doses, moment, zone)
            else -> if (operation.name.isEmpty()) GooseFormatter.tookDoses(doses, moment, zone) else GooseFormatter.savedNotice(operation.name)
        }
    }

    /** After it worked. */
    fun undone(operation: UndoableOperation): String {
        val names = List(maxOf(operation.counts["doses"] ?: 1, 1)) { operation.name }
        return when (operation.act) {
            "deleted" -> GooseFormatter.undoneDeleted(operation.name)
            "skipped", "taken" -> GooseFormatter.undoneDue(names)
            "changed", "keptApart" -> GooseFormatter.undoneChanged(operation.name)
            else -> GooseFormatter.undoneAdded(names, areDoses = operation.kind.startsWith("dose"))
        }
    }

    private val UndoableOperation.act: String get() = kind.substringAfterLast('.')
}
