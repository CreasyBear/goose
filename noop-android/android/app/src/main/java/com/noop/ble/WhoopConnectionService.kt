package com.noop.ble

import com.noop.biohack.resolveTodayRow
import com.noop.biohack.widgetRow
import com.noop.core.runCatchingCancellable
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.noop.NoopApplication
import com.noop.canAwaitLiveStartup
import kotlinx.coroutines.flow.first
import com.noop.R
import com.noop.alarm.SleepWindowWatcher
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.SmartWake
import com.noop.analytics.BatteryEstimator
import com.noop.analytics.IllnessWatch
import com.noop.core.CoreMath
import com.noop.ble.control.ServiceDecision
import com.noop.ble.control.ServiceInput
import com.noop.ble.control.ServiceLifecycleSnapshot
import com.noop.ble.control.StrapControl
import com.noop.ble.control.StrapOperationalTruth
import com.noop.data.DailyMetric
import com.noop.location.GpsSession
import com.noop.location.LocationTracker
import com.noop.notif.BatteryAlertNotifier
import com.noop.notif.IllnessAlertNotifier
import com.noop.domain.LiveConsoleReadout
import com.noop.prefs.NoopPrefs
import com.noop.domain.appLaunchIntent
import com.noop.sample.inSample
import com.noop.widget.StressWidgetProducer
import com.noop.widget.WidgetSnapshot
import com.noop.widget.WidgetSnapshotStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Foreground service that keeps the WHOOP BLE connection alive while the app is backgrounded or
 * closed.
 *
 * Android tears a process down shortly after its last Activity goes away, which is exactly why
 * people on Reddit saw the strap disconnect the moment they closed NOOP. A started foreground
 * service — with an ongoing notification — keeps the process (and therefore the
 * [com.noop.NoopApplication]-owned [WhoopBleClient] and its GATT link) resident, so heart rate
 * keeps streaming and offloads keep landing in the background.
 *
 * It does **not** own or drive the connection: it simply holds the process up and mirrors the
 * client's [LiveState] into the notification. Start/stop is gated by a Settings toggle (see
 * `NoopPrefs.backgroundConnection`) and only ever happens from the foreground (on connect / when
 * the user flips the toggle), so we never trip Android 12+'s background-start restriction.
 *
 * The matching capability on macOS is free: `AppModel` is an app-level `@StateObject` kept alive by
 * the menu-bar extra, so closing the window leaves the strap connected.
 */
/**
 * One tick of the ongoing-notification/widget stream. [dayState] is memoized separately from the
 * ~1 Hz [LiveState] so daily analytics are not recomputed for every heart-rate sample.
 */
private data class NotifyTick(
    val state: LiveState,
    val dayState: NotifyDayState,
)

internal data class NotificationLiveSlice(
    val charging: Boolean?,
    val batteryPctRounded: Int?,
) {
    companion object {
        fun from(state: LiveState) = NotificationLiveSlice(
            charging = state.charging,
            batteryPctRounded = state.batteryNow?.roundToInt(),
        )
    }
}

internal data class StrapNotificationKey(val truth: StrapOperationalTruth.Status, val charging: Boolean?,
    val battery: Int?, val recovery: Int?, val locale: String) {
    companion object {
        fun from(state: LiveState, truth: StrapOperationalTruth.Status, recovery: Double?, locale: String) =
            StrapNotificationKey(truth, state.charging, state.batteryNow?.roundToInt(), recovery?.roundToInt(), locale)
    }
}

/**
 * Daily values consumed by the foreground-service collector. [todayRecovery] is the notification's value and the
 * widget fields are the day Today is on ([widgetRow]); neither carries an earlier day's number. [days] stays by reference for the battery night-guard, which reads it
 * only when the strap's battery percentage changes.
 */
internal data class NotifyDayState(
    val todayRecovery: Double?,
    val widgetRecovery: Int?,
    val widgetRest: Int?,
    /** Tenths of the 0 to 21 Strain Today prints. */
    val widgetStrainTenths: Int?,
    val illness: String?,
    val days: List<DailyMetric>,
    val localKey: String = "",
    val widgetDayKey: String = "",
    val calibrationStatus: com.noop.ui.today.GooseCalibrationStatus =
        com.noop.ui.today.GooseCalibrationStatus(validNights = 0, nightsSinceUpdate = 0),
)

/**
 * Memoizes daily-row selection and Illness Watch evaluation across live-state emissions.
 *
 * `combine` reuses the exact immutable day-list instance until the Room flow emits again, while BLE
 * state can emit about once per second. Identity is therefore the cheap generation token: a new list,
 * a logical/local-day rollover, or an Illness Watch preference change refreshes the projection. This
 * preserves the old behavior at midnight/04:00 and when the opt-out changes without rescanning up to
 * 800 day rows or allocating Illness Watch slices for every heart-rate sample.
 */
internal class NotifyDayStateCache(
    private val rest: (DailyMetric, com.noop.analytics.RestTraitLookup) -> Double? = CoreMath::restFromDaily,
    private val illnessEvaluator: (List<DailyMetric>) -> String? = IllnessWatch::evaluate,
) {
    private var cachedDays: List<DailyMetric>? = null
    private var cachedLogicalKey: String? = null
    private var cachedLocalKey: String? = null
    private var cachedIllnessEnabled: Boolean? = null
    private var cachedRestTraits: com.noop.analytics.RestTraitLookup? = null
    private var cachedState: NotifyDayState? = null

    fun resolve(
        days: List<DailyMetric>,
        logicalKey: String,
        localKey: String,
        illnessEnabled: Boolean,
        /** AI-35: the stored traits the widget's Rest is rebuilt with. Null while nobody has read them: then there is no Rest. */
        restTraits: com.noop.analytics.RestTraitLookup? = com.noop.analytics.RestTraitLookup.EMPTY,
    ): NotifyDayState {
        cachedState?.let { state ->
            if (days === cachedDays && logicalKey == cachedLogicalKey && localKey == cachedLocalKey &&
                illnessEnabled == cachedIllnessEnabled && restTraits == cachedRestTraits
            ) {
                return state
            }
        }

        val todayRow = com.noop.biohack.resolveTodayRow(days, logicalKey, localKey)
        val widgetDay = widgetRow(days, logicalKey)
        // R1-05 / M1 #19 / KS-10: gate Recovery % across BOTH notification and Glance widget
        // producers via Wave 1 GooseCalibrationStatus, each day on its own prior qualifying nights, so an
        // uncalibrated day or a stale baseline never leaks Recovery % into notification or widget.
        val todayCalibration = com.noop.ui.resolveCalibrationStatus(days, logicalKey)
        val todayRowCalibration = todayRow?.let { com.noop.ui.resolveCalibrationStatus(days, it.day) } ?: todayCalibration
        val widgetDayCalibration = widgetDay?.let { com.noop.ui.resolveCalibrationStatus(days, it.day) } ?: todayCalibration
        val gatedTodayRecovery = if (todayCalibration.canShowRecoveryPct && todayRowCalibration.canShowRecoveryPct) {
            todayRow?.recovery
        } else null
        val gatedWidgetRecovery = if (todayCalibration.canShowRecoveryPct && widgetDayCalibration.canShowRecoveryPct) {
            widgetDay?.recovery?.roundToInt()
        } else null
        val state = NotifyDayState(
            todayRecovery = gatedTodayRecovery,
            widgetRecovery = gatedWidgetRecovery,
            widgetRest = if (widgetDay == null || restTraits == null) null
                else rest(widgetDay, restTraits)?.roundToInt(),
            widgetStrainTenths = com.noop.widget.widgetStrainTenths(widgetDay?.strain),
            illness = if (illnessEnabled && todayRow != null && days.lastOrNull()?.day == todayRow.day) {
                illnessEvaluator(days)
            } else null,
            days = days,
            localKey = localKey,
            widgetDayKey = logicalKey,
            calibrationStatus = todayCalibration,
        )
        cachedDays = days
        cachedLogicalKey = logicalKey
        cachedLocalKey = localKey
        cachedIllnessEnabled = illnessEnabled
        cachedRestTraits = restTraits
        cachedState = state
        return state
    }
}

internal fun CoroutineScope.launchNotificationWork(
    gate: Mutex,
    collect: suspend CoroutineScope.() -> Unit,
): Job = launch(Dispatchers.IO) {
    // A restarted collector must wait for the old one (including its children) to finish using the caches.
    gate.withLock { coroutineScope(collect) }
}


/**
 * A stored value that is read again after an error, with what was read last meanwhile, or [none] when nothing was yet. One
 * failed read must not stand for the rest of the service's life.
 */
internal fun <T> Flow<T>.readAgain(none: T, everyMs: Long = 30_000L, onError: (Throwable) -> Unit): Flow<T> = flow {
    var last = none
    emitAll(this@readAgain.onEach { last = it }.retryWhen { error, _ ->
        onError(error)
        emit(last)
        delay(everyMs)
        true
    })
}

class WhoopConnectionService : Service() {

    /** Main-thread scope for the service lifecycle, GPS and alarm; notification work switches to IO. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The single live-state→notification collector. Re-`start`s land here repeatedly (on every
     *  connect, plus any OS restart), so we cancel the old one before launching a new one. */
    private var notifyJob: Job? = null
    private val notifyGate = Mutex()

    /** Daily analytics projection shared across the notification's ~1 Hz live-state ticks. */
    private val notifyDayStateCache = NotifyDayStateCache()

    /** Watches [GpsSession] and runs the platform location stream while a GPS workout is active. This
     *  is what makes route tracking survive the screen turning off (#215): the collection lives on the
     *  always-on service, not the Activity-scoped ViewModel that Android cancels when it's cleared. */
    private var gpsGateJob: Job? = null

    /** The actual location collector, alive only while a GPS workout is in flight. Cancelled (which
     *  removes the LocationManager updates via the stream's awaitClose) the moment the workout ends. */
    private var gpsJob: Job? = null

    /** Platform-GPS wrapper (no Google Play Services). Lazily built — the service holds a Context. */
    private val locationTracker by lazy { LocationTracker(this) }

    /** Last battery % the predictive runtime alert was evaluated at. The live-state flow emits far
     *  more often than the strap's ~8-min battery cadence; gating the Room read + estimator fit on an
     *  actual SoC change keeps the predictive path as cheap as the SoC-only alert beside it. */
    private var lastRuntimeEvalPct: Int? = null

    /**
     * Last (SoC %, charging) pair the battery-alert policies were evaluated for, so they run on a CHANGE
     * rather than on every live-state emission.
     *
     * The collector below ticks at live-HR cadence (~1/s while connected). Both notifiers early-exit on
     * their own PERSISTED once-per-crossing gates, but not before each has done a SharedPreferences read,
     * a `NotificationManagerCompat.areNotificationsEnabled()` binder call and an `ensureChannel()` —
     * roughly two binder calls and half a dozen prefs reads every second, to re-answer a question the
     * strap only changes every ~8 minutes.
     *
     * Gated on the PAIR, not the percentage alone: [BatteryAlertNotifier.onBatteryUpdate] owns the
     * charge-complete and re-arm transitions, which key off `charging`. A user plugging in before the
     * percentage ticks would otherwise have their re-arm deferred by up to a battery-report cycle.
     */
    private var lastIllnessEvalDays: List<DailyMetric>? = null
    private var lastIllnessEvalAlert: String? = null
    private var lastIllnessEvalLocalKey: String? = null
    private var hasIllnessEval: Boolean = false

    /** T1-7: memoizes [IllnessAlertNotifier.onEvaluated] on `(days identity, illness, localKey)` so
     *  1 Hz live-HR emissions do not re-enter the `@Synchronized` SharedPreferences read path while
     *  still reporting every real evaluation (raised, clear, day rollover, or new daily rows). */
    internal fun dispatchIllnessAlert(
        dayState: NotifyDayState,
        localKey: String = dayState.localKey,
        evaluate: (Context, String?) -> Unit = IllnessAlertNotifier::onEvaluated,
        formatWindow: (Context, String, List<DailyMetric>) -> String = IllnessAlertNotifier::withWindow,
    ) {
        if (dayState.days.size < 14) return
        if (hasIllnessEval &&
            dayState.days === lastIllnessEvalDays &&
            dayState.illness == lastIllnessEvalAlert &&
            localKey == lastIllnessEvalLocalKey
        ) {
            return
        }
        val alert = dayState.illness?.let { formatWindow(this, it, dayState.days) }
        evaluate(this, alert)
        lastIllnessEvalDays = dayState.days
        lastIllnessEvalAlert = dayState.illness
        lastIllnessEvalLocalKey = localKey
        hasIllnessEval = true
    }

    private var lastBatteryAlertKey: Pair<Int?, Boolean?>? = null

    internal fun dispatchBatteryAlerts(
        state: LiveState,
        battery: (Context, Int?, Boolean?) -> Unit = BatteryAlertNotifier::onBatteryUpdate,
        critical: (Context, Int?, Boolean?) -> Unit = BatteryAlertNotifier::onCriticalBattery,
    ) {
        val key = state.batteryPct?.roundToInt() to state.charging
        if (lastBatteryAlertKey == key) return
        battery(this, key.first, key.second)
        critical(this, key.first, key.second)
        lastBatteryAlertKey = key
    }

    /** The user's LEARNED habitual midsleep (local seconds-of-day), cached for the battery
     *  night-guard. null = cold start (< [com.noop.analytics.SleepStageTotals.HABITUAL_MIN_DAYS]
     *  nights), which is what makes `BatteryEstimator.bedtimeAlert` stay silent instead of testing
     *  against a fabricated bedtime. */
    private var habitualMidsleepCache: Int? = null

    /** Wall-clock ms of the last [refreshHabitualMidsleep] attempt; 0 = never. */
    private var habitualMidsleepCachedAtMs: Long = 0L

    /**
     * Wall-clock ms of the last stress scoring done for the widget; 0 = never this process.
     *
     * The widget's stress curve used to be scored ONLY by `AppViewModel`, which runs while the app is
     * open. `load` drops any curve that is not today's, so the widget reset to a bare dash every
     * midnight and nothing refilled it until the app happened to be opened during waking hours. For
     * anyone who uses the widget INSTEAD of opening the app, which is the point of a widget, it read as
     * permanently broken.
     *
     * This service is the widget's heartbeat, so it scores here too. It cannot do so on every emission:
     * this collector runs on `ble.state`, which moves at the live HR rate, while scoring reads a day of
     * HR rows. [STRESS_RESCORE_INTERVAL_MS] is the gate, and it is matched to the data rather than to
     * the stream, since the curve resolves to half-hours.
     */
    private var lastStressScoreAtMs: Long = 0L

    /** Smart-alarm light-sleep watcher (#207). Feeds the live HR while we're inside the wake window
     *  and, on a lighter-phase reading, advances the GUARANTEED alarm earlier. It can only ever move
     *  the alarm earlier within the window — the hard deadline scheduled via AlarmManager is the floor
     *  of safety, so if BLE drops or no light sleep is found the user is still woken at the window end.
     *  The detector is reset each time we (re)enter a window. */
    private val sleepWatcher = SleepWindowWatcher()
    private var inAlarmWindow = false
    /** Whether this window has already logged a live-HR reading (#1858). The window-open line is worth
     *  one line a night, and it must report a REAL reading: `heartRate ?: 0` means the collector also
     *  runs when nothing is streaming, which is the very case the line exists to rule out. */
    private var loggedAlarmWindowHr = false

    /** The smart-alarm HR collector, alive for the life of the service. */
    private var alarmJob: Job? = null

    /** Motion over the minutes before [nowMs], read only when the HR detector fires; no data reads as UNKNOWN. */
    private suspend fun motionAt(nowMs: Long): SmartWake.Motion = withContext(Dispatchers.IO) {
        val toSec = nowMs / 1000L
        val fromSec = toSec - SmartWake.MOTION_LOOKBACK_SEC
        val device = (application as NoopApplication).activeDeviceId
        runCatchingCancellable {
            SmartWake.motion(fromSec, toSec, repo.gravitySamplesForDevice(device, fromSec, toSec), repo.stepSamples(device, fromSec, toSec))
        }.getOrDefault(SmartWake.Motion.UNKNOWN)
    }

    private val ble get() = (application as NoopApplication).ble
    private val repo get() = (application as NoopApplication).repository

    /** Pure typed lifecycle state (`SM-04`), owned by `:ble-control`. */
    private val serviceController = StrapControl.createServiceController()

    internal fun currentServiceState(): ServiceLifecycleSnapshot = serviceController.currentState

    private fun dispatchServiceEvent(event: ServiceInput): ServiceDecision {
        val action = serviceController.dispatch(event)
        _serviceActive.value = serviceController.currentState.isRunning
        return action
    }

    private fun stopForegroundAndSelf() = synchronized(Companion) {
        resumeLaunchPending.set(false)
        restoreIssued = false
        _serviceActive.value = false
        if (deferStopUntilPromotion()) return@synchronized
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    internal fun onBackgroundToggleChanged(enabled: Boolean) {
        val action = dispatchServiceEvent(ServiceInput.BackgroundToggleChanged(enabled))
        if (action is ServiceDecision.StopSelf) {
            stopForegroundAndSelf()
        }
    }

    private var pendingAdmission: Job? = null
    private var restoreIssued = false

    override fun onCreate() {
        super.onCreate()
        (application as NoopApplication).radioObserver.stopServiceOnLoss = { state ->
            // The link is gone, so the next resume connects again, also when a route keeps this service up.
            restoreIssued = false
            if (dispatchServiceEvent(ServiceInput.BluetoothAdapterStateChanged(state)) is ServiceDecision.StopSelf)
                stopForegroundAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pendingAdmission?.cancel()
        // The notification "Disconnect" action routes back here as a self-intent.
        if (intent?.action == ACTION_STOP) {
            StrapResume.ownerAction(this, stopped = true)
            val action = dispatchServiceEvent(ServiceInput.UserStopRequested)
            if (action is ServiceDecision.StopSelf && action.teardownBluetoothLink) {
                runCatching { ble.disconnect() }
            }
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        val app = application as NoopApplication
        val restore = intent == null || intent.action == StrapResume.ACTION
        if (restore) resumeLaunchPending.set(true)
        fun selectionMatches(selected: com.noop.StartupDeviceIdentitySnapshot?) =
            intent?.action != StrapResume.ACTION ||
                (intent.getStringExtra(EXTRA_RESTORE_DEVICE) == selected?.activeDeviceId &&
                    intent.getStringExtra(EXTRA_RESTORE_ADDRESS).equals(selected?.activePeripheralId, ignoreCase = true))
        val launchId = intent?.getLongExtra(EXTRA_LAUNCH_ID, 0L) ?: 0L
        val ticket = intent?.getLongExtra(StrapResume.TICKET, 0L) ?: StrapResume.current(app)
        val workoutAtAdmission = GpsSession.state.value.active
        // This service is already recording a route: a strap that cannot be resumed is no reason to end it, and a
        // promotion without the location type would.
        val recording = currentServiceState().hasLocationType
        val admitted = com.noop.allowsExternalLiveAccess(app)
        // A sticky or boot restore can arrive before the native launch finishes.
        // Discharge the foreground obligation with a neutral notification only.
        val refused = !admitted && !app.canAwaitLiveStartup()
        val ineligible = refused || if (restore) !recording && (!StrapResume.eligible(app) || !selectionMatches(app.startupIdentity.snapshot()))
            else StrapResume.ownerStopped(app) && !workoutAtAdmission
        if (intent == null && (ineligible || !StrapResume.matches(app, ticket))) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        // Must call startForeground promptly after startForegroundService(). If it fails (e.g. the
        // API 34 connectedDevice type needs BLUETOOTH_CONNECT and the user denied it) we stop cleanly
        // rather than crash — the connection itself keeps working in the foreground regardless.
        val includeLocationInitial = !ineligible && (recording || (!admitted && workoutAtAdmission))
        val startAction = synchronized(Companion) {
            val cancelled = launchId > 0 && launchId <= stopThroughLaunch ||
                (!recording && !workoutAtAdmission && !StrapResume.matches(app, ticket))
            if (cancelled || ineligible) {
                if (launchId == latestQueuedLaunch) latestQueuedLaunch = 0
                if (latestQueuedLaunch == 0L && !recording) {
                    // A queued Android foreground start must still be discharged. Do not
                    // initialize BLE, publish the old selection or authorize a reconnect.
                    if (intent != null && launchId > 0 && awaitingInitialPromotion) {
                        startForegroundCompat(false, LiveState(), null, StrapOperationalTruth.Status.DISCONNECTED)
                    }
                    resumeLaunchPending.set(false)
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            val state = if (restore || !admitted) LiveState() else ble.state.value
            if (launchId == latestQueuedLaunch) latestQueuedLaunch = 0
            val truth = if (restore || !admitted) StrapOperationalTruth.Status.DISCONNECTED else ble.strapOperationalTruth.value
            val recovery = if (restore || !admitted) null else lastNotificationKey?.recovery?.toDouble()
            val promoted = startForegroundCompat(includeLocationInitial, state, recovery, truth)
            if (!promoted) return START_NOT_STICKY
            dispatchServiceEvent(
                ServiceInput.StartRequested(
                    bgEnabled = NoopPrefs.backgroundConnection(this) || workoutAtAdmission,
                    btEnabled = isBluetoothEnabled(this),
                    workout = workoutAtAdmission,
                ),
            )
        }
        when (startAction) {
            is ServiceDecision.StopSelf -> {
                if (startAction.teardownBluetoothLink && app.isBleInitialized()) ble.onBluetoothRadioOff()
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            is ServiceDecision.PromoteForeground -> {
                if (admitted && !restore && startAction.includeLocation != includeLocationInitial &&
                    !startForegroundCompat(startAction.includeLocation)
                ) return START_NOT_STICKY
            }
            else -> Unit
        }

        if (admitted) {
            startReaders(app, restore, ticket, workoutAtAdmission, ::selectionMatches)
        } else {
            pendingAdmission = scope.launch {
                val route = if (workoutAtAdmission) launch {
                    GpsSession.state.first { !it.active }
                    if (!StrapResume.eligible(app)) stopForegroundAndSelf()
                } else null
                val ready = kotlinx.coroutines.withTimeoutOrNull(12_000L) { app.liveStartup.awaitAdmission() }
                val recordingNow = workoutAtAdmission && GpsSession.state.value.active
                if (ready == true && (recordingNow || StrapResume.matches(app, ticket)) &&
                    selectionMatches(app.startupIdentity.snapshot())) {
                    route?.cancel()
                    startReaders(app, restore, ticket, workoutAtAdmission, ::selectionMatches)
                } else if (!currentServiceState().hasLocationType) stopForegroundAndSelf()
            }
        }
        return if (StrapResume.eligible(app)) START_STICKY else START_NOT_STICKY
    }

    private fun startReaders(
        app: NoopApplication,
        restore: Boolean,
        ticket: Long,
        workoutAtAdmission: Boolean,
        selectionMatches: (com.noop.StartupDeviceIdentitySnapshot?) -> Boolean,
    ) {
        if (restore && !restoreIssued) {
            restoreIssued = true
            scope.launch {
                val restored = kotlinx.coroutines.withTimeoutOrNull(12_000L) {
                    app.startupIdentity.withHydratedSelection { selected ->
                        val target = StrapResume.target(app)
                        if (!com.noop.allowsExternalLiveAccess(app) || target == null || !selectionMatches(selected) || !StrapResume.eligible(app)) {
                            if (!currentServiceState().hasLocationType) stopForegroundAndSelf()
                            return@withHydratedSelection
                        }
                        if (!StrapResume.resumed(app, ticket)) {
                            if (!currentServiceState().hasLocationType) stopForegroundAndSelf()
                            return@withHydratedSelection
                        }
                        if (!ble.state.value.connected && !ble.state.value.scanning) {
                            ble.selectWhoopTarget(selected.activeDeviceId, target.first, repointSamples = false)
                            ble.connectFromSystem(target.second)
                        }
                    }
                }
                if (restored == null && !currentServiceState().hasLocationType) stopForegroundAndSelf()
            }
        }
        // Keep the ongoing notification in step with the live connection state AND today's recovery
        // (the 15-min IntelligenceEngine recompute), so it re-posts when either changes — a glanceable
        // poor-man's Live Activity (#42). daysMergedFlow is the same merged store the dashboard reads.
        notifyJob?.cancel()
        notifyJob = scope.launchNotificationWork(notifyGate) {
            val recovery = MutableStateFlow<Double?>(null)
            launch {
                // T1-7: project ble.state to notification-relevant fields before combine so 1 Hz
                // live-HR ticks do not wake this collector or query Configuration locales every second.
                combine(
                    ble.state.map(NotificationLiveSlice::from).distinctUntilChanged(),
                    ble.strapOperationalTruth,
                    recovery.map { it?.roundToInt() }.distinctUntilChanged(),
                    ::Triple,
                ).collect { (slice, truth, pct) ->
                    postNotification(slice.charging, slice.batteryPctRounded, pct, truth)
                }
            }
            combine(
                ble.state,
                // Defence-in-depth: a Room/disk error in this flow would otherwise propagate uncaught
                // out of scope.launch and kill the process — the FGS exists to protect the connection,
                // not to take it down. (Audited during #82, which proved unrelated/unreproducible —
                // this guard is belt-and-braces, not a diagnosed fix.) What was read last stands, and it is read again.
                // #797: the bounded merge (recentDaysMergedFlow) is enough here, the notification only reads
                // today's row; this stops a years-deep import re-merging the whole history on every change.
                // #1304/#512: the active strap's live day is under its own id ("whoop-<uuid>"); a raw
                // "my-whoop" read (which the union method collapses to) misses it. Same accessor as :606.
                repo.recentDaysMergedFlow((application as NoopApplication).activeDeviceId)
                    .readAgain(emptyList()) { ble.externalLog("Notification: the days could not be read, ${it.javaClass.simpleName}") },
                repo.restTraitsFlow((application as NoopApplication).activeDeviceId)
                    .readAgain<com.noop.analytics.RestTraitLookup?>(null) {
                        ble.externalLog("Notification: the sleep need could not be read, ${it.javaClass.simpleName}")
                    },
                // The state has no heart rate, so its ticks are joined here: the widget shows a new one, and drops an old one.
                merge(dayTurns(), ble.heartTicks),
            ) { state, days, restTraits, _ ->
                // #911: resolve the day the way the dashboard does, via the LOGICAL local day (rolls at
                // 04:00, with the #304 pre-04:00 carve-out), NOT a naive LocalDate.now() that rolls at
                // midnight and starts looking up a brand-new, not-yet-scored calendar day. Two DISTINCT
                // rows come out, so the two surfaces keep their own honest contracts:
                val context = com.noop.domain.GooseSessionClocks.current().capture()
                val logicalKey = context.logicalDay.toString()
                val localKey = context.instant.atZone(context.zone).toLocalDate().toString()
                //  - todayRow: the naive/unscored today row. The ongoing notification's Recovery line must
                //    stay on THIS (honest-null until tonight is scored), never on a carried prior-day
                //    figure, or the lock-screen would silently show yesterday's Recovery% as if it were
                //    live, with no provenance caption.
                //    The widget reads the row of the same day (`widgetRow`), so it says what Today says.
                NotifyTick(
                    state = state,
                    dayState = notifyDayStateCache.resolve(
                        days = days,
                        logicalKey = logicalKey,
                        localKey = localKey,
                        // The preference remains part of the per-tick cache key, so toggling the opt-out
                        // still takes effect on the next live-state emission without re-running the
                        // evaluation while the value is unchanged.
                        illnessEnabled = NoopPrefs.illnessWatch(this@WhoopConnectionService),
                        restTraits = restTraits,
                    ),
                )
            }.catch { /* belt-and-braces: a frozen notification beats a dead process */ }
                // conflate + collect, NOT collectLatest (#82): the widget push suspends in Glance
                // machinery longer than the live-HR emission interval, so collectLatest cancelled
                // every push mid-flight and the widget starved on stale data the moment HR started
                // streaming. Conflation still processes only the latest value — just without the axe.
                .onEach { tick -> recovery.value = tick.dayState.todayRecovery }
                .conflate()
                .collect { (state, dayState) ->
                // Honest-null: the notification's Recovery line reads the NAIVE today row, never the
                // carried anchor, so it stays blank until tonight's recovery actually lands (#911).
                // EVERY evaluation is reported, raised or clear. The clear-to-raised edge now lives in
                // the notifier's PERSISTED state (#2586): gating here on an in-memory field meant a
                // service restart re-armed the edge and the day gate let a fresh notification through
                // for an alert that never transitioned. Reporting the clear ones is what lets the next
                // genuine transition be recognised.
                dispatchIllnessAlert(dayState)
                dispatchBatteryAlerts(state)

                // Predictive runtime alert (iOS/macOS twin: BatteryNotifier.onRuntimeEstimate):
                // re-fit the "~X left" estimate from the persisted SoC series and warn at ≤24 h of
                // runtime, whatever the strap generation. Evaluated only when the battery % actually
                // changes (~8-min strap cadence), so the Room read + slope fit never rides every
                // live-state emission. Same samples/rated inputs as the Today badge, so the alert can
                // never disagree with the number on screen.
                val runtimePct = state.batteryPct?.roundToInt()
                if (runtimePct != null && runtimePct != lastRuntimeEvalPct) {
                    lastRuntimeEvalPct = runtimePct
                    runCatching {
                        val nowS = System.currentTimeMillis() / 1000
                        // #1304/#512: read the active strap's own SoC (banked under "whoop-<uuid>" for a
                        // 2nd strap), not the hardcoded canonical id. Same accessor as :606.
                        val samples = repo.batterySamples((application as NoopApplication).activeDeviceId, nowS - 14L * 86_400, nowS, limit = 2_000)
                            .mapNotNull { s -> s.soc?.let { s.ts to it } }
                        currentCoroutineContext().ensureActive()
                        val rated = if (state.whoop5Detected) BatteryEstimator.ratedLifeHoursWhoop5
                                    else BatteryEstimator.ratedLifeHoursWhoop4
                        val estimate = BatteryEstimator.estimate(samples, rated)
                        BatteryAlertNotifier.onRuntimeEstimate(
                            this@WhoopConnectionService,
                            remainingHours = estimate?.hoursRemaining,
                            charging = state.charging,
                        )
                        // ESCALATION 2 — bedtime night-guard (iOS/macOS twin:
                        // BatteryNotifier.onBedtimeRunway). Near the LEARNED habitual bedtime, does the
                        // strap actually clear TONIGHT? Uses the cutoff-aware runtime, because the raw
                        // estimate is time-to-0% and the strap dies ~10 pp above that — ~6 h of phantom
                        // runway at the reference user's drain. Cold start (no learned midsleep, or
                        // fewer than 7 nights of durations) returns silent rather than inventing a
                        // bedtime, which would fire at the wrong hour for the shift/late sleepers the
                        // midsleep learner exists to serve. Rides the same SoC-change gate as the
                        // runtime alert, so it never adds work to the live-HR path.
                        refreshHabitualMidsleep()
                        currentCoroutineContext().ensureActive()
                        BatteryAlertNotifier.onBedtimeRunway(
                            this@WhoopConnectionService,
                            nowSecOfDay = localSecOfDayNow(),
                            habitualMidsleepSec = habitualMidsleepCache,
                            typicalSleepHours = BatteryEstimator.typicalSleepHours(
                                dayState.days.mapNotNull { d -> d.totalSleepMin?.let { it / 60.0 } },
                            ),
                            usableRemainingHours = estimate?.let { BatteryEstimator.usableRemainingHours(it) },
                            charging = state.charging,
                        )
                    }
                }
                // Feed the home-screen widget from the same stream — this service is its heartbeat
                // while the app UI is closed. T2-4: skip stress-placement IPCs and WidgetSnapshot
                // allocations altogether when the cached check reports zero widgets placed.
                // R1-05: suppress all widget writes while in ephemeral Sample mode.
                if (!(application as NoopApplication).writerAdmission.isSampleMode &&
                    WidgetSnapshotStore.hasAnyPlacedWidget(this@WhoopConnectionService)
                ) runCatching {
                    // #2034 sibling: score today's stress HERE too, not only in the app. A null day is
                    // the "this push says nothing about stress" signal `save` honours, so a throttled
                    // tick leaves the stored curve alone instead of blanking it, and the widget keeps
                    // whatever the last scoring pass produced.
                    val nowMs = System.currentTimeMillis()
                    val pushAdmission = (application as NoopApplication).writerAdmission
                    val pushGen = pushAdmission.currentGeneration()
                    val stressCurve = if (
                        !pushAdmission.isSampleMode &&
                        StressWidgetProducer.shouldRescore(
                            nowMs, lastStressScoreAtMs, STRESS_RESCORE_INTERVAL_MS,
                        )
                    ) {
                        // Stamped BEFORE the placement check and the read, then CORRECTED once the
                        // outcome is known. Stamping inside the placement branch would leave the gate
                        // permanently open for anyone WITHOUT the widget, so `hasStressWidget` — which
                        // crosses into GlanceAppWidgetManager — would run on every emission of a
                        // collector driven by live heart rate; and a failing pass must not retry on the
                        // very next sample. Both still hold.
                        //
                        // #2120: what did NOT hold is spending the whole interval on an attempt that
                        // produced nothing. The placement check used to arrive here as a plain Boolean
                        // that had already collapsed its own failure into `false`, so one Glance hiccup
                        // read as "no widget" and the curve was skipped; `todayCurve` returns null on a
                        // blank device id or a caught failure. Either left a placed widget blank for
                        // fifteen minutes, and the wearer fixed it by opening the app. This now reads
                        // the placement as a TRI-STATE and rewinds the stamp to a short retry floor for
                        // both of those, while a settled "no widget" still keeps the full interval.
                        lastStressScoreAtMs = nowMs
                        // Tri-state: null means the widget host did not answer, which is NOT the same
                        // as a settled "no widget" and must not spend the interval like one.
                        val widgetPlaced =
                            WidgetSnapshotStore.stressWidgetPlacement(this@WhoopConnectionService)
                        // `!= false` rather than `== true`: an UNANSWERED placement check scores anyway.
                        // Skipping on unknown meant a device whose Glance check fails persistently never
                        // scored at all, it just failed faster, and the widget the wearer is looking at
                        // stayed blank. Pushing a curve nobody displays is harmless, it is stored and
                        // unread; withholding one from a widget that IS placed is the reported bug.
                        val curve = if (widgetPlaced != false) {
                            StressWidgetProducer.todayCurve(
                                repo, (application as NoopApplication).activeDeviceId,
                            )
                        } else {
                            null
                        }
                        currentCoroutineContext().ensureActive()
                        lastStressScoreAtMs = StressWidgetProducer.stampAfterAttempt(
                            nowMs = nowMs,
                            producedCurve = curve != null,
                            widgetPlaced = widgetPlaced,
                            intervalMs = STRESS_RESCORE_INTERVAL_MS,
                        )
                        // Published so the periodic worker can see it (#2185). Without this the two
                        // rescore on the same cadence with no knowledge of each other, and an install
                        // with background connection on pays two full passes a quarter hour for one
                        // curve. The stamp is the one the memo logic already computed.
                        if (!pushAdmission.isSampleMode && pushAdmission.isGenerationCurrent(pushGen)) {
                            WidgetSnapshotStore.noteStressScored(
                                this@WhoopConnectionService, lastStressScoreAtMs,
                            )
                        }
                        curve
                    } else {
                        null
                    }
                    if (!pushAdmission.isSampleMode && pushAdmission.isGenerationCurrent(pushGen)) {
                        val settled = com.noop.widget.settledNight(dayState.widgetDayKey)
                        WidgetSnapshotStore.push(
                            context = this@WhoopConnectionService,
                            snap = WidgetSnapshot(
                                scoreDay = dayState.widgetDayKey,
                                sleepSettled = settled,
                                recoveryPct = dayState.widgetRecovery.takeIf { settled == true },
                            // Rest = the sleep_performance composite from the anchor row's banked stage
                            // figures (pure, honest-null until last night is scored); Strain on
                            // Today's 0 to 21 scale. The same day as Today. (#516)
                            restPct = dayState.widgetRest.takeIf { settled == true },
                            strainTenths = dayState.widgetStrainTenths,
                            heartRate = withContext(Dispatchers.IO) { ble.liveBpm() },
                            // The ACTIVE device's charge (#2075). This service is the widget's
                            // HEARTBEAT, so publishing the WHOOP's field here would have overwritten the
                            // app-side fix within a minute and left the ring showing the strap's charge.
                            // `activeDeviceIsWhoop` is the coordinator's own flag, so no registry read
                            // lands on a collector driven by live heart rate.
                            batteryPct = LiveConsoleReadout.batteryPercent(
                                activeIsWhoop = ble.activeDeviceIsWhoop,
                                whoopPct = state.batteryNow,
                                ringPct = null,
                            ),
                            connected = state.connected,
                            stressSeries = stressCurve?.points ?: emptyList(),
                            stressDay = stressCurve?.epochDay,
                                updatedAtMs = nowMs,
                            ),
                            writerAdmission = pushAdmission,
                            expectedGeneration = pushGen,
                        )
                    }
                }
            }
        }

        // Drive GPS route tracking from here so it OUTLIVES the UI (#215). While a GPS workout is
        // active we collect the platform location stream into the process-level [GpsSession]; the
        // ViewModel only observes that shared route. Gated on the active flag so the location radio is
        // off (and the FGS's location type unused) outside a GPS workout. Re-`start`s land here, so we
        // cancel + relaunch the gate, never stack collectors.
        gpsGateJob?.cancel()
        gpsGateJob = scope.launch {
            GpsSession.state
                .map { it.active }
                .distinctUntilChanged()
                .collect { active ->
                    gpsJob?.cancel()
                    gpsJob = null
                    if (active) {
                        // Re-post with the location service type added via [ConnectionServiceStateMachine]
                        // so background location is permitted while tracking; on Android 14+ a service that
                        // reads location in the background must declare the location FGS type. Reverted to
                        // connectedDevice-only when the workout ends.
                        val promo = dispatchServiceEvent(ServiceInput.WorkoutLocationStarted)
                        if (promo is ServiceDecision.PromoteForeground) {
                            if (!startForegroundCompat(promo.includeLocation)) {
                                ble.externalLog("Workout route: the phone did not let the service use location")
                                return@collect
                            }
                        }
                        // Workouts & GPS test mode (Test Centre): wire the GpsSession fix-progress sink to the
                        // .workouts-tagged strap log ONLY when the WORKOUTS mode is on (one SharedPreferences
                        // bool read here). When off, the sink stays null and the route fold is byte-identical.
                        GpsSession.workoutsLog =
                            if (com.noop.testcentre.TestCentre.from(applicationContext)
                                    .active(com.noop.testcentre.TestDomain.WORKOUTS)
                            ) {
                                { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.WORKOUTS) }
                            } else {
                                null
                            }
                        gpsJob = launch {
                            // Without permission or a provider the stream ends with the error. It must not tear down the
                            // service, and the page of the workout says that there is no route.
                            com.noop.core.runCatchingCancellable {
                                locationTracker.stream(
                                    onMotion = GpsSession::noteMotion,
                                    onSwitchedOff = { GpsSession.noRoute(GpsSession.NoRoute.SWITCHED_OFF) },
                                ).collect { pt -> GpsSession.append(pt) }
                            }.onFailure { error ->
                                ble.externalLog("Workout route: ended, ${error.javaClass.simpleName}")
                                GpsSession.noRoute(
                                    if (error is SecurityException) GpsSession.NoRoute.NOT_ALLOWED else GpsSession.NoRoute.STOPPED,
                                )
                            }
                        }
                    } else {
                        GpsSession.workoutsLog = null   // route finished: drop the test-mode sink
                        if ((workoutAtAdmission || currentServiceState().hasLocationType) && !StrapResume.eligible(app)) {
                            dispatchServiceEvent(if (StrapResume.ownerStopped(app)) ServiceInput.UserStopRequested
                                else ServiceInput.BackgroundToggleChanged(false))
                            stopForegroundAndSelf()
                            return@collect
                        }
                        val demo = dispatchServiceEvent(ServiceInput.WorkoutLocationStopped)
                        if (demo is ServiceDecision.PromoteForeground) {
                            startForegroundCompat(demo.includeLocation)
                        }
                    }
                }
        }

        // Smart alarm light-sleep watcher (#207). Live HR samples count only inside
        // [deadline - window - 30 min, deadline] (SmartWake.phase): the pre-window learns the trough, the window may
        // move the GUARANTEED alarm earlier once per schedule (persisted, so a restart cannot do it twice), and a
        // perfectly still wrist vetoes an HR-only rise. The scheduler clamps any move into the window and can never
        // push it later or cancel it; the AlarmManager deadline is independent of this collector, so if the
        // service is not running the hard deadline still fires.
        alarmJob?.cancel()
        alarmJob = scope.launch {
            val store = SmartAlarmStore.from(this@WhoopConnectionService)
            // T1-7: gate on reactive SmartAlarmSchedule (enabled + deadlineMs > 0) with
            // distinctUntilChanged so the collector stays completely dormant when Smart Alarm is
            // disabled instead of polling SharedPreferences at 1 Hz.
            store.observeSchedule().collectLatest { schedule ->
                if (!schedule.isArmed) {
                    // Disarmed while we were inside the window. SmartAlarmReceiver zeroes the
                    // edges before re-arming, and an explicit disable zeroes them for good, so
                    // without this the end-of-window line is simply lost — and a window line with
                    // no end line is documented to mean the HR stream stopped, which would be the
                    // wrong reading. Log it here so every opened window closes with a line.
                    if (inAlarmWindow) {
                        ble.externalLog(
                            "Smart alarm: wake window ended (alarm no longer armed), detector " +
                                "${if (sleepWatcher.hasFired) "fired" else "never fired"} - " +
                                "${sleepWatcher.trough?.let { "trough $it bpm" } ?: "trough never established"} " +
                                "from ${sleepWatcher.samples} readings",
                        )
                    }
                    inAlarmWindow = false
                    return@collectLatest
                }
                // Event-driven: each HR sample re-reads the wall clock, so no timer can stall in deep sleep. Samples
                // before the pre-window are dropped; the first one inside it starts a fresh night.
                var opened = false
                ble.heartArrivals
                    .filter { it.bpm != null }
                    .conflate()
                    .takeWhile { SmartWake.phase(schedule, System.currentTimeMillis()) != SmartWake.Phase.PAST }
                    .collect {
                        val now = System.currentTimeMillis()
                        if (SmartWake.phase(schedule, now) == SmartWake.Phase.DORMANT) return@collect
                        // 0 is no sample to the detector: the strap is off the wrist, or the reading was old when this ran.
                        val hr = withContext(Dispatchers.IO) { ble.liveBpm() } ?: 0
                        if (!opened) {
                            opened = true
                            sleepWatcher.reset()
                            loggedAlarmWindowHr = false
                        }
                        if (SmartWake.phase(schedule, now) == SmartWake.Phase.WINDOW) {
                            // #1858: the alarm package had no logging at all, so "the smart alarm never works"
                            // could not be told apart from "nothing was streaming all night" — the two need
                            // opposite fixes. These lines are diagnostics ONLY.
                            //
                            // Reading an exported log. It takes BOTH the window line and the end line, because
                            // the end line carries the sample count and only that separates a detector that
                            // declined to fire from a stream that stopped underneath it:
                            //
                            //   window + advance                  -> worked
                            //   window + end (no fire, samples n) -> HR flowed all window and it still never
                            //                                        fired: the detector's own defect
                            //   window, NO end line               -> the stream stopped before the window ended
                            //                                        (no post-deadline sample to log on)
                            //   no window + end (samples 0)       -> nothing streamed inside the window at all
                            //   neither line                      -> the collector never ran in-window: the
                            //                                        service was down, or the alarm was off
                            inAlarmWindow = true
                            if (hr > 0 && !loggedAlarmWindowHr) {
                                loggedAlarmWindowHr = true
                                store.noteLiveHr(schedule.deadlineMs, (application as NoopApplication).activeDeviceId)
                                val mins = (schedule.deadlineMs - now) / 60_000L
                                ble.externalLog("Smart alarm: in wake window with live HR $hr bpm, deadline in $mins min")
                            }
                        }
                        val alreadyAdvanced = store.advancedDeadlineMs == schedule.deadlineMs
                        when (val step = SmartWake.onSample(schedule, now, hr, sleepWatcher, alreadyAdvanced) { motionAt(now) }) {
                            SmartWake.Step.Quiet -> Unit
                            is SmartWake.Step.Declined -> ble.externalLog(
                                "Smart alarm: detector fired at HR $hr bpm but " +
                                    if (step.alreadyAdvanced) "this schedule was already advanced" else "a still wrist vetoed it",
                            )
                            is SmartWake.Step.Advance -> {
                                // advanceTo() returns silently when the OS will not honour an exact alarm (the
                                // API 31+ permission can be revoked AFTER the alarm was armed, leaving a
                                // deadline that can never be moved). Claiming "advancing" would then assert
                                // something this line cannot attribute - and that is precisely the case someone
                                // reading the log would be hunting. State the request and the permission apart.
                                val permitted = SmartAlarmScheduler.canScheduleExact(this@WhoopConnectionService)
                                ble.externalLog(
                                    "Smart alarm: detector fired, asking to advance the wake - HR $hr bpm vs " +
                                        "trough ${sleepWatcher.trough} after ${sleepWatcher.samples} readings, motion ${step.motion}" +
                                        if (permitted) "" else " - IGNORED, exact alarms are not permitted",
                                )
                                if (permitted) {
                                    store.markAdvanced(schedule.deadlineMs, step.riseBpm, step.motion == SmartWake.Motion.CONFIRM)
                                    SmartAlarmScheduler.advanceTo(this@WhoopConnectionService, store, step.atMs)
                                }
                            }
                        }
                    }
                if (inAlarmWindow) {
                    ble.externalLog(
                        "Smart alarm: wake window ended, detector ${if (sleepWatcher.hasFired) "fired" else "never fired"} " +
                            "- ${sleepWatcher.trough?.let { "trough $it bpm" } ?: "trough never established"} " +
                            "from ${sleepWatcher.samples} readings",
                    )
                }
                inAlarmWindow = false
            }
        }
    }

    /**
     * The logical day and the calendar day, again whenever one of them turns. With the strap out of reach nothing else
     * wakes the collector, and yesterday's Recovery would stay in the notification. The phone sends its minute tick only
     * while it is awake, and at once when it wakes.
     */
    private fun dayTurns(): Flow<Pair<String, String>> = callbackFlow {
        fun keys() = com.noop.domain.GooseSessionClocks.current().capture().let {
            it.logicalDay.toString() to it.instant.atZone(it.zone).toLocalDate().toString()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { trySend(keys()) }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        trySend(keys())
        runCatching {
            ContextCompat.registerReceiver(this@WhoopConnectionService, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        awaitClose { runCatching { unregisterReceiver(receiver) } }
    }.distinctUntilChanged()

    private fun startForegroundCompat(tracking: Boolean): Boolean = synchronized(Companion) {
        startForegroundCompat(tracking, ble.state.value, lastNotificationKey?.recovery?.toDouble(),
            ble.strapOperationalTruth.value)
    }

    /** Promote to the foreground. Returns false (rather than throwing) if the platform refuses. When
     *  [tracking] a GPS workout we add the location FGS type — Android 14+ requires it for a service
     *  that reads location in the background (the manifest declares `connectedDevice|location`). */
    private fun startForegroundCompat(
        tracking: Boolean,
        state: LiveState,
        recoveryPct: Double?,
        truth: StrapOperationalTruth.Status,
    ): Boolean {
        val type =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val locationType = if (tracking) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or locationType
            } else {
                0
            }
        val promoted = StrapResume.startOrDefer(this, "promotion") {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(state, recoveryPct, truth), type)
        }
        // Android checks the service record on the promotion attempt, independently of queued starts.
        foregroundRecord = if (promoted) ForegroundRecord.Promoted else ForegroundRecord.Stopped
        if (promoted) {
            lastNotificationKey = StrapNotificationKey.from(state, truth, recoveryPct, resources.configuration.locales[0].toLanguageTag())
        } else {
            dispatchServiceEvent(ServiceInput.ForegroundPromotionFailed)
            // The service ends here, and with it the only place that records the route of a workout.
            GpsSession.noRoute(GpsSession.NoRoute.STOPPED)
            stopForegroundAndSelf()
        }
        return promoted
    }

    /** Signature of the fields the notification actually renders (#216). The live HR stream emits ~1 Hz
     *  but the notification no longer shows BPM, so we only re-post when one of THESE changes — turning
     *  a per-beat wakeup into a handful of updates a day. */
    @Volatile private var lastNotificationKey: StrapNotificationKey? = null

    private suspend fun postNotification(
        charging: Boolean?,
        batteryPctRounded: Int?,
        recoveryRounded: Int?,
        truth: StrapOperationalTruth.Status,
    ) {
        val key = StrapNotificationKey(
            truth = truth,
            charging = charging,
            battery = batteryPctRounded,
            recovery = recoveryRounded,
            locale = resources.configuration.locales[0].toLanguageTag(),
        )
        if (key == lastNotificationKey) return
        val context = currentCoroutineContext()
        runCatchingCancellable {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = buildNotification(batteryPctRounded, recoveryRounded, truth)
            // Order the post with foreground promotion/removal; do not hold this monitor for analytics.
            synchronized(Companion) {
                if (foregroundRecord != ForegroundRecord.Promoted || key == lastNotificationKey) return
                context.ensureActive()
                mgr.notify(NOTIF_ID, notification)
                lastNotificationKey = key
            }
        }
    }

    private fun buildNotification(
        state: LiveState,
        recoveryPct: Double?,
        truth: StrapOperationalTruth.Status = ble.strapOperationalTruth.value,
    ): Notification = buildNotification(state.batteryNow?.roundToInt(), recoveryPct?.roundToInt(), truth)

    private fun buildNotification(
        batteryPctRounded: Int?,
        recoveryRounded: Int?,
        truth: StrapOperationalTruth.Status,
    ): Notification {
        // #216: deliberately NO live BPM in the title. A per-beat-changing notification forces the
        // foreground service to re-post (and wake the device) ~once a second all day, which is a real
        // battery cost for a number nobody reads off the lock screen. The title now reflects only the
        // connection / sync state, which changes rarely — see postNotification's dedup.
        val title = when (truth) {
            StrapOperationalTruth.Status.DISCONNECTED -> getString(R.string.fgs_title_reconnecting)
            StrapOperationalTruth.Status.SYNCING -> getString(R.string.fgs_title_syncing)
            StrapOperationalTruth.Status.READY -> getString(R.string.fgs_title_connected)
            else -> truth.badge
        }
        val detail = buildList {
            add(truth.reason)
            recoveryRounded?.let { add(getString(R.string.fgs_detail_recovery, it)) }
            batteryPctRounded?.let { add(getString(R.string.fgs_detail_battery, it)) }
        }.joinToString("  ·  ")

        val openApp = PendingIntent.getActivity(
            this,
            0,
            appLaunchIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAction = PendingIntent.getService(
            this,
            1,
            Intent(this, WhoopConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_goose)
            .setColor(com.noop.notif.gooseNotifAccentColor(this))
            .setContentTitle(title)
            .setContentText(detail)
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.fgs_action_disconnect), stopAction)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    /**
     * Refresh [habitualMidsleepCache], at most hourly. `WhoopRepository.habitualMidsleepSec` reads the
     * WHOLE sleep history (both source namespaces, de-duplicated) and the learned value moves on a
     * timescale of WEEKS, so recomputing it on every ~8-minute battery reading would be a large read
     * for a number that cannot have changed. The timestamp advances BEFORE the read, so a failing read
     * cannot spin the throttle. Mirrors the iOS/macOS `AppModel.refreshHabitualMidsleep` cache.
     */
    private suspend fun refreshHabitualMidsleep() {
        val now = System.currentTimeMillis()
        if (habitualMidsleepCachedAtMs != 0L && now - habitualMidsleepCachedAtMs < 3_600_000L) return
        habitualMidsleepCachedAtMs = now
        // Thread the ACTIVE strap id so the learner unions active + canonical nights (#814/#1008),
        // exactly as SleepScreen does; the repository resolves the canonical sibling internally.
        habitualMidsleepCache = runCatchingCancellable {
            repo.habitualMidsleepSec((application as NoopApplication).activeDeviceId)?.toInt()
        }.getOrNull()
    }

    /**
     * Local time-of-day in seconds, [0, 86400) — the clock the night-guard's bedtime window is in.
     * Reads the CURRENT zone, so a traveller's window follows them rather than sticking to home time.
     * Twin of the Swift `AppModel.localSecOfDayNow`.
     */
    private fun localSecOfDayNow(now: java.time.LocalTime = java.time.LocalTime.now()): Int =
        now.toSecondOfDay()

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        // Defensive: channel creation can throw on some OEM ROMs / under memory pressure; never let
        // that crash onStartCommand (it would take the FGS — and the connection — down with it).
        runCatching {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Deliberately NOT skipping when the channel already exists. createNotificationChannel is
            // idempotent and updates the name/description of an existing channel, which is the only way
            // those follow a language change — they are set once at creation and are user-visible in
            // system Settings, so an early return here left them in the install-time language forever.
            // Everything else about the channel is unchanged, and importance/sound are not re-applied
            // by the OS once a user has adjusted them.
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.fgs_channel_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        synchronized(Companion) {
            notifyJob?.cancel()
            if (foregroundRecord == ForegroundRecord.Promoted) foregroundRecord = ForegroundRecord.Stopped
        }
        resumeLaunchPending.set(false)
        (application as NoopApplication).radioObserver.stopServiceOnLoss = null
        dispatchServiceEvent(ServiceInput.ServiceDestroyed)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** How often this service rescores the widget's stress curve. Matched to the curve's own
         *  half-hour resolution and to the in-app analytics cadence, not to the live HR stream that
         *  drives the collector it sits in. */
        private val STRESS_RESCORE_INTERVAL_MS = StressWidgetProducer.RESCORE_INTERVAL_MS

        private val resumeLaunchPending = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val CHANNEL_ID = "noop_strap_connection"
        private const val NOTIF_ID = 4201
        const val ACTION_STOP = "com.noop.ble.action.STOP_CONNECTION"

        /**
         * Promote the process to the foreground so the strap stays connected. Safe to call when
         * already running. MUST be called from a foreground context (we call it from connect / the
         * Settings toggle) to satisfy Android 12+'s background-start rule. Defensive: any failure is
         * swallowed so it can never break the core connect flow.
         */
        private val _serviceActive = MutableStateFlow(false)
        /** True while [WhoopConnectionService] is actively holding a foreground BLE connection. */
        val serviceActive: StateFlow<Boolean> = _serviceActive

        /** True when the device has a Bluetooth adapter and it is currently enabled. */
        fun isBluetoothEnabled(context: Context): Boolean =
            runCatching {
                (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                    ?.adapter?.isEnabled == true
            }.getOrDefault(false)

        /** Pure policy for radio-off teardown: release the FGS on TURNING_OFF or OFF (`SM-04`). */
        internal fun shouldStopServiceForBluetoothState(adapterState: Int): Boolean =
            StrapControl.shouldStopForBluetoothState(adapterState)

        private const val EXTRA_RESTORE_ADDRESS = "restorePeripheralId"
        private const val EXTRA_RESTORE_DEVICE = "restoreDeviceId"

        private const val EXTRA_LAUNCH_ID = "foregroundLaunchId"
        // Guarded by the companion monitor across platform launch, promotion and direct stop.
        private var nextLaunchId = 0L
        private var latestQueuedLaunch = 0L
        private enum class ForegroundRecord { Stopped, AwaitingInitialPromotion, Promoted }
        private var foregroundRecord = ForegroundRecord.Stopped
        private val awaitingInitialPromotion: Boolean get() = foregroundRecord == ForegroundRecord.AwaitingInitialPromotion
        private var stopThroughLaunch = 0L

        @Synchronized fun start(context: Context, restore: Boolean = false) {
            // The service holds the user's strap, in the user's own process. The sample neither starts it nor stops it.
            if (inSample()) return
            val workout = GpsSession.state.value.active
            if (StrapResume.ownerStopped(context) && (restore || !workout)) return
            val bgAllowed = NoopPrefs.backgroundConnection(context) || workout
            // The route of a GPS workout is recorded here too, and it needs no Bluetooth.
            if (!StrapControl.canStartService(bgEnabled = bgAllowed, btEnabled = isBluetoothEnabled(context), workout = workout)) {
                return
            }
            val ticket = StrapResume.ticket(context) ?: if (workout && !restore) 0L else return
            val resume = restore || (!workout && StrapResume.pending(context))
            if (resume && !resumeLaunchPending.compareAndSet(false, true)) return
            val launchId = ++nextLaunchId
            val launched = StrapResume.startOrDefer(context, "launch") {
                ContextCompat.startForegroundService(context, Intent(context, WhoopConnectionService::class.java).apply {
                    putExtra(EXTRA_LAUNCH_ID, launchId)
                    putExtra(StrapResume.TICKET, ticket)
                    if (resume) {
                        action = StrapResume.ACTION
                        val app = context as? NoopApplication ?: context.applicationContext as NoopApplication
                        val selection = app.startupIdentity.snapshot()
                        putExtra(EXTRA_RESTORE_DEVICE, selection?.activeDeviceId)
                        putExtra(EXTRA_RESTORE_ADDRESS, selection?.activePeripheralId)
                    }
                })
            }
            if (!launched) resumeLaunchPending.set(false)
            else {
                if (foregroundRecord == ForegroundRecord.Stopped) foregroundRecord = ForegroundRecord.AwaitingInitialPromotion
                latestQueuedLaunch = launchId
            }
        }

        private fun deferStopUntilPromotion(): Boolean {
            stopThroughLaunch = nextLaunchId
            if (awaitingInitialPromotion) return true
            foregroundRecord = ForegroundRecord.Stopped
            latestQueuedLaunch = 0
            return false
        }

        /** Drop the foreground promotion. The connection itself is torn down by the caller. */
        @Synchronized fun stop(context: Context) {
            if (inSample()) return
            resumeLaunchPending.set(false)
            _serviceActive.value = false
            if (deferStopUntilPromotion()) return
            runCatching { context.stopService(Intent(context, WhoopConnectionService::class.java)) }
        }
    }
}
