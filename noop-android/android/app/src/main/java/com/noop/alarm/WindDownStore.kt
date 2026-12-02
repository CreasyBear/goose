package com.noop.alarm

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted state for the wind-down nudge (#207) — a gentle evening local notification suggesting
 * it's time to start winding down, so the user can hit their usual wake time with enough sleep.
 *
 * NON-safety-critical (unlike the wake alarm): a missed nudge has no consequence, so it uses an
 * inexact daily repeating alarm. The nudge time is DERIVED, not hand-set: usual wake time − sleep
 * need − a short lead, recomputed whenever the inputs change. Single-user, on-device.
 */
class WindDownStore(private val prefs: SharedPreferences) {

    /** Master enable. Default OFF (opt-in like every NOOP automation). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    /**
     * Typical sleep need in minutes. Auto-inferred from 14-day rolling median actual sleep (via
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

    /** Auto-inferred sleep need persisted from recent sleep history (fallback [DEFAULT_SLEEP_NEED]). */
    val inferredSleepNeedMinutes: Int
        get() = prefs.getInt(KEY_INFERRED_SLEEP_NEED, DEFAULT_SLEEP_NEED).coerceIn(SLEEP_MIN, SLEEP_MAX)

    /** True when [sleepNeedMinutes] is currently driven by strap history auto-inference. */
    val isSleepNeedAutoInferred: Boolean
        get() = !prefs.contains(KEY_SLEEP_NEED)

    /** Update the auto-inferred sleep need from recent nights' sleep durations (in minutes). */
    fun updateInferredSleepNeed(recentSleepMinutes: List<Int>): Int {
        val inferred = inferSleepNeedMinutes(recentSleepMinutes)
        if (prefs.getInt(KEY_INFERRED_SLEEP_NEED, -1) != inferred) {
            prefs.edit().putInt(KEY_INFERRED_SLEEP_NEED, inferred).apply()
        }
        return inferred
    }

    /** Lead time (minutes) before bed to nudge. Defaults to canonical [DEFAULT_LEAD] (45 min). */
    var leadMinutes: Int
        get() = prefs.getInt(KEY_LEAD, DEFAULT_LEAD).coerceIn(LEAD_MIN, LEAD_MAX)
        set(v) = prefs.edit().putInt(KEY_LEAD, v.coerceIn(LEAD_MIN, LEAD_MAX)).apply()

    /**
     * How many days BEFORE the wake day the nudge falls: 0 for the same day, -1 for the evening before.
     *
     * Only matters once the nudge is pinned to a WEEKDAY (#1858's per-day fan-out). The single daily
     * schedule never needed it — it fires at a minute-of-day every day, so which day "owns" it is not a
     * question anyone asks.
     *
     * It matters now because per-day wake times exist precisely to support EARLY wakes: a 03:30 wake with
     * an 8 h need and a 30 min lead puts the nudge at 19:00 the PREVIOUS evening. Pinning that to the
     * wake's own weekday would fire it eight hours AFTER the wake it is meant to precede — and it would be
     * pointing at the next day's wake, which may be a different time entirely.
     */
    fun nudgeDayShift(wakeMinutes: Int): Int =
        nudgeDayShift(wakeMinutes, sleepNeedMinutes, leadMinutes)

    /**
     * Minute-of-day the nudge should fire, derived from a wake time: wake − sleepNeed − lead,
     * wrapped into [0, 1440). With an 06:30 wake, 8 h need and 30 min lead this is 22:00.
     *
     * The wrap loses WHICH day that minute belongs to, which is why [nudgeDayShift] exists beside it.
     */
    fun nudgeMinuteOfDay(wakeMinutes: Int): Int {
        val raw = wakeMinutes - sleepNeedMinutes - leadMinutes
        val day = 24 * 60
        return ((raw % day) + day) % day
    }

    companion object {
        /** Pure form of [nudgeDayShift], so the day arithmetic is testable without a Context. */
        fun nudgeDayShift(wakeMinutes: Int, sleepNeedMinutes: Int, leadMinutes: Int): Int =
            Math.floorDiv(wakeMinutes - sleepNeedMinutes - leadMinutes, 24 * 60)

        /**
         * Pure Bucket 1 auto-inference rule for sleep need: 14-day rolling median of valid nightly
         * sleep durations (in `[SLEEP_MIN, SLEEP_MAX]`), rounded to the nearest 5 minutes; falls back
         * to [DEFAULT_SLEEP_NEED] (480 min = 8h) when no valid nights are available.
         */
        fun inferSleepNeedMinutes(recentSleepMinutes: List<Int>): Int {
            val valid = recentSleepMinutes
                .takeLast(14)
                .filter { it in SLEEP_MIN..SLEEP_MAX }
                .sorted()
            if (valid.isEmpty()) return DEFAULT_SLEEP_NEED
            val mid = valid.size / 2
            val median = if (valid.size % 2 == 1) valid[mid] else (valid[mid - 1] + valid[mid]) / 2
            val snapped = ((median + 2) / 5) * 5
            return snapped.coerceIn(SLEEP_MIN, SLEEP_MAX)
        }

        /**
         * Pure Bucket 1 auto-inference rule for habitual midsleep (minutes since local midnight,
         * `[0, 1440)`): computes circular median/mean midpoint over valid main sleep sessions
         * (`duration in [SLEEP_MIN, SLEEP_MAX]`) from the most recent 14 nights. Returns `null`
         * when fewer than 7 valid nights exist (matching Audit 1.1 fallback threshold).
         */
        fun inferHabitualMidsleepMinutes(
            sessions: List<Pair<Long, Long>>,
            zoneId: java.time.ZoneId = java.time.ZoneId.systemDefault(),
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
