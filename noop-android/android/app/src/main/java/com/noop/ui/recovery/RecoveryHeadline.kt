package com.noop.ui.recovery

import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeReasonDetail
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseValueSource
import com.noop.domain.GooseLogic
import com.noop.domain.RecoveryTier
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.designsystem.components.GooseGuide
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightLines
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.today.GooseCalibrationStage
import java.time.LocalDate
import kotlin.math.abs

/**
 * The tier of a day's Recovery: the core's band ("red", "yellow", "green"; `read.day`). [charge] places a day the core
 * gave no band, which is sample data and a working score read from the provenance.
 */
internal fun recoveryTierOf(band: String?, charge: Double?): RecoveryTier = when (band) {
    "green" -> RecoveryTier.High
    "yellow" -> RecoveryTier.Medium
    "red" -> RecoveryTier.Low
    else -> GooseLogic.recoveryTier(charge)
}

/** Which of the formatter's words belongs to what the core answered. No number is made here. */
internal object RecoveryWords {
    val guides = listOf(GooseGuide(at = 0.67f, label = "High 67"), GooseGuide(at = 0.34f, label = "Low 34"))

    fun score(day: RecoveryDay): GooseShown =
        day.score?.let { GooseShown.Value(GooseFormatter.percent(it)) } ?: GooseShown.Missing(missingScore(day))

    /** Why the day has no score. A night that can still change is never called too short. */
    fun missingScore(day: RecoveryDay): GooseMissing {
        val scored = day.scored[day.date]
        val known = why(scored?.reason, scored?.reasonDetail)
        val calibration = day.calibration
        return when {
            // Neither changes with more nights: a watch's are not counted among them.
            known != null && (known == GooseMissing.NotWorn || known == GooseMissing.WatchOnly) -> known
            !day.isSettled -> GooseMissing.Settling
            calibration?.stage == GooseCalibrationStage.DAY0_EMPTY -> GooseMissing.NoNights
            day.isBeingWorkedOut || day.rebuild?.waits(day.date) == true -> GooseMissing.BeingWorkedOut
            known != null -> known
            // Totals of a night are a night, without its hours.
            day.night.night == null && day.night.figures == null && day.row?.sleepMinutes == null -> GooseMissing.NoSleep
            calibration == null || calibration.canShowRecoveryPct -> GooseMissing.NotLoaded
            // After more than 14 days without a night the baseline is too old, and one night brings it back.
            calibration.stage == GooseCalibrationStage.STALE -> GooseMissing.TooFewNights(0, 1)
            else -> GooseMissing.TooFewNights(calibration.validNights, GooseCalibrationStage.SEED_NIGHTS)
        }
    }

    /** The core's own reason for a missing score, `ChargeProvenance.reason`. Null for one that is no reason, such as `scored`. */
    fun why(reason: String?, detail: ChargeReasonDetail? = null): GooseMissing? = when (reason) {
        ChargeReason.OFF_WRIST.wire -> GooseMissing.NotWorn
        ChargeReason.NO_SLEEP.wire -> GooseMissing.NoSleep
        ChargeReason.SLEEP_UNSETTLED.wire -> GooseMissing.Settling
        ChargeReason.HRV_MISSING.wire, ChargeReason.HRV_REFUSED_OVERCOUNT.wire, ChargeReason.LOW_CONFIDENCE.wire,
        ChargeReason.HRV_TOO_FEW_BEATS.wire,
        -> GooseMissing.TooFewCleanBeats
        ChargeReason.WATCH_ONLY.wire -> GooseMissing.WatchOnly
        ChargeReason.RHR_MISSING.wire, ChargeReason.RHR_TOO_FEW_READINGS.wire -> GooseMissing.NotEnoughHeartRate
        ChargeReason.HRV_BASELINE_CALIBRATING.wire, ChargeReason.HRV_BASELINE_RECALIBRATING.wire ->
            detail?.let { GooseMissing.TooFewNights(it.have, it.need) }
        else -> null
    }

    fun isCalibrating(reason: String?): Boolean =
        reason == ChargeReason.HRV_BASELINE_CALIBRATING.wire || reason == ChargeReason.HRV_BASELINE_RECALIBRATING.wire

    /** Nothing was slept, or nothing was worn: no part of the score has anything to show. */
    fun hasNoNight(day: RecoveryDay): Boolean =
        day.score == null && RecoveryPart.entries.none { it.measured(day.row) != null } && day.row?.sleepMinutes == null &&
            missingScore(day) in setOf(GooseMissing.NoSleep, GooseMissing.NotWorn, GooseMissing.NoNights)

    /** The band's word and its colour, by the core's rule. The page's title says of what. */
    fun band(day: RecoveryDay): Pair<String, GooseTone> = when (recoveryTierOf(day.row?.recoveryBand, day.score)) {
        RecoveryTier.High -> "High" to GooseTone.Good
        RecoveryTier.Medium -> "Middle" to GooseTone.Middle
        else -> "Low" to GooseTone.Low
    }

    /** `5 of 5 vitals in range`, as the Health monitor judges each of them. Null while there is no reading with a range. */
    fun vitalsInRange(day: RecoveryDay, scoring: RecoveryScoring): String? {
        val ranges = buildMap {
            for ((part, usual) in scoring.usual) {
                if (part.rangeKey != null && usual.range != null) put(part.rangeKey, usual.range)
            }
            scoring.bloodOxygen?.let { put("spo2", it) }
        }
        return MonitorVitals(day.date, day.row, ranges).summary()
    }

    /** How the score compares with the average of the seven days before it. The core leaves rest and sick days out. */
    fun against7Days(score: Double, day: RecoveryDay): GooseShown {
        val week = day.weekBefore
        val mean = week.mean
        return when {
            mean != null -> GooseShown.Value(GooseFormatter.points(score - mean))
            week.notLoaded || week.needed <= 0 -> GooseShown.Missing(GooseMissing.NotLoaded)
            else -> {
                val have = (1L..7L).map { day.date.minusDays(it) }.count { day.scoreOf(it) != null && it.toString() !in day.leftOut }
                GooseShown.Missing(GooseMissing.TooFewNights(have, week.needed))
            }
        }
    }

    /** The newest score before this day, with its own date. */
    fun lastScore(day: RecoveryDay): Pair<LocalDate, Double>? =
        (1L until RecoveryDay.HISTORY_DAYS).firstNotNullOfOrNull { back ->
            val night = day.date.minusDays(back)
            day.scoreOf(night)?.let { night to it }
        }

    fun nights(day: RecoveryDay, count: Int): List<GooseNight> = (count - 1 downTo 0).map { back ->
        val night = day.date.minusDays(back.toLong())
        val score = day.scoreOf(night)
        // The column of the page's day is the figure over it.
        val shown = if (night == day.date) score(day)
        else score?.let { GooseShown.Value(GooseFormatter.percent(it)) } ?: GooseShown.Missing(missingNight(night, day))
        GooseNight(night, shown, height = (score ?: 0.0) / 100)
    }

    private fun missingNight(night: LocalDate, day: RecoveryDay): GooseMissing {
        if (day.rebuild?.waits(night) == true) return GooseMissing.BeingWorkedOut
        // A night the core has nothing about had no sleep to score, as it says for one day.
        val scored = day.scored[night] ?: return GooseMissing.NoSleep
        why(scored.reason, scored.reasonDetail)?.let { return it }
        val nights = scored.terms.firstOrNull { it.id == "hrv" }?.baseline?.nightsUsed ?: 0
        return if (nights < GooseCalibrationStage.SEED_NIGHTS) GooseMissing.TooFewNights(nights, GooseCalibrationStage.SEED_NIGHTS)
        else GooseMissing.NotLoaded
    }

    /** Whose score it is. A day without one has nothing to name. */
    fun source(day: RecoveryDay): String? {
        if (day.score == null) return null
        return when (day.row?.chargeSource) {
            "strap" -> GooseFormatter.source(GooseValueSource.Strap)
            "imported" -> GooseFormatter.source(GooseValueSource.WhoopImport)
            else -> GooseSourceLabel.scoreSource(day.row?.chargeSource, day.row?.chargeAlsoFrom, day.row?.chargeDevice, beingWorkedOut = false)
        }
    }

    /** What is true now, after a flip that was not saved. */
    fun notSaved(isRest: Boolean, wanted: Boolean): String = when {
        isRest -> if (wanted) "Not saved. Rest mode is still off." else "Not saved. Rest mode is still on."
        else -> if (wanted) "Not saved. This day is not marked as sick." else "Not saved. This day is still marked as sick."
    }

    fun stage(stage: String): GooseNightStageKind? = when (stage) {
        "wake", "awake" -> GooseNightStageKind.Awake
        "rem" -> GooseNightStageKind.Rem
        "light" -> GooseNightStageKind.Light
        "deep" -> GooseNightStageKind.Deep
        else -> null
    }

    fun heartRate(beats: List<GooseBeat>, at: Long): List<Pair<String, GooseShown>> {
        val beat = beats.minByOrNull { abs(it.at - at) }?.takeIf { abs(it.at - at) <= GooseNightLines.LONGEST_SILENCE / 2 } ?: return emptyList()
        return listOf("" to GooseShown.Value(GooseFormatter.heartRate(beat.bpm)))
    }
}
