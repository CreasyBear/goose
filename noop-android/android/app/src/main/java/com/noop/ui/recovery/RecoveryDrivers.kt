package com.noop.ui.recovery

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseTemperatureUnit
import com.noop.biohack.format.slept
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseTrack
import com.noop.ui.today.GooseCalibrationStage
import com.noop.ui.today.TodayScale
import com.noop.ui.trends.GooseMetricKey

/**
 * One thing that moves the score. The order is the page's, the same every day. [driver] is the core's name for it
 * (`ChargeDriver.label`), [term] its id in `ChargeProvenance` when it is held against a baseline of the user's own, and [rangeKey] its
 * key in `read.usualRange`. [history] is what a tap opens.
 *
 * The scale is the same every day, so places can be compared from day to day. HRV has the one of Today. The other numbers stand in
 * `RecoveryPart` of the iPhone too.
 */
internal enum class RecoveryPart(
    val title: String,
    val driver: String,
    val term: String?,
    val rangeKey: String?,
    val metric: CoreRead.Metric,
    val history: GooseMetricKey,
    private val low: Double,
    private val high: Double,
) {
    Hrv("HRV", "Heart rate variability", "hrv", "hrv", CoreRead.Metric.Hrv, GooseMetricKey.Hrv, TodayScale.Hrv.start, TodayScale.Hrv.endInclusive),
    RestingHeartRate("Resting heart rate", "Resting heart rate", "rhr", "restingHr", CoreRead.Metric.RestingHr, GooseMetricKey.RestingHr, 40.0, 80.0),

    /** `read.usualRange` has none for it, and its history is that of the time asleep: there is no key for the score itself. */
    Sleep("Sleep performance", "Sleep quality", null, null, CoreRead.Metric.Rest, GooseMetricKey.SleepMinutes, 50.0, 100.0),
    Breathing("Respiratory rate", "Respiratory rate", "resp", "respRate", CoreRead.Metric.RespRate, GooseMetricKey.RespRate, 10.0, 20.0),
    Skin("Skin temperature", "Skin temperature", null, "skinTemp", CoreRead.Metric.SkinTemp, GooseMetricKey.SkinTemp, -1.5, 1.5),
    ;

    fun track(band: GooseTrack.Band? = null, marker: Double? = null, earlier: List<Double> = emptyList()): GooseTrack =
        GooseTrack(low, high, band = band, marker = marker, earlier = earlier, tone = GooseTone.Good)

    fun readout(value: Double, unit: GooseTemperatureUnit): GooseReadout = when (this) {
        Hrv -> GooseFormatter.hrv(value)
        RestingHeartRate -> GooseFormatter.heartRate(value)
        Sleep -> GooseFormatter.percent(value)
        Breathing -> GooseFormatter.breathing(value)
        Skin -> GooseFormatter.temperatureDifference(value, unit)
    }

    fun range(low: Double, high: Double, unit: GooseTemperatureUnit): GooseReadout = when (this) {
        Hrv -> GooseFormatter.range(low, high, "ms")
        RestingHeartRate -> GooseFormatter.range(low, high, "bpm")
        Sleep -> GooseFormatter.range(low, high, "%")
        Breathing -> GooseFormatter.range(low, high, "br/min", decimals = 1)
        Skin -> GooseFormatter.temperatureRange(low, high, unit)
    }

    fun measured(day: CoreRead.Day?): Double? = when (this) {
        Hrv -> day?.hrv
        RestingHeartRate -> day?.restingHr?.toDouble()
        Sleep -> day?.rest
        Breathing -> day?.respRate
        Skin -> day?.skinTempDev
    }?.takeIf(Double::isFinite)
}

/**
 * One contributor as its row shows it: the day's own number, its place on the scale, the points the core gave it, and what is usual.
 * [scoring] is null when it could not be read. The day's own numbers still stand then.
 */
internal class RecoveryPartWords(part: RecoveryPart, day: RecoveryDay, scoring: RecoveryScoring?, temperature: GooseTemperatureUnit) {
    val shown: GooseShown
    val track: GooseTrack
    val points: Double?
    val note: String

    /** The points as a value of their own, for the sheet. */
    val pointsShown: GooseShown
        get() = when (val value = shown) {
            is GooseShown.Missing -> value
            else -> points?.let { GooseShown.Value(GooseFormatter.points(it)) } ?: GooseShown.Missing(GooseMissing.NotLoaded)
        }

    init {
        // What an open night has measured so far can still change.
        val value = part.measured(day.row).takeIf { day.isSettled }
        shown = value?.let { GooseShown.Value(part.readout(it, temperature)) }
            ?: GooseShown.Missing(if (day.isSettled) missing(part, day) else GooseMissing.Settling)
        val usual = scoring?.usual?.get(part)
        track = part.track(
            band = (usual?.range as? CoreUsualRange.Range.Own)?.let { GooseTrack.Band(it.low, it.high) },
            marker = value, earlier = usual?.earlier.orEmpty(),
        )
        points = if (value == null || day.score == null) null
        else scoring?.drivers?.drivers?.firstOrNull { it.label == part.driver }?.deltaPoints?.toDouble()
        note = note(part, value, usual, day, scoring, temperature)
    }

    private fun missing(part: RecoveryPart, day: RecoveryDay): GooseMissing {
        val whole = RecoveryWords.missingScore(day)
        if (day.score == null && whole in WHOLE_NIGHT) return whole
        if (part == RecoveryPart.Hrv && whole == GooseMissing.WatchOnly) return whole
        // Each of the two says why by itself: the reason of the score names only one of them.
        val reading = when (part) {
            RecoveryPart.Hrv -> day.row?.hrvReading
            RecoveryPart.RestingHeartRate -> day.row?.restingHrReading
            else -> null
        }
        when (reading?.missing) {
            "too_few_clean_beats", "beats_counted_twice" -> return GooseMissing.TooFewCleanBeats
            "too_few_readings", "no_readings" -> return GooseMissing.NotEnoughHeartRate
        }
        if (part == RecoveryPart.Sleep && day.isBeingWorkedOut) return GooseMissing.BeingWorkedOut
        // A difference needs nights to differ from.
        val calibration = day.calibration
        if (part == RecoveryPart.Skin && calibration?.stage == GooseCalibrationStage.SEEDING) {
            return GooseMissing.TooFewNights(calibration.validNights, GooseCalibrationStage.SEED_NIGHTS)
        }
        return GooseMissing.NotMeasured
    }

    /** `Usual 66 to 86 ms. +12 vs 7 days`. Beside sleep performance stands what was slept of what was needed. */
    private fun note(
        part: RecoveryPart, value: Double?, usual: RecoveryScoring.Usual?, day: RecoveryDay, scoring: RecoveryScoring?, unit: GooseTemperatureUnit,
    ): String {
        if (scoring == null) return GooseMissing.NotLoaded.text
        val before = usual?.before
        val beside: GooseReadout? = when (part) {
            RecoveryPart.Sleep -> day.night.figures?.asleepMinutes?.let { asleep -> scoring.sleepNeeded?.let { GooseFormatter.slept(asleep, it) } }
            RecoveryPart.Skin -> null
            else -> if (value == null || before == null) null
            else GooseFormatter.difference(value - before, decimals = if (part == RecoveryPart.Breathing) 1 else 0, against = "7 days")
        }
        return when (val range = usual?.range) {
            is CoreUsualRange.Range.Own -> part.range(range.low, range.high, unit).let {
                if (part == RecoveryPart.Skin) GooseFormatter.usualDifference(it) else GooseFormatter.usual(it, beside)
            }
            is CoreUsualRange.Range.TooFew -> GooseMissing.TooFewNights(range.nights, range.needed).text
            // No range is said to be missing here: the core gives none for sleep performance.
            is CoreUsualRange.Range.General, null -> beside?.text ?: if (part.rangeKey == null) "" else GooseMissing.NotLoaded.text
        }
    }

    private companion object {
        /** What is missing for the whole night, and so for each part of it. */
        val WHOLE_NIGHT = setOf(
            GooseMissing.NotWorn, GooseMissing.NoSleep, GooseMissing.NoNights, GooseMissing.BeingWorkedOut, GooseMissing.Settling,
        )
    }
}
