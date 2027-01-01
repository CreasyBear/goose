package com.noop.prefs

import android.content.Context
import android.content.SharedPreferences
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ble.WhoopModel
import com.noop.domain.BackgroundFillMode
import com.noop.sample.SampleContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** May Goose tell the strap what it has saved? Nobody has answered, or the user said yes or no. */
enum class StrapMemoryChoice { NOT_ASKED, ON, OFF }

/** Shared accessor for the onboarding / changelog flags (the macOS @AppStorage equivalent). */
object NoopPrefs {
    const val NAME = "noop_prefs"
    const val KEY_ONBOARDED = "noop.onboarded"
    const val KEY_LAST_SEEN_CHANGELOG = "noop.lastSeenChangelogVersion"
    /** Terms-of-use version the user last accepted. Empty until the first-run gate is accepted; a
     *  material terms change bumps [Terms.CURRENT_VERSION] and re-prompts. Mirrors macOS @AppStorage. */
    const val KEY_ACCEPTED_TERMS_VERSION = "noop.acceptedTermsVersion"
    /** ISO-8601 timestamp of the last terms acceptance — the on-device consent record (version + when). */
    const val KEY_ACCEPTED_TERMS_AT = "noop.acceptedTermsAt"

    /** The clickwrap acceptance on record: the terms version and the ISO-8601 instant it was accepted. */
    data class ConsentRecord(val version: String, val acceptedAt: String)

    /** The consent on record, or null when no version has been accepted. */
    fun consentRecord(prefs: SharedPreferences): ConsentRecord? {
        val version = prefs.getString(KEY_ACCEPTED_TERMS_VERSION, null)?.takeIf { it.isNotEmpty() } ?: return null
        return ConsentRecord(version, prefs.getString(KEY_ACCEPTED_TERMS_AT, null).orEmpty())
    }

    /** True only when the version on record is exactly [currentVersion]; a material terms change asks again. */
    @Synchronized
    fun consentAccepted(prefs: SharedPreferences, currentVersion: String): Boolean =
        consentRecord(prefs)?.version == currentVersion

    /**
     * Records consent to [version] at [acceptedAt] with a synchronous `commit()`, and returns whether it reached disk.
     * On a failed write the earlier record is put back, so a later read in this process cannot report a consent the
     * disk does not hold. A caller moves on only on true.
     */
    // SharedPreferences exposes the edit in memory before commit returns.
    // Readers must wait through a failed commit and its rollback.
    @Synchronized
    fun commitConsent(prefs: SharedPreferences, version: String, acceptedAt: java.time.Instant): Boolean {
        val before = consentRecord(prefs)
        val written = prefs.edit()
            .putString(KEY_ACCEPTED_TERMS_VERSION, version)
            .putString(KEY_ACCEPTED_TERMS_AT, acceptedAt.toString())
            .commit()
        if (!written) {
            val restored = prefs.edit().apply {
                if (before == null) {
                    remove(KEY_ACCEPTED_TERMS_VERSION).remove(KEY_ACCEPTED_TERMS_AT)
                } else {
                    putString(KEY_ACCEPTED_TERMS_VERSION, before.version).putString(KEY_ACCEPTED_TERMS_AT, before.acceptedAt)
                }
            }.commit()
            if (!restored) android.util.Log.w("NoopPrefs", "consent record could not be written or restored")
        }
        return written
    }

    /** Whether Setup was finished (a source connected, or skipped). */
    fun onboardingCompleted(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_ONBOARDED, false)

    /**
     * Marks Setup finished with a synchronous `commit()` and returns whether it reached disk. [changelogVersion] is
     * recorded as already seen, so someone who has just arrived is not also shown the release notes.
     */
    fun commitOnboardingCompleted(prefs: SharedPreferences, changelogVersion: String): Boolean {
        val onboardedBefore = if (prefs.contains(KEY_ONBOARDED)) prefs.getBoolean(KEY_ONBOARDED, false) else null
        val seenBefore = prefs.getString(KEY_LAST_SEEN_CHANGELOG, null)
        val written = prefs.edit()
            .putBoolean(KEY_ONBOARDED, true)
            .putString(KEY_LAST_SEEN_CHANGELOG, changelogVersion)
            .commit()
        if (!written) {
            val restored = prefs.edit().apply {
                if (onboardedBefore == null) remove(KEY_ONBOARDED) else putBoolean(KEY_ONBOARDED, onboardedBefore)
                if (seenBefore == null) remove(KEY_LAST_SEEN_CHANGELOG) else putString(KEY_LAST_SEEN_CHANGELOG, seenBefore)
            }.commit()
            if (!restored) android.util.Log.w("NoopPrefs", "setup completion could not be written or restored")
        }
        return written
    }

    /** "Keep connected in the background", drives [com.noop.ble.WhoopConnectionService]. Default on. */
    const val KEY_BACKGROUND_CONNECTION = "noop.backgroundConnection"

    /** Optional CompanionDeviceManager association & presence observation (API 31+, wo-cdm, #106).
     *  Strictly default OFF and per-phone (excluded from .noopbak settings sync). */
    const val KEY_COMPANION_PRESENCE = "noop.companionPresence"

    /** Canonical Goose day-cycle boundary (Bucket 2): physiological sleep onset. */
    const val KEY_DAY_CYCLE_MODE = "noop.dayCycleMode"

    fun dayCycleMode(@Suppress("UNUSED_PARAMETER") context: Context): com.noop.analytics.DayCycleMode =
        com.noop.analytics.DayCycleMode.SLEEP_ONSET

    fun setDayCycleMode(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") mode: com.noop.analytics.DayCycleMode) {
        // Canonical Bucket 2 collapse: Goose locks DayCycleMode.SLEEP_ONSET.
    }

    /** "Continuous HRV capture", when on (AND background connection is on), NOOP holds the dense
     *  realtime HR stream armed even with no Live screen open, so the strap banks beat-to-beat R-R 24/7
     *  for far better overnight HRV/recovery/sleep. Uses more battery (continuous HR streaming). Default
     *  OFF. Drives [com.noop.ble.WhoopBleClient.setKeepStreamForData] via [AppViewModel]. */
    const val KEY_CONTINUOUS_HRV = "noop.continuousHrv"

    /** "Overnight only" refinement of Continuous HRV capture (#927): when on (with [KEY_CONTINUOUS_HRV]),
     *  the dense realtime stream is armed only inside the nightly quiet-hours window (22:00 to 07:00 by
     *  default, wrap-aware, local wall time) instead of 24/7, roughly halving the battery cost. Defaults
     *  ON for fresh installs and OFF for anyone who has already used Continuous HRV (#1008), so existing
     *  users keep the always-on behaviour with no migration. Read by
     *  [com.noop.ble.WhoopBleClient] at every arm site (re-derived at arm time, never cached). */
    const val KEY_CONTINUOUS_HRV_OVERNIGHT = "noop.continuousHrvOvernight"

    /** #103: "Blood Oxygen: strap estimate" opt-in. When ON, the WHOOP 5/MG `spo2_candidate_82` nightly
     *  mean is surfaced in the Blood Oxygen tile as a "strap estimate (unverified)" fallback when no
     *  calibrated `spo2Pct` exists. Display-only — writes nothing to the strap. The @82 candidate has
     *  split cross-device evidence (corr +0.99 on 8 nights, but 2 nights moved opposite on the original
     *  device), so it ships behind a default-off toggle per the derived-biosignal rule (CLAUDE.md).
     *  Mirrors iOS `PuffinExperiment.spo2CandidateDisplayKey`. */
    const val KEY_SPO2_CANDIDATE_DISPLAY = "noop.spo2CandidateDisplay"

    /** "Personal daytime-stress baseline" (#463). When ON, the intraday stress timeline scores TODAY
     *  against a PERSONAL cross-day rolling baseline (Oura-style `.baselineRelative`) instead of the
     *  day's own calm hours (`.dayRelative`, the default). Default OFF — the validated r≈0.6 HR-only
     *  margin is single-subject so far, so it ships as a chooseable lens, not a silent default, per the
     *  derived-biosignal rule (CLAUDE.md). Mirrors iOS `PuffinExperiment.stressPersonalBaselineKey`. */
    const val KEY_STRESS_PERSONAL_BASELINE = "noop.stressPersonalBaseline"

    /** Opt-in "Banister Effort" (#1545): score Effort with Banister's EXPONENTIAL TRIMP instead of the
     *  default Edwards 5-zone summation.
     *
     *  Edwards is time-in-zone and pays NOTHING below 50% HRR. A reporter's weightlifting session scored
     *  1.7 while a walk scored higher — working that back gives a TRIMP of about 1, i.e. the model saw
     *  essentially no time above the floor for the whole session. An hour held at 45% HRR scores 0.00
     *  under Edwards and about 43 under Banister: the difference between under-rating intermittent work
     *  and not seeing it at all.
     *
     *  Default OFF and it must stay a choice, not become the default — it re-scores every day in the
     *  window against a different recipe, so flipping it silently would move a headline metric's whole
     *  history. Each method maps a theoretical maximum day to exactly 100 via its own log denominator
     *  ([StrainScorer.logMapDenominator]), so the two share an axis. Mirrors iOS
     *  `PuffinExperiment.banisterEffortKey`. */
    const val KEY_BANISTER_EFFORT = "noop.banisterEffort"

    /** Canonical Goose Effort recipe (Bucket 2): Edwards 5-zone TRIMP (false). */
    fun banisterEffort(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    /** The TRIMP recipe every Effort computation on this device uses: canonical EDWARDS. */
    fun effortMethod(@Suppress("UNUSED_PARAMETER") context: Context): com.noop.analytics.StrainScorer.Method =
        com.noop.analytics.StrainScorer.Method.EDWARDS

    /** The calendar day (yyyy-MM-dd) on which the morning-journal nudge was last shown, keeps the
     *  Sleep screen's "Good morning" sheet to at most once per day. */
    const val KEY_LAST_JOURNAL_PROMPT = "noop.lastJournalPromptDay"

    /** "Journal reminder" (#627). When ON, Today shows a dismissible card whenever nothing has been
     *  logged to today's journal yet, and the Sleep screen's morning sheet may fire — one switch gates
     *  both surfaces. Default ON. Mirrors iOS @AppStorage("noopJournalReminder"). */
    const val KEY_JOURNAL_REMINDER_ENABLED = "noop.journalReminder"

    /** The calendar day (yyyy-MM-dd) on which the Today journal-reminder card was last dismissed, so an
     *  X hides it until the next day (per-day, like [KEY_LAST_JOURNAL_PROMPT]). */
    const val KEY_JOURNAL_REMINDER_DISMISSED_DAY = "noop.journalReminderDismissedDay"

    /** "Debug logging", when on, the strap log is also written to logcat (`adb`). Default OFF so a
     *  normal user never emits the connection log to the system log; the in-app ring buffer (and the
     *  "Share strap log" export) work regardless. See [com.noop.ble.WhoopBleClient.debugLogcat]. */
    const val KEY_DEBUG_LOGGING = "noop.debugLogging"
    const val KEY_HISTORY_ACK = "noop.historyAckEnabled"
    const val KEY_STRAP_SETTING_WRITES = "noop.strapSettingWritesEnabled"
    /** "Broadcast heart rate", when on, NOOP acts as a standard BLE Heart Rate peripheral (0x180D /
     *  0x2A37) and re-broadcasts the live strap HR so a gym treadmill / Zwift / Peloton can read it.
     *  LOCAL Bluetooth only, nothing leaves the device. Default OFF. Drives [com.noop.ble.HrBroadcaster]
     *  via [AppViewModel]. Distinct from the WHOOP strap's own "broadcast HR" firmware config. */
    const val KEY_HR_BROADCAST = "noop.hrBroadcast"


    /** "Power saving" (#477): when on, NOOP stretches its periodic strap-sync cadence (15 → 45 min) while
     *  the STRAP is discharging at/below [KEY_POWER_SAVING_BATTERY_PCT].
     *
     *  This doc used to say "the phone is discharging … OR the OS Battery Saver is on". Both were wrong:
     *  `WhoopBleClient.nextBackfillDelayMs` reads `batteryPctAndCharging()`, which is the connected
     *  STRAP's battery, and nothing on that path touches PowerManager. The intent is deliberate and
     *  documented at that function — the levers reduce what the STRAP transmits, so they extend the
     *  strap's life — but the description here promised a phone-battery behaviour that does not exist,
     *  which is exactly what a triager reaches for on a phone-drain report like #1005.
     *
     *  Benign — the strap banks to flash meanwhile, so sync just batches; no data loss, no link risk.
     *  Default OFF. Drives [com.noop.ble.WhoopBleClient.setLowBatteryOffloadThrottle] via [AppViewModel]. */
    const val KEY_POWER_SAVING = "noop.powerSaving"
    const val KEY_LOW_REFRESH = "low_refresh"
    /** Battery-% threshold for [KEY_POWER_SAVING] (10/15/20/25/30). Default 20. */
    const val KEY_POWER_SAVING_BATTERY_PCT = "noop.powerSavingBatteryPct"
    /** "Pause HRV capture when the strap is low" (#477): when on, NOOP releases the held-open background
     *  continuous-HRV stream while the STRAP is discharging at/below [KEY_POWER_SAVING_BATTERY_PCT]
     *  (a Live screen still arms it on demand).
     *
     *  Named "in Battery Saver" here and described as keying on the OS Battery Saver, which it does not:
     *  `reconcileRealtime` gates on `idleThrottleActive(strap battery, …)`. Same correction as
     *  [KEY_POWER_SAVING] above.
     *
     *  The SHIPPED COPY was always right — `power_saving_hrv_pause_desc` says "while your strap's battery
     *  is low", `power_saving_kick_in` reads "Kick in at (strap battery)", and the label is just "Pause
     *  HRV capture" with no mention of Battery Saver. So no user was ever misled; the wrong description
     *  lived only here, where a maintainer triaging a battery report would read it. Which is what
     *  happened on #1005.
     *  A sub-option of [KEY_POWER_SAVING] — only effective while the master is on. Default ON (so enabling
     *  Power saving pauses capture by default; the user can turn it off). Drives
     *  [com.noop.ble.WhoopBleClient.setPauseCaptureOnPowerSave] via [AppViewModel]. */
    const val KEY_PAUSE_HRV_ON_POWER_SAVE = "noop.pauseHrvOnPowerSave"

    fun of(context: Context): SharedPreferences =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Canonical self-regulating power-saving threshold (Bucket 1): engage <= 20%, release >= 25%. */
    const val CANONICAL_POWER_SAVING_BATTERY_PCT = 20

    /** Canonical self-regulating power-saving policy (Bucket 1): always ON with 20% strap hysteresis. */
    fun powerSaving(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setPowerSaving(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-regulated: always self-managing ON.
    }

    /** Canonical cadence (Bucket 1): 15 min normal, 45 min when strap <= 20% discharging; low-refresh toggle removed. */
    fun lowRefresh(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setLowRefresh(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-regulated: canonical adaptive cadence.
    }

    /** Canonical strap battery threshold for self-regulating power saving (Bucket 1): 20%. */
    fun powerSavingBatteryPct(@Suppress("UNUSED_PARAMETER") context: Context): Int = CANONICAL_POWER_SAVING_BATTERY_PCT

    fun setPowerSavingBatteryPct(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") pct: Int) {
        // Bucket 1 auto-regulated: canonical 20% threshold.
    }

    /** Always pause held-open background HRV capture when strap is discharging <= 20% (Bucket 1). */
    fun pauseHrvOnPowerSave(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setPauseHrvOnPowerSave(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-regulated: always ON at <= 20% strap battery.
    }

    /** EXPERIMENTAL (#533): escalate the GATT connection interval to HIGH for the bounded historical
     *  offload burst, so a large backlog drains faster. Drives the SAFE half of #477's connection-priority
     *  management via [com.noop.ble.WhoopBleClient.setConnectionPriorityManagement]; the risky idle
     *  throttle stays off, and the live/overnight stream never escalates.
     *
     *  DEFAULT OFF and behind an "(experimental)" label on purpose: BLE behaviour cannot be CI- or
     *  Linux-tested, so both the speedup and its battery cost need real-strap field reports before this
     *  could ever be considered for default-on. */
    const val KEY_FAST_HISTORY_SYNC = "noop.fastHistorySync"

    fun fastHistorySync(context: Context): Boolean =
        of(context).getBoolean(KEY_FAST_HISTORY_SYNC, false)

    fun setFastHistorySync(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_FAST_HISTORY_SYNC, enabled).apply()
    }

    /** EXPERIMENTAL (#477): strap-battery % at/below which an IDLE link drops to LOW_POWER while the
     *  strap is discharging. 0 = off, which is the default and today's behaviour for everyone.
     *
     *  Two preconditions, both easy to miss. It needs [KEY_FAST_HISTORY_SYNC] on as well, because
     *  `refreshConnectionPriority` early-returns without connection-priority management; and it keys on
     *  the STRAP's battery, not the phone's, so a healthy strap never trips it however low the phone is.
     *  Neither is a bug, but a value set here alone will look like it does nothing.
     *
     *  Deliberately has NO Settings control yet. #477's validation plan needs the throttle enabled on a
     *  real strap and nobody could do that while the caller passed a hard-coded 0; this makes it
     *  reachable, without shipping a user-facing row whose two preconditions are invisible. LOW_POWER
     *  lengthens the connection interval, which can drop a link, so it stays opt-in until a field report
     *  says otherwise.
     *
     *  CLAMPED to 0 or 10..30 on read: settable out-of-band on a debug build, and an unclamped 95 would
     *  engage the throttle at essentially all times, which is a foot-gun rather than a test. */
    const val KEY_IDLE_THROTTLE_BATTERY_PCT = "noop.idleThrottleBatteryPct"

    /** Bucket 1 hard-pin: risky GATT LOW_POWER idle throttle is permanently disabled (0). */
    fun idleThrottleBatteryPct(@Suppress("UNUSED_PARAMETER") context: Context): Int = 0

    fun setIdleThrottleBatteryPct(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") pct: Int) {
        // Bucket 1 hard-pin: idle throttle disabled to prevent GATT link drops.
    }

    /** Bucket 1 hard-pin: always 0 (disabled). */
    internal fun clampIdleThrottlePct(@Suppress("UNUSED_PARAMETER") raw: Int): Int = 0

    /** EXPERIMENTAL (#533): prefer the LE 2M PHY around the historical offload. LE 2M doubles the symbol
     *  rate, so the same bytes spend half the air-time — it should cost LESS radio energy per byte, not
     *  more (unlike [KEY_FAST_HISTORY_SYNC]'s connection-interval lever). NOOP has never called
     *  setPreferredPhy, so every offload to date has run on 1M. Orthogonal to that lever; they stack, and
     *  they are separate toggles so a field report can attribute which one did what.
     *
     *  DEFAULT OFF: it is a preference the strap may decline, 2M trades range for speed, and BLE behaviour
     *  can't be CI-tested — the negotiated PHY and the speedup both need real-strap field reports. The
     *  request always allows 1M too, so the controller can fall back. */
    const val KEY_FAST_LINK_PHY = "noop.fastLinkPhy"

    fun fastLinkPhy(context: Context): Boolean =
        of(context).getBoolean(KEY_FAST_LINK_PHY, false)

    fun setFastLinkPhy(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_FAST_LINK_PHY, enabled).apply()
    }

    /** Whether NOOP should hold the strap connection open via a foreground service. Default true. */
    fun backgroundConnection(context: Context): Boolean =
        of(context).getBoolean(KEY_BACKGROUND_CONNECTION, true)

    fun setBackgroundConnection(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_BACKGROUND_CONNECTION, enabled).apply()
    }

    /** Whether optional CompanionDeviceManager presence observation is enabled (wo-cdm, #106).
     *  Fail-closed: defaults to false and returns false on any prefs/type error. */
    fun companionPresence(context: Context): Boolean =
        runCatching { of(context).getBoolean(KEY_COMPANION_PRESENCE, false) }.getOrDefault(false)

    fun setCompanionPresence(context: Context, enabled: Boolean) {
        runCatching { of(context).edit().putBoolean(KEY_COMPANION_PRESENCE, enabled).apply() }
    }

    /**
     * Bucket 1 auto-inferred overnight HRV capture: enabled automatically whenever
     * [backgroundConnection] is ON (and automatically paused by [pauseHrvOnPowerSave] when strap
     * battery <= 20% discharging, and restricted to overnight hours by [continuousHrvOvernight]).
     */
    fun continuousHrv(context: Context): Boolean = backgroundConnection(context)

    fun setContinuousHrv(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-inferred from backgroundConnection + overnight window + strap battery.
    }

    /** Bucket 1 canonical overnight window: always true (disarmed daytime except Live HR / Live Workout). */
    fun continuousHrvOvernight(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun migrateContinuousHrvOvernightDefault(@Suppress("UNUSED_PARAMETER") context: Context) {
        // Bucket 1 auto-inferred: overnight-only capture is now canonical.
    }

    internal fun shouldPinLegacyOvernightDefault(
        hasOvernightChoice: Boolean,
        hasUsedContinuousHrv: Boolean,
    ): Boolean = !hasOvernightChoice && hasUsedContinuousHrv

    fun setContinuousHrvOvernight(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-inferred: overnight window is canonical.
    }

    /** #103: whether the SpO₂ candidate @82 strap estimate is surfaced in the Blood Oxygen tile.
     *  Default false — the @82 candidate has split cross-device evidence and ships behind a toggle. */
    fun spo2CandidateDisplay(context: Context): Boolean =
        of(context).getBoolean(KEY_SPO2_CANDIDATE_DISPLAY, false)

    /**
     * [spo2CandidateDisplay] as a flow that re-emits when the user changes it.
     *
     * The plain getter is a point read, which is right for a composable that re-reads on every
     * recomposition and wrong for a `StateFlow` built once. `AppViewModel.spo2CandidateByDay` combined
     * against `flowOf(spo2CandidateDisplay(…))` — a flow that emits once and completes — so the toggle
     * was frozen at ViewModel construction: turning the setting off left the Key Metrics tile showing
     * strap estimates until the process restarted, and turning it on showed nothing until then. iOS reads
     * `PuffinExperiment.spo2CandidateDisplayEnabled` per render and has never had the lag.
     *
     * Named for this one key rather than generic, so it sits beside the getter it mirrors and the two
     * cannot drift on the default.
     */
    fun spo2CandidateDisplayFlow(context: Context): Flow<Boolean> = callbackFlow {
        // `applicationContext`, unlike every other accessor here. Those are point reads that return
        // before the caller's Context can matter; this one captures it in a flow that lives as long as
        // something collects, so an Activity passed by a future caller would be held across a rotation.
        // The only caller today already passes an application Context — this makes it not depend on that.
        val prefs = of(context.applicationContext)
        // Strong local for the flow's lifetime: Android holds these listeners WEAKLY, so one referenced
        // only by the register call is collected and silently stops firing (same reason SettingsScreen's
        // experiment listener keeps one).
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            // `key` is @Nullable on modern SDKs — it arrives null when the whole file is cleared, which
            // reads as "everything changed". The null check is required to compile, not just defensive.
            if (key == null || key == KEY_SPO2_CANDIDATE_DISPLAY) {
                trySend(changed.getBoolean(KEY_SPO2_CANDIDATE_DISPLAY, false))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        // Seed AFTER registering, not before. A write landing between the read and the register would
        // otherwise be missed entirely, and — since nothing re-reads until the NEXT change — the flow
        // would serve a stale value indefinitely, which is the failure this whole function exists to
        // remove. In this order the same interleaving costs at most a duplicate emit, and
        // `distinctUntilChanged` drops it.
        trySend(prefs.getBoolean(KEY_SPO2_CANDIDATE_DISPLAY, false))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun setSpo2CandidateDisplay(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_SPO2_CANDIDATE_DISPLAY, enabled).apply()
    }

    // Only the live session owns this device-local choice. In particular, the dedicated
    // sample process has its own preferences and never enters ephemeral sample mode.
    private fun liveStressSettings(context: Context): ProcessWriterAdmission? {
        val app = context.applicationContext as? NoopApplication ?: return null
        if (context is SampleContext || app.isSampleProcess || app.isGoldenFixtureProcess) return null
        return app.writerAdmission.takeUnless { it.isSampleMode }
    }

    fun stressPersonalBaseline(context: Context): Boolean =
        liveStressSettings(context) != null && of(context).getBoolean(KEY_STRESS_PERSONAL_BASELINE, false)

    /** Serialize the switch with entry to Sample so a delayed tap cannot cross sessions. */
    suspend fun setStressPersonalBaseline(context: Context, enabled: Boolean, expectedGeneration: Long): Boolean {
        val admission = liveStressSettings(context) ?: return false
        return admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration) {
            of(context).edit().putBoolean(KEY_STRESS_PERSONAL_BASELINE, enabled).apply()
        } is ProcessWriterAdmission.AdmissionResult.Executed
    }

    fun setBanisterEffort(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse: Edwards 5-zone Effort.
    }

    /** Whether the strap log is mirrored to logcat. Default false (normal users don't log to adb). */
    fun debugLogging(context: Context): Boolean =
        of(context).getBoolean(KEY_DEBUG_LOGGING, false)

    internal fun isSampleContext(context: Context): Boolean {
        if (context is SampleContext || com.noop.sample.inSample() ||
            SampleContext.isSampleProcessName(com.noop.data.GoldenFixtureBoot.currentProcessName())
        ) return true
        val app = context.applicationContext as? NoopApplication ?: return false
        return app.isSampleProcess || app.isGoldenFixtureProcess || app.writerAdmission.isSampleMode
    }

    /** The one stored choice whether Goose may tell the strap what it has saved. Until somebody answers, it may not. */
    fun strapMemoryChoice(context: Context): StrapMemoryChoice = of(context).let { prefs ->
        when {
            !prefs.contains(KEY_HISTORY_ACK) -> StrapMemoryChoice.NOT_ASKED
            prefs.getBoolean(KEY_HISTORY_ACK, false) -> StrapMemoryChoice.ON
            else -> StrapMemoryChoice.OFF
        }
    }

    /**
     * Whether Goose offers the choice at all. Production offers it (`true`, strictly default `false` / `NOT_ASKED` until
     * the wearer answers). Twin of `GooseBleSafetyGates.historyAckOffered`; tests may override to verify withheld states.
     */
    @Volatile internal var historyAckOffered = true

    /** Whether the app may acknowledge a history chunk. Strictly false by default and always false in Sample mode. */
    fun historyAckEnabled(context: Context): Boolean =
        !isSampleContext(context) && historyAckOffered && strapMemoryChoice(context) == StrapMemoryChoice.ON

    /**
     * Whether the app may write a persistent strap setting (rename 77/140, SET_DEVICE_CONFIG 119, SET_CONFIG 120).
     * False in a fresh install; only the confirmed owner action in Test Centre sets it.
     */
    fun strapSettingWritesEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_STRAP_SETTING_WRITES, false)

    private val settingWritesOptOutCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val settingWritesOptOutListeners =
        java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<() -> Unit>>()

    /** Monotonic counter incremented synchronously whenever persistent strap-setting writes are turned OFF. */
    internal fun settingWritesOptOutGeneration(): Long = settingWritesOptOutCounter.get()

    /**
     * Register a weakly-held callback invoked synchronously whenever persistent strap-setting writes
     * are disabled. Callers MUST retain a strong reference to [listener].
     */
    internal fun registerSettingWritesOptOutListener(listener: () -> Unit) {
        settingWritesOptOutListeners.removeIf { it.get() == null }
        settingWritesOptOutListeners.add(java.lang.ref.WeakReference(listener))
    }

    internal fun notifySettingWritesOptOut() {
        settingWritesOptOutCounter.incrementAndGet()
        for (ref in settingWritesOptOutListeners) {
            val cb = ref.get()
            if (cb == null) {
                settingWritesOptOutListeners.remove(ref)
            } else {
                runCatching { cb.invoke() }
            }
        }
    }

    fun setStrapSettingWritesEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_STRAP_SETTING_WRITES, enabled).apply()
        if (!enabled) notifySettingWritesOptOut()
    }

    private val historyAckLock = Any()
    @Volatile private var historyAckRevocations = 0
    internal fun historyAckRevision(): Int = historyAckRevocations

    internal fun submitHistoryAckIfAllowed(context: Context, revision: Int, submit: () -> Boolean): Boolean? =
        synchronized(historyAckLock) {
            if (revision != historyAckRevocations ||
                !runCatching { historyAckEnabled(context) }.getOrDefault(false)
            ) null else submit()
        }

    /** The user's tap. Refused in Sample mode so the sandbox never mutates live preferences; on disk before this returns. */
    fun setHistoryAckEnabled(context: Context, enabled: Boolean) = synchronized(historyAckLock) {
        if (isSampleContext(context)) return@synchronized
        if (!enabled) historyAckRevocations += 1
        of(context).edit().putBoolean(KEY_HISTORY_ACK, enabled).commit()
        Unit
    }

    fun setDebugLogging(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_DEBUG_LOGGING, enabled).apply()
    }

    /** #1121: whether the opt-in "detailed capture" rolling strap-log file is on. Persisted so capture
     *  RESUMES after the process is killed (AppViewModel re-arms the BLE client from this on launch). */
    const val KEY_DETAILED_CAPTURE = "noop.detailedCapture"
    fun detailedCapture(context: Context): Boolean =
        of(context).getBoolean(KEY_DETAILED_CAPTURE, false)

    fun setDetailedCapture(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_DETAILED_CAPTURE, enabled).apply()
    }

    /** Whether NOOP re-broadcasts its live HR as a standard BLE Heart Rate peripheral. Default OFF. */
    fun hrBroadcast(context: Context): Boolean =
        of(context).getBoolean(KEY_HR_BROADCAST, false)

    fun setHrBroadcast(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_HR_BROADCAST, enabled).apply()
    }

    /** "Buzz WHOOP 4" (#536): arm the strap's firmware alarm at the phone smart alarm's earliest wake
     *  time, so the strap buzzes first and the OS alarm fires at the hard deadline as backup. Default OFF. */
    const val KEY_BUZZ_WHOOP4_WITH_ALARM = "noop.buzzWhoop4WithAlarm"
    fun buzzWhoop4WithAlarm(context: Context): Boolean =
        of(context).getBoolean(KEY_BUZZ_WHOOP4_WITH_ALARM, false)

    fun setBuzzWhoop4WithAlarm(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_BUZZ_WHOOP4_WITH_ALARM, enabled).apply()
    }

    /** Launcher-icon preference (v3 "Titanium & Gold"). false = machined-titanium (.IconDefault,
     *  the default); true = blued/dark-blue titanium (.IconNavy). The actual swap is done by
     *  enabling exactly one of the two <activity-alias> entries via PackageManager, this bool just
     *  records the user's choice so the App Icon control reflects it across restarts. */
    const val KEY_APP_ICON_NAVY = "noop.appIconNavy"

    /** Canonical Bucket 2: single Goose app icon (false). */
    fun appIconNavy(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setAppIconNavy(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") navy: Boolean) {
        // Canonical Bucket 2 collapse: single Goose launcher icon.
    }

    /** #1839: hide the overlay bottom bar while scrolling down, restore it on scrolling up. Default
     *  ON (#1841). Only meaningful with the overlay layout, where the bar sits over content. */
    const val KEY_BOTTOM_BAR_AUTO_HIDE = "noop.bottomBarAutoHide"

    /** #1836 follow-up: the bar's glass alpha, as one of eight steps. See [com.noop.ui.alphaForOpacityStep]. */
    const val KEY_BOTTOM_BAR_OPACITY_STEP = "noop.bottomBarOpacityStep"

    /** #1836 follow-up: how much bigger the bar is drawn, one of [com.noop.ui.BOTTOM_BAR_SCALES]. */
    const val KEY_BOTTOM_BAR_SCALE = "noop.bottomBarScale"

    /** #1836: draw the bottom bar as an overlay (glass over the screen's backdrop) instead of a reserved
     *  Scaffold slot. Default ON (#1841), after the overlay was confirmed on a device. */
    const val KEY_OVERLAY_BOTTOM_BAR = "noop.overlayBottomBar"


    /** Display-only unit preferences; stored data stays SI. `units.system` remains the body preference
     *  for compatibility, while exercise distance can override it independently. */
    const val KEY_UNIT_SYSTEM = "units.system"
    const val KEY_DISTANCE_UNIT_SYSTEM = "units.distance"
    const val KEY_TEMPERATURE_UNIT = "units.temperature"

    /** #1846: which skin-temp number the cards lead with — "" / absent = a temperature (default), or the
     *  DEVIATION raw to lead with the ±baseline move. Display-only; nothing stored ever changes. */
    const val KEY_SKIN_TEMP_DISPLAY = "units.skinTempDisplay"

    fun setUnitSystem(context: Context, system: UnitSystem) {
        of(context).edit().putString(KEY_UNIT_SYSTEM, system.raw).apply()
    }

    fun setDistanceUnitSystem(context: Context, system: UnitSystem) {
        of(context).edit().putString(KEY_DISTANCE_UNIT_SYSTEM, system.raw).apply()
    }

    /** Persist the temperature override, or pass null to clear it back to "match the system". */
    fun setSkinTempDisplay(context: Context, kind: com.noop.analytics.SkinTempDisplay.Kind?) {
        of(context).edit().apply {
            if (kind == null || kind == com.noop.analytics.SkinTempDisplay.Kind.ABSOLUTE) {
                remove(KEY_SKIN_TEMP_DISPLAY)
            } else {
                putString(KEY_SKIN_TEMP_DISPLAY, kind.raw)
            }
        }.apply()
    }

    fun setTemperatureUnit(context: Context, unit: TemperatureUnit?) {
        of(context).edit().apply {
            if (unit == null) remove(KEY_TEMPERATURE_UNIT) else putString(KEY_TEMPERATURE_UNIT, unit.raw)
        }.apply()
    }

    /** Health Connect periodic auto-sync (Samsung Health → Health Connect → NOOP). Default OFF.
     *  Interval in hours (default 12). Last successful sync as epoch millis (0 = never). */
    const val KEY_HC_AUTO_SYNC = "noop.hcAutoSync"
    const val KEY_HC_SYNC_HOURS = "noop.hcSyncHours"
    const val KEY_HC_LAST_SYNC = "noop.hcLastSync"
    /** Persisted Health Connect Changes API token & record-type scope for incremental auto-sync.
     *  Device-specific sync state — cleared on full manual re-import or permission/type selection change. */
    const val KEY_HC_CHANGES_TOKEN = "noop.hcChangesToken"
    const val KEY_HC_CHANGES_TOKEN_SCOPE = "noop.hcChangesTokenScope"

    fun hcAutoSync(context: Context): Boolean =
        of(context).getBoolean(KEY_HC_AUTO_SYNC, false)

    fun setHcAutoSync(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_HC_AUTO_SYNC, enabled).apply()
    }

    /** Canonical Health Connect periodic cadence (Bucket 1): 12 hours. */
    const val CANONICAL_HC_SYNC_HOURS = 12

    fun hcSyncHours(@Suppress("UNUSED_PARAMETER") context: Context): Int = CANONICAL_HC_SYNC_HOURS

    fun setHcSyncHours(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") hours: Int) {
        // Bucket 1 auto-regulated: canonical 12h periodic sync cadence.
    }

    fun hcLastSync(context: Context): Long =
        of(context).getLong(KEY_HC_LAST_SYNC, 0L)

    fun setHcLastSync(context: Context, epochMs: Long) {
        of(context).edit().putLong(KEY_HC_LAST_SYNC, epochMs).apply()
    }

    fun hcChangesToken(context: Context): String? =
        of(context).getString(KEY_HC_CHANGES_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun setHcChangesToken(context: Context, token: String?) {
        of(context).edit().apply {
            if (token.isNullOrBlank()) remove(KEY_HC_CHANGES_TOKEN)
            else putString(KEY_HC_CHANGES_TOKEN, token)
        }.apply()
    }

    fun hcChangesTokenScope(context: Context): String? =
        of(context).getString(KEY_HC_CHANGES_TOKEN_SCOPE, null)?.takeIf { it.isNotBlank() }

    fun setHcChangesTokenScope(context: Context, scope: String?) {
        of(context).edit().apply {
            if (scope.isNullOrBlank()) remove(KEY_HC_CHANGES_TOKEN_SCOPE)
            else putString(KEY_HC_CHANGES_TOKEN_SCOPE, scope)
        }.apply()
    }

    fun clearHcChangesToken(context: Context) {
        of(context).edit()
            .remove(KEY_HC_CHANGES_TOKEN)
            .remove(KEY_HC_CHANGES_TOKEN_SCOPE)
            .apply()
    }

    /** Health Connect writeback (NOOP's computed metrics → HC, for other apps). Default OFF. */
    const val KEY_HC_WRITEBACK = "noop.hcWriteback"
    const val KEY_HC_VO2MAX_ASKED = "noop.hcVo2MaxAsked"
    const val KEY_HC_ROUTE_ASKED = "noop.hcRouteAsked"

    /**
     * #1525: have we already asked this install for the VO2 max write permission? Health Connect grants
     * are per-permission, so a user who set NOOP up before VO2 max existed passes the writeback's own
     * gate and is never prompted for it. We ask ONCE on the next writeback and remember that we did --
     * a decline must not turn every subsequent sync into another dialog.
     */
    fun hcVo2MaxAsked(context: Context): Boolean = of(context).getBoolean(KEY_HC_VO2MAX_ASKED, false)

    fun setHcVo2MaxAsked(context: Context, asked: Boolean) {
        of(context).edit().putBoolean(KEY_HC_VO2MAX_ASKED, asked).apply()
    }

    /** Like [hcVo2MaxAsked], for the GPS route permission: asked once, a decline is respected. */
    fun hcRouteAsked(context: Context): Boolean = of(context).getBoolean(KEY_HC_ROUTE_ASKED, false)

    fun setHcRouteAsked(context: Context, asked: Boolean) {
        of(context).edit().putBoolean(KEY_HC_ROUTE_ASKED, asked).apply()
    }

    fun hcWriteback(context: Context): Boolean =
        of(context).getBoolean(KEY_HC_WRITEBACK, false)

    fun setHcWriteback(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_HC_WRITEBACK, enabled).apply()
    }

    /** Last writeback OUTCOME (#660) — surfaced in Data Sources so a silently-failing share (revoked
     *  permission, provider error) is visible instead of a healthy-looking toggle. [KEY_HC_WB_STATUS]
     *  holds a PII-safe category ([HC_WB_OK] / [HC_WB_PERMISSION_DENIED] / [HC_WB_REMOTE_ERROR]); "" = never. */
    const val KEY_HC_WB_STATUS = "noop.hcWritebackStatus"
    const val KEY_HC_WB_AT = "noop.hcWritebackAtMs"
    const val KEY_HC_WB_WRITTEN = "noop.hcWritebackWritten"
    const val HC_WB_OK = "OK"
    const val HC_WB_PERMISSION_DENIED = "PERMISSION_DENIED"
    const val HC_WB_REMOTE_ERROR = "REMOTE_ERROR"

    fun hcWritebackStatus(context: Context): String = of(context).getString(KEY_HC_WB_STATUS, "") ?: ""
    fun hcWritebackAt(context: Context): Long = of(context).getLong(KEY_HC_WB_AT, 0L)
    fun hcWritebackWritten(context: Context): Int = of(context).getInt(KEY_HC_WB_WRITTEN, 0)
    fun setHcWritebackStatus(context: Context, code: String, written: Int, atMs: Long) {
        of(context).edit()
            .putString(KEY_HC_WB_STATUS, code)
            .putInt(KEY_HC_WB_WRITTEN, written)
            .putLong(KEY_HC_WB_AT, atMs)
            .apply()
    }

    /** #528, last HR sample epoch-second exported to Health Connect (0 = nothing exported yet). The
     *  HR share-back only emits samples newer than this, so each writeback is incremental. */
    const val KEY_HC_HR_FRONTIER = "noop.hcHrFrontierTs"

    fun hcHrFrontier(context: Context): Long =
        of(context).getLong(KEY_HC_HR_FRONTIER, 0L)

    fun setHcHrFrontier(context: Context, tsSec: Long) {
        of(context).edit().putLong(KEY_HC_HR_FRONTIER, tsSec).apply()
    }

    /** Last epoch-ms when a clean full Health Connect writeback repair completed (0 = never).
     *  Device-specific sync state — intentionally excluded from `.noopbak` backups. */
    const val KEY_HC_FULL_WRITE_AT = "noop.hcFullWriteAtMs"

    fun hcFullWriteAtMs(context: Context): Long =
        of(context).getLong(KEY_HC_FULL_WRITE_AT, 0L)

    fun setHcFullWriteAtMs(context: Context, epochMs: Long) {
        of(context).edit().putLong(KEY_HC_FULL_WRITE_AT, epochMs).apply()
    }

    /** Smart alarm: arm the strap's firmware alarm to buzz at a wake time. Default off; default time 07:00. */
    const val KEY_SMART_ALARM = "noop.smartAlarmEnabled"
    const val KEY_SMART_ALARM_MINUTES = "noop.smartAlarmMinutes"

    fun smartAlarmEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_SMART_ALARM, false)

    fun setSmartAlarmEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_SMART_ALARM, enabled).apply()
    }

    /** Wake time as minutes since midnight (default 420 = 07:00). */
    fun smartAlarmMinutes(context: Context): Int =
        of(context).getInt(KEY_SMART_ALARM_MINUTES, 7 * 60)

    fun setSmartAlarmMinutes(context: Context, minutes: Int) {
        of(context).edit().putInt(KEY_SMART_ALARM_MINUTES, minutes).apply()
    }

    /** Weekdays the smart alarm fires on (Calendar.DAY_OF_WEEK: 1=Sun … 7=Sat). Empty = every day,      *  the backward-compatible default for anyone upgrading from before per-day scheduling (#539). Stored
     *  as a string set; only valid day numbers (1…7) are kept so a corrupted entry can't schedule a
     *  bogus day. Mirrors macOS `BehaviorStore.smartAlarmWeekdays`. */
    const val KEY_SMART_ALARM_WEEKDAYS = "noop.smartAlarmWeekdays"

    fun smartAlarmWeekdays(context: Context): Set<Int> =
        of(context).getStringSet(KEY_SMART_ALARM_WEEKDAYS, emptySet())
            ?.mapNotNull { it.toIntOrNull() }?.filter { it in 1..7 }?.toSet() ?: emptySet()

    fun setSmartAlarmWeekdays(context: Context, days: Set<Int>) {
        val clean = days.filter { it in 1..7 }.map { it.toString() }.toSet()
        of(context).edit().putStringSet(KEY_SMART_ALARM_WEEKDAYS, clean).apply()
    }

    /** Per-weekday wake-time OVERRIDES (reimpl of @MumiZed's PR #554): a map of Calendar.DAY_OF_WEEK
     *  (1=Sun…7=Sat) → minute-of-day. A day with no entry uses the default [smartAlarmMinutes]. Stored as
     *  a "dow:minute" string set; only valid days (1…7) and minutes [0,1440) survive a load, so a corrupt
     *  entry can never schedule a bogus time. Empty = no overrides (the pre-#554 behaviour). */
    const val KEY_SMART_ALARM_OVERRIDES = "noop.smartAlarmDayOverrides"

    fun smartAlarmDayOverrides(context: Context): Map<Int, Int> =
        of(context).getStringSet(KEY_SMART_ALARM_OVERRIDES, emptySet())
            ?.mapNotNull { entry ->
                val parts = entry.split(":")
                if (parts.size != 2) return@mapNotNull null
                val dow = parts[0].toIntOrNull() ?: return@mapNotNull null
                val min = parts[1].toIntOrNull() ?: return@mapNotNull null
                if (dow !in 1..7 || min !in 0 until 24 * 60) return@mapNotNull null
                dow to min
            }?.toMap() ?: emptyMap()

    fun setSmartAlarmDayOverrides(context: Context, overrides: Map<Int, Int>) {
        val clean = overrides
            .filterKeys { it in 1..7 }
            .filterValues { it in 0 until 24 * 60 }
            .map { (dow, min) -> "$dow:$min" }
            .toSet()
        of(context).edit().putStringSet(KEY_SMART_ALARM_OVERRIDES, clean).apply()
    }

    /** HR-zone haptic coaching: buzz the strap on entering the top zone (ease off) and, when the
     *  recovery buzz is on, on dropping back to Zone 1. Zone-based off the profile's HR-max; mirrors
     *  macOS. Coaching default off; recovery buzz default on (matches macOS's always-both behaviour).
     *  Reimplemented from @cbarrado's PR #350. */
    const val KEY_ZONE_COACHING = "noop.zoneCoaching"
    const val KEY_ZONE_COACH_RECOVERY = "noop.zoneCoachRecovery"

    fun zoneCoaching(context: Context): Boolean =
        of(context).getBoolean(KEY_ZONE_COACHING, false)

    fun setZoneCoaching(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_ZONE_COACHING, enabled).apply()
    }

    /** Canonical Bucket 2: always buzz on recovering to Zone 1 when live workout zone haptics are active. */
    fun zoneCoachRecovery(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setZoneCoachRecovery(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse: recovery buzz is always ON when zone haptics are active.
    }

    /** Illness early-warning (banner + notification). Default ON, the watch has always run on
     *  Android, so this is an opt-OUT; macOS is opt-in (behavior.illnessWatch, default off). */
    const val KEY_ILLNESS_WATCH = "noop.illnessWatch"

    fun illnessWatch(context: Context): Boolean =
        of(context).getBoolean(KEY_ILLNESS_WATCH, true)

    fun setIllnessWatch(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_ILLNESS_WATCH, enabled).apply()
    }

    /** Cycle awareness (v5): read a coarse menstrual-cycle PHASE from the nightly skin-temperature
     *  shift. OPT-IN, default OFF (manual-first ethos), the Health hub's Cycle card only renders once
     *  this is on. Awareness only; never contraception / fertility / diagnosis. */
    const val KEY_CYCLE_TRACKING = "noop.cycleTracking"

    fun cycleTracking(context: Context): Boolean =
        of(context).getBoolean(KEY_CYCLE_TRACKING, false)

    fun setCycleTracking(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_CYCLE_TRACKING, enabled).apply()
    }

    /** Canonical Bucket 2: Cycle Tracking is default OFF and never nags when OFF; secondary hide key removed. */
    const val KEY_CYCLE_AWARENESS_HIDDEN = "noop.cycleAwarenessHidden"

    fun cycleAwarenessHidden(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setCycleAwarenessHidden(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") hidden: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: separate hydration feature gate removed. */
    const val KEY_HYDRATION_TRACKING = "noop.hydrationTracking"

    fun hydrationTracking(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setHydrationTracking(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: Goose uses its calm obsidian theme canvas exclusively. */
    const val KEY_SHOW_DAY_CYCLE_BACKGROUND = "noop.showDayCycleBackground"

    fun showDayCycleBackground(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setShowDayCycleBackground(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: Goose uses tokenized opaque slabs (100%). */
    const val KEY_CARD_OPACITY = "noop.cardOpacityPercent"

    fun cardOpacityPercent(@Suppress("UNUSED_PARAMETER") context: Context): Int = 100

    fun setCardOpacityPercent(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") percent: Int) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: always false under tokenized Goose surfaces. */
    fun cardOpacityChosen(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    /** Canonical Bucket 2: legacy Forge/Classic sky chrome removed. */
    const val KEY_SKY_BEHIND_CARDS = "noop.skyBehindCards"

    fun skyBehindCards(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setSkyBehindCards(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** One WHOOP entry (fork): "Keep separate" on the Devices offer, remembered so the offer does not come
     *  back — two people's straps are a reason to keep them apart. Same key as the Apple apps
     *  (`AppModel.whoopFoldDeclinedKey`), so an install reads the choice it made on either platform. */
    const val KEY_WHOOP_MERGE_DECLINED = "devices.whoopFoldDeclined"

    fun whoopMergeDeclined(context: Context): Boolean =
        of(context).getBoolean(KEY_WHOOP_MERGE_DECLINED, false)

    fun setWhoopMergeDeclined(context: Context, declined: Boolean) {
        of(context).edit().putBoolean(KEY_WHOOP_MERGE_DECLINED, declined).apply()
    }

    /** Canonical Bucket 2: custom background photo chrome removed. */
    const val KEY_BACKGROUND_IMAGE_ENABLED = "noop.backgroundImageEnabled"

    fun backgroundImageEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setBackgroundImageEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** The [BackgroundFillMode] rawValue (default "fill"). */
    const val KEY_BACKGROUND_FILL_MODE = "noop.backgroundFillMode"

    fun backgroundFillMode(@Suppress("UNUSED_PARAMETER") context: Context): BackgroundFillMode =
        BackgroundFillMode.fromStorage(null)

    fun setBackgroundFillMode(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") mode: BackgroundFillMode) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: custom background photo chrome removed. */
    const val KEY_BACKGROUND_IMAGE_PRESENT = "noop.backgroundImagePresent"

    fun backgroundImagePresent(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setBackgroundImagePresent(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") present: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /** Canonical Bucket 2: custom background photo chrome removed. */
    const val KEY_BACKGROUND_RECENTS = "noop.backgroundRecents"

    fun backgroundRecents(@Suppress("UNUSED_PARAMETER") context: Context): String = ""

    fun setBackgroundRecents(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") value: String) {
        // Canonical Bucket 2 collapse.
    }

    /** Bucket 1 auto-inferred: reads Android OS `ANIMATOR_DURATION_SCALE == 0f` directly. */
    const val KEY_QUIET_MOTION = "noop.quietMotion"

    fun quietMotion(context: Context): Boolean = runCatching {
        android.provider.Settings.Global.getFloat(
            context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

    fun setQuietMotion(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-inferred from OS accessibility animator scale.
    }

    /** Canonical Bucket 2: Goose Today uses its single canonical metric hero (ring gauges true). */
    const val KEY_TODAY_RING_GAUGES = "noop.todayRingGauges"

    fun todayRingGauges(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setTodayRingGauges(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Canonical Bucket 2 collapse.
    }

    /**
     * When the live /models catalogue was last pulled for a provider, epoch millis, keyed per
     * provider so switching does not hide a stale list behind another provider's refresh.
     *
     * Exists so the model picker can carry what the provider offers TODAY without this app shipping a
     * new build for every model release. The built-in lists stay as the offline seed.
     */
    fun coachModelsRefreshedAt(context: Context, provider: String): Long =
        of(context).getLong("noop.coachModelsRefreshed.$provider", 0L)

    fun setCoachModelsRefreshedAt(context: Context, provider: String, atMillis: Long) {
        of(context).edit().putLong("noop.coachModelsRefreshed.$provider", atMillis).apply()
    }

    /** Master switch for the AI Coach, offered in Settings under Bottom bar because the Coach tab is
     *  what a wearer sees it as (#2218 promoted Coach to a top-level tab). A fresh install starts with it
     *  OFF, as the fork's iOS `CoachFeaturePrefs` does; an install that already used the app keeps it ON
     *  ([migrateCoachEnabledDefault], decided once at launch), so an update never takes the Coach away.
     *
     *  This is NOT tab chrome. Turning it off disables the AI itself: the tab goes, the Today launcher
     *  card goes, and the daily brief scheduler is cancelled. That last one is why this is a single pref
     *  rather than a per-surface hide - CoachBriefScheduler is a SEPARATE default-off feature with its
     *  own `enabled` flag that makes a provider call from the background and posts a notification, so
     *  hiding only the tab would leave a wearer who had enabled briefs still receiving AI output from a
     *  feature they had just switched off.
     *
     *  Saved provider keys are deliberately KEPT. The switch is meant to be reversible, and wiping a key
     *  a wearer pasted in would make turning it back on a re-setup rather than a flip. */
    const val KEY_COACH_ENABLED = "noop.coachEnabled"

    fun coachEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_COACH_ENABLED, false)

    /** Records the switch's starting value once, at launch, before anything reads it (the #1008 pattern). */
    fun migrateCoachEnabledDefault(context: Context) {
        val prefs = of(context)
        coachEnabledStartingValue(hasCoachChoice = prefs.contains(KEY_COACH_ENABLED),
                                  hasAcceptedTerms = !prefs.getString(KEY_ACCEPTED_TERMS_VERSION, null).isNullOrEmpty())
            ?.let { prefs.edit().putBoolean(KEY_COACH_ENABLED, it).apply() }
    }

    /**
     * The value to record, or null when the wearer already chose. An install past the terms gate used the app
     * while the Coach was on by default, so it stays on; anything else is a fresh install and starts off. Keyed
     * on the terms, not on anything the Coach itself creates, so the answer cannot change once the wearer
     * starts using it.
     */
    internal fun coachEnabledStartingValue(hasCoachChoice: Boolean, hasAcceptedTerms: Boolean): Boolean? =
        if (hasCoachChoice) null else hasAcceptedTerms

    fun setCoachEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_COACH_ENABLED, enabled).apply()
    }

    /**
     * Bucket 2 collapse: folded into the single Private Coach enable + Data-Sharing Consent gate
     * (`KEY_COACH_ENABLED` && `AiKeyStore.readConsent`). Strictly `false` on fresh install (`0 0 0 0`).
     */
    const val KEY_COACH_SIGNALS = "noop.coachSignals"

    fun coachSignals(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setCoachSignals(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 collapse: follows Private Coach + single Data-Sharing Consent.
    }

    /**
     * Bucket 2 collapse: folded into Private Coach + Data-Sharing Consent when user explicitly
     * attaches media. Strictly `false` on fresh install (`0 0 0 0`).
     */
    const val KEY_COACH_MULTIMODAL = "noop.coachMultimodal"

    fun coachMultimodal(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setCoachMultimodal(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 collapse: follows Private Coach + single Data-Sharing Consent.
    }

    /** Bucket 2 collapse: canonical built-in Goose Concierge system prompt (no raw prompt editor). */
    const val KEY_COACH_SYSTEM_PROMPT = "noop.coachSystemPrompt"

    fun coachSystemPrompt(@Suppress("UNUSED_PARAMETER") context: Context): String = ""

    fun setCoachSystemPrompt(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") prompt: String) {
        // Bucket 2 collapse: built-in Goose Concierge prompt is canonical.
    }

    /** Bucket 2 canonical ON: non-destructive 1-tap workout suggestion card on Today (never silently writes). */
    const val KEY_AUTO_DETECT_WORKOUTS = "noop.autoDetectWorkouts"

    fun autoDetectWorkouts(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setAutoDetectWorkouts(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 canonical ON.
    }

    fun journalReminderEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_JOURNAL_REMINDER_ENABLED, true)

    fun setJournalReminderEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_JOURNAL_REMINDER_ENABLED, enabled).apply()
    }

    /** Last local day (ISO yyyy-MM-dd) an illness notification was posted, the once-a-day gate,
     *  persisted so the app-open and background-service call sites can't double-post. */
    const val KEY_ILLNESS_LAST_NOTIFIED_DAY = "noop.illnessLastNotifiedDay"

    fun illnessLastNotifiedDay(context: Context): String? =
        of(context).getString(KEY_ILLNESS_LAST_NOTIFIED_DAY, null)

    fun setIllnessLastNotifiedDay(context: Context, day: String) {
        of(context).edit().putString(KEY_ILLNESS_LAST_NOTIFIED_DAY, day).apply()
    }

    /** Whether the illness banner was RAISED at the last evaluation, persisted so the clear-to-raised
     *  edge survives process death. It used to live only in memory (a service field and a StateFlow
     *  that starts null), so every cold start re-armed the edge and the once-a-day gate then allowed a
     *  fresh notification about an alert that had not transitioned at all (#2586). */
    const val KEY_ILLNESS_WAS_RAISED = "noop.illnessWasRaised"

    /** Null means no evaluable history has established a previous state yet. Treating it as clear
     *  would invent a transition on upgrade when an existing two-night warning is already raised. */
    fun illnessWasRaised(context: Context): Boolean? {
        val prefs = of(context)
        return if (prefs.contains(KEY_ILLNESS_WAS_RAISED))
            prefs.getBoolean(KEY_ILLNESS_WAS_RAISED, false) else null
    }

    fun setIllnessWasRaised(context: Context, raised: Boolean) {
        of(context).edit().putBoolean(KEY_ILLNESS_WAS_RAISED, raised).apply()
    }

    /** Battery alerts, low (≤15%) + charge-complete (100%) strap notifications (#368, thanks @ujix).
     *  Default ON; gated here and behind the OS notification permission. */
    const val KEY_BATTERY_ALERTS = "noop.batteryAlerts"

    fun batteryAlerts(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_ALERTS, true)

    fun setBatteryAlerts(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_ALERTS, enabled).apply()
    }

    /** The predictive ~24 h runtime warning, under the Health & Strap Alerts switch. Default on, as it was when collapsed. */
    const val KEY_BATTERY_PREDICTIVE_ALERTS = "noop.batteryPredictiveAlerts"

    fun predictiveBatteryAlerts(context: Context): Boolean =
        batteryAlerts(context) && of(context).getBoolean(KEY_BATTERY_PREDICTIVE_ALERTS, true)

    fun setPredictiveBatteryAlerts(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_PREDICTIVE_ALERTS, enabled).apply()
    }

    /** Persisted once-per-crossing flags behind BatteryAlertPolicy, they survive process death so a
     *  battery hovering near a threshold fires exactly once per cycle (low re-arms above 25%, full
     *  re-arms below 100%). */
    const val KEY_BATTERY_LOW_ALERTED = "noop.batteryLowAlerted"
    const val KEY_BATTERY_FULL_ALERTED = "noop.batteryFullAlerted"

    fun batteryLowAlerted(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_LOW_ALERTED, false)

    fun setBatteryLowAlerted(context: Context, alerted: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_LOW_ALERTED, alerted).apply()
    }

    /** The banked reading `onStrapNotSeen` last warned about, as its epoch SECONDS (#2556). Keyed on the
     *  reading rather than a boolean so one stale value cannot re-notify on every app open, while a NEWER
     *  low reading still counts as a new fact. 0 means never. */
    const val KEY_BATTERY_STALE_ALERTED_TS = "noop.batteryStaleAlertedTs"

    fun batteryStaleAlertedTs(context: Context): Long? =
        of(context).getLong(KEY_BATTERY_STALE_ALERTED_TS, 0L).takeIf { it > 0L }

    fun setBatteryStaleAlertedTs(context: Context, ts: Long) {
        of(context).edit().putLong(KEY_BATTERY_STALE_ALERTED_TS, ts).apply()
    }

    fun batteryFullAlerted(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_FULL_ALERTED, false)

    fun setBatteryFullAlerted(context: Context, alerted: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_FULL_ALERTED, alerted).apply()
    }

    /** Persisted once-per-discharge gate behind BatteryEstimator.runtimeAlert (the predictive
     *  "~X left" alert; fires ≤24 h, re-arms ≥36 h). Same survive-process-death contract as the
     *  SoC flags above. */
    const val KEY_BATTERY_RUNTIME_ALERTED = "noop.batteryRuntimeAlerted"

    fun batteryRuntimeAlerted(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_RUNTIME_ALERTED, false)

    fun setBatteryRuntimeAlerted(context: Context, alerted: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_RUNTIME_ALERTED, alerted).apply()
    }

    /** Persisted gates behind the two ESCALATION alerts. Deliberately separate keys from the low /
     *  runtime flags above: the bug those alerts fix IS the latch, so a `KEY_BATTERY_LOW_ALERTED` or
     *  `KEY_BATTERY_RUNTIME_ALERTED` that is already true must never be able to silence them.
     *  - CRITICAL (BatteryEstimator.criticalAlert): once per discharge cycle, re-arms above 25%.
     *  - BEDTIME (BatteryEstimator.bedtimeAlert): once per NIGHT — it re-arms whenever the pre-bed
     *    window is not open, so it speaks again tomorrow without needing a charge.
     *  iOS/macOS twin keys: behavior.batteryCriticalAlerted / behavior.batteryBedtimeAlerted. */
    const val KEY_BATTERY_CRITICAL_ALERTED = "noop.batteryCriticalAlerted"
    const val KEY_BATTERY_BEDTIME_ALERTED = "noop.batteryBedtimeAlerted"

    fun batteryCriticalAlerted(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_CRITICAL_ALERTED, false)

    fun setBatteryCriticalAlerted(context: Context, alerted: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_CRITICAL_ALERTED, alerted).apply()
    }

    fun batteryBedtimeAlerted(context: Context): Boolean =
        of(context).getBoolean(KEY_BATTERY_BEDTIME_ALERTED, false)

    fun setBatteryBedtimeAlerted(context: Context, alerted: Boolean) {
        of(context).edit().putBoolean(KEY_BATTERY_BEDTIME_ALERTED, alerted).apply()
    }

    /** Scheduled report notifications (#517), opt-in, default OFF, no AI. Two independent toggles:
     *  - [KEY_REPORT_MORNING]: a morning recap (Charge + Rest) posted once after a fresh night is
     *    processed. It is NOT alarm-precise, it lands when the next sync + analytics pass completes,
     *    so the copy is honest about timing.
     *  - [KEY_REPORT_WORKOUT]: a post-workout summary (Effort + duration + avg HR) posted when a newly
     *    synced workout is first seen. Same post-sync-timing caveat, a strap-only workout surfaces on
     *    the next history offload, not the instant the session ends.
     *  The dedupe state ([KEY_REPORT_MORNING_DAY] / [KEY_REPORT_LAST_WORKOUT_TS]) survives process death
     *  so the app-open and background call sites can't double-post. Mirrors the BatteryAlert/Illness gate
     *  idiom (a persisted "last fired" marker behind a pure policy object). */
    const val KEY_REPORT_MORNING = "noop.report.morningRecap"
    const val KEY_REPORT_WORKOUT = "noop.report.postWorkout"
    const val KEY_REPORT_MORNING_DAY = "noop.report.lastMorningDay"
    const val KEY_REPORT_STRAIN_TARGET = "noop.report.strainTarget"
    const val KEY_REPORT_STRAIN_TARGET_DAY = "noop.report.lastStrainTargetDay"
    const val KEY_RUNNING_WORKOUT_TARGET_ZONE = "noop.workout.runningTargetZone"
    const val KEY_REPORT_LAST_WORKOUT_TS = "noop.report.lastWorkoutTs"

    /** Bucket 2 canonical OFF: Today screen is the calm morning recap (zero notification spam). */
    fun morningReportEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setMorningReportEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 canonical OFF.
    }

    /** Bucket 2 canonical OFF: post-workout summaries appear on Today. */
    fun postWorkoutReportEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setPostWorkoutReportEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 canonical OFF.
    }

    fun reportMorningDay(context: Context): String? =
        of(context).getString(KEY_REPORT_MORNING_DAY, null)

    fun setReportMorningDay(context: Context, day: String) {
        of(context).edit().putString(KEY_REPORT_MORNING_DAY, day).apply()
    }

    /** Bucket 2 canonical OFF: calm non-nagging posture. */
    fun strainTargetEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    fun setStrainTargetEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 2 canonical OFF.
    }

    fun reportStrainTargetDay(context: Context): String? =
        of(context).getString(KEY_REPORT_STRAIN_TARGET_DAY, null)

    fun setReportStrainTargetDay(context: Context, day: String) {
        of(context).edit().putString(KEY_REPORT_STRAIN_TARGET_DAY, day).apply()
    }

    /** The zone the running workout aims for, 1 to 5, so that it is still there after the app was closed. */
    fun runningWorkoutTargetZone(context: Context): Int? =
        of(context).getInt(KEY_RUNNING_WORKOUT_TARGET_ZONE, 0).takeIf { it in 1..5 }

    fun setRunningWorkoutTargetZone(context: Context, zone: Int?) {
        of(context).edit().putInt(KEY_RUNNING_WORKOUT_TARGET_ZONE, zone ?: 0).apply()
    }

    fun reportLastWorkoutTs(context: Context): Long =
        of(context).getLong(KEY_REPORT_LAST_WORKOUT_TS, 0L)

    fun setReportLastWorkoutTs(context: Context, ts: Long) {
        of(context).edit().putLong(KEY_REPORT_LAST_WORKOUT_TS, ts).apply()
    }

    /**
     * Bucket 1 auto-inferred caffeine cutoff: quiet inline hint is always shown when caffeine is
     * logged (zero notification, zero toggle), and bedtime is auto-inferred from Smart Alarm wake
     * time minus inferred sleep need (fallback 23:00 = 1380 min).
     */
    const val KEY_CAFFEINE_CUTOFF = "noop.caffeine.cutoffNudge"
    const val KEY_CAFFEINE_BEDTIME_MIN = "noop.caffeine.bedtimeMinutes"
    const val KEY_HABITUAL_MIDSLEEP_MIN = "noop.inferredHabitualMidsleepMin"
    const val DEFAULT_CAFFEINE_BEDTIME_MIN = 23 * 60

    fun caffeineCutoffEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    fun setCaffeineCutoffEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Bucket 1 auto-inferred: quiet inline cutoff hint is always active when caffeine is logged.
    }

    /** Cached habitual midsleep minute-of-day (`[0, 1440)`) inferred from `>= 7` nights of sleep history, or null. */
    fun habitualMidsleepMinutes(context: Context): Int? =
        of(context).getInt(KEY_HABITUAL_MIDSLEEP_MIN, -1).takeIf { it in 0 until 24 * 60 }

    fun setHabitualMidsleepMinutes(context: Context, minutes: Int?) {
        val prefs = of(context)
        val clean = minutes?.takeIf { it in 0 until 24 * 60 }
        val current = prefs.getInt(KEY_HABITUAL_MIDSLEEP_MIN, -1)
        if (clean == null) {
            if (current >= 0) prefs.edit().remove(KEY_HABITUAL_MIDSLEEP_MIN).apply()
        } else if (current != clean) {
            prefs.edit().putInt(KEY_HABITUAL_MIDSLEEP_MIN, clean).apply()
        }
    }

    /** Wall-clock compatibility for settings readers that cannot issue blocking core reads. */
    fun inferCaffeineBedtimeMinutes(
        alarmEnabled: Boolean,
        wakeMinutes: Int?,
        sleepNeedMinutes: Int = com.noop.alarm.WindDownStore.DEFAULT_SLEEP_NEED,
        habitualMidsleepMinutes: Int? = null,
    ): Int = when {
        alarmEnabled && wakeMinutes != null -> com.noop.alarm.WindDownPlan.windDownWallClock(
            wakeMinutes, sleepNeedMinutes, com.noop.alarm.WindDownPlan.FULL, 0,
        ).first
        habitualMidsleepMinutes != null -> com.noop.analytics.BatteryEstimator.bedtimeSec(
            habitualMidsleepMinutes * 60, sleepNeedMinutes / 60.0,
        ) / 60
        else -> DEFAULT_CAFFEINE_BEDTIME_MIN
    }

    /** Bedtime as minutes since midnight, auto-inferred from Smart Alarm / habitual midsleep + inferred sleep need (fallback 23:00). */
    fun caffeineBedtimeMinutes(context: Context): Int {
        val read = com.noop.domain.GooseSessionClocks.current().capture()
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper() && !read.isSample) {
            val resolved = com.noop.alarm.PlannedBedtime.of(context, read.logicalDay, read.zone, logged = null)
            resolved.known?.let { return java.time.Instant.ofEpochSecond(it).atZone(read.zone).toLocalTime().toSecondOfDay() / 60 }
        }
        val alarm = com.noop.alarm.SmartAlarmStore.from(context)
        val windDown = com.noop.alarm.WindDownStore.from(context)
        val phoneAlarmActive = alarm.enabled
        val strapAlarmActive = smartAlarmEnabled(context)
        val wakeMinutes = when {
            phoneAlarmActive -> alarm.targetMinutes
            strapAlarmActive -> smartAlarmMinutes(context)
            else -> null
        }
        return inferCaffeineBedtimeMinutes(
            alarmEnabled = phoneAlarmActive || strapAlarmActive,
            wakeMinutes = wakeMinutes,
            sleepNeedMinutes = windDown.tonightMinutes,
            habitualMidsleepMinutes = habitualMidsleepMinutes(context),
        )
    }

    fun setCaffeineBedtimeMinutes(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") minutes: Int) {
        // Bucket 1 auto-inferred from wake schedule & sleep need.
    }

    /** Whether the one-shot #547 implausible-timestamp heal has run. Set true once it completes so the
     *  on-upgrade purge of bad-strap-clock rows (far-past / future-dated) never re-runs. Re-running is
     *  harmless (the deletes are idempotent), but the flag avoids the work on every launch. */
    const val KEY_TS_HEAL_DONE = "noop.tsHeal.v547.done"

    fun tsHealDone(context: Context): Boolean =
        of(context).getBoolean(KEY_TS_HEAL_DONE, false)

    /**
     * The purge is in the store, and the store syncs its own file later. A phone that dies before that brings the purged rows
     * back, so a purge that removed something is not done yet: the first pass after another start of the phone looks again,
     * and only a pass that finds nothing is the last. [boot] is the phone's own count of its starts.
     */
    fun noteTsHeal(context: Context, purged: Int, boot: Int) {
        of(context).edit().putBoolean(KEY_TS_HEAL_DONE, purged == 0).putInt(KEY_TS_HEAL_BOOT, boot).commit()
    }

    private const val KEY_TS_HEAL_BOOT = "noop.tsHeal.v547.boot"

    /** Whether the purge is to run now, on the phone's start number [boot]. */
    fun tsHealDue(context: Context, boot: Int): Boolean =
        tsHealPending(context) || (!tsHealDone(context) && of(context).getInt(KEY_TS_HEAL_BOOT, -1) != boot)

    /** #547 RE-POLLUTION re-arm: set true by the BLE layer when a sync's ingest gate dropped implausible
     *  (bad-clock) records, so the next analyze tick re-runs the purge even after [KEY_TS_HEAL_DONE] is set,      *  a wandering-clock strap re-sends bad-dated records across syncs, and may have banked similar garbage
     *  on an OLDER build whose gate was weaker. Cleared once the re-heal runs. */
    const val KEY_TS_HEAL_PENDING = "noop.tsHeal.v547.pending"

    fun tsHealPending(context: Context): Boolean =
        of(context).getBoolean(KEY_TS_HEAL_PENDING, false)

    fun setTsHealPending(context: Context, pending: Boolean) {
        of(context).edit().putBoolean(KEY_TS_HEAL_PENDING, pending).apply()
    }

    /** The last strap we bonded to (address + model), persisted so NOOP can reconnect to it directly on
     *  the next launch, e.g. after an APK update restarts the process (#67). On-device only; never sent. */
    const val KEY_LAST_DEVICE_ADDR = "noop.lastDeviceAddress"
    const val KEY_LAST_DEVICE_MODEL = "noop.lastDeviceModel"

    fun setLastDevice(context: Context, address: String, model: WhoopModel) {
        of(context).edit()
            .putString(KEY_LAST_DEVICE_ADDR, address)
            .putString(KEY_LAST_DEVICE_MODEL, model.name)
            .apply()
    }

    /** The saved strap as (address, model), or null if none has bonded yet. */
    fun lastDevice(context: Context): Pair<String, WhoopModel>? {
        val addr = of(context).getString(KEY_LAST_DEVICE_ADDR, null) ?: return null
        val model = of(context).getString(KEY_LAST_DEVICE_MODEL, null)
            ?.let { name -> runCatching { WhoopModel.valueOf(name) }.getOrNull() }
            ?: WhoopModel.WHOOP4
        return addr to model
    }

    fun clearLastDevice(context: Context) {
        of(context).edit().remove(KEY_LAST_DEVICE_ADDR).remove(KEY_LAST_DEVICE_MODEL).apply()
    }

    /** Wall-clock (unix seconds) of the last history offload that ran to HISTORY_COMPLETE. Persisted
     *  (reimpl of @tavelli's PR #556) so the Live screen's "Last synced N ago" SURVIVES a BLE-client
     *  recreation / process restart and stops reverting to "Never". 0 = never synced on this install. */
    const val KEY_LAST_SYNC_AT = "noop.lastSyncAtSec"

    /** Wall-clock (unix seconds) of the last peek-mode offload attempt (ACK 23 off). */
    const val KEY_LAST_PEEK_AT = "noop.lastPeekAt"


    /** This strap's own last completed ACK-on offload, keyed by BLE address — see
     *  [com.noop.ble.lastSyncPrefKey]. 0 when this strap has never completed an ACK-on sync. */
    fun lastSyncAtFor(context: Context, peripheralId: String?): Long =
        com.noop.ble.lastSyncPrefKey(peripheralId)?.let { of(context).getLong(it, 0L) } ?: 0L

    /** Stamp a completed ACK-on offload against the strap it came from. On the disk before this returns; false when it is not. */
    fun setLastSyncAtFor(context: Context, peripheralId: String?, epochSec: Long): Boolean {
        val key = com.noop.ble.lastSyncPrefKey(peripheralId) ?: return false
        return of(context).edit().putLong(key, epochSec).commit()
    }

    /** Move unverified legacy stamps to peek without touching the new per-strap ACK stamp. */
    fun migrateLegacyHistorySyncFor(context: Context, peripheralId: String?, pairedCount: Int) {
        val peekKey = com.noop.ble.lastPeekPrefKey(peripheralId) ?: return
        val legacyKey = com.noop.ble.legacyLastSyncPrefKey(peripheralId) ?: return
        val prefs = of(context)
        val global = if (pairedCount == 1) prefs.getLong(KEY_LAST_SYNC_AT, 0L) else 0L
        val previousPeek = prefs.getLong(peekKey, 0L)
        val legacy = maxOf(prefs.getLong(legacyKey, 0L), global)
        if (legacy <= 0L) return
        prefs.edit().putLong(peekKey, maxOf(previousPeek, legacy)).remove(legacyKey).apply {
            if (pairedCount == 1) remove(KEY_LAST_SYNC_AT)
        }.apply()
    }

    fun lastPeekAtFor(context: Context, peripheralId: String?): Long =
        com.noop.ble.lastPeekPrefKey(peripheralId)?.let { of(context).getLong(it, 0L) } ?: 0L

    fun setLastPeekAtFor(context: Context, peripheralId: String?, epochSec: Long): Boolean {
        val key = com.noop.ble.lastPeekPrefKey(peripheralId) ?: return false
        return of(context).edit().putLong(key, epochSec).commit()
    }

    /** This strap's own newest banked-record timestamp, keyed by BLE address — see
     *  [com.noop.ble.strapClockPrefKey]. 0 when this strap has never reported a range. */
    fun strapNewestRecordTsFor(context: Context, peripheralId: String?): Long =
        com.noop.ble.strapClockPrefKey(peripheralId)?.let { of(context).getLong(it, 0L) } ?: 0L

    /** Stamp a range reply against the strap that sent it. A blank address writes nothing rather than
     *  writing to a key that belongs to no device. */
    fun setStrapNewestRecordTsFor(context: Context, peripheralId: String?, epochSec: Long) {
        val key = com.noop.ble.strapClockPrefKey(peripheralId) ?: return
        of(context).edit().putLong(key, epochSec).apply()
    }

    /** Last-known strap firmware string, persisted on connect so the debug export can name it OFFLINE
     *  (LiveState.strapFirmware is cleared on disconnect and gone in the scheduled/background export). */
    const val KEY_LAST_FIRMWARE = "noop.lastFirmware"

    fun lastFirmware(context: Context): String? = of(context).getString(KEY_LAST_FIRMWARE, null)

    fun setLastFirmware(context: Context, fw: String?) {
        of(context).edit().apply {
            if (fw.isNullOrBlank()) remove(KEY_LAST_FIRMWARE) else putString(KEY_LAST_FIRMWARE, fw)
        }.apply()
    }

    /** This device's own persisted firmware, keyed by BLE address - see [com.noop.ble.firmwarePrefKey].
     *  Null when nothing was ever recorded for that device. */
    fun firmwareFor(context: Context, peripheralId: String?): String? =
        com.noop.ble.firmwarePrefKey(peripheralId)?.let { of(context).getString(it, null) }

    /** True when the 5/MG CLIENT_HELLO has been latched off for this device after the give-up (#1635).
     *  Absent key == not suppressed, so an unknown device always gets its first attempt. */
    fun helloSuppressed(context: Context, peripheralId: String?): Boolean =
        com.noop.ble.helloSuppressionPrefKey(peripheralId)?.let { of(context).getBoolean(it, false) } ?: false

    /** Latch or clear the hello suppression for one device. A blank address writes nothing. */
    fun setHelloSuppressed(context: Context, peripheralId: String?, suppressed: Boolean) {
        val key = com.noop.ble.helloSuppressionPrefKey(peripheralId) ?: return
        of(context).edit().apply { if (suppressed) putBoolean(key, true) else remove(key) }.apply()
    }

    /** The retired Structured Experiments gate (the N-of-1 Lab is always on More now); kept so old backups restore. */
    const val KEY_STRUCTURED_EXPERIMENTS = "goose.structuredExperimentsEnabled"

    /**
     * Opt-in front-door Multimodal Concierge Composer on Today (Voice · Photo · Text).
     * Strictly default OFF so Today stays a calm Editorial Dawn hero + metrics layout.
     */
    const val KEY_CONCIERGE_COMPOSER = "goose.conciergeComposerEnabled"

    fun conciergeComposerEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_CONCIERGE_COMPOSER, false)

    fun setConciergeComposerEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_CONCIERGE_COMPOSER, enabled).apply()
    }

    fun conciergeComposerEnabledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_CONCIERGE_COMPOSER, default = false)

    /**
     * Silly Goose Digital Twin dial aperture on Today (`RC-H12`).
     * Default ON (`true`): the goose is in the Charge dial from first launch; Settings keeps one off switch.
     */
    const val KEY_GOOSE_TWIN_ENABLED = "noop.gooseTwinEnabled"

    /**
     * Audible procedural piezo `HONK!` synth toggle when the Digital Twin is active.
     * Defaults `true`; strictly auto-muted whenever the device ringer is silent or vibrate.
     */
    const val KEY_GOOSE_TWIN_SOUND_ENABLED = "noop.gooseTwinSoundEnabled"
    private const val KEY_APP_LOCK = "goose.appLock"

    fun appLock(context: Context): Boolean = of(context).getBoolean(KEY_APP_LOCK, false)

    fun setAppLock(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_APP_LOCK, enabled).apply()
    }

    private const val KEY_VIBRATION = "goose.vibration"

    fun vibrationEnabled(context: Context): Boolean = of(context).getBoolean(KEY_VIBRATION, true)

    fun setVibrationEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_VIBRATION, enabled).apply()
    }

    fun vibrationEnabledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_VIBRATION, default = true)

    /**
     * Pure 1-Bit Leica Monochrom palette mode for the Digital Twin porthole (`Obsidian × Bone`).
     * Defaults `false` (2bpp Braun Copper500 + semantic signal palette).
     */
    const val KEY_GOOSE_TWIN_MONO_1BIT = "noop.gooseTwinMono1Bit"

    fun gooseTwinEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_GOOSE_TWIN_ENABLED, true)

    fun setGooseTwinEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_GOOSE_TWIN_ENABLED, enabled).apply()
    }

    fun gooseTwinEnabledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_GOOSE_TWIN_ENABLED, default = true)

    fun gooseTwinSoundEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_GOOSE_TWIN_SOUND_ENABLED, true)

    fun setGooseTwinSoundEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_GOOSE_TWIN_SOUND_ENABLED, enabled).apply()
    }

    fun gooseTwinSoundEnabledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_GOOSE_TWIN_SOUND_ENABLED, default = true)

    fun gooseTwinMono1Bit(context: Context): Boolean =
        of(context).getBoolean(KEY_GOOSE_TWIN_MONO_1BIT, false)

    fun setGooseTwinMono1Bit(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_GOOSE_TWIN_MONO_1BIT, enabled).apply()
    }

    fun gooseTwinMono1BitFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_GOOSE_TWIN_MONO_1BIT, default = false)

    /** Pure OLED void canvas override (`0xFF030406` flat canvas without ambient field glow). Default OFF. */
    const val KEY_PURE_OLED = "goose.pureOled"

    fun pureOled(context: Context): Boolean =
        of(context).getBoolean(KEY_PURE_OLED, false)

    fun setPureOled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_PURE_OLED, enabled).apply()
    }

    fun pureOledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_PURE_OLED, default = false)

    /** Hero numeral face override (`dot_matrix` 5x7 instrument matrix default vs `tabular` sans). */
    const val KEY_NUMERAL_STYLE = "goose.numeralStyle"
    const val NUMERAL_STYLE_DOT_MATRIX = "dot_matrix"
    const val NUMERAL_STYLE_TABULAR = "tabular"

    fun numeralStyleTabular(context: Context): Boolean =
        of(context).getString(KEY_NUMERAL_STYLE, NUMERAL_STYLE_DOT_MATRIX) == NUMERAL_STYLE_TABULAR

    fun setNumeralStyleTabular(context: Context, tabular: Boolean) {
        of(context).edit()
            .putString(KEY_NUMERAL_STYLE, if (tabular) NUMERAL_STYLE_TABULAR else NUMERAL_STYLE_DOT_MATRIX)
            .apply()
    }

    fun numeralStyleTabularFlow(context: Context): Flow<Boolean> = callbackFlow {
        val prefs = of(context.applicationContext)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == null || key == KEY_NUMERAL_STYLE) {
                trySend(changed.getString(KEY_NUMERAL_STYLE, NUMERAL_STYLE_DOT_MATRIX) == NUMERAL_STYLE_TABULAR)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getString(KEY_NUMERAL_STYLE, NUMERAL_STYLE_DOT_MATRIX) == NUMERAL_STYLE_TABULAR)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** High-contrast legibility override (stronger graticules, stroke weights, and muted labels). Default OFF. */
    const val KEY_HIGH_CONTRAST = "goose.highContrast"

    fun highContrast(context: Context): Boolean =
        of(context).getBoolean(KEY_HIGH_CONTRAST, false)

    fun setHighContrast(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_HIGH_CONTRAST, enabled).apply()
    }

    fun highContrastFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_HIGH_CONTRAST, default = false)

    /** Opt-in raw telemetry export bundle for community research. Strictly default OFF. */
    const val KEY_RAW_DATA_DONATION_ENABLED = "goose.rawDataDonationEnabled"

    fun rawDataDonationEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_RAW_DATA_DONATION_ENABLED, false)

    fun setRawDataDonationEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_RAW_DATA_DONATION_ENABLED, enabled).apply()
    }

    fun rawDataDonationEnabledFlow(context: Context): Flow<Boolean> =
        booleanPrefFlow(context, KEY_RAW_DATA_DONATION_ENABLED, default = false)

    private fun booleanPrefFlow(context: Context, prefKey: String, default: Boolean): Flow<Boolean> = callbackFlow {
        val prefs = of(context.applicationContext)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == null || key == prefKey) {
                trySend(changed.getBoolean(prefKey, default))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getBoolean(prefKey, default))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** Opt-in automatic >14d cold-tier hot-row compaction during daily charging maintenance.
     *  Default OFF until all store readers hydrate `coldHourBlock`. */
    const val KEY_COLD_TIER_COMPACTION = "goose.coldTierCompactionEnabled"

    fun coldTierCompactionEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_COLD_TIER_COMPACTION, false)

    fun setColdTierCompactionEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_COLD_TIER_COMPACTION, enabled).apply()
    }

    /** Record a firmware string against the device it came from. A blank address writes nothing rather
     *  than writing to a key that belongs to no device. */
    fun setFirmwareFor(context: Context, peripheralId: String?, fw: String?) {
        val key = com.noop.ble.firmwarePrefKey(peripheralId) ?: return
        of(context).edit().apply {
            if (fw.isNullOrBlank()) remove(key) else putString(key, fw)
        }.apply()
    }

    /**
     * Lightweight Travel Mode state persisted as JSON `{activatedAtEpochMs, expiresAtEpochMs, originZoneId}`.
     * Default `null` (OFF). Per-device and intentionally excluded from `.noopbak` backups (0 DB migrations).
     */
    const val KEY_TRAVEL_MODE = "goose.travelMode.v1"

    data class TravelModeState(
        val activatedAtEpochMs: Long,
        val expiresAtEpochMs: Long?,
        val originZoneId: String,
    ) {
        fun isActive(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
            expiresAtEpochMs == null || nowEpochMs < expiresAtEpochMs

        fun toJson(): String {
            val obj = org.json.JSONObject()
                .put("activatedAtEpochMs", activatedAtEpochMs)
                .put("originZoneId", originZoneId)
            if (expiresAtEpochMs != null) {
                obj.put("expiresAtEpochMs", expiresAtEpochMs)
            } else {
                obj.put("expiresAtEpochMs", org.json.JSONObject.NULL)
            }
            return obj.toString()
        }

        companion object {
            fun fromJson(raw: String?): TravelModeState? {
                if (raw.isNullOrBlank()) return null
                val obj = try {
                    org.json.JSONObject(raw)
                } catch (_: Exception) {
                    return null
                }
                if (!obj.has("activatedAtEpochMs") || obj.isNull("activatedAtEpochMs")) return null
                val activated = obj.optLong("activatedAtEpochMs", -1L)
                if (activated <= 0L) return null
                val expires = if (obj.has("expiresAtEpochMs") && !obj.isNull("expiresAtEpochMs")) {
                    obj.optLong("expiresAtEpochMs", -1L).takeIf { it > 0L }
                } else {
                    null
                }
                val originZoneId = obj.optString("originZoneId", "").trim()
                if (originZoneId.isEmpty()) return null
                return TravelModeState(
                    activatedAtEpochMs = activated,
                    expiresAtEpochMs = expires,
                    originZoneId = originZoneId,
                )
            }
        }
    }

    /** Read persisted Travel Mode state, or `null` when OFF / unset. */
    fun travelMode(context: Context): TravelModeState? =
        TravelModeState.fromJson(of(context).getString(KEY_TRAVEL_MODE, null))

    /** Persist Travel Mode state, or clear it when [state] is `null`. */
    fun setTravelMode(context: Context, state: TravelModeState?) {
        of(context).edit().apply {
            if (state == null) remove(KEY_TRAVEL_MODE) else putString(KEY_TRAVEL_MODE, state.toJson())
        }.apply()
    }

    /** True when Travel Mode is persisted and has not expired at [nowEpochMs]. */
    fun isTravelModeActive(context: Context, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        travelMode(context)?.isActive(nowEpochMs) == true

    /**
     * Durable monotonic scoring-debt generations scoped per `(deviceId, storeGeneration)` (`R1-02` / `2A` / `2B`).
     *
     * Every incoming history chunk persists dirty intent synchronously (`commit()`, fail-closed)
     * BEFORE either durable sink (native core commit or Kotlin repository insert) and BEFORE ACK 23.
     * Scored watermarks advance ONLY for the originating `(deviceId, storeGeneration)` snapshot and
     * ONLY after `CoreAnalysis` commits cleanly, so switching to Device B can never settle Device A's
     * debt and a chunk arriving mid-pass keeps `dirty > scored` (`BACKLOG`).
     */
    const val KEY_LAST_DIRTY_SENSOR_GENERATION = "noop.score.lastDirtySensorGeneration"
    const val KEY_LAST_SCORED_SENSOR_GENERATION = "noop.score.lastScoredSensorGeneration"
    const val KEY_SCORING_PENDING_REASON = "noop.score.pendingReason"
    const val KEY_SCORING_STORE_GENERATION = "noop.score.storeGeneration"
    private const val KEY_SCORING_IN_FLIGHT_PREFIX = "noop.score.inFlightGen."
    private const val KEY_SCORING_DIRTY_PREFIX = "noop.score.dirtyGen."
    private const val KEY_SCORING_SCORED_PREFIX = "noop.score.scoredGen."
    private const val KEY_SCORING_REASON_PREFIX = "noop.score.pendingReason."
    private const val KEY_SCORING_DIRTY_DEVICES = "noop.score.dirtyDevices"
    const val DEFAULT_SCORING_DEVICE_ID = "my-whoop"

    private val scoringDebtLock = Any()
    /**
     * Process-local safeguard (`2B`): if a `SharedPreferences` implementation mutates its in-memory
     * cache before returning `false` from `commit()`, we still remember `(storeGen, deviceId)` as
     * unsettled so in-process reads never falsely report `CURRENT`.
     */
    private val failedScoredCommitFallback = mutableSetOf<Pair<Long, String>>()

    private fun normalizedScoringDeviceId(deviceId: String?): String =
        deviceId?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SCORING_DEVICE_ID

    private fun inFlightKeyFor(deviceId: String, storeGen: Long): String =
        "$KEY_SCORING_IN_FLIGHT_PREFIX$storeGen.${normalizedScoringDeviceId(deviceId)}"

    private fun dirtyKeyFor(deviceId: String, storeGen: Long): String =
        "$KEY_SCORING_DIRTY_PREFIX$storeGen.${normalizedScoringDeviceId(deviceId)}"

    private fun scoredKeyFor(deviceId: String, storeGen: Long): String =
        "$KEY_SCORING_SCORED_PREFIX$storeGen.${normalizedScoringDeviceId(deviceId)}"

    private fun reasonKeyFor(deviceId: String, storeGen: Long): String =
        "$KEY_SCORING_REASON_PREFIX$storeGen.${normalizedScoringDeviceId(deviceId)}"

    fun scoringStoreGeneration(context: Context): Long = synchronized(scoringDebtLock) {
        of(context).getLong(KEY_SCORING_STORE_GENERATION, 0L)
    }

    /**
     * Synchronously (`commit()`, fail-closed) bumps the store generation (e.g. on restore/swap) so
     * any scoring pass started against an earlier store image cannot settle the new store's debt.
     */
    fun bumpScoringStoreGenerationSync(context: Context): Long = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val next = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L) + 1L
        val committed = prefs.edit()
            .putLong(KEY_SCORING_STORE_GENERATION, next)
            .remove(KEY_SCORING_DIRTY_DEVICES)
            .commit()
        if (!committed) throw java.io.IOException("Failed to commit scoring store generation bump")
        failedScoredCommitFallback.removeAll { it.first < next }
        next
    }

    fun lastInFlightSensorGeneration(context: Context, deviceId: String = DEFAULT_SCORING_DEVICE_ID): Long =
        synchronized(scoringDebtLock) {
            val prefs = of(context)
            val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
            prefs.getLong(inFlightKeyFor(deviceId, storeGen), 0L)
        }

    fun lastDirtySensorGeneration(context: Context, deviceId: String = DEFAULT_SCORING_DEVICE_ID): Long =
        synchronized(scoringDebtLock) {
            val prefs = of(context)
            val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
            prefs.getLong(dirtyKeyFor(deviceId, storeGen), 0L)
        }

    fun lastScoredSensorGeneration(context: Context, deviceId: String = DEFAULT_SCORING_DEVICE_ID): Long =
        synchronized(scoringDebtLock) {
            val prefs = of(context)
            val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
            prefs.getLong(scoredKeyFor(deviceId, storeGen), 0L)
        }

    fun hasPendingScoringDebt(context: Context, deviceId: String = DEFAULT_SCORING_DEVICE_ID): Boolean =
        synchronized(scoringDebtLock) {
            val prefs = of(context)
            val dev = normalizedScoringDeviceId(deviceId)
            val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
            val committedDirty = prefs.getLong(dirtyKeyFor(dev, storeGen), 0L)
            val inFlight = prefs.getLong(inFlightKeyFor(dev, storeGen), 0L)
            val scored = prefs.getLong(scoredKeyFor(dev, storeGen), 0L)
            maxOf(committedDirty, inFlight) > scored || (storeGen to dev) in failedScoredCommitFallback
        }

    fun hasAnyPendingScoringDebt(context: Context): Boolean = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        if (failedScoredCommitFallback.any { it.first == storeGen }) return@synchronized true
        val devices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty()
        devices.any { dev ->
            val committedDirty = prefs.getLong(dirtyKeyFor(dev, storeGen), 0L)
            val inFlight = prefs.getLong(inFlightKeyFor(dev, storeGen), 0L)
            val scored = prefs.getLong(scoredKeyFor(dev, storeGen), 0L)
            maxOf(committedDirty, inFlight) > scored
        }
    }

    fun scoringPendingReason(context: Context, deviceId: String = DEFAULT_SCORING_DEVICE_ID): String? =
        synchronized(scoringDebtLock) {
            val prefs = of(context)
            val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
            prefs.getString(reasonKeyFor(deviceId, storeGen), null)?.takeIf { it.isNotBlank() }
        }

    /**
     * Synchronously (`commit()`, fail-closed) records a durable **in-flight** scoring intent BEFORE
     * durable history sinks commit or ACK (`2A`), WITHOUT advancing the committed scoreable dirty
     * generation yet. A concurrent scoring pass running over pre-sink rows can therefore NEVER retire
     * this uncommitted intent; on process crash before [markSensorIntentCommittedSync], restart
     * reconciles the unresolved intent into pending scoreable debt.
     */
    fun markSensorIntentInFlightSync(
        context: Context,
        reason: String = "pre_commit_intent",
        deviceId: String = DEFAULT_SCORING_DEVICE_ID,
    ): Long = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val dev = normalizedScoringDeviceId(deviceId)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        val iKey = inFlightKeyFor(dev, storeGen)
        val dKey = dirtyKeyFor(dev, storeGen)
        val sKey = scoredKeyFor(dev, storeGen)
        val rKey = reasonKeyFor(dev, storeGen)
        val currentInFlight = prefs.getLong(iKey, 0L)
        val currentDirty = prefs.getLong(dKey, 0L)
        val currentScored = prefs.getLong(sKey, 0L)
        val next = maxOf(currentInFlight, currentDirty, currentScored) + 1L
        val dirtyDevices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        dirtyDevices.add(dev)
        val committed = prefs.edit()
            .putLong(iKey, next)
            .putString(rKey, reason)
            .putStringSet(KEY_SCORING_DIRTY_DEVICES, dirtyDevices)
            .commit()
        if (!committed) throw java.io.IOException("Failed to durably commit in-flight scoring intent for $dev")
        next
    }

    /**
     * Synchronously (`commit()`, fail-closed) promotes an in-flight intent into the committed,
     * scoreable dirty generation AFTER the durable history sink finishes (`2A`).
     */
    fun markSensorIntentCommittedSync(
        context: Context,
        deviceId: String = DEFAULT_SCORING_DEVICE_ID,
        reason: String = "chunk_committed",
        intentGeneration: Long? = null,
    ): Long = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val dev = normalizedScoringDeviceId(deviceId)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        val iKey = inFlightKeyFor(dev, storeGen)
        val dKey = dirtyKeyFor(dev, storeGen)
        val rKey = reasonKeyFor(dev, storeGen)
        val currentInFlight = prefs.getLong(iKey, 0L)
        val currentDirty = prefs.getLong(dKey, 0L)
        val target = maxOf(currentDirty, intentGeneration ?: currentInFlight)
        val nextInFlight = maxOf(currentInFlight, target)
        val dirtyDevices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        dirtyDevices.add(dev)
        val committed = prefs.edit()
            .putLong(iKey, nextInFlight)
            .putLong(dKey, target)
            .putString(rKey, reason)
            .putStringSet(KEY_SCORING_DIRTY_DEVICES, dirtyDevices)
            .commit()
        if (!committed) throw java.io.IOException("Failed to durably promote committed dirty generation for $dev")
        target
    }

    /**
     * Called on cold process start (`2A`): promotes any unresolved `inFlightIntentGeneration > committedDirtyGeneration`
     * left behind by a kill mid-sink into scoreable dirty debt so foreground recovery scores the committed rows.
     */
    fun reconcileInFlightScoringIntentsSync(context: Context): Int = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        val devices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        devices.add(DEFAULT_SCORING_DEVICE_ID)
        var promotedCount = 0
        val editor = prefs.edit()
        val updatedDevices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        for (dev in devices) {
            val inFlight = prefs.getLong(inFlightKeyFor(dev, storeGen), 0L)
            val dirty = prefs.getLong(dirtyKeyFor(dev, storeGen), 0L)
            if (inFlight > dirty) {
                editor.putLong(dirtyKeyFor(dev, storeGen), inFlight)
                editor.putString(reasonKeyFor(dev, storeGen), "reconciled_in_flight_restart")
                updatedDevices.add(dev)
                promotedCount++
            }
        }
        if (promotedCount > 0) {
            editor.putStringSet(KEY_SCORING_DIRTY_DEVICES, updatedDevices)
            val committed = editor.commit()
            if (!committed) throw java.io.IOException("Failed to durably reconcile in-flight scoring intents")
        }
        promotedCount
    }

    /**
     * Synchronously (`commit()`, fail-closed) bumps the per-device monotonic committed dirty generation.
     * Throws [java.io.IOException] if `commit()` returns `false`.
     */
    fun markSensorGenerationDirtySync(
        context: Context,
        reason: String = "chunk_committed",
        deviceId: String = DEFAULT_SCORING_DEVICE_ID,
    ): Long = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val dev = normalizedScoringDeviceId(deviceId)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        val iKey = inFlightKeyFor(dev, storeGen)
        val dKey = dirtyKeyFor(dev, storeGen)
        val sKey = scoredKeyFor(dev, storeGen)
        val rKey = reasonKeyFor(dev, storeGen)
        val currentInFlight = prefs.getLong(iKey, 0L)
        val currentDirty = prefs.getLong(dKey, 0L)
        val currentScored = prefs.getLong(sKey, 0L)
        val next = maxOf(currentInFlight, currentDirty, currentScored) + 1L
        val dirtyDevices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        dirtyDevices.add(dev)
        val committed = prefs.edit()
            .putLong(iKey, next)
            .putLong(dKey, next)
            .putString(rKey, reason)
            .putStringSet(KEY_SCORING_DIRTY_DEVICES, dirtyDevices)
            .commit()
        if (!committed) throw java.io.IOException("Failed to durably commit dirty scoring generation for $dev")
        next
    }

    /**
     * Synchronously (`commit()`, fail-closed) advances the scored generation for `(deviceId, expectedStoreGen)`
     * up to [scoredUpToGeneration] ONLY after `CoreAnalysis` commits cleanly.
     *
     * Never settles a different device's debt, never settles across a [storeGeneration] mismatch, never
     * retires an uncommitted in-flight intent (`inFlight > committedDirty`), and preserves pending debt
     * if another chunk bumped dirty generation past [scoredUpToGeneration].
     * Returns `true` ONLY when all pending debt (committed AND in-flight) for [deviceId] is cleared and
     * durably committed.
     */
    fun markSensorGenerationScoredSync(
        context: Context,
        scoredUpToGeneration: Long,
        deviceId: String = DEFAULT_SCORING_DEVICE_ID,
        expectedStoreGeneration: Long? = null,
    ): Boolean = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val dev = normalizedScoringDeviceId(deviceId)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        if (expectedStoreGeneration != null && storeGen != expectedStoreGeneration) {
            return@synchronized false
        }
        val iKey = inFlightKeyFor(dev, storeGen)
        val dKey = dirtyKeyFor(dev, storeGen)
        val sKey = scoredKeyFor(dev, storeGen)
        val rKey = reasonKeyFor(dev, storeGen)
        val currentInFlight = prefs.getLong(iKey, 0L)
        val currentDirty = prefs.getLong(dKey, 0L)
        val currentScored = prefs.getLong(sKey, 0L)
        val clampedTarget = minOf(scoredUpToGeneration, currentDirty)
        val nextScored = maxOf(currentScored, clampedTarget)
        val cleared = nextScored >= currentDirty && nextScored >= currentInFlight
        val dirtyDevices = prefs.getStringSet(KEY_SCORING_DIRTY_DEVICES, emptySet()).orEmpty().toMutableSet()
        if (cleared) dirtyDevices.remove(dev)
        val committed = prefs.edit().apply {
            putLong(sKey, nextScored)
            putStringSet(KEY_SCORING_DIRTY_DEVICES, dirtyDevices)
            if (cleared) remove(rKey)
        }.commit()
        if (!committed) {
            failedScoredCommitFallback.add(storeGen to dev)
            throw java.io.IOException("Failed to durably commit scored generation for $dev")
        }
        if (cleared) {
            failedScoredCommitFallback.remove(storeGen to dev)
        }
        cleared
    }

    /** Test-only helper to reset the process-local failed-commit fallback between simulated process restarts. */
    internal fun resetFailedScoredCommitFallbackForTest() = synchronized(scoringDebtLock) {
        failedScoredCommitFallback.clear()
    }

    /**
     * Synchronously (`commit()`, fail-closed) records why [deviceId]'s pending scoring pass was deferred
     * (e.g. background policy refusal) without ever advancing its scored generation.
     */
    fun markScoringDeferredSync(
        context: Context,
        reason: String = "deferred_background",
        deviceId: String = DEFAULT_SCORING_DEVICE_ID,
    ) = synchronized(scoringDebtLock) {
        val prefs = of(context)
        val dev = normalizedScoringDeviceId(deviceId)
        val storeGen = prefs.getLong(KEY_SCORING_STORE_GENERATION, 0L)
        val committed = prefs.edit()
            .putString(reasonKeyFor(dev, storeGen), reason)
            .commit()
        if (!committed) throw java.io.IOException("Failed to durably commit deferred scoring reason for $dev")
    }
}
