package com.noop.alarm

import android.content.Context
import android.content.SharedPreferences
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ReadContext
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * Persisted state for the wind-down nudge (#207) — a gentle evening local notification suggesting
 * it's time to start winding down, so the user can hit their usual wake time with enough sleep.
 *
 * NON-safety-critical (unlike the wake alarm): a missed nudge has no consequence, so it uses an
 * inexact daily repeating alarm. The nudge time is DERIVED, not hand-set: [WindDownPlan.reminder] for the chosen
 * tier, recomputed whenever the inputs change. Single-user, on-device.
 */
class WindDownStore(private val prefs: SharedPreferences) {

    /** Master enable. Default OFF (opt-in like every NOOP automation). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    /**
     * Typical sleep need in minutes. Auto-set from the base of the core's need (via
     * [updateInferredSleepNeed], fallback [DEFAULT_SLEEP_NEED] = 8 h) unless an explicit override was
     * stored. Used to back-compute the wind-down nudge and caffeine cutoff from wake time.
     */
    var sleepNeedMinutes: Int
        get() {
            if (prefs.contains(KEY_SLEEP_NEED)) {
                return prefs.getInt(KEY_SLEEP_NEED, DEFAULT_SLEEP_NEED).coerceIn(SLEEP_MIN, SLEEP_MAX)
            }
            return inferredSleepNeedMinutes
        }
        set(v) = prefs.edit().putInt(KEY_SLEEP_NEED, v.coerceIn(SLEEP_MIN, SLEEP_MAX)).apply()

    /** The core ledger's sleep need, persisted (fallback [DEFAULT_SLEEP_NEED]). */
    val inferredSleepNeedMinutes: Int
        get() = prefs.getInt(KEY_INFERRED_SLEEP_NEED, DEFAULT_SLEEP_NEED).coerceIn(SLEEP_MIN, SLEEP_MAX)

    /** True when [sleepNeedMinutes] currently follows the core ledger's need. */
    val isSleepNeedAutoInferred: Boolean
        get() = !prefs.contains(KEY_SLEEP_NEED)

    /** Store the core sleep-debt ledger's need (`CoreSleepDebt.Ledger.needMin`, minutes). */
    fun updateInferredSleepNeed(ledgerNeedMin: Double): Int {
        val inferred = ledgerNeedMin.roundToInt().coerceIn(SLEEP_MIN, SLEEP_MAX)
        if (prefs.getInt(KEY_INFERRED_SLEEP_NEED, -1) != inferred) {
            prefs.edit().putInt(KEY_INFERRED_SLEEP_NEED, inferred).apply()
        }
        return inferred
    }

    /** Lead time (minutes) before bed to nudge. Defaults to canonical [DEFAULT_LEAD] (45 min). */
    var leadMinutes: Int
        get() = prefs.getInt(KEY_LEAD, DEFAULT_LEAD).coerceIn(LEAD_MIN, LEAD_MAX)
        set(v) = prefs.edit().putInt(KEY_LEAD, v.coerceIn(LEAD_MIN, LEAD_MAX)).apply()

    /** The bed-by tier the planner shows and the nudge leads: 100, 85 or 70 % of tonight's need. Default 100. */
    var tierPercent: Int
        get() = prefs.getInt(KEY_TIER, WindDownPlan.FULL).takeIf { it in WindDownPlan.TIERS } ?: WindDownPlan.FULL
        set(v) = prefs.edit().putInt(KEY_TIER, v.takeIf { it in WindDownPlan.TIERS } ?: WindDownPlan.FULL).apply()

    /**
     * Tonight's need as the core last gave it, in minutes; null before the first answer. Persisted so the scheduler, which
     * never asks the core, leads the same bed-by the screen shows.
     */
    var ledgerTonightMinutes: Int?
        get() = prefs.getInt(KEY_LEDGER_TONIGHT, 0).takeIf { it > 0 }
        set(v) = prefs.edit().apply { if (v == null || v <= 0) remove(KEY_LEDGER_TONIGHT) else putInt(KEY_LEDGER_TONIGHT, v) }.apply()

    /** The minutes every tier is a share of: the ledger's tonight, else the planner need. */
    val tonightMinutes: Int get() = WindDownPlan.tonightMinutes(ledgerTonightMinutes, sleepNeedMinutes)

    /** Where the nudge for a wake at [wakeMinutes] falls on the wall clock: minute of day and day shift (-1 = the evening before). */
    fun nudgeAt(wakeMinutes: Int): Pair<Int, Int> =
        WindDownPlan.windDownWallClock(wakeMinutes, tonightMinutes, tierPercent, leadMinutes)

    companion object {
        /**
         * Pure Bucket 1 auto-inference rule for habitual midsleep (minutes since local midnight,
         * `[0, 1440)`): computes circular median/mean midpoint over valid main sleep sessions
         * (`duration in [SLEEP_MIN, SLEEP_MAX]`) from the most recent 14 nights. Returns `null`
         * when fewer than 7 valid nights exist (matching Audit 1.1 fallback threshold).
         */
        fun inferHabitualMidsleepMinutes(
            sessions: List<Pair<Long, Long>>,
            zoneId: java.time.ZoneId = GooseSessionClocks.current().zone,
        ): Int? {
            val day = 24 * 60
            // Center offsets around 03:00 (180m) so late-night / early-morning midsleeps stay contiguous.
            val anchor = 3 * 60
            val offsets = sessions
                .filter { (startSec, endSec) ->
                    val durMin = (endSec - startSec) / 60L
                    durMin in SLEEP_MIN.toLong()..SLEEP_MAX.toLong()
                }
                .takeLast(14)
                .map { (startSec, endSec) ->
                    val midSec = startSec + (endSec - startSec) / 2L
                    val local = java.time.Instant.ofEpochSecond(midSec).atZone(zoneId).toLocalTime()
                    val minuteOfDay = local.hour * 60 + local.minute
                    var delta = minuteOfDay - anchor
                    if (delta > day / 2) delta -= day
                    if (delta < -day / 2) delta += day
                    delta
                }
                .sorted()
            if (offsets.size < 7) return null
            val mid = offsets.size / 2
            val medianOffset = if (offsets.size % 2 == 1) offsets[mid] else (offsets[mid - 1] + offsets[mid]) / 2
            return ((anchor + medianOffset) % day + day) % day
        }

        private const val PREFS = "noop_wind_down"
        private const val KEY_ENABLED = "windDown.enabled"
        private const val KEY_SLEEP_NEED = "windDown.sleepNeedMinutes"
        private const val KEY_INFERRED_SLEEP_NEED = "windDown.inferredSleepNeedMinutes"
        private const val KEY_LEAD = "windDown.leadMinutes"
        private const val KEY_TIER = "windDown.tierPercent"
        private const val KEY_LEDGER_TONIGHT = "windDown.ledgerTonightMinutes"

        const val DEFAULT_SLEEP_NEED = 8 * 60
        const val DEFAULT_LEAD = 45
        const val SLEEP_MIN = 5 * 60
        const val SLEEP_MAX = 11 * 60
        const val LEAD_MIN = 0
        const val LEAD_MAX = 120

        fun from(context: Context): WindDownStore =
            WindDownStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}

/**
 * B10: the one owner of "when to be in bed". The planner screen and [WindDownScheduler] both call these, so the
 * wind-down can never land after the bed-by it leads (the old nudge used the baseline need and fired 50 min late).
 */
object WindDownPlan {
    const val FULL = 100
    val TIERS = listOf(FULL, 85, 70)

    /** Tonight's minutes in bed at 100 %: the ledger's need plus debt when there is a ledger, else the planner need. */
    fun tonightMinutes(ledgerTonightMinutes: Int?, plannerNeedMinutes: Int): Int = ledgerTonightMinutes ?: plannerNeedMinutes

    data class Resolved internal constructor(val sleepMinutes: Int, val bedBy: ZonedDateTime)

    /** The tier is elapsed time before a specific wake, including across a change of UTC offset. */
    fun resolve(wake: ZonedDateTime, tonightMinutes: Int, tierPercent: Int): Resolved {
        val minutes = Math.round(tonightMinutes * tierPercent / 100.0).toInt()
        return Resolved(minutes, wake.minusMinutes(minutes.toLong()))
    }

    fun bedBy(wake: ZonedDateTime, tonightMinutes: Int, tierPercent: Int): ZonedDateTime =
        resolve(wake, tonightMinutes, tierPercent).bedBy

    fun reminder(bedBy: ZonedDateTime, leadMinutes: Int): ZonedDateTime =
        bedBy.minusMinutes(leadMinutes.toLong())

    /** Native alarm registration takes a wall minute and weekday shift. Resolve the next nudge
     * first, as the next wake may already be inside its wind-down period. */
    fun windDownWallClock(
        wakeMinutes: Int, tonightMinutes: Int, tierPercent: Int, leadMinutes: Int,
        reading: ReadContext = GooseSessionClocks.current().capture(),
    ): Pair<Int, Int> {
        val wakeTime = LocalTime.ofSecondOfDay(Math.floorMod(wakeMinutes, 24 * 60) * 60L)
        var day = reading.civilDate
        while (true) {
            val wake = day.atTime(wakeTime).atZone(reading.zone)
            val at = reminder(resolve(wake, tonightMinutes, tierPercent).bedBy, leadMinutes)
            if (at.toInstant() > reading.instant) {
                return (at.hour * 60 + at.minute) to ChronoUnit.DAYS.between(day, at.toLocalDate()).toInt()
            }
            day = day.plusDays(1)
        }
    }
}
