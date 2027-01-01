package com.noop.alarm

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Immutable snapshot of the smart-alarm arming state observed by long-lived collectors. */
data class SmartAlarmSchedule(
    val enabled: Boolean,
    val windowStartMs: Long,
    val deadlineMs: Long,
) {
    // M2: require a valid non-zero windowStartMs < deadlineMs so transient intermediate states while
    // SmartAlarmScheduler.arm() writes scheduledDeadlineMs before scheduledWindowStartMs never report
    // armed and falsely open/close inAlarmWindow.
    val isArmed: Boolean get() = enabled && windowStartMs > 0L && deadlineMs > windowStartMs
}

/**
 * Persisted state for the PHONE-based smart alarm (#207).
 *
 * This is deliberately SEPARATE from the strap's firmware buzz-alarm (NoopPrefs.smartAlarm*, which
 * arms the WHOOP itself). This one is a guaranteed phone alarm: a hard OS alarm is scheduled at the
 * LATEST edge of the wake window via AlarmManager, and the overnight sleep watcher may only move it
 * EARLIER inside the window when it detects light sleep — it can never cancel the fallback. So the
 * user is woken even if Bluetooth drops, no light sleep is found, or the app is killed.
 *
 * Times are stored as minutes since local midnight. The "target" is the EARLIEST the user wants to
 * be woken; [windowMinutes] is how much later the hard deadline sits (e.g. target 06:30 + 30 min
 * window = guaranteed wake by 07:00, with the smart logic allowed to fire any time from 06:30).
 *
 * Single-user, on-device. Mirrors the macOS UserDefaults pattern; nothing is ever sent off-device.
 */
class SmartAlarmStore(
    /** The schedule ([SCHEDULE_KEYS]): device-protected in production, so it can re-arm before the first unlock. */
    private val prefs: SharedPreferences,
    /** Strap id, wake heart-rate evidence and read-backs: credential-encrypted, read only when used (never while locked). */
    credentialPrefs: () -> SharedPreferences = { prefs },
) {
    private val private by lazy(credentialPrefs)

    /** Master enable. Default OFF (every automation in NOOP is opt-in). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    /** Earliest acceptable wake time, minutes since midnight. Default 06:30. */
    var targetMinutes: Int
        get() = prefs.getInt(KEY_TARGET, DEFAULT_TARGET).coerceIn(0, MINUTES_PER_DAY - 1)
        set(v) = prefs.edit().putInt(KEY_TARGET, v.coerceIn(0, MINUTES_PER_DAY - 1)).apply()

    /** True once the wearer has set [targetMinutes]; until then it is the factory time. */
    val wakeTimeChosen: Boolean get() = prefs.contains(KEY_TARGET)

    /** Window length in minutes — how long after [targetMinutes] the guaranteed hard deadline sits.
     *  Clamped 5..60; default 30. A 0 window would collapse smart + fallback into one exact alarm,
     *  so we keep a floor that leaves the watcher room to find a lighter phase. */
    var windowMinutes: Int
        get() = prefs.getInt(KEY_WINDOW, DEFAULT_WINDOW).coerceIn(WINDOW_MIN, WINDOW_MAX)
        set(v) = prefs.edit().putInt(KEY_WINDOW, v.coerceIn(WINDOW_MIN, WINDOW_MAX)).apply()

    /** Days the phone alarm fires on (`Calendar.DAY_OF_WEEK`: 1=Sun … 7=Sat).
     *
     *  EMPTY MEANS EVERY DAY — the backward-compatible default, so an existing install with no key set
     *  keeps firing daily exactly as before. Only 1..7 survive a load, so a corrupted entry cannot
     *  schedule a bogus day. Same encoding and same empty-set semantics as the STRAP alarm's
     *  `NoopPrefs.smartAlarmWeekdays`, deliberately: the two are edited by the same
     *  `AlarmWeekdayPicker`, and a user toggling identical-looking circles on one screen would not
     *  forgive them meaning different things.
     *
     *  The day tested is the one the HARD DEADLINE lands on — the morning you are actually woken —
     *  not the window's opening edge, which can sit on the previous date when the window crosses
     *  midnight. See `SmartAlarmScheduler.arm`. */
    var weekdays: Set<Int>
        get() = prefs.getStringSet(KEY_WEEKDAYS, emptySet())
            ?.mapNotNull { it.toIntOrNull() }?.filter { it in 1..7 }?.toSet() ?: emptySet()
        set(v) = prefs.edit()
            .putStringSet(KEY_WEEKDAYS, v.filter { it in 1..7 }.map { it.toString() }.toSet())
            .apply()

    /**
     * PER-DAY wake times (#1858): `Calendar.DAY_OF_WEEK` → earliest-wake minutes, for the days that
     * differ from [targetMinutes].
     *
     * A sparse OVERRIDE map, not a full schedule: absent days fall back to [targetMinutes], so an install
     * that never sets one behaves exactly as before and there is nothing to migrate. Reported as
     * "04:45 three days a week and 03:30 on two others" — a shape the single-time model could not express
     * at all, so the honest answer to that user was "the app cannot do this", not "you set it up wrong".
     *
     * Keyed on the day the HARD DEADLINE lands on — the morning you are actually woken — matching
     * [weekdays] and what a person means by "Monday at 04:45". Stored as `day:minutes` strings so the
     * whole map lives in one SharedPreferences key with no serialiser; entries outside 1..7 or outside a
     * valid minute-of-day are dropped on read, so a corrupted value can never schedule a bogus time.
     */
    var targetOverrides: Map<Int, Int>
        get() = prefs.getStringSet(KEY_TARGET_OVERRIDES, emptySet())
            .orEmpty()
            .mapNotNull { entry ->
                val parts = entry.split(':')
                val day = parts.getOrNull(0)?.toIntOrNull()
                val minutes = parts.getOrNull(1)?.toIntOrNull()
                if (day != null && minutes != null && day in 1..7 && minutes in 0 until MINUTES_PER_DAY) {
                    day to minutes
                } else {
                    null
                }
            }
            .toMap()
        set(v) = prefs.edit()
            .putStringSet(
                KEY_TARGET_OVERRIDES,
                v.filter { (d, m) -> d in 1..7 && m in 0 until MINUTES_PER_DAY }
                    .map { (d, m) -> "$d:$m" }
                    .toSet(),
            )
            .apply()

    /** The earliest-wake minute for [dayOfWeek] — its override, else the single [targetMinutes]. */
    fun targetFor(dayOfWeek: Int): Int = targetOverrides[dayOfWeek] ?: targetMinutes

    /**
     * Exports `goose.sleepPlanner.wakeMinutes` (`0..1439`) for portable v2 only when explicitly chosen (`DC-DUR-043`).
     */
    fun exportPortableWakeMinutes(): Int? =
        if (prefs.contains(KEY_TARGET)) prefs.getInt(KEY_TARGET, DEFAULT_TARGET).takeIf { it in 0 until MINUTES_PER_DAY } else null

    /**
     * Applies portable v2 `goose.sleepPlanner.wakeMinutes` (`0..1439`) with synchronous `commit()`,
     * NEVER modifying [enabled], [scheduledDeadlineMs], or arming any OS/strap alarm (`DC-DUR-043`).
     */
    fun applyPortableWakeMinutes(minutes: Int): Boolean {
        if (minutes !in 0 until MINUTES_PER_DAY) return false
        return prefs.edit().putInt(KEY_TARGET, minutes).commit()
    }

    /**
     * Exports `alarm.weekdays` in portable v2 with explicit `Calendar.SUNDAY=1 .. Calendar.SATURDAY=7` mapping
     * only when explicitly stored (`DC-DUR-045`).
     */
    fun exportPortableWeekdays(): List<Int>? {
        if (!prefs.contains(KEY_WEEKDAYS)) return null
        val raw = prefs.getStringSet(KEY_WEEKDAYS, emptySet()).orEmpty()
        val parsed = ArrayList<Int>(raw.size)
        for (token in raw) {
            val day = token.toIntOrNull() ?: return null
            if (day !in java.util.Calendar.SUNDAY..java.util.Calendar.SATURDAY) return null
            parsed.add(day)
        }
        return parsed.distinct().sorted()
    }

    /**
     * Applies portable v2 `alarm.weekdays` (`Calendar.SUNDAY=1 .. Calendar.SATURDAY=7`) with synchronous `commit()`,
     * rejecting out-of-range days without partial mutation and NEVER activating or arming an alarm (`DC-DUR-045`).
     */
    fun applyPortableWeekdays(days: Collection<Int>): Boolean {
        if (days.any { it !in java.util.Calendar.SUNDAY..java.util.Calendar.SATURDAY }) return false
        val encoded = days.distinct().sorted().map { it.toString() }.toSet()
        return prefs.edit().putStringSet(KEY_WEEKDAYS, encoded).commit()
    }

    /**
     * Exports `targetOverrides` in portable v2 as sparse deadline-day (`1..7`) to `WakeMinute` (`0..1439`)
     * only when explicitly stored (`DC-DUR-046`).
     */
    fun exportPortableTargetOverrides(): Map<Int, Int>? {
        if (!prefs.contains(KEY_TARGET_OVERRIDES)) return null
        return targetOverrides.toSortedMap()
    }

    /**
     * Applies portable v2 `targetOverrides` (`1..7 -> 0..1439`) with synchronous `commit()`,
     * rejecting invalid days or minutes without partial mutation and NEVER arming an alarm on restore (`DC-DUR-046`).
     */
    fun applyPortableTargetOverrides(overrides: Map<Int, Int>): Boolean {
        if (overrides.any { (day, minute) ->
                day !in java.util.Calendar.SUNDAY..java.util.Calendar.SATURDAY || minute !in 0 until MINUTES_PER_DAY
            }) {
            return false
        }
        val encoded = overrides.entries
            .sortedBy { it.key }
            .map { (d, m) -> "$d:$m" }
            .toSet()
        return prefs.edit().putStringSet(KEY_TARGET_OVERRIDES, encoded).commit()
    }

    /** The wall-clock epoch (ms) of the currently-scheduled HARD deadline, or 0 if none. Persisted so
     *  the boot receiver can re-arm the exact alarm after a restart without recomputing intent. */
    var scheduledDeadlineMs: Long
        get() = prefs.getLong(KEY_DEADLINE_MS, 0L)
        set(v) = prefs.edit().putLong(KEY_DEADLINE_MS, v).apply()

    /** The earliest epoch (ms) the smart logic may fire (the window's opening edge), for the watcher. */
    var scheduledWindowStartMs: Long
        get() = prefs.getLong(KEY_WINDOW_START_MS, 0L)
        set(v) = prefs.edit().putLong(KEY_WINDOW_START_MS, v).apply()

    /** Single-fire key: the deadline whose alarm the watcher already moved earlier. Committed, so it survives process death. */
    val advancedDeadlineMs: Long get() = private.getLong(KEY_ADVANCED_DEADLINE_MS, 0L)

    /** Record the one early move for [deadlineMs], with what the morning read-back will say about it. */
    fun markAdvanced(deadlineMs: Long, riseBpm: Int, motionConfirmed: Boolean) {
        private.edit()
            .putLong(KEY_ADVANCED_DEADLINE_MS, deadlineMs)
            .putInt(KEY_ADVANCED_RISE_BPM, riseBpm)
            .putBoolean(KEY_ADVANCED_MOTION, motionConfirmed)
            .commit()
    }

    /** The deadline whose window saw live HR, and the strap it came from; without it the read-back says "unavailable". */
    fun noteLiveHr(deadlineMs: Long, deviceId: String?) {
        private.edit().putLong(KEY_LIVE_HR_DEADLINE_MS, deadlineMs).putString(KEY_WATCH_DEVICE, deviceId).apply()
    }

    /** Single-fire key for the receiver: the deadline that already rang. Committed, so a restart cannot ring it twice. */
    var lastFiredDeadlineMs: Long
        get() = prefs.getLong(KEY_LAST_FIRED_DEADLINE_MS, 0L)
        set(v) { prefs.edit().putLong(KEY_LAST_FIRED_DEADLINE_MS, v).commit() }

    /**
     * B6: a restart re-armed [deadlineMs] at the deadline. Kept with the schedule (device-protected), because the
     * locked-boot re-arm cannot reach credential storage.
     */
    fun markRearmedAfterBoot(deadlineMs: Long) {
        prefs.edit().putLong(KEY_REARMED_DEADLINE_MS, deadlineMs).apply()
    }

    /**
     * What woke the user for [deadlineMs], from the fields the watcher persisted. [smart] is the fired intent's own tag;
     * it only counts when the watcher recorded the move for this same deadline. A restart counts only when nothing
     * moved the alarm after it and no live HR reached the watcher in its window.
     */
    fun readbackFor(deadlineMs: Long, firedAtMs: Long, smart: Boolean): WakeReadback {
        val advanced = smart && advancedDeadlineMs == deadlineMs
        val liveHr = advanced || private.getLong(KEY_LIVE_HR_DEADLINE_MS, 0L) == deadlineMs
        return WakeReadback(
            firedAtMs = firedAtMs,
            deadlineMs = deadlineMs,
            riseBpm = private.getInt(KEY_ADVANCED_RISE_BPM, 0).takeIf { advanced },
            motionConfirmed = advanced && private.getBoolean(KEY_ADVANCED_MOTION, false),
            liveHr = liveHr,
            // Live HR in the window means the watcher ran after the restart, so smart wake was not paused.
            rearmedAfterBoot = !advanced && !liveHr && prefs.getLong(KEY_REARMED_DEADLINE_MS, 0L) == deadlineMs,
        )
    }

    /** The strap whose live HR the watcher read in [deadlineMs]'s window, or null when none streamed then. */
    fun watchDeviceFor(deadlineMs: Long): String? =
        private.getString(KEY_WATCH_DEVICE, null).takeIf { private.getLong(KEY_LIVE_HR_DEADLINE_MS, 0L) == deadlineMs }

    /** The last morning read-back for [deviceId], or null. Keyed per strap so one strap's morning never shows on another. */
    fun readback(deviceId: String): WakeReadback? = WakeReadback.decode(private.getString(KEY_READBACK_PREFIX + deviceId, null))

    fun saveReadback(deviceId: String, r: WakeReadback) {
        private.edit().putString(KEY_READBACK_PREFIX + deviceId, r.encode()).apply()
    }

    /** Reactive arming snapshot driven by [SharedPreferences.OnSharedPreferenceChangeListener] so
     *  background collectors stay dormant while disabled instead of reading prefs at 1 Hz. */
    fun observeSchedule(): Flow<SmartAlarmSchedule> = changes().map {
        SmartAlarmSchedule(
            enabled = enabled,
            windowStartMs = scheduledWindowStartMs,
            deadlineMs = scheduledDeadlineMs,
        )
    }.distinctUntilChanged()

    /** Once now, and again after each change of this store, whoever made it. */
    fun changes(): Flow<Unit> = callbackFlow {
        // L2: register listener BEFORE the first word so concurrent edits between the first read and the registration are never missed.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    companion object {
        private const val PREFS = "noop_smart_alarm"
        private const val KEY_ENABLED = "alarm.enabled"
        private const val KEY_TARGET = "alarm.targetMinutes"
        private const val KEY_WINDOW = "alarm.windowMinutes"
        private const val KEY_WEEKDAYS = "alarm.weekdays"
        private const val KEY_TARGET_OVERRIDES = "alarm.targetOverrides"
        private const val KEY_DEADLINE_MS = "alarm.scheduledDeadlineMs"
        private const val KEY_WINDOW_START_MS = "alarm.scheduledWindowStartMs"
        private const val KEY_ADVANCED_DEADLINE_MS = "alarm.advancedDeadlineMs"
        private const val KEY_ADVANCED_RISE_BPM = "alarm.advancedRiseBpm"
        private const val KEY_ADVANCED_MOTION = "alarm.advancedMotionConfirmed"
        private const val KEY_LIVE_HR_DEADLINE_MS = "alarm.liveHrDeadlineMs"
        private const val KEY_WATCH_DEVICE = "alarm.watchDeviceId"
        private const val KEY_LAST_FIRED_DEADLINE_MS = "alarm.lastFiredDeadlineMs"
        private const val KEY_READBACK_PREFIX = "alarm.readback."
        private const val KEY_REARMED_DEADLINE_MS = "alarm.rearmedAfterBootDeadlineMs"

        const val MINUTES_PER_DAY = 24 * 60
        const val DEFAULT_TARGET = 6 * 60 + 30   // 06:30
        const val DEFAULT_WINDOW = 30
        const val WINDOW_MIN = 5
        const val WINDOW_MAX = 60

        /** The keys that live in device-protected storage: what a locked boot needs to re-arm and ring. */
        internal val SCHEDULE_KEYS = setOf(
            KEY_ENABLED, KEY_TARGET, KEY_WINDOW, KEY_WEEKDAYS, KEY_TARGET_OVERRIDES,
            KEY_DEADLINE_MS, KEY_WINDOW_START_MS, KEY_LAST_FIRED_DEADLINE_MS,
        )

        /** Set once per process when the one-time schedule move was attempted while unlocked, even if it failed. */
        @Volatile internal var scheduleMoveAttempted = false

        /**
         * A9: the schedule lives in device-protected storage, so [SmartAlarmBootReceiver] can re-arm it on
         * LOCKED_BOOT_COMPLETED, before the first unlock. Everything else (strap id, wake heart-rate evidence,
         * read-backs) stays in credential-encrypted storage. The first unlocked call after an upgrade copies the
         * old schedule keys across, then removes them from the old file.
         */
        fun from(context: Context): SmartAlarmStore {
            val device = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!scheduleMoveAttempted && context.getSystemService(UserManager::class.java)?.isUserUnlocked != false) {
                scheduleMoveAttempted = true
                runCatching { moveSchedule(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), device) }
            }
            return SmartAlarmStore(device) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
        }

        /**
         * Copies each schedule key [from] holds into [to] unless [to] already has it (a later edit always wins, so a
         * retry after a failed removal can never roll an edit back), then removes the schedule keys from [from].
         */
        internal fun moveSchedule(from: SharedPreferences, to: SharedPreferences) {
            val old = from.all.filterKeys { it in SCHEDULE_KEYS }
            if (old.isEmpty()) return
            val edit = to.edit()
            for ((key, value) in old) {
                if (to.contains(key)) continue
                @Suppress("UNCHECKED_CAST")
                when (value) {
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is String -> edit.putString(key, value)
                    is Set<*> -> edit.putStringSet(key, value as Set<String>)
                }
            }
            if (!edit.commit()) return
            from.edit().apply { old.keys.forEach(::remove) }.commit()
        }
    }
}
