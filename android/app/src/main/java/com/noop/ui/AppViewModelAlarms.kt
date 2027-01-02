package com.noop.ui

import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownScheduler
import com.noop.ble.StrapWake
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.StrapAlarmQuestion

// Declared BEFORE the init block for the SAME reason as _illnessWatchEnabled above: the bond
// collector launched from init runs synchronously on Main.immediate and reads _smartAlarmEnabled on
// its first (cached) emission. A declaration after init is null there and NPEs the constructor on a
// cold start where the strap is already bonded — the #84 "crashes once, fine on the retry" race on
// fast devices (S24+). Port of macOS BehaviorStore (Swift two-phase init makes this safe for free).

// --- Smart alarm (persisted; arms the strap's firmware alarm). Port of macOS BehaviorStore +
// AppModel.applySmartAlarm. The previous Android UI was a non-persisted mock-up (issue #51).
// NOTE: the _smartAlarm* state fields are declared ABOVE the init block (next to _illnessWatchEnabled)
// so the init bond-collector can't read them before they're initialized (#84). ---

internal fun AppViewModel.setSmartAlarmEnabledImpl(enabled: Boolean) {
    _smartAlarmEnabled.value = enabled
    NoopPrefs.setSmartAlarmEnabled(appContext, enabled)
    ble.strapAlarmTapped(StrapWake.OWN)
}

internal fun AppViewModel.setSmartAlarmMinutesImpl(minutes: Int) {
    _smartAlarmMinutes.value = minutes.coerceIn(0, 24 * 60 - 1)
    NoopPrefs.setSmartAlarmMinutes(appContext, _smartAlarmMinutes.value)
    ble.strapAlarmTapped(StrapWake.OWN)
}

/** Set which weekdays the strap alarm fires on (Calendar.DAY_OF_WEEK 1=Sun…7=Sat; empty = every
 *  day). Re-arms so the change takes effect immediately. Mirrors macOS (#539). */
internal fun AppViewModel.setSmartAlarmWeekdaysImpl(days: Set<Int>) {
    val clean = days.filter { it in 1..7 }.toSet()
    _smartAlarmWeekdays.value = clean
    NoopPrefs.setSmartAlarmWeekdays(appContext, clean)
    ble.strapAlarmTapped(StrapWake.OWN)
}

/** Set a per-weekday wake-time override (#554 reimpl). [minutes] = null clears the override for [dow]
 *  (that day falls back to the default time). Persists + re-arms immediately so the next occurrence
 *  uses the new time. */
internal fun AppViewModel.setSmartAlarmDayOverrideImpl(dow: Int, minutes: Int?) {
    if (dow !in 1..7) return
    val next = _smartAlarmDayOverrides.value.toMutableMap()
    if (minutes == null) next.remove(dow) else next[dow] = minutes.coerceIn(0, 24 * 60 - 1)
    _smartAlarmDayOverrides.value = next
    NoopPrefs.setSmartAlarmDayOverrides(appContext, next)
    ble.strapAlarmTapped(StrapWake.OWN)
}

// --- PHONE smart alarm (#207). The setters persist + (re)arm the GUARANTEED OS alarm via
// [SmartAlarmScheduler]: scheduling the hard deadline FIRST, before any smart logic exists, so the
// fallback is in place the instant the alarm is enabled. Whether the strap is connected is
// irrelevant — that's the whole point. The exact-alarm permission is requested by the UI before
// these are called on a fresh enable; if it's somehow missing, arm() returns null and the UI shows
// the permission prompt. ---

/**
 * What the pages show of the phone's alarm is what its store says, whoever wrote it: a card of the Concierge changes it too, and so does
 * a restored backup.
 */
internal fun AppViewModel.showStoredPhoneAlarm() {
    _phoneAlarmEnabled.value = phoneAlarmStore.enabled
    _phoneAlarmTargetMinutes.value = phoneAlarmStore.targetMinutes
    _phoneAlarmWindowMinutes.value = phoneAlarmStore.windowMinutes
    _phoneAlarmWeekdays.value = phoneAlarmStore.weekdays
    _phoneAlarmDayOverrides.value = phoneAlarmStore.targetOverrides
}

/** Enable/disable the phone smart alarm. Enabling arms the guaranteed hard-deadline alarm now;
 *  disabling cancels it. Returns false if exact alarms aren't permitted (the UI then routes the
 *  user to grant the permission and re-tries). */
internal fun AppViewModel.setPhoneAlarmEnabledImpl(enabled: Boolean): Boolean {
    if (enabled && !SmartAlarmScheduler.canScheduleExact(appContext)) return false
    phoneAlarmStore.enabled = enabled
    _phoneAlarmEnabled.value = enabled
    if (enabled) SmartAlarmScheduler.arm(appContext, phoneAlarmStore)
    else SmartAlarmScheduler.cancel(appContext, phoneAlarmStore)
    ble.phoneAlarmTapped()
    return true
}

/** Change the earliest wake time (minutes since midnight). Re-arms while enabled so the new
 *  window takes effect immediately. */
internal fun AppViewModel.setPhoneAlarmTargetMinutesImpl(minutes: Int) {
    phoneAlarmStore.targetMinutes = minutes
    _phoneAlarmTargetMinutes.value = phoneAlarmStore.targetMinutes
    if (phoneAlarmStore.enabled) SmartAlarmScheduler.arm(appContext, phoneAlarmStore)
    // The wind-down nudge is derived from the wake time, so keep it in step.
    if (windDownStore.enabled) WindDownScheduler.schedule(
        appContext, windDownStore, phoneAlarmStore.targetMinutes, phoneAlarmStore.targetOverrides,
    )
    ble.phoneAlarmTapped()   // #536
}

/**
 * #1858: set or clear ONE weekday's wake-time override for the phone alarm.
 *
 * `null` clears, so a day can go back to following the single time without a second control. Re-arms
 * afterwards for the same reason every other alarm edit does: the scheduled deadline is computed from
 * these values, so leaving it stale would keep waking the user at the old time until something else
 * happened to re-arm. Mirrors `setSmartAlarmDayOverride` for the strap.
 */
internal fun AppViewModel.setPhoneAlarmDayOverrideImpl(dayOfWeek: Int, minutes: Int?) {
    val next = phoneAlarmStore.targetOverrides.toMutableMap()
    if (minutes == null) next.remove(dayOfWeek) else next[dayOfWeek] = minutes
    phoneAlarmStore.targetOverrides = next
    _phoneAlarmDayOverrides.value = phoneAlarmStore.targetOverrides
    if (phoneAlarmStore.enabled) SmartAlarmScheduler.arm(appContext, phoneAlarmStore)
    // The strap-buzz companion derives its buzz time FROM the phone alarm, so an override that moves a
    // wake time has to move the buzz with it, or the strap buzzes at the old hour.
    ble.phoneAlarmTapped()
    // The wind-down nudge is anchored to the wake time this just moved, so it has to move too —
    // Apple's WindDownNudge has fanned out per-day since #554. Without this the reminder keeps
    // pointing at the old wake on exactly the day the user changed.
    if (windDownStore.enabled) {
        WindDownScheduler.schedule(
            appContext, windDownStore, phoneAlarmStore.targetMinutes, phoneAlarmStore.targetOverrides,
        )
    }
}

/** Set the days the phone alarm fires on. EMPTY = every day (see [SmartAlarmStore.weekdays]).
 *
 *  Re-arms while enabled so deselecting today's day moves the alarm to the next selected one
 *  immediately, rather than at the next fire. The strap follows: "Buzz the strap" rings it at THIS
 *  alarm's time, so a day switched off here must not leave the strap buzzing on it. */
internal fun AppViewModel.setPhoneAlarmWeekdaysImpl(days: Set<Int>) {
    phoneAlarmStore.weekdays = days
    _phoneAlarmWeekdays.value = phoneAlarmStore.weekdays
    if (phoneAlarmStore.enabled) SmartAlarmScheduler.arm(appContext, phoneAlarmStore)
    ble.phoneAlarmTapped()
}

/** Toggle the "Buzz WHOOP 4/5" companion (#536). It shares the strap's one alarm with the strap-only alarm, so switching
 *  it off keeps that one when it is still on (#5): the core gives the strap's one place to the earliest. */
internal fun AppViewModel.setBuzzWhoop4EnabledImpl(enabled: Boolean) {
    _buzzWhoop4Enabled.value = enabled
    NoopPrefs.setBuzzWhoop4WithAlarm(appContext, enabled)
    ble.strapAlarmTapped(StrapWake.PHONE)
}

/**
 * The user's answer to [question]. "Keep off" turns back what rings the strap, because without the yes no alarm goes there. "Leave it" is for
 * the core to keep: what is on the strap stays there. "Not now" changes nothing: the alarm waits on.
 */
internal fun AppViewModel.answerStrapAlarm(question: StrapAlarmQuestion, isYes: Boolean) {
    when {
        question.about == StrapAlarmQuestion.About.STRAP -> if (isYes) ble.strapAlarmIsFor(question.strap)
        isYes || question.about == StrapAlarmQuestion.About.CLEAR -> ble.answerStrapAlarm(question.strap, isYes)
        else -> {
            if (_smartAlarmEnabled.value) setSmartAlarmEnabled(false)
            if (_buzzWhoop4Enabled.value) setBuzzWhoop4Enabled(false)
        }
    }
}

/** Change the window length (minutes after the target the hard deadline sits). Re-arms while
 *  enabled. */
internal fun AppViewModel.setPhoneAlarmWindowMinutesImpl(minutes: Int) {
    phoneAlarmStore.windowMinutes = minutes
    _phoneAlarmWindowMinutes.value = phoneAlarmStore.windowMinutes
    if (phoneAlarmStore.enabled) SmartAlarmScheduler.arm(appContext, phoneAlarmStore)
}

/** Enable/disable the evening wind-down nudge. Schedules the daily inexact reminder from the
 *  current earliest wake time, or cancels it. */
internal fun AppViewModel.setWindDownEnabledImpl(enabled: Boolean) {
    windDownStore.enabled = enabled
    _windDownEnabled.value = enabled
    if (enabled) WindDownScheduler.schedule(
        appContext, windDownStore, phoneAlarmStore.targetMinutes, phoneAlarmStore.targetOverrides,
    )
    else WindDownScheduler.cancel(appContext)
}
