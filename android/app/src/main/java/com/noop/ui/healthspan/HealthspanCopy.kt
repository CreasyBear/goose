package com.noop.ui.healthspan

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.noop.R
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * The Healthspan page's words, all from `strings_goals.xml`. Every number it prints comes verbatim from
 * `CoreAgeLess` / `CoreRhythmAge`; this file only names and formats them, and does no arithmetic on them.
 */
internal object HealthspanCopy {
    // Mirrors of the core's coverage bars (`HealthspanWindow`, `CosinorAgeEngine`), used only as label denominators.
    const val AGE_WINDOW_DAYS = 182
    const val MIN_NIGHTS = 30
    const val MIN_PACE_NIGHTS = 14
    const val PACE_WINDOW_DAYS = 30
    const val RHYTHM_WEAR_HOURS = 72

    /** `HealthspanDetail.PaceClass` boundaries: below [STEADY_LOW] is slowing, above [STEADY_HIGH] accelerating. */
    const val STEADY_LOW = 0.95
    const val STEADY_HIGH = 1.05

    /** The pace meter's ends: 0.5× to 1.5× of the calendar across the track. */
    const val METER_LOW = 0.5
    const val METER_HIGH = 1.5

    const val DASH = "—"

    fun one(v: Double): String = String.format(Locale.getDefault(), "%.1f", v)

    fun two(v: Double): String = String.format(Locale.getDefault(), "%.2f", v)

    /** Where a pace sits on the meter, 0..1; presentation only, the pace itself is the core's. */
    fun meter(pace: Double): Float = ((pace - METER_LOW) / (METER_HIGH - METER_LOW)).toFloat().coerceIn(0f, 1f)

    /** −1, 0 or 1 for a year count as it is printed: anything that rounds to 0.0 is 0, so no `±0.0 y`. */
    fun sign(v: Double): Int = when {
        one(abs(v)) == one(0.0) -> 0
        v < 0 -> -1
        else -> 1
    }

    /** "+0.6 y" / "−0.4 y" / "0.0 y" for a signed year count from the core (negative is younger). */
    @Composable
    fun signedYears(v: Double?): String {
        if (v == null || !v.isFinite()) return DASH
        val text = one(abs(v))
        return when (sign(v)) {
            0 -> stringResource(R.string.healthspan_years_value, text)
            -1 -> stringResource(R.string.healthspan_advance_younger, text)
            else -> stringResource(R.string.healthspan_advance_older, text)
        }
    }

    /** The core's delta (healthspan age − actual age) in words. */
    @Composable
    fun delta(delta: Double): String {
        val text = one(abs(delta))
        return when (sign(delta)) {
            0 -> stringResource(R.string.healthspan_even)
            -1 -> stringResource(R.string.healthspan_younger, text)
            else -> stringResource(R.string.healthspan_older, text)
        }
    }

    /** `HealthspanEngine.PaceClass` raw values, youngest first. */
    val PACE_CLASSES = listOf("reversing", "slowing", "steady", "accelerating")

    fun paceClassRes(raw: String?): Int? = when (raw) {
        "reversing" -> R.string.healthspan_class_reversing
        "slowing" -> R.string.healthspan_class_slowing
        "steady" -> R.string.healthspan_class_steady
        "accelerating" -> R.string.healthspan_class_accelerating
        else -> null
    }

    @Composable
    fun paceClass(raw: String?): String? = paceClassRes(raw)?.let { stringResource(it) }

    fun componentRes(raw: String): Int? = when (raw) {
        "sleepDuration" -> R.string.healthspan_c_sleep_duration
        "sleepConsistency" -> R.string.healthspan_c_sleep_consistency
        "dailySteps" -> R.string.healthspan_c_daily_steps
        "zone13" -> R.string.healthspan_c_zone13
        "zone45" -> R.string.healthspan_c_zone45
        "strength" -> R.string.healthspan_c_strength
        "vo2max" -> R.string.healthspan_c_vo2max
        "restingHR" -> R.string.healthspan_c_resting_hr
        "leanMass" -> R.string.healthspan_c_lean_mass
        else -> null
    }

    @Composable
    fun component(raw: String): String = componentRes(raw)?.let { stringResource(it) } ?: raw

    /** A measure's value with its unit, rounded the way the measure is read; number and unit never split. */
    @Composable
    fun measure(raw: String, value: Double?): String {
        if (value == null || !value.isFinite()) return DASH
        val whole = NumberFormat.getIntegerInstance(Locale.getDefault()).format(round(value).toLong())
        return when (raw) {
            "sleepDuration" -> stringResource(R.string.healthspan_u_hours, one(value))
            "sleepConsistency" -> stringResource(R.string.healthspan_u_percent, whole)
            "dailySteps" -> stringResource(R.string.healthspan_u_steps, whole)
            "zone13", "zone45", "strength" -> stringResource(R.string.healthspan_u_min_week, whole)
            "vo2max" -> stringResource(R.string.healthspan_u_vo2, one(value))
            "restingHR" -> stringResource(R.string.healthspan_u_bpm, whole)
            "leanMass" -> stringResource(R.string.healthspan_u_percent, one(value))
            else -> one(value)
        }
    }

    @Composable
    fun trend(rising: Boolean?, better: Boolean?): String? {
        if (rising == null) return null
        val way = stringResource(if (rising) R.string.healthspan_rising else R.string.healthspan_falling)
        return if (better == null) way else "$way · ${stringResource(if (better) R.string.healthspan_better else R.string.healthspan_worse)}"
    }
}
