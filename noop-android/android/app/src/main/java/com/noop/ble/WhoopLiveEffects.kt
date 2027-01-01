package com.noop.ble

import com.noop.analytics.NapPrefs
import com.noop.analytics.NapVerdict
import com.noop.analytics.SedentaryDetector
import com.noop.analytics.StressOnsetDetector
import com.noop.analytics.WorkoutDetector
import com.noop.data.NapStore
import com.noop.notif.InactivityNotifier
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.InactivityPrefs
import com.noop.domain.StressNudgeCenter
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseSessionClocks
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class WhoopLiveEffectsState(private val a: WhoopClientAssembly) {

}

/**
 * Inactivity reminder (#419): on each natural offload completion, run the shipped, unit-tested
 * [SedentaryDetector] over the freshly-arrived gravity window and buzz the wrist if the user has
 * been seated too long. NO offload-timer change — a read-only hook on an event that already happens,
 * so the nudge lags the stillness by the offload cadence (~7-15 min). Best-effort.
 *
 * All gating + de-dup lives in the engine: we only supply honest inputs (recent gravity, the live
 * worn flag, the prefs→[SedentaryConfig]/[SedentaryState]) and persist the engine's `nextState`. The
 * engine acts only when this offload advanced the newest gravity ts (a replayed / no-new-rows sync
 * can't re-buzz), only for a bout whose end is still current, only through its mayBuzz gate (master /
 * quiet hours / worn / active-hours-by-bout-end-time), and either re-nudges a continuing bout on the
 * user's cadence or alerts a distinct new bout separated by movement.
 */
/**
 * A3: Wrist alerts off silences every strap buzz, and the one strap quiet time holds them all, stress nudges included.
 * Reads the same MASTER and QUIET prefs the move reminder's engine reads, through [InactivityPrefs.config].
 */
internal fun strapBuzzAllowed(context: android.content.Context, nowSec: Long = GooseSessionClocks.current().nowSec()): Boolean {
    val c = InactivityPrefs.config(context)
    if (!c.notificationsMasterOn) return false
    val minute = SedentaryDetector.localMinuteOfDay(nowSec, InactivityPrefs.tzOffsetSec(nowSec))
    return !c.quietHoursEnabled || !SedentaryDetector.windowContains(minute, c.quietStartMinutes, c.quietEndMinutes)
}

/**
 * R5-02 B5: the engine's config for a stress check-in. Its auto-nudge gate stands for "someone wants this onset": the
 * in-app check-in needs only its own switch, so the engine runs whenever that is on and the buzz is gated apart.
 */
internal fun checkInEngineConfig(config: StressOnsetDetector.Config): StressOnsetDetector.Config = config.copy(autoNudge = true)

/** Where a stress onset goes: the in-app check-in, the strap buzz, or both. */
internal data class StressNudgeTargets(val card: Boolean, val buzz: Boolean)

/**
 * R5-02 B5: the in-app check-in follows its own switch (the Stress quiet hours are the engine's); the strap buzz also
 * needs Auto nudge and [strapAllowed] (Wrist alerts on, out of the strap quiet hours), and never stops the card.
 */
internal fun stressNudgeTargets(config: StressOnsetDetector.Config, strapAllowed: Boolean): StressNudgeTargets =
    StressNudgeTargets(card = config.enabled, buzz = config.enabled && config.autoNudge && strapAllowed)

internal fun WhoopClientAssembly.maybeBuzzInactivity() {
    // MASTER and the strap quiet hours are judged inside the engine (InactivityPrefs.config), by the bout's end time.
    if (!InactivityPrefs.enabled(context)) return
    ioScope.launch(GooseSessionClocks.element()) {
        try {
            val nowSec = GooseSessionClocks.current().nowSec()
            val from = nowSec - INACTIVITY_LOOKBACK_S
            val grav = repository.gravitySamplesForDevice(deviceId, from, nowSec)
            if (grav.isEmpty()) return@launch

            val decision = SedentaryDetector.evaluate(
                gravity = grav,
                state = InactivityPrefs.state(context),
                config = InactivityPrefs.config(context),
                worn = projection._state.value.worn,
                nowSec = nowSec,
                tzOffsetSec = InactivityPrefs.tzOffsetSec(nowSec),
            )
            // Persist the advanced de-dup state every run (the engine always advances
            // lastProcessedGravityTs when a window arrived), so a replayed window can't re-buzz.
            ensureActive()
            InactivityPrefs.saveState(context, decision.nextState)

            if (decision.shouldBuzz) {
                handler.post { buzz(decision.buzzLoops) }
                val mins = ((decision.bout?.durationS ?: 0.0) / 60).toInt()
                log("Inactivity: nudged after a $mins-min sedentary stretch.")
                // #577 — also surface the wrist buzz as a local notification (a pocketed phone can't
                // show it on screen the way the Mac does). Self-gated on the wrist-alerts master.
                InactivityNotifier.onNudged(context, mins)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            log("Inactivity: check failed (${t.message})")
        }
    }
}

/**
 * L3 closed-loop stress check-in (v5 haptic-biofeedback). On the same natural offload completion that
 * drives [maybeBuzzInactivity], run the shipped, unit-tested [StressOnsetDetector] over the live R-R
 * buffer: a FRESH, non-metabolic HRV dip while still fires a single confirming buzz + a passive in-app
 * card via [StressNudgeCenter.present]. NEVER a push, NEVER a diagnosis — "stress" is an autonomic
 * proxy vs the user's OWN baseline. All gating + de-dup is in the engine; we only supply honest inputs
 * (the beats of the running stream, the live HR, recent motion, the worn flag) and persist the engine's [nextState] so
 * a replayed window can't re-fire. Master/sub toggles + quiet hours come from [BiofeedbackPrefs].
 *
 * See docs/superpowers/specs/2026-06-19-v5-haptic-biofeedback-design.md (L3).
 */
internal fun WhoopClientAssembly.maybeNudgeStress() {
    val config = BiofeedbackPrefs.stressConfig(context)
    // Cheap gate before any DB work: inert while the check-in is off. Auto nudge, Wrist alerts and the strap quiet
    // hours gate only the buzz (R5-02 B5); the Stress quiet hours are judged by the engine for both.
    if (!config.enabled) return
    ioScope.launch(GooseSessionClocks.element()) {
        try {
            val nowSec = GooseSessionClocks.current().nowSec()
            // Recent wrist-motion (g): the smoothed activity intensity over the freshly-arrived
            // gravity window, the same primitive SedentaryDetector reuses. Null when there's no
            // recent gravity — the engine then leans on the resting-HR band gate (spec Q3).
            val from = nowSec - INACTIVITY_LOOKBACK_S
            val grav = runCatchingCancellable { repository.gravitySamplesForDevice(deviceId, from, nowSec) }.getOrDefault(emptyList())
            val recentMotionG = WorkoutDetector.activitySeries(grav).lastOrNull()?.intensity

            // Without a live heart rate there are no beats either, and the engine then answers that it has too little to say.
            val heart = projection.liveHeart()
            val decision = StressOnsetDetector.evaluate(
                rrBuffer = heart.beats.takeLast(StressOnsetDetector.FAST_WINDOW_BEATS),
                currentHR = heart.bpm?.toDouble(),
                recentMotionG = recentMotionG,
                // We never offer the cue over a manual Breathe/L1/L2 session; the BLE layer doesn't
                // track that, so leave it false — the in-app card is also suppressed by its own UI.
                sessionActive = false,
                state = BiofeedbackPrefs.loadStressState(context),
                config = checkInEngineConfig(config),
                nowSec = nowSec,
                tzOffsetSec = InactivityPrefs.tzOffsetSec(nowSec),
            )
            // Persist the advanced de-dup/EMA state every run so a replayed window can't re-fire.
            ensureActive()
            BiofeedbackPrefs.saveStressState(context, decision.nextState)

            if (decision.shouldNudge) {
                val targets = stressNudgeTargets(config, strapBuzzAllowed(context, nowSec))
                if (targets.buzz) handler.post { buzz(decision.buzzLoops) }
                if (targets.card) StressNudgeCenter.present(
                    fastRMSSD = decision.fastRMSSD,
                    baselineRMSSD = decision.baselineRMSSD,
                )
                log("Stress check-in: nudged on a fresh non-metabolic HRV dip.")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            log("Stress check-in: check failed (${t.message})")
        }
    }
}

/**
 * On-device SHORT-NAP detection (reimplemented from @cbarrado's PR #569 under NoopApp identity).
 *
 * Read-only hook on the natural offload completion — the SAME instant [maybeNudgeStress] /
 * [maybeBuzzInactivity] run, so it adds NO cadence of its own. Over the freshly-offloaded daytime
 * window it runs the pure, unit-tested [NapDetector] (dense-gravity eligibility gate → tri-state
 * NAP / NONE / INCONCLUSIVE) and, ONLY on a confident NAP, queues the candidate for review via
 * [NapStore]. It NEVER auto-writes a sleep session: a confirmed nap goes through the user's review
 * card → `addManualNap` (#508), the same overlap-guarded path a hand-corrected nap uses. Honest by
 * construction: an INCONCLUSIVE window queues nothing.
 *
 * Self-gates on the NapPrefs toggle (default OFF, opt-in), so it's fully inert until enabled.
 */
internal fun WhoopClientAssembly.maybeDetectNaps() {
    if (!NapPrefs.enabled(context)) return   // cheap master gate before any DB work
    ioScope.launch(GooseSessionClocks.element()) {
        try {
            val nowSec = GooseSessionClocks.current().nowSec()
            // Look back over the freshly-offloaded daytime window (the same lookback the inactivity /
            // stress hooks read), so a brief afternoon nap that just landed gets judged.
            val from = nowSec - INACTIVITY_LOOKBACK_S
            // Honest resting band: the newest daily metric's resting HR, or null (the engine then
            // leans on motion alone at lower confidence — it never fabricates a band).
            val restingHr = runCatchingCancellable {
                repository.days(deviceId).mapNotNull { it.restingHr }.lastOrNull()
            }.getOrNull()

            // High-water mark: never surface a nap whose window ended before nap detection first ran
            // (a deep first-offload backlog would otherwise dredge up days of old naps). Seeded to
            // "now" on the first read.
            val highWater = NapPrefs.highWaterOrSeed(context, nowSec)

            val config = NapPrefs.config(context)
            val decision = com.noop.core.CoreNap.evaluate(deviceId, from, nowSec, restingHr, config) ?: return@launch
            ensureActive()
            if (decision.verdict == NapVerdict.NAP && decision.candidate != null &&
                decision.candidate.end > highWater
            ) {
                val queued = NapStore.enqueue(context, decision.candidate, nowSec)
                // Advance the mark past this nap's window so the same window isn't re-judged on the next
                // overlapping offload — whether or not it newly queued (a dup the user already saw or
                // dismissed is still "past"). NapStore's own dedup is the belt to this braces.
                NapPrefs.setHighWaterTs(context, decision.candidate.end)
                if (queued) {
                    val mins = decision.candidate.durationS / 60
                    log("Nap detection: queued a ~$mins-min nap for review.")
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            log("Nap detection: check failed (${t.message})")
        }
    }
}
