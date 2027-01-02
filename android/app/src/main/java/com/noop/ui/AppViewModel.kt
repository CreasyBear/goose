package com.noop.ui

import com.noop.data.GooseRepoHandle
import com.noop.data.GooseScreenSnapshotCache

import com.noop.domain.GooseDayProvenance
import com.noop.domain.WhoopBridgeImportState

import android.app.Activity
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.noop.NoopApplication
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.ble.control.StrapOperationalTruth
import com.noop.analytics.ChargeBaselines
import com.noop.analytics.CircadianEngine
import com.noop.analytics.V5HealthSignals
import com.noop.analytics.RouteMath
import com.noop.analytics.Sport
import com.noop.analytics.UserProfile
import com.noop.analytics.WorkoutSport
import com.noop.location.GpsSession
import kotlinx.coroutines.Job
import com.noop.ble.HrBroadcaster
import com.noop.ble.LiveState
import com.noop.ble.WhoopConnectionService
import com.noop.ble.WhoopModel
import com.noop.ble.companion.CompanionStatus
import com.noop.data.DailyMetric
import com.noop.data.CycleTrackingStore
import com.noop.data.HrSample
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.ble.WhoopBleClient
import com.noop.core.LiveHeartReadings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore

/**
 * The single app-wide view model. Holds the BLE client and the Room-backed
 * repository, re-publishes the BLE [LiveState], maintains a spike-filtered/smoothed
 * BPM for the big read-outs, and runs the on-device illness watch over cached
 * daily metrics. Mirrors the macOS AppModel responsibilities (LiveState bridge,
 * `bpm` smoothing, health-alert string) without any networking.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    internal val appContext = app.applicationContext
    internal val gooseArchive = com.noop.ui.device.GooseArchiveOperation()
    /** The process owns the store + BLE client (see [NoopApplication]) so the connection can outlive
     *  this Activity-scoped ViewModel and keep streaming under [WhoopConnectionService]. */
    internal val noopApp = app as NoopApplication
    // Offline store — process-wide, shared with the background service.
    private val repository: WhoopRepository = noopApp.repository
    // BLE client — process-owned; emits LiveState and persists decoded live + historical streams
    // into [repository] (same process-wide DB).
    val ble = noopApp.ble
    val repo: WhoopRepository get() = repository
    /** The registry's active strap id (the same id the read path resolves to). The getter stays source
     * compatible for existing call sites; reactive screens collect [activeStrapIdFlow]. */
    val activeStrapId: String get() = noopApp.sourceCoordinator.activeDeviceId.value ?: noopApp.activeDeviceId
    val activeStrapIdFlow: StateFlow<String?> get() = noopApp.sourceCoordinator.activeDeviceId
    /** Authoritative active device id stream that follows startup warm resolution, setActiveDevice,
     *  serial adoption, and merge retargeting without capturing a stale startup value (W6.2 P1 #2). */
    val authoritativeDeviceIdFlow: StateFlow<String> =
        combine(noopApp.sourceCoordinator.activeDeviceId, noopApp.activeDeviceIdFlow) { coordId, appId ->
            coordId?.takeIf { it.isNotEmpty() } ?: appId
        }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, activeStrapId)
    /** True once startup device identity has resolved authoritatively off Main (W6.2 P2 #8). */
    val startupIdentityReady: StateFlow<Boolean> get() = noopApp.startupIdentityReady

    // so the screen reloads the list after each op via [pairedDevices].

    /** The process-wide device registry — the single source of paired devices + the active one. */
    val deviceRegistry: com.noop.data.DeviceRegistry get() = noopApp.deviceRegistry
    /** All paired devices (oldest first), read fresh. The screen re-reads after every mutation. */
    suspend fun pairedDevices(): List<com.noop.data.PairedDeviceRow> = noopApp.deviceRegistry.all()
    /** Add (or update) a paired device. */
    suspend fun addPairedDevice(row: com.noop.data.PairedDeviceRow) =
        noopApp.startupIdentity.withPinMutation { noopApp.deviceRegistry.add(row) }
    suspend fun setActiveDevice(id: String): Boolean = setActiveDeviceImpl(id)
    fun registerDeviceInBackground(device: com.noop.data.PairedDeviceRow, makeActive: Boolean) =
        registerDeviceInBackgroundImpl(device, makeActive)
    fun registerWhoopInBackground(device: com.noop.data.PairedDeviceRow, replaces: Boolean,
                                  makeActive: Boolean) = registerWhoopInBackgroundImpl(device, replaces, makeActive)

    internal val _strapLogSharing = MutableStateFlow(false)
    /** True while the strap log is being written for the share sheet. */
    val strapLogSharing: StateFlow<Boolean> = _strapLogSharing.asStateFlow()
    fun shareStrapLog(context: android.content.Context) = shareStrapLogImpl(context)

    /** The active band's display name (nickname, else collapsed brand+model), surfaced on the Live screen
     *  (MW-6). Null until the first registry read resolves; falls back to "WHOOP" in the UI when null. */
    internal val _activeDeviceName = MutableStateFlow<String?>(null)
    val activeDeviceName: StateFlow<String?> = _activeDeviceName.asStateFlow()
    /** Whether the ACTIVE registry device is a WHOOP (#2075). Published beside the name and refreshed in
     *  the SAME registry read, so the console can never name one device while reading another's state.
     *
     *  For the SCREENS, which need something to recompose on. The widget producers deliberately read
     *  `WhoopBleClient.activeDeviceIsWhoop` instead: two of them write that one snapshot field, and a
     *  flow that lags the coordinator's flag would make the widget flicker between the two devices'
     *  charges. Both derive from `SourceIdentity.isWhoop` on the active row. */
    internal val _activeIsWhoop = MutableStateFlow(true)
    val activeIsWhoop: StateFlow<Boolean> = _activeIsWhoop.asStateFlow()
    internal val _activeWhoopPeripheralId = MutableStateFlow<String?>(null)

    /** Whether the device list holds a strap this phone was paired with ([isPairedStrap]); null until it was read. */
    internal val _hasPairedStrap = MutableStateFlow<Boolean?>(null)
    internal val activeWhoopPeripheralId: StateFlow<String?> = _activeWhoopPeripheralId.asStateFlow()

    val streaks: StateFlow<com.noop.analytics.StreakCalculator.Streaks> = observeStreaks()
    fun refreshActiveDeviceName() = refreshActiveDeviceNameImpl()
    suspend fun archivePairedDevice(id: String) = archivePairedDeviceImpl(id)
    /** Rename a device (blank clears the nickname → falls back to brand+model). */
    suspend fun renamePairedDevice(id: String, nickname: String?) =
        noopApp.deviceRegistry.rename(id, nickname)
    internal suspend fun deletePairedDeviceData(
        id: String, generation: Long, offered: com.noop.data.PairedDeviceRow? = null,
    ) = eraseDevice(id, generation, offered, removePairing = false)
    internal suspend fun forgetPairedDevice(device: com.noop.data.PairedDeviceRow, generation: Long) =
        eraseDevice(device.id, generation, device, removePairing = true)
    fun makeStrapScanner(): com.noop.ble.StandardHrSource = makeStrapScannerImpl()
    fun makeFtmsScanner(): com.noop.ble.FtmsSource = makeFtmsScannerImpl()
    fun makeHuamiScanner(): com.noop.ble.HuamiHrSource = makeHuamiScannerImpl()
    // MARK: - Add-a-device wizard (multi-WHOOP, MW-4) — thin pass-throughs to the BLE client.

    /** WHOOP straps surfaced by the wizard's present-scan ([presentWhoopScan]), WITHOUT auto-connecting.
     *  The wizard observes this directly so its pick list updates as straps appear. */
    val discoveredWhoops: StateFlow<List<com.noop.ble.WhoopBleClient.DiscoveredWhoop>> = ble.discoveredWhoops

    /** #656: a journal day-offset (daysBack; -1 = Tomorrow) the Today journal widget asks the journal
     *  (Insights) to open at, so tapping a SPECIFIC day's bar lands on THAT day instead of always today.
     *  InsightsScreen consumes it on open and clears it via [requestJournalDay]`(null)`. */
    private val _pendingJournalDayOffset = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    val pendingJournalDayOffset: StateFlow<Long?> = _pendingJournalDayOffset
    fun requestJournalDay(offset: Long?) { _pendingJournalDayOffset.value = offset }
    fun presentWhoopScan(model: WhoopModel) = presentWhoopScanImpl(model)
    /** End the WHOOP present-scan (idempotent). Call on leaving the wizard's pick step / on dismiss. */
    fun stopWhoopScan() = ble.stopWhoopScan()
    suspend fun registerDevice(device: com.noop.data.PairedDeviceRow, makeActive: Boolean) =
        registerDeviceImpl(device, makeActive)
    internal suspend fun takeOverWhoopEntry(peripheralId: String, model: String, nickname: String?,
                                            makeActive: Boolean): WhoopTakeOver =
        takeOverWhoopEntryImpl(peripheralId, model, nickname, makeActive)

    internal val _pairingNotice = MutableStateFlow<String?>(null)
    /** What went wrong with the last pairing, for the devices page: the panel it was asked in is closed by then. */
    val pairingNotice: StateFlow<String?> = _pairingNotice.asStateFlow()

    internal val _devicesChanged = MutableStateFlow(0)
    /** Goes up each time the stored list of devices has changed, so that a page that is open reads it again. */
    val devicesChanged: StateFlow<Int> = _devicesChanged.asStateFlow()
    /**
     * More than one WHOOP answered a scan this install names no strap for, so nothing connected and the
     * wearer picks (`StrapClaim`). Null whenever there is nothing to ask, which is every ordinary scan.
     */
    val strapChoice: StateFlow<com.noop.ble.WhoopBleClient.StrapQuestion?> = ble.strapChoice
    fun pickStrap(model: WhoopModel, strap: com.noop.ble.WhoopBleClient.DiscoveredWhoop) = pickStrapImpl(model, strap)
    /** Put the question away without naming a strap. Nothing connects until one is named: falling back
     *  to the loudest strap is the behaviour the question exists to end. */
    fun dismissStrapChoice() { ble.clearStrapChoice() }
    /** The strap's clock is more than an hour off. Nothing sets it until [answerClockQuestion] says so. */
    val clockQuestion: StateFlow<com.noop.ble.WhoopBleClient.ClockQuestion?> = ble.clockQuestion
    fun answerClockQuestion(set: Boolean) = ble.answerClockQuestion(set)
    suspend fun whoopMergeOffer(): com.noop.core.CoreDeviceData.MergeOffer? = whoopMergeOfferImpl()
    /** One WHOOP entry: how far a running merge has got. Lives on the application, so leaving the Devices
     *  screen does not stop it. */
    val whoopMerge: StateFlow<WhoopMergeRunner.State> get() = noopApp.whoopMerge.state
    /** The name of the safety copy the next merge writes, so a picked destination carries the same one. */
    fun whoopMergeBackupName(): String = noopApp.whoopMerge.backupName()
    /** Start the merge. [backup] writes the full `.noopbak` first; nothing moves if it fails. */
    fun startWhoopMerge(backup: WhoopMergeRunner.Backup) = noopApp.whoopMerge.start(backup)

    // Body profile (age/sex/weight/height + HR-max override) — the same SharedPreferences
    // store the Settings screen edits. Feeds the on-device scorer's HRmax/zones/calories.
    internal val profileStore = ProfileStore.from(app.applicationContext)
    /** The active strap source id (raw streams + imported history live under this). Dynamically follows
     *  authoritative identity across startup warm verification, `setActiveDevice`, and serial adoption
     *  so consumers can never stay pinned to a stale startup value (W6.2 P1 #2). */
    val deviceId: String get() = activeStrapId

    internal var lastCircadianBins: Pair<List<CircadianEngine.ActivityBin>, Int> =
        emptyList<CircadianEngine.ActivityBin>() to 0
    /** Live connection + biometric snapshot, surfaced straight from the BLE client. */
    internal val strapOperationalTruth get() = ble.strapOperationalTruth
    internal fun performOperationalAction(action: StrapOperationalTruth.Action) = performOperationalActionImpl(action)

    val live: StateFlow<LiveState> = ble.state
    /** Low-frequency projection for top-bar and Today status chrome that ignores 1 Hz HR/RR updates. */
    val strapStatusChrome: StateFlow<StrapStatusChrome> = combine(live, ble.strapOperationalTruth, _hasPairedStrap) { state, truth, _ -> strapChromeOf(state, truth) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, strapChromeOf(live.value, ble.strapOperationalTruth.value))
    private fun strapChromeOf(state: LiveState, truth: StrapOperationalTruth.Status) =
        StrapStatusChrome.from(state, paired = _hasPairedStrap.value ?: (NoopPrefs.lastDevice(appContext) != null), truth = truth)
    /** Low-frequency projection for history consumers that need to refresh after an offload without
     *  collecting the full live state (which republishes every heart-rate packet). */
    val lastHistorySyncAt: StateFlow<Long?> = live
        .map { it.lastSyncAt }
        .stateIn(viewModelScope, SharingStarted.Eagerly, live.value.lastSyncAt)
    internal val _selectedModel = createSelectedModel()
    val selectedModel: StateFlow<WhoopModel> = _selectedModel.asStateFlow()
    fun setSelectedModel(model: WhoopModel) = setSelectedModelImpl(model)

    internal val hrWindow = ArrayDeque<Int>()
    internal val hrWindowSize = 5
    internal val workoutHearts = WorkoutHeartInbox()
    /** The readings and beats of the last two minutes, each with its time. */
    internal val heartReadings = LiveHeartReadings()
    /**
     * The live heart rate, smoothed, asked anew every second while a page shows it, so a strap that falls silent leaves no
     * number behind. Null when nothing is live.
     */
    val liveBpm: StateFlow<Int?> = everySecond { liveBpmNow() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)
    /** The same with the chart of the last two minutes and the HRV. */
    val liveHeart: StateFlow<com.noop.core.LiveHeart> = everySecond { heartReadings.read() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), com.noop.core.LiveHeart())
    /** The live heart rate at this moment, for what no page draws. Blocking: off the main thread only. */
    internal fun liveBpmNow(): Int? = com.noop.core.CoreLive.bpm(heartReadings.last())
    private fun <T> everySecond(read: () -> T) = flow {
        while (true) { emit(read()); kotlinx.coroutines.delay(1_000L) }
    }.flowOn(kotlinx.coroutines.Dispatchers.IO)

    // MARK: - Illness watch banner

    internal val _healthAlert = MutableStateFlow<String?>(null)
    /** Non-null when the illness watch flags an early-warning pattern. Drives the banner. */
    val healthAlert: StateFlow<String?> = _healthAlert.asStateFlow()
    internal val _illnessWatchEnabled = MutableStateFlow(NoopPrefs.illnessWatch(appContext))
    /** Whether the illness early-warning runs (banner + notification). */
    val illnessWatchEnabled: StateFlow<Boolean> = _illnessWatchEnabled.asStateFlow()
    // Cycle awareness (v5 skin-temp suite) — OPT-IN, default OFF (manual-first). Declared BEFORE init for
    // the same reason as _illnessWatchEnabled: the recentDays collector reads it on its synchronous first
    // (cached) emission. Gates whether CyclePhaseEngine actually classifies in the v5 analytics pass.
    internal val _cycleAwarenessHidden = MutableStateFlow(NoopPrefs.cycleAwarenessHidden(appContext))
    /** #hide-cycle: the user's "not for me" opt-out (never age-based). Twin of iOS AppModel.cycleAwarenessHidden. */
    val cycleAwarenessHidden: StateFlow<Boolean> = _cycleAwarenessHidden.asStateFlow()
    internal val _cycleTrackingEnabled = MutableStateFlow(NoopPrefs.cycleTracking(appContext))
    /** Whether cycle-phase awareness is enabled (reads a coarse phase from nightly skin temperature). */
    val cycleTrackingEnabled: StateFlow<Boolean> = _cycleTrackingEnabled.asStateFlow()
    /** User-entered period-start days under the isolated local `noop-cycle` source, oldest first. */
    internal val _periodStarts = MutableStateFlow<List<String>>(emptyList())
    val periodStarts: StateFlow<List<String>> = _periodStarts.asStateFlow()
    // The v5 Health-hub skin-temp-suite engine snapshot (Cycle / Body clock / Illness heads-up), recomputed
    // from the cached merged days each analytics pass and published for HealthScreen's skin-temp section.
    // Declared BEFORE init for the same first-emission-ordering reason as the toggles above.
    internal val _v5Signals = MutableStateFlow<V5HealthSignals.Snapshot?>(null)
    /** Published engine RESULTS for the Health hub's skin-temp suite (null until the first pass runs). */
    val v5Signals: StateFlow<V5HealthSignals.Snapshot?> = _v5Signals.asStateFlow()
    // Battery alerts (low ≤15% + charge-complete 100%). Opt-OUT, default ON; the actual firing
    // happens in BatteryAlertNotifier off the live-state stream — this flag just gates it (#368).
    internal val _batteryAlertsEnabled = MutableStateFlow(NoopPrefs.batteryAlerts(appContext))
    /** Whether strap low/full battery notifications fire. */
    val batteryAlertsEnabled: StateFlow<Boolean> = _batteryAlertsEnabled.asStateFlow()

    internal val _smartAlarmEnabled = MutableStateFlow(NoopPrefs.smartAlarmEnabled(appContext))
    val smartAlarmEnabled: StateFlow<Boolean> = _smartAlarmEnabled.asStateFlow()
    internal val _smartAlarmMinutes = MutableStateFlow(NoopPrefs.smartAlarmMinutes(appContext))
    val smartAlarmMinutes: StateFlow<Int> = _smartAlarmMinutes.asStateFlow()
    // Enabled weekdays for the strap alarm (Calendar.DAY_OF_WEEK 1=Sun…7=Sat). Empty = every day.
    // Declared alongside the other _smartAlarm* fields (above init) for the same #84 reason. Mirrors
    // macOS BehaviorStore.smartAlarmWeekdays (#539).
    internal val _smartAlarmWeekdays = MutableStateFlow(NoopPrefs.smartAlarmWeekdays(appContext))
    val smartAlarmWeekdays: StateFlow<Set<Int>> = _smartAlarmWeekdays.asStateFlow()
    // Per-weekday wake-time OVERRIDES (#554 reimpl): DAY_OF_WEEK → minute-of-day; a day with no entry uses
    // the default time. Declared above init for the same #84 reason. Empty = no overrides (pre-#554).
    internal val _smartAlarmDayOverrides = MutableStateFlow(NoopPrefs.smartAlarmDayOverrides(appContext))
    val smartAlarmDayOverrides: StateFlow<Map<Int, Int>> = _smartAlarmDayOverrides.asStateFlow()

    internal val _zoneCoaching = MutableStateFlow(NoopPrefs.zoneCoaching(appContext))
    val zoneCoaching: StateFlow<Boolean> = _zoneCoaching.asStateFlow()
    internal val _zoneCoachRecovery = MutableStateFlow(NoopPrefs.zoneCoachRecovery(appContext))
    /** Whether to also buzz on recovering to Zone 1 (the macOS default; some users want only the top-zone buzz). */
    val zoneCoachRecovery: StateFlow<Boolean> = _zoneCoachRecovery.asStateFlow()
    /** Last HR zone the coach saw (1..5, 0 = below Zone 1); -1 until the first sample. Mirrors macOS lastCoachZone. */
    internal var lastZone = -1
    internal val _doubleTapAction = createDoubleTapAction()
    /** What a strap double-tap triggers. */
    val doubleTapAction: StateFlow<DoubleTapAction> = _doubleTapAction.asStateFlow()
    internal var lastDispatchedEvent: String? = ble.state.value.lastEvent
    /** Fork: set by the strength session while it is open and Settings › Training lets the strap log a set. */
    @Volatile var strapDoubleTapOverride: (() -> Unit)? = null
    /** Fork: writes a strength-session line to the strap log, as iOS's `strapLog`. */
    fun strapLog(line: String) = ble.externalLog(line)

    // PHONE smart alarm (#207) — distinct from the strap-firmware buzz alarm above. The state lives in
    // its own [SmartAlarmStore]; the GUARANTEED wake is an exact OS alarm via [SmartAlarmScheduler],
    // independent of Bluetooth, sleep detection, or this process being alive. The overnight watcher
    // (WhoopConnectionService) may only move it EARLIER within the window.
    internal val phoneAlarmStore = SmartAlarmStore.from(appContext)
    internal val _phoneAlarmEnabled = MutableStateFlow(phoneAlarmStore.enabled)
    /** Whether the phone smart alarm is armed (a guaranteed OS alarm is scheduled). */
    val phoneAlarmEnabled: StateFlow<Boolean> = _phoneAlarmEnabled.asStateFlow()
    /** #1858: per-weekday wake-time overrides for the PHONE alarm — the strap alarm's #554 feature,
     *  which this screen has shown beside it since then. Empty = every enabled day uses the single time. */
    internal val _phoneAlarmDayOverrides = MutableStateFlow(phoneAlarmStore.targetOverrides)
    val phoneAlarmDayOverrides: StateFlow<Map<Int, Int>> = _phoneAlarmDayOverrides.asStateFlow()
    internal val _phoneAlarmTargetMinutes = MutableStateFlow(phoneAlarmStore.targetMinutes)
    /** Earliest acceptable wake time, minutes since midnight. */
    val phoneAlarmTargetMinutes: StateFlow<Int> = _phoneAlarmTargetMinutes.asStateFlow()
    internal val _phoneAlarmWindowMinutes = MutableStateFlow(phoneAlarmStore.windowMinutes)
    /** How long after the target the guaranteed hard deadline sits. */
    val phoneAlarmWindowMinutes: StateFlow<Int> = _phoneAlarmWindowMinutes.asStateFlow()
    internal val _phoneAlarmWeekdays = MutableStateFlow(phoneAlarmStore.weekdays)
    /** Days the phone alarm fires on (Calendar.DAY_OF_WEEK). EMPTY = every day — see
     *  [SmartAlarmStore.weekdays]; same encoding as the strap alarm's `smartAlarmWeekdays`. */
    val phoneAlarmWeekdays: StateFlow<Set<Int>> = _phoneAlarmWeekdays.asStateFlow()
    // "Buzz WHOOP 4" companion (#536): arm the strap's firmware alarm at the phone alarm's EARLIEST wake
    // time, so the strap buzzes first and the OS alarm fires at the hard deadline as backup. Declared here
    // with the phone-alarm flows (BEFORE init) so the init bond collector can read it. Default OFF.
    internal val _buzzWhoop4Enabled = MutableStateFlow(NoopPrefs.buzzWhoop4WithAlarm(appContext))
    /** Whether the strap should also buzz at the phone smart alarm's earliest wake time (#536). */
    val buzzWhoop4Enabled: StateFlow<Boolean> = _buzzWhoop4Enabled.asStateFlow()
    // Wind-down nudge (#207) — cross-platform, NON-safety-critical. A gentle evening notification
    // derived from the user's earliest wake time. Inexact daily alarm; no exact-alarm permission.
    internal val windDownStore = WindDownStore.from(appContext)
    internal val _windDownEnabled = MutableStateFlow(windDownStore.enabled)
    /** Whether the evening wind-down nudge is scheduled. */
    val windDownEnabled: StateFlow<Boolean> = _windDownEnabled.asStateFlow()

    // MARK: - Today's cached metrics

    internal val _today = MutableStateFlow<DailyMetric?>(null)
    val today: StateFlow<DailyMetric?> = _today.asStateFlow()

    /** Isolated zero-write ephemeral Sample sandbox gated through [NoopApplication.writerAdmission]. */
    val sampleSandbox: com.noop.ui.today.GooseSampleSandbox =
        com.noop.ui.today.GooseSampleSandbox(noopApp.writerAdmission)
    internal val samplePlannerTarget = com.noop.ui.sleep.SamplePlannerTarget()
    val isSampleMode: StateFlow<Boolean> = noopApp.writerAdmission.sessionMode
        .map { it == com.noop.ProcessWriterAdmission.SessionMode.EPHEMERAL_SAMPLE }
        .stateIn(viewModelScope, SharingStarted.Eagerly, noopApp.writerAdmission.isSampleMode)

    // Declared ABOVE observeRecentDays() and init {} so initial replay emissions never observe null.
    internal val _calibrationStatus = MutableStateFlow(com.noop.ui.today.GooseCalibrationStatus(validNights = 0, nightsSinceUpdate = 0))
    val calibrationStatus: StateFlow<com.noop.ui.today.GooseCalibrationStatus> = _calibrationStatus.asStateFlow()
    internal val _twinReadout = MutableStateFlow(com.noop.ui.twin.TwinStateReadout.day0Empty)
    val twinReadout: StateFlow<com.noop.ui.twin.TwinStateReadout> = _twinReadout.asStateFlow()
    internal val _mergedSources = MutableStateFlow(com.noop.ui.today.SourceMergeResult(emptyList(), emptyList()))
    val mergedSources: StateFlow<com.noop.ui.today.SourceMergeResult> = _mergedSources.asStateFlow()
    /**
     * #849: Today's heavy history-wide reload guard. The Today screen runs a couple of expensive
     * history-wide passes (the workouts/sources footer, which derives HR per imported workout from raw strap
     * samples, and the pinned Stress / Fitness-age / Vitality reads over the whole metric history). Those run
     * in screen-level `LaunchedEffect(days)` blocks, which re-fire on EVERY re-mount of the screen
     * (tab-away + return, or an Apple-Health import that recreates it) even when the underlying data is
     * unchanged (`remember`/`LaunchedEffect` reset on a fresh composition). That repeated full reload is the
     * lag users see returning to Today after an import. This holds the content signature of the `days` list
     * the footer was last loaded for; the screen skips the reload when the signature is unchanged. It lives
     * on the long-lived ViewModel (not in the screen's `remember`), so it SURVIVES the re-mount that resets
     * the screen's local state. `null` = never loaded this process. Pure load-bookkeeping; never drives UI.
     */
    var todayFooterLoadedSig: Int? = null
    /**
     * #849: the last computed Today footer state, cached so a re-mount can RESTORE it without recomputing.
     * The Android bottom-tab NavHost disposes + recreates the Today composable on a tab switch (its plain
     * `remember` state resets), so simply skipping the reload would blank the footer. Seeding the screen's
     * `footer` from this cache on first composition keeps it populated while the redundant heavy reload is
     * skipped. Updated in lockstep with [todayFooterLoadedSig]. `null` = nothing cached yet this process.
     */
    var todayFooterCache: TodayFooterState? = null
    /**
     * #849: the same re-mount guard for Today's pinned "Your cards" reads (Stress / Fitness age / Vitality),
     * which scan the whole metric history. Signature + last-computed values are cached on the ViewModel so a
     * re-mount restores them and skips the redundant reload, exactly like the footer above. `null` = not yet
     * loaded this process; the cached triple is restored into the screen's local state on first composition.
     */
    var todayCardsLoadedSig: Int? = null
    var todayStressCache: Double? = null
    var todayFitnessAgeCache: Double? = null
    var todayVitalityCache: Double? = null
    var todayVo2maxCache: Double? = null

    val recentDays: StateFlow<List<DailyMetric>> = observeRecentDays()
    suspend fun compareDailyRowsWithCore(): List<com.noop.core.CoreDailyRows.Deviation>? =
        compareDailyRowsWithCoreImpl()

    /** The rows and epochs the Charge baselines resolve from, so any shown day resolves its own (AI-35). */
    data class ChargeBaselineInputs(
        val imported: List<DailyMetric>,
        val own: List<DailyMetric>,
        val todayKey: String,
        val hrvEpoch: Double,
        val recoveryEpoch: Double,
    ) {
        /** The baselines [day]'s Charge was scored against: the nights before it. Swift twin: `Repository.chargeBaselines(forDay:)`. */
        fun resolve(day: String): ChargeBaselines.Resolved =
            ChargeBaselines.resolve(imported, own, day, hrvEpoch, recoveryEpoch)
    }
    val chargeBaselineInputs: StateFlow<ChargeBaselineInputs?> = observeChargeInputs()
    val restTraits: StateFlow<com.noop.analytics.RestTraitLookup> = observeRestTraits()
    val chargeBaselines: StateFlow<ChargeBaselines.Resolved?> = observeChargeBaselines()
    val spo2CandidateByDay: StateFlow<Map<String, Double>> = observeSpo2Candidates()
    val hrvOverCountByDay: StateFlow<Map<String, Double>> = observeHrvOverCounts()

    private val salvageProbeLifecycleCallbacks = createSalvageProbeCallbacks()

    // Declared ABOVE the first init block (JVM field-init order): viewModelScope uses
    // Dispatchers.Main.immediate, so StateFlow.collect in init {} (ble.state, recentDays,
    // noopApp.maintenance.completed) executes its first emission synchronously inside <init>.
    // Keeping _activeWorkout, _hcWriteback, and _hcWritebackStatus here
    // guarantees none of them can ever be null during construction / ActivityRelaunchItem.

    /** A manual workout in progress. [samples] accumulate from the smoothed live bpm; [liveStrain] is
     *  recomputed as the window grows so the active card shows strain building in real time. */
    data class ActiveWorkout(
        val startMs: Long,
        val sport: Sport,
        val gpsEnabled: Boolean,
        val samples: List<HrSample> = emptyList(),
        val track: List<RouteMath.LatLng> = emptyList(),
        val distanceM: Double = 0.0,
        val paceSecPerKm: Double? = null,
        /** Null while there is none: no readings yet, or no maximum or resting heart rate to score them with. */
        val liveStrain: Double? = null,
        val avgHr: Int = 0,
        val peakHr: Int = 0,
        /** The strap it is recorded under. */
        val deviceId: String? = null,
        /** Every pause so far, in order; the last one is open while the workout is held. */
        val pauses: List<WorkoutPause> = emptyList(),
        /** The zone (1 to 5) the wearer aims for, as iOS's target zone; null without one. */
        val targetZone: Int? = null,
        /** Paused by auto-pause rather than by the wearer, so moving again may resume it. */
        val autoPaused: Boolean = false,
        /** When Finish was tapped, while the save is running or after it failed. The session's end time stays this one. */
        val endedAtMs: Long? = null,
        /** The route's fixes with their times, held with a finished session until it is saved. */
        val routePoints: List<com.noop.location.RoutePoint> = emptyList(),
        /** The core asked whether to keep a workout of under a minute. The next End and save says yes. */
        val askedShort: Boolean = false,
        /** Stable across updates, unique even when a new workout starts at the same wall time. */
        internal val recordingId: Any = Any(),
    ) {
        val pausedAtMs: Long? get() = pauses.lastOrNull()?.takeIf { it.endMs == null }?.startMs
        /** The finished pauses; the open one is counted from [pausedAtMs] by whoever reads the clock. */
        val pausedDurationMs: Long get() = pauses.sumOf { (it.endMs ?: it.startMs) - it.startMs }
    }
    data class WorkoutPause(val startMs: Long, val endMs: Long? = null)
    internal val _activeWorkout = MutableStateFlow<ActiveWorkout?>(null)
    val activeWorkout: StateFlow<ActiveWorkout?> = _activeWorkout.asStateFlow()
    internal val _lastWorkout = MutableStateFlow<WorkoutRow?>(null)
    val lastWorkout: StateFlow<WorkoutRow?> = _lastWorkout.asStateFlow()
    // Only an acknowledged, unpaused Stop in this session authorizes strict recovery.
    internal val _trackedRecoveryStop = MutableStateFlow<WorkoutRow?>(null)
    internal val trackedRecoveryStop = _trackedRecoveryStop.asStateFlow()
    internal var recoveryRecordingDevice: String? = null
    /** One-shot: the Today "workout in progress" indicator card raises this (via [openActiveWorkout]) so the
     *  Live screen presents the in-exercise overlay for an ALREADY-RUNNING workout. The overlay normally only
     *  opens at workout start (StartWorkoutSheet), so this is the single path that re-opens it for a session
     *  already in flight, the Android analogue of iOS NavRouter.presentActiveWorkout. LiveScreen consumes it
     *  on appear via [consumeActiveWorkoutRequest]; a normal Live visit never raises it, so it is inert. */
    internal val _presentActiveWorkout = MutableStateFlow(false)
    val presentActiveWorkout: StateFlow<Boolean> = _presentActiveWorkout.asStateFlow()
    /** What the core already holds of the running workout: the readings handed over, and when that last worked. */
    internal val runningWorkoutLock = kotlinx.coroutines.sync.Mutex()
    internal var keptReadings = 0
    internal var keptAtMs = 0L
    internal val _unreadableWorkout = MutableStateFlow(false)
    /** The core holds a running workout that cannot be read. It has to be discarded before another can start. */
    val unreadableWorkout: StateFlow<Boolean> = _unreadableWorkout.asStateFlow()
    /** Mirrors the process-level [GpsSession] route into [_activeWorkout] for live display. The route
     *  itself is collected by [WhoopConnectionService], not here, so it survives the screen turning off
     *  (#215) — this observer just republishes it to the UI while the ViewModel is alive. */
    internal var gpsJob: Job? = null

    internal val _hcAutoSync = MutableStateFlow(NoopPrefs.hcAutoSync(appContext))
    val hcAutoSync: StateFlow<Boolean> = _hcAutoSync.asStateFlow()
    internal val _hcSyncHours = MutableStateFlow(NoopPrefs.hcSyncHours(appContext))
    val hcSyncHours: StateFlow<Int> = _hcSyncHours.asStateFlow()
    internal val _hcLastSync = MutableStateFlow(NoopPrefs.hcLastSync(appContext))
    val hcLastSync: StateFlow<Long> = _hcLastSync.asStateFlow()
    /** Process-scoped Health Connect sync status surviving ViewModel recreation. */
    val hcSyncState: StateFlow<HcSyncUiState> get() = HealthConnectSyncCoordinator.state
    internal val _hcWriteback = MutableStateFlow(NoopPrefs.hcWriteback(appContext))
    val hcWriteback: StateFlow<Boolean> = _hcWriteback.asStateFlow()
    // A changed profile goes to the core, and its HRmax is asked for again, off Main: UI readers only read the cached value.
    private val hrMaxPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in ProfileStore.BODY_KEYS) viewModelScope.launch(Dispatchers.IO) {
                // The new revision reloads the pages, and with them the HRmax.
                if (com.noop.core.CoreWearerBody.send(profileStore)) com.noop.core.CoreReaderState.noteDataChanged() else refreshHrMax()
            }
        }
    private fun refreshHrMax() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { profileStore.refreshHrMax() } }
    }
    // Declared ABOVE init {} per AppViewModelInitOrderTest so warm-process maintenance replay never sees null.
    internal val lastHcWritebackRevision = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    private val hcWritebackPrefsListener = createHcWritebackListener()
    // Last writeback outcome (#660). Read from prefs (the writer persists it — including on the
    // background BLE path, which never touches this VM), so Data Sources shows a failing share
    // instead of a healthy-looking toggle. [refreshHcWritebackStatus] re-reads after each attempt.
    internal val _hcWritebackStatus = MutableStateFlow(readHcWritebackStatus())
    val hcWritebackStatus: StateFlow<HcWritebackStatus> = _hcWritebackStatus.asStateFlow()

    /**
     * The data layer's handle on the repository. A screen passes `viewModel.repoHandle` to `GooseStoreGateway`; it
     * never holds a `WhoopRepository` itself, which is what the direct-DB ratchet enforces (Gate 1 P1-5).
     */
    internal val repoHandle: GooseRepoHandle = GooseRepoHandle { repo }

    /** The repository itself, for the importers `device/DataSourcesState` runs. A test keeps it out of `today`, `twin` and `capture` only. */
    internal fun dataRepo(): WhoopRepository = repo

    internal val gooseSnapshots = com.noop.data.GooseScreenSnapshotCache()
    /** The snapshot cache is this ViewModel's, so the memory trim reaches it here; the Application trims its own caches. */
    private val snapshotTrim = object : android.content.ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (NoopApplication.trimsReadCaches(level)) gooseSnapshots.clear()
        }
        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    // A block body: P07's lexer read the expression body to the end of `init`, hiding its Main collectors.
    private fun reconcileDosesOnWrites() {
        viewModelScope.launch {
            com.noop.biohack.BiohackMutationSignal.generation.drop(1).debounce(1_000L)
                .collect {
                    if (!noopApp.writerAdmission.isSampleMode) {
                        com.noop.widget.DoseDueLoop.requestReconcile(appContext)
                    }
                }
        }
    }

    init {
        noopApp.registerComponentCallbacks(snapshotTrim)
        // R5-04: a dose, schedule or supply write re-arms the due loop (widget, reminder, next wake); a burst of
        // writes is one reconcile.
        reconcileDosesOnWrites()

        // #1410: on the first launch after an update, append an APP_VERSION_CHANGED event so a single
        // export can answer "what ran when". Idempotent — the stored last-seen version only advances
        // once the transition is recorded, so a background-only launch is caught on the next UI open.
        viewModelScope.launch { recordAppVersionChange() }
        // #1121: re-arm the opt-in detailed-capture rolling log on launch, so a capture the user started
        // keeps going across the process being killed (this phone class is not battery-exempt and Android
        // kills the background BLE overnight — the very window a battery capture needs to span).
        if (NoopPrefs.detailedCapture(appContext)) ble.setDetailedCapture(true)
        // #78 hole-4: wire the app-foreground salvage probe (see salvageProbeLifecycleCallbacks above).
        noopApp.registerActivityLifecycleCallbacks(salvageProbeLifecycleCallbacks)
        NoopPrefs.of(appContext).registerOnSharedPreferenceChangeListener(hcWritebackPrefsListener)
        appContext.getSharedPreferences(ProfileStore.PREFS, android.content.Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(hrMaxPrefsListener)
        viewModelScope.launch { com.noop.core.CoreReaderState.dataRevision.collect { refreshHrMax() } }
        viewModelScope.launch { phoneAlarmStore.changes().collect { showStoredPhoneAlarm() } }
        // Resolve the active band's name for the Live screen header (MW-6). Falls back to "WHOOP" in the
        // UI until this first read lands.
        refreshActiveDeviceName()
        // #577 — surface the strap's smart-alarm wake as a local notification too (iOS AppModel.postSmartAlarm
        // twin), so a pocketed phone doesn't miss the wrist buzz. Self-gates on the wrist-alerts master.
        ble.onSmartAlarmFired = { com.noop.notif.SmartAlarmNotifier.onFired(appContext) }
        observeStrapLink()
        observeDailySummary()
        observeHealthConnectWriteback()

        // Apply the persisted "Continuous HRV capture" intent so the BLE client holds the dense realtime
        // stream armed once bonded (the reconciler arms it post-bond). Only effective with background
        // connection on — without it there's nothing keeping the link up to stream over, so a continuous
        // want would be meaningless. Pushed BEFORE autoReconnectOnLaunch so a launch reconnect arms it.
        ble.setKeepStreamForData(continuousHrvEffective())

        // #477: push the persisted Power-saving prefs so the battery-adaptive levers apply from launch.
        applyPowerSaving()

        // Reconnect to the strap we last bonded to, so the user doesn't have to tap Connect after an
        // app update / restart (#67). Self-gates on the keep-connected pref + a saved strap + permission.
        autoReconnectOnLaunch()
    }
    fun setPowerSaving(enabled: Boolean) = setPowerSavingImpl(enabled)
    fun setPowerSavingBatteryPct(pct: Int) = setPowerSavingBatteryPctImpl(pct)
    fun setLowRefresh(enabled: Boolean) = setLowRefreshImpl(enabled)
    fun setPauseHrvOnPowerSave(enabled: Boolean) = setPauseHrvOnPowerSaveImpl(enabled)
    fun setFastHistorySync(enabled: Boolean) = setFastHistorySyncImpl(enabled)
    fun setFastLinkPhy(enabled: Boolean) = setFastLinkPhyImpl(enabled)
    /** Snapshot the user's body profile from SharedPreferences as an analytics [UserProfile]. */

    /** Raise the one-shot so the Live screen opens the in-exercise overlay on its next appearance. AppRoot
     *  also navigates to the Live destination; together that is one tap from the Today indicator card. */
    fun openActiveWorkout() { _presentActiveWorkout.value = true }
    fun consumeActiveWorkoutRequest(): Boolean = consumeActiveWorkoutRequestImpl()
    fun startWorkout(sport: Sport = WorkoutSport.default, gpsEnabled: Boolean = false,
                     targetZone: Int? = WorkoutVoicePrefs.targetZone(appContext)) =
        startWorkoutImpl(sport, gpsEnabled, targetZone)

    /** The live workout's voice (iOS `WorkoutVoiceCoach`): announcements and range warnings, decided in the core. */
    internal val workoutVoice by lazy { WorkoutVoice(appContext) }
    internal var voiceJob: kotlinx.coroutines.Job? = null
    fun toggleWorkoutPause() = toggleWorkoutPauseImpl()

    internal val _endNotice = MutableStateFlow<String?>(null)
    /** One plain line when a session could not be started, saved or discarded; cleared when the next one starts. */
    val endNotice: StateFlow<String?> = _endNotice.asStateFlow()
    fun discardWorkout() = discardWorkoutImpl()

    /**
     * Finishes the running workout and saves it. It leaves [activeWorkout] once it is stored. If the store refuses it,
     * it stays there, [endNotice] says so, and calling this again saves it. False when there was nothing to save.
     */
    fun endWorkout(): Boolean = endWorkoutImpl()
    internal var savingWorkout = false

    /** A recording too long to end now: the core's reason with the question, and the time the picker opens on. */
    data class EndQuestion(val title: String, val minutes: Int)
    internal val _endQuestion = MutableStateFlow<EndQuestion?>(null)
    val endQuestion: StateFlow<EndQuestion?> = _endQuestion.asStateFlow()
    fun endWorkoutAt(minutes: Int): Boolean = endWorkoutAtImpl(minutes)
    fun dismissEndQuestion() { _endQuestion.value = null }

    internal val workoutReadLock = kotlinx.coroutines.sync.Mutex()
    internal val _workouts = MutableStateFlow<List<WorkoutRow>>(emptyList())
    /** All workouts for the Workouts screen (newest first), dismissed detected bouts removed. */
    val workouts: StateFlow<List<WorkoutRow>> = _workouts.asStateFlow()
    /** Brings [sessions] back, one after another; see [SleepUndo]. */
    suspend fun undoDeleteSleepSessions(sessions: List<com.noop.data.SleepSession>): SleepUndo =
        undoDeleteSleepSessionsImpl(sessions)
    suspend fun recomputeDeletedSleep(marker: com.noop.data.DismissedSleep): Boolean =
        recomputeDeletedSleepImpl(marker)
    /** Null once the nap is stored, else one sentence for why it is not. */
    suspend fun addManualNap(startTs: Long, endTs: Long): String? = addManualNapImpl(startTs, endTs)

    // --- On-device short-nap detection (PR #569 reimpl under NoopApp). Candidates are detected on the
    // offload hook (WhoopBleClient.maybeDetectNaps) and queued in NapStore; this is the review surface. ---

    /** Whether on-device nap detection is enabled (opt-in, default OFF). */
    val napDetectionEnabled: StateFlow<Boolean> get() = _napDetectionEnabled
    internal val _napDetectionEnabled = MutableStateFlow(com.noop.analytics.NapPrefs.enabled(appContext))
    fun setNapDetectionEnabled(enabled: Boolean) = setNapDetectionEnabledImpl(enabled)
    /** The detected naps awaiting review (newest first). Read on demand by the Automations review card. */
    fun pendingNaps(): List<com.noop.analytics.NapCandidate> =
        com.noop.data.NapStore.pending(appContext)
    internal fun dismissedNapIds(): Set<String> = dismissedNapIdsImpl()
    /** Null once the suggested nap is stored, else one sentence for why it is not; the suggestion then stays. */
    internal suspend fun commitDetectedNap(candidate: com.noop.analytics.NapCandidate): String? =
        commitDetectedNapImpl(candidate)
    /** Dismiss a detected nap: drop it AND remember the window so a re-detect can't re-queue it. */
    fun dismissDetectedNap(candidate: com.noop.analytics.NapCandidate): List<com.noop.analytics.NapCandidate> =
        com.noop.data.NapStore.dismiss(appContext, com.noop.data.NapStore.idFor(candidate))
    internal suspend fun rescoreAfterEdit(day: String? = null) = rescoreAfterEditImpl(day)

    init {
        observeWorkoutHistory()
    }
    fun loadWorkouts() = loadWorkoutsImpl()
    internal suspend fun readWorkoutHistory(): List<WorkoutRow> = readWorkoutHistoryImpl()
    suspend fun mergedDays(deviceId: String): List<com.noop.data.DailyMetric> = mergedDaysImpl(deviceId)

    internal val _whoopBridgeState = MutableStateFlow(com.noop.domain.WhoopBridgeImportState())
    /** Progress, counts, and last outcome for Goose's 900-Day WHOOP CSV/ZIP history bridge. */
    val whoopBridgeState: StateFlow<com.noop.domain.WhoopBridgeImportState> = _whoopBridgeState.asStateFlow()
    fun refreshWhoopBridgeStats() = refreshWhoopBridgeStatsImpl()
    fun importWhoopHistory(uri: android.net.Uri) = importWhoopHistoryImpl(uri)
    suspend fun resolveDayProvenance(
        dayKey: String,
        heroSources: List<String> = emptyList(),
    ): com.noop.domain.GooseDayProvenance? = resolveDayProvenanceImpl(dayKey, heroSources)
    suspend fun compareWorkoutsWithCore(): List<com.noop.core.CoreWorkoutRows.Deviation>? =
        compareWorkoutsWithCoreImpl()
    fun seedWorkoutReportFrontier() = seedWorkoutReportFrontierImpl()
    suspend fun workoutHrBuckets(
        from: Long,
        to: Long,
        source: String = "",
        rowDeviceId: String = deviceId,
    ): List<com.noop.data.HrBucket> = workoutHrBucketsImpl(from, to, source, rowDeviceId)
    suspend fun workoutHeartRateRecovery(
        from: Long,
        to: Long,
        source: String = "",
        rowDeviceId: String = deviceId,
    ): com.noop.analytics.HeartRateRecovery.Result? = workoutHeartRateRecoveryImpl(from, to, source, rowDeviceId)
    suspend fun workoutSteps(from: Long, to: Long): Int? = workoutStepsImpl(from, to)
    fun connect(promoteService: Boolean = true) = connectImpl(promoteService)
    fun promoteBackgroundConnectionIfActive() = promoteBackgroundConnectionIfActiveImpl()
    fun disconnect() = disconnectImpl()

    /** #592 opcode probe: read-only GET_EXTENDED_BATTERY_INFO(98) with a full raw-response dump to the
     *  strap log. Confirmation-gated in DevicesScreen (Test Centre → Connection); settles the disputed
     *  battery-info opcode (98 vs an APK decompile's 87) from a normal strap-log export. */
    fun probeExtendedBatteryInfo() = ble.probeExtendedBatteryInfo()
    /** #592 probe result text (null until a reply lands; " waiting" sentinel while in flight). */
    val extendedBatteryProbe = ble.extendedBatteryProbe
    fun clearExtendedBatteryProbe() = ble.clearExtendedBatteryProbe()
    /** #690: read-only body-location/status probe (0x54). User-initiated, Test-Centre-gated in
     *  DevicesScreen; decodes revision/location/confidence/status to a diagnostic report + strap log.
     *  Never changes wear detection, sleep gating, or scoring. */
    fun probeBodyLocationAndStatus() = ble.probeBodyLocationAndStatus()
    /** #690 probe result text (null until a reply lands; waiting sentinel while in flight). */
    val bodyLocationProbe = ble.bodyLocationProbe
    fun clearBodyLocationProbe() = ble.clearBodyLocationProbe()
    /** Read-only battery-pack probe (cmd 151) — asks the strap for its pack's charge, serial and BT
     *  address. User-initiated, Test-Centre-gated in DevicesScreen; the decoded report goes to the
     *  dialog + strap log only, and feeds no live state. 5/MG only in practice (a 4.0 has no pack
     *  command), and whether a 5/MG answers at all is the hardware question being asked. */
    fun probeBatteryPackInfo() = ble.probeBatteryPackInfo()
    /** cmd-151 probe result text (null until a reply lands; waiting sentinel while in flight). */
    val batteryPackProbe = ble.batteryPackProbe
    /** #2338: the read-only advertising-name probe result, for the Settings strap-name section. */
    val advertisingNameProbe = ble.advertisingNameProbe
    fun clearBatteryPackProbe() = ble.clearBatteryPackProbe()
    /** #761: READ-ONLY feature-flag ENUMERATION probe (117 then repeated 118) — reads the flag NAMES the
     *  strap's own firmware knows and writes nothing (no SET_FF_VALUE, no value of any kind).
     *  User-initiated, Test-Centre-gated in DevicesScreen; the report goes to the dialog + strap log. */
    fun probeFeatureFlags() = ble.probeFeatureFlags()
    /** Stop an offload part-way through (#ABORT). Twin of Swift `AppModel`/`BLEManager.abortBackfill()`. */
    fun abortBackfill() = ble.abortBackfill()
    /** #761 probe report text (null until the walk finishes; waiting sentinel while it runs). */
    val featureFlagProbe = ble.featureFlagProbe
    fun clearFeatureFlagProbe() = ble.clearFeatureFlagProbe()
    /** #103: READ-ONLY device-config READ probe (GET_DEVICE_CONFIG_VALUE/121 + GET_FF_VALUE/128) — asks
     *  the strap for a config key's VALUE, the follow-up to #761's key-NAME enumeration. Writes nothing.
     *  User-initiated, Test-Centre-gated in DevicesScreen; the report goes to the dialog + strap log. */
    fun probeDeviceConfigValues() = ble.probeDeviceConfigValues()
    /** #103 probe report text (null until the plan finishes; waiting sentinel while it runs). */
    val deviceConfigProbe = ble.deviceConfigProbe
    fun clearDeviceConfigProbe() = ble.clearDeviceConfigProbe()
    fun setBackgroundConnection(enabled: Boolean) = setBackgroundConnectionImpl(enabled)

    // MARK: - Optional CompanionDeviceManager Presence (wo-cdm, #106)

    /** Live companion presence status from the process-owned `SM-21` controller. */
    val companionStatus: StateFlow<CompanionStatus>
        get() = noopApp.companion.status
    internal fun hasCompanionTarget(): Boolean = hasCompanionTargetImpl()
    internal fun requestCompanionEnable(activity: ComponentActivity) = requestCompanionEnableImpl(activity)
    internal fun disableCompanion() = noopApp.companion.disable()
    fun setContinuousHrv(enabled: Boolean) = setContinuousHrvImpl(enabled)
    fun setContinuousHrvOvernight(enabled: Boolean) = setContinuousHrvOvernightImpl(enabled)
    fun setStrapSettingWritesEnabled(enabled: Boolean) = setStrapSettingWritesEnabledImpl(enabled)
    fun setDebugLogging(enabled: Boolean) = setDebugLoggingImpl(enabled)
    fun setDetailedCapture(enabled: Boolean) = setDetailedCaptureImpl(enabled)

    internal val broadcaster = HrBroadcaster(appContext, freshBpm = { ble.liveBpm() }, log = { ble.externalLog(it) })
    internal val _hrBroadcast = MutableStateFlow(NoopPrefs.hrBroadcast(appContext))
    /** Whether the "Broadcast heart rate" toggle is on. Default OFF. */
    val hrBroadcast: StateFlow<Boolean> = _hrBroadcast.asStateFlow()
    /** True while NOOP is actually advertising as an HR peripheral (radio on + permission granted). */
    val hrBroadcastAdvertising: StateFlow<Boolean> = broadcaster.advertising
    /** How many centrals (gym kit / apps) are subscribed to the broadcast right now. */
    val hrBroadcastSubscribers: StateFlow<Int> = broadcaster.subscriberCount
    /** A human-readable reason the broadcast can't run (Bluetooth off / no permission), or null. */
    val hrBroadcastStatus: StateFlow<String?> = broadcaster.statusNote

    init {
        startHrBroadcast()
    }
    fun setHrBroadcast(enabled: Boolean) = setHrBroadcastImpl(enabled)
    fun refreshHcWritebackStatus() = refreshHcWritebackStatusImpl()

    init {
        // On app open, catch up the Health Connect sync if it's overdue. This on-open import is the
        // ONLY auto-sync path: we deliberately skip a true-background worker — it needs a sensitive
        // background-health permission and is unreliable on Android 14+, and opening the app regularly
        // is enough for a personal health app.
        syncHealthConnectIfStale()

        // A workout that was running when the app was closed comes back from the core, and its route from the location
        // service when that is still at it (#215, #529). Kept in THIS init, after workoutVoice / voiceJob are initialised.
        rehydrateActiveWorkout()
    }
    fun setHcAutoSync(enabled: Boolean) = setHcAutoSyncImpl(enabled)
    fun setHcSyncHours(@Suppress("UNUSED_PARAMETER") hours: Int) = setHcSyncHoursImpl(hours)
    fun setHcWriteback(enabled: Boolean) = setHcWritebackImpl(enabled)
    fun writebackHealthConnectNow(everything: Boolean = true) = writebackHealthConnectNowImpl(everything)
    fun syncHealthConnectIfStale(force: Boolean = false) = syncHealthConnectIfStaleImpl(force)
    suspend fun syncHealthConnectDay0(
        selectedTypes: Set<com.noop.ingest.HealthConnectImporter.ImportType>? = null,
        includeNutrition: Boolean = false,
        includeHeight: Boolean = false,
        now: java.time.Instant = java.time.Instant.now(),
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): com.noop.ingest.HealthConnectImporter.SyncOutcome = noopApp.syncHealthConnectDay0Impl(
        selectedTypes = selectedTypes,
        includeNutrition = includeNutrition,
        includeHeight = includeHeight,
        now = now,
        zone = zone,
    )
    suspend fun loadCircadian36h(
        anchorEpochSec: Long,
        isHistorical: Boolean = false,
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): com.noop.ui.today.Circadian36hWindow = loadCircadian36hImpl(anchorEpochSec, isHistorical, zone)
    suspend fun loadRrTimedComplete(
        deviceId: String = activeStrapId,
        fromEpochSec: Long,
        toEpochSec: Long,
        pageLimit: Int = com.noop.ui.today.DEFAULT_RR_PAGE_LIMIT,
        maxTotalRows: Int = com.noop.ui.today.DEFAULT_RR_MAX_ROWS,
    ): com.noop.ui.today.PaginatedRrResult = loadRrTimedCompleteImpl(deviceId, fromEpochSec, toEpochSec, pageLimit, maxTotalRows)

    /** How many screens currently want the live HR stream (Live, Health Monitor, …). The stream stays
     *  on while ANY of them is visible, so navigating between them doesn't stop it (issue #18: leaving
     *  Live sent TOGGLE_REALTIME_HR=0, leaving Health Monitor with a frozen value). */
    internal var realtimeWanters = 0
    fun requestRealtimeHr() = requestRealtimeHrImpl()
    fun releaseRealtimeHr() = releaseRealtimeHrImpl()
    /** Refresh the battery reading. Reads the standard 0x2A19 characteristic (works on 5/MG, where the
     *  proprietary command is dropped) and also fires the legacy command on WHOOP 4. */
    fun getBattery() = ble.refreshBattery()
    /**
     * User-initiated "Sync now": kick a historical offload on demand (#93). A thin pass-through to the
     * BLE client's gated [WhoopBleClient.syncNow], which forwards to the same connected+bonded+
     * not-already-backfilling guard the auto-kick and 900s periodic timer use — so it's a safe no-op
     * when the strap isn't ready or a session is already running. Progress is unknowable from the
     * protocol, so the UI shows an indeterminate indicator + live.syncChunksThisSession, never a percent. */
    fun syncNow() = ble.syncNow()
    fun refreshPersistedSyncHold() = ble.refreshPersistedSyncHold()
    suspend fun clearStuckSyncHold(): Boolean = ble.clearStuckSyncHold()
    fun setSmartAlarmEnabled(enabled: Boolean) = setSmartAlarmEnabledImpl(enabled)
    fun setSmartAlarmMinutes(minutes: Int) = setSmartAlarmMinutesImpl(minutes)
    fun setSmartAlarmWeekdays(days: Set<Int>) = setSmartAlarmWeekdaysImpl(days)
    fun setSmartAlarmDayOverride(dow: Int, minutes: Int?) = setSmartAlarmDayOverrideImpl(dow, minutes)
    fun setPhoneAlarmEnabled(enabled: Boolean): Boolean = setPhoneAlarmEnabledImpl(enabled)
    fun setPhoneAlarmTargetMinutes(minutes: Int) = setPhoneAlarmTargetMinutesImpl(minutes)
    fun setPhoneAlarmDayOverride(dayOfWeek: Int, minutes: Int?) = setPhoneAlarmDayOverrideImpl(dayOfWeek, minutes)
    fun setPhoneAlarmWeekdays(days: Set<Int>) = setPhoneAlarmWeekdaysImpl(days)
    fun setBuzzWhoop4Enabled(enabled: Boolean) = setBuzzWhoop4EnabledImpl(enabled)
    fun setPhoneAlarmWindowMinutes(minutes: Int) = setPhoneAlarmWindowMinutesImpl(minutes)
    /** Whether the OS will honour an exact alarm right now (API 31+ gates it behind a permission). */
    fun canScheduleExactAlarms(): Boolean = SmartAlarmScheduler.canScheduleExact(appContext)
    fun setWindDownEnabled(enabled: Boolean) = setWindDownEnabledImpl(enabled)
    fun setIllnessWatchEnabled(enabled: Boolean) = setIllnessWatchEnabledImpl(enabled)
    fun setCycleAwarenessHidden(hidden: Boolean) = setCycleAwarenessHiddenImpl(hidden)
    fun setCycleTrackingEnabled(enabled: Boolean) = setCycleTrackingEnabledImpl(enabled)
    fun setSpo2CandidateDisplay(enabled: Boolean) = setSpo2CandidateDisplayImpl(enabled)
    fun setBanisterEffort(enabled: Boolean) = setBanisterEffortImpl(enabled)
    fun setEffortStrengthBonus(enabled: Boolean) = setEffortStrengthBonusImpl(enabled)
    fun setSleepStagerMethod(method: String) = setSleepStagerMethodImpl(method)
    fun refreshCycle() = refreshCycleImpl()
    fun logPeriodStart(day: String = CycleTrackingStore.todayKey()) = logPeriodStartImpl(day)
    fun deletePeriodStart(day: String) = deletePeriodStartImpl(day)
    fun deleteAllPeriodStarts() = deleteAllPeriodStartsImpl()
    fun setBatteryAlertsEnabled(enabled: Boolean) = setBatteryAlertsEnabledImpl(enabled)
    fun setPredictiveBatteryAlertsEnabled(enabled: Boolean) = setPredictiveBatteryAlertsEnabledImpl(enabled)
    /** Fire a haptic buzz on the strap (requires a bonded connection). Scheduled cues only; for a
     *  user-facing "buzz the strap now" action use [buzzStrapOnce] instead (#921). */
    fun buzz(loops: Int = 2) = ble.buzz(loops)
    fun buzz(loops: Int, gate: String) = buzzImpl(loops, gate)
    /** One-shot user buzz (#921): the confirmed pattern + RUN_ALARM sequence, written acknowledged
     *  (RUN_ALARM only where the family gate allows it). Drives the Live-screen Buzz button. */
    fun buzzStrapOnce() = ble.buzzStrapOnce()
    /** Tell the strap to stop an in-progress haptic pattern (#769). Best-effort; no-op when not connected
     *  or on a 5/MG (cmd 122 isn't confirmed on its 0x13 path). Used by the Breathe session teardown. */
    fun stopHaptics() = ble.stopHaptics()
    fun setDoubleTapAction(action: DoubleTapAction) = setDoubleTapActionImpl(action)
    fun testDoubleTapAction() = testDoubleTapActionImpl()
    fun setZoneCoaching(enabled: Boolean) = setZoneCoachingImpl(enabled)
    fun setZoneCoachRecovery(enabled: Boolean) = setZoneCoachRecoveryImpl(enabled)
    override fun onCleared() {
        noopApp.unregisterComponentCallbacks(snapshotTrim)
        gooseSnapshots.clear()
        super.onCleared()
        _activeWorkout.value?.let { w ->
            noopApp.appIoScope.launch {
                if (com.noop.allowsExternalLiveAccess(noopApp)) keepRunningWorkout(w)
            }
        }
        // #78 hole-4: drop the app-foreground salvage-probe hook with this ViewModel (the next Activity's
        // ViewModel re-registers its own), so a cleared VM can never leak resume callbacks.
        noopApp.unregisterActivityLifecycleCallbacks(salvageProbeLifecycleCallbacks)
        NoopPrefs.of(appContext).unregisterOnSharedPreferenceChangeListener(hcWritebackPrefsListener)
        appContext.getSharedPreferences(ProfileStore.PREFS, android.content.Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(hrMaxPrefsListener)
        // The BLE client is process-owned (NoopApplication) and may be held up by
        // WhoopConnectionService, so we never shut it down here. Only drop the connection when the
        // user hasn't opted into background streaming — otherwise closing the UI would defeat the
        // foreground service. (We deliberately do NOT call ble.shutdown(): the client outlives the
        // ViewModel and is reused by the next Activity.)
        if (!NoopPrefs.backgroundConnection(appContext)) {
            ble.disconnect()
        }
        // Release the HR-broadcast radio when this ViewModel goes away — the broadcast is a foreground
        // convenience (read your strap HR on nearby gym kit), not a background service. A relaunch
        // re-resumes it from the persisted toggle.
        broadcaster.stop()
    }
}
