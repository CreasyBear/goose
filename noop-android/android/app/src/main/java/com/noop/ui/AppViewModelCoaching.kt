package com.noop.ui

import androidx.lifecycle.viewModelScope
import com.noop.analytics.SleepMark
import com.noop.ble.LiveState
import com.noop.ble.WhoopBleClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.noop.prefs.NoopPrefs

/** Last strap [LiveState.lastEvent] the double-tap dispatch acted on, so a single physical tap fires
 *  exactly once: a DOUBLE_TAP event lingers in lastEvent (it's the most-recent event) and the
 *  collector re-runs on every LiveState emission, so we only dispatch on a FRESH transition into a
 *  DOUBLE_TAP event. Mirrors the iOS AppModel debounce (lastDoubleTapAt). Seeded with whatever event
 *  is already current so a ViewModel recreated right after a double-tap (e.g. a screen rotation, the
 *  process-owned BLE client keeps the old lastEvent) treats it as already-handled, not a fresh tap. */

// HR-zone haptic coaching (persisted; zone-based, mirrors macOS AppModel.coachZone). Buzzes when you
// climb into the top zone (ease off) and — if the recovery buzz is on — when you drop back to Zone 1.
// Declared ABOVE the init block (like _smartAlarmEnabled) because the init HR collector calls
// coachZone() on its synchronous first (cached) emission; a declaration after init is null there and
// would NPE the constructor on a fast device where the strap is already bonded (the #84 class).
// Reimplemented from @cbarrado's PR #350.

/**
 * What a strap double-tap does on Android (parity promised since 4.2.8). Mirrors the Apple-applicable
 * subset of iOS `MacActionKind` (Strand/System/MacActions.swift): the macOS-only `lockScreen` and the
 * Shortcuts-only `runShortcut` cases are deliberately DROPPED — Android has neither. Persisted by raw
 * value (the enum NAME) in NoopPrefs; default [NONE] keeps it manual-first. The dispatch lives in
 * [AppViewModel] (the Android analogue of iOS AppModel.runMacAction).
 */
enum class DoubleTapAction {
    NONE,         // do nothing (default — manual-first)
    BUZZ_BACK,    // a single confirming buzz
    MARK_MOMENT,  // log a timestamped "moment" to the strap log
    SLEEP_MARK,   // log a sleep mark (#461)
    HAPTIC_CLOCK; // buzz the current time out on the strap (#460)

    /** The picker label, mirroring the iOS `MacActionKind.label` wording for the same cases. */
    val label: String
        get() = when (this) {
            NONE -> "Nothing"
            BUZZ_BACK -> "Buzz back (confirm)"
            MARK_MOMENT -> "Mark a moment"
            SLEEP_MARK -> "Log a sleep mark"
            HAPTIC_CLOCK -> "Buzz the time"
        }

    companion object {
        /** Decode a persisted name back to an action; tolerant of an unknown/blank value (→ [NONE]). */
        fun fromRaw(raw: String?): DoubleTapAction =
            entries.firstOrNull { it.name == raw } ?: NONE
    }
}

/**
 * HR-zone coaching buzz decision (pure; mirrors macOS AppModel.coachZone). Returns how many haptic
 * loops to fire on a zone change, or 0 for none:
 *  - Climbing into the top zone (5) from below → 3 loops ("ease off").
 *  - Dropping back to Zone 1 or below from above → 1 loop, only when [recoveryEnabled].
 * No buzz on the first observation ([previousZone] == -1) or when the zone is unchanged.
 * Reimplemented from @cbarrado's PR #350.
 */
internal fun zoneCoachBuzzLoops(previousZone: Int, zone: Int, recoveryEnabled: Boolean): Int {
    if (previousZone == -1 || zone == previousZone) return 0
    return when {
        zone == 5 && previousZone < 5 -> 3
        zone <= 1 && previousZone > 1 && recoveryEnabled -> 1
        else -> 0
    }
}

/** SharedPreferences key for the persisted double-tap action (stored as the enum NAME). */
private const val DOUBLE_TAP_ACTION_KEY = "noop.doubleTapAction"

// Double-tap action (parity since 4.2.8) — persisted in SharedPreferences (NoopPrefs). Default NONE,
// manual-first. The Automations screen edits this; the live double-tap dispatch (init collector below)
// reads it. Port of macOS BehaviorStore.doubleTapAction + AppModel.runMacAction (the Apple-applicable
// subset only — no lockScreen / runShortcut on Android).
internal fun AppViewModel.createDoubleTapAction(): MutableStateFlow<DoubleTapAction> =
    MutableStateFlow(DoubleTapAction.fromRaw(NoopPrefs.of(appContext).getString(DOUBLE_TAP_ACTION_KEY, null)))

/** #haptics (#1115 offshoot): an IN-SESSION cue buzz, GATED by its per-event [HapticPrefs] toggle
 *  (default-off / opt-in, migrated-on for existing installs). Each in-session cue site passes its
 *  [gate] key (e.g. [HapticPrefs.BREATHING]) so the enable check lives in ONE place rather than at every
 *  Compose call site — and can't be forgotten, since the param is required. The ungated [buzz] /
 *  [buzzStrapOnce] remain for ambient cues (which carry their own existing gates) and explicit user
 *  buzzes (the Live-screen button, settings test), which are deliberately NOT default-off. */
internal fun AppViewModel.buzzImpl(loops: Int, gate: String) {
    if (HapticPrefs.enabled(appContext, gate)) ble.buzz(loops)
}

// --- Double-tap action (parity since 4.2.8). Persisted via NoopPrefs; dispatched from the init
// LiveState collector on a fresh DOUBLE_TAP event. Port of macOS BehaviorStore.doubleTapAction +
// AppModel.handleDoubleTap / runMacAction (Apple-applicable subset only). ---

/** Set the double-tap action (driven by the Automations screen) and persist it. */
internal fun AppViewModel.setDoubleTapActionImpl(action: DoubleTapAction) {
    _doubleTapAction.value = action
    NoopPrefs.of(appContext).edit().putString(DOUBLE_TAP_ACTION_KEY, action.name).apply()
}

/** Run the configured double-tap action NOW (the Automations "Test action" button). Mirrors the iOS
 *  AutomationsView "Test action" calling model.runMacAction directly. */
internal fun AppViewModel.testDoubleTapActionImpl() = runDoubleTapAction(_doubleTapAction.value)

/**
 * Dispatch the double-tap action when the strap reports a FRESH double-tap. The BLE client already
 * surfaces the gesture as [LiveState.lastEvent] = "DOUBLE_TAP(14)" (WhoopBleClient onInbound) — it
 * does NOT change the decode; this just consumes the event it already publishes. Debounced on the
 * event identity: [lastEvent] keeps its last value across many LiveState emissions, so without the
 * [lastDispatchedEvent] guard a single tap would fire on every subsequent emission. Mirrors the iOS
 * AppModel.handleDoubleTap (which debounces on a 1.2s window over the same onDoubleTap closure).
 */
internal fun AppViewModel.dispatchDoubleTap(state: LiveState) {
    val ev = state.lastEvent
    if (ev == lastDispatchedEvent) return       // not a fresh event since we last looked
    lastDispatchedEvent = ev
    if (ev == null || !ev.startsWith("DOUBLE_TAP")) return
    // Fork: a running strength session claims the gesture to log its next set (iOS strapDoubleTapOverride).
    strapDoubleTapOverride?.let { override ->
        ble.externalLog("Double-tap -> strength session: next set")
        override()
        return
    }
    val action = _doubleTapAction.value
    if (action == DoubleTapAction.NONE) return
    ble.externalLog("Double-tap -> ${action.label}")
    runDoubleTapAction(action)
}

/** Execute one double-tap action using the primitives that already exist on Android. In-app side
 *  effects (buzz / log / sleep mark) stay on-device; there is no lockScreen / Shortcuts action on
 *  Android (those Apple-only cases were dropped from [DoubleTapAction]). */
private fun AppViewModel.runDoubleTapAction(action: DoubleTapAction) {
    when (action) {
        DoubleTapAction.NONE -> {}
        DoubleTapAction.BUZZ_BACK -> ble.buzz(1)
        DoubleTapAction.MARK_MOMENT -> markMoment()
        DoubleTapAction.SLEEP_MARK -> markSleep()
        DoubleTapAction.HAPTIC_CLOCK -> ble.buzzTimeNow(is24h = true) // the app's one clock, as it is written everywhere
    }
}

/** Record a "moment" (a double-tap marker) with a confirming buzz. Android has no separate moments
 *  store yet, so — matching the iOS markMoment's user-visible effect (a buzz + a greppable log line)
 *  — this writes a timestamped line into the shareable strap log and buzzes once. Additive: no new
 *  persistence, no change to any existing path. */
private fun AppViewModel.markMoment() {
    val clock = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
    ble.externalLog("Moment marked @ $clock")
    ble.buzz(1)
}

/** Record a "sleep mark" via the existing [SleepMark] analytics + the shareable strap log, with a
 *  confirming buzz — the same logging-only path the Sleep screen's mark card uses (#461). A double-tap
 *  can't pick bedtime vs wake, so it defaults to bedtime ([SleepMark.nowDefault]). */
private fun AppViewModel.markSleep() {
    val mark = SleepMark.nowDefault()
    ble.externalLog(mark.logLine())
    ble.buzz(1)
    viewModelScope.launch {
        // Use the SAME "my-whoop" series source the Sleep screen's mark card writes (SleepScreen.kt)
        // and reads back from, so a double-tap mark lands in the same place a tapped one does.
        runCatching { repo.upsertMetricSeries(listOf(mark.metricPoint("my-whoop"))) }
    }
}

// --- HR-zone haptic coaching setters + behaviour. State (_zoneCoaching/_zoneCoachRecovery/lastZone)
// is declared ABOVE the init block (see the note there) so the synchronous first emission is safe. ---

internal fun AppViewModel.setZoneCoachingImpl(enabled: Boolean) {
    _zoneCoaching.value = enabled
    NoopPrefs.setZoneCoaching(appContext, enabled)
    if (enabled) lastZone = -1   // a fresh enable shouldn't buzz on the first sample
}

internal fun AppViewModel.setZoneCoachRecoveryImpl(enabled: Boolean) {
    _zoneCoachRecovery.value = enabled
    NoopPrefs.setZoneCoachRecovery(appContext, enabled)
}

/** HR-zone coaching: buzz on climbing into the top zone (ease off) or back to Zone 1 (recovered).
 *  Fires once per zone change; mirrors macOS AppModel.coachZone. The buzz decision is the pure
 *  [zoneCoachBuzzLoops] so it can be unit-tested without a strap. */
internal fun AppViewModel.coachZone(state: LiveState, hr: Int, link: Any, owner: String) {
    if (!_zoneCoaching.value || !state.linkEstablished || !state.worn) return
    if (hr < 30) return
    // The zones are the core's (cached there), those of a running workout or else today's, so the buzz and the screen agree.
    // Without zones there is no buzz.
    viewModelScope.launch {
        val running = _activeWorkout.value
        val zones = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (running != null) workoutZones(running)
            else runCatching { com.noop.core.CoreHeartZones.forDay(com.noop.domain.logicalDayNow().toString()) }.getOrNull()
        } ?: return@launch
        // Zone lookup can outlive the link just as the contact check can.
        if (ble.assembly.projection._heartArrivals.link !== link || deviceId != owner ||
            _activeWorkout.value?.recordingId !== running?.recordingId) return@launch
        val zone = zones.zoneNumber(hr.toDouble()) ?: 0
        val previous = lastZone
        lastZone = zone
        val loops = zoneCoachBuzzLoops(previous, zone, _zoneCoachRecovery.value)
        if (loops > 0) ble.buzz(loops)
    }
}
