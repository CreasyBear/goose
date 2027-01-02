package com.noop.ui.device

import com.noop.domain.GooseSessionClocks
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntRect
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.CrashCapture
import com.noop.CrashLog
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.hidesDoseNames
import com.noop.biohack.format.needsScreenLock
import com.noop.biohack.format.notSavedThere
import com.noop.biohack.format.opensWithScreenLock
import com.noop.biohack.format.quietOnSilent
import com.noop.biohack.format.savedThere
import com.noop.biohack.format.strapAndItsLogs
import com.noop.biohack.format.whatVibrates
import com.noop.biohack.format.whereDaysComeFrom
import com.noop.ble.BackgroundHealth
import com.noop.data.BackupSyncPrefs
import com.noop.domain.LogicalDay
import com.noop.domain.logicalDayNow
import com.noop.food.FoodDataPrefs
import com.noop.ingest.FoodHealthConnect
import com.noop.ingest.HealthConnectGroup
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.HealthConnectSaves
import com.noop.ingest.HealthConnectShare
import com.noop.ingest.HealthConnectWriter
import com.noop.notif.DoseDueNotifier
import com.noop.notif.DoseNoticeReach
import com.noop.prefs.NoopPrefs
import com.noop.prefs.NotifPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.DoseReminderSettings
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMenu
import com.noop.ui.designsystem.components.GooseMenuRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSettingsSection
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.gooseMenuAnchor
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseLoopPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the phone itself allows. The user changes it outside the app, so it is read again whenever the page comes back. */
private data class PhoneSays(val limitsGoose: Boolean = false, val doseNotices: DoseNoticeReach = DoseNoticeReach.Reaches)

/**
 * Settings: choices about the app, and the way to the pages with more of them. The twin of `DayReviewAndSettingsScreen.swift`.
 *
 * What needs something outside the app is there in the sample and does not work. Its row asks [inSample] before it asks the phone,
 * and says [NOT_IN_SAMPLE].
 */
@Composable
fun GooseSettingsScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDataSources: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onOpenWristAlerts: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val phone by produceState(PhoneSays(), resumes) {
        if (!inSample()) {
            value = withContext(Dispatchers.IO) {
                PhoneSays(BackgroundHealth.restrictions(context).needsAttention, DoseDueNotifier.reach(context))
            }
        }
    }
    GooseSettingsPage(
        header = GooseHeader(title = "Settings", back = GooseAction("Back", run = onBack)),
        sections = listOf(
            GooseSettingsSection("Units") { UnitRows() },
            GooseSettingsSection("Your day") { DayStartsRow() },
            GooseSettingsSection("Display") { DisplayRows() },
            GooseSettingsSection("Sound and touch") { SoundRow() },
            GooseSettingsSection("Privacy") { PrivacyRow(resumes) },
            GooseSettingsSection("Alerts") {
                if (inSample()) {
                    NotInSampleRows("Wake alarm", "Wrist alerts", "Reminders", "Health and strap alerts")
                } else {
                    AlertRows(viewModel, phone.doseNotices, resumes, { resumes++ }, onOpenWristAlerts)
                }
            },
            GooseSettingsSection("Connections") {
                if (inSample()) {
                    NotInSampleRows("Stay connected in the background", "Data sources", "Save to Health Connect")
                } else {
                    ConnectionRows(viewModel, phone.limitsGoose, resumes, onOpenDataSources)
                }
            },
            GooseSettingsSection("If something goes wrong") {
                // No crash is caught in the sample, and nothing in it can turn Safe mode on. A backup is made of the user's own data, and
                // Diagnostics is about this phone and hands files on.
                if (inSample()) {
                    NotInSampleRows("Safe mode", "Crash logs", "Backup", "Diagnostics")
                } else {
                    CrashRows(onOpenBackupSync, onOpenDiagnostics)
                    WayOutRows(onOpenBackupSync, onOpenDiagnostics)
                }
            },
        ),
    )
}

/** When a day starts. Settings and Profile both show it, and nothing changes it. */
@Composable
internal fun DayStartsRow() = GooseListRow(
    title = "Day starts",
    kind = GooseRowKind.Fact(GooseFormatter.time(minutesAfterMidnight = LogicalDay.DEFAULT_ROLLOVER_HOUR * 60)),
    detail = "Entries after midnight stay with the day before",
)

/** What is not as the row above it says, and the way to put it right. With [opensPage] that is a place outside Goose. */
private class Trouble(val text: String, val retry: GooseAction, val opensPage: Boolean = false)

/** The phone does not let the work of a row through. It asks only once or twice, so [allow] opens its settings. */
private fun notAllowed(text: String, spoken: String, allow: () -> Unit) =
    Trouble(text, GooseAction("Allow", spoken = spoken, run = allow), opensPage = true)

@Composable
private fun SwitchRow(title: String, detail: String, isOn: Boolean, trouble: Trouble? = null, change: (Boolean) -> Unit) =
    GooseListRow(
        title = title, kind = GooseRowKind.Toggle(isOn, change), detail = detail,
        problem = trouble?.text, retry = trouble?.retry, retryOpensPage = trouble?.opensPage == true,
    )

private fun onOrOff(on: Boolean) = if (on) "On" else "Off"

/** Rows that need the phone, as they stand in the sample. */
@Composable
private fun NotInSampleRows(vararg titles: String) =
    titles.forEach { GooseListRow(title = it, kind = GooseRowKind.NotYet(NOT_IN_SAMPLE)) }

// Units

private enum class UnitRow { Measurements, Temperature }

@Composable
private fun UnitRows() {
    val context = LocalContext.current
    var system by remember { mutableStateOf(UnitPrefs.system(context)) }
    // Follows the measurements until the user chooses one of its own.
    var temperature by remember { mutableStateOf(UnitPrefs.temperature(context)) }
    var menu by remember { mutableStateOf<UnitRow?>(null) }
    var measurementsRow by remember { mutableStateOf(IntRect.Zero) }
    var temperatureRow by remember { mutableStateOf(IntRect.Zero) }

    fun name(unit: UnitSystem) = if (unit == UnitSystem.METRIC) "Metric" else "Imperial"
    fun name(unit: TemperatureUnit) = if (unit == TemperatureUnit.CELSIUS) "Celsius" else "Fahrenheit"

    GooseListRow(
        title = "Measurements", kind = GooseRowKind.Link(name(system)),
        modifier = Modifier.gooseMenuAnchor { measurementsRow = it }, open = { menu = UnitRow.Measurements },
    )
    GooseListRow(
        title = "Temperature", kind = GooseRowKind.Link(name(temperature)),
        modifier = Modifier.gooseMenuAnchor { temperatureRow = it }, open = { menu = UnitRow.Temperature },
    )
    when (menu) {
        UnitRow.Measurements -> GooseMenu(
            rows = UnitSystem.entries.map {
                GooseMenuRow(
                    it.raw, name(it), chosen = it == system,
                    detail = if (it == UnitSystem.METRIC) "kg, cm and km" else "lb, feet and miles",
                )
            },
            anchor = measurementsRow,
            select = { raw ->
                NoopPrefs.setUnitSystem(context, UnitSystem.fromRaw(raw))
                system = UnitPrefs.system(context)
                temperature = UnitPrefs.temperature(context)
            },
            dismiss = { menu = null },
        )
        UnitRow.Temperature -> GooseMenu(
            rows = TemperatureUnit.entries.map { GooseMenuRow(it.raw, name(it), chosen = it == temperature) },
            anchor = temperatureRow,
            select = { raw ->
                NoopPrefs.setTemperatureUnit(context, TemperatureUnit.fromRaw(raw))
                temperature = UnitPrefs.temperature(context)
            },
            dismiss = { menu = null },
        )
        null -> Unit
    }
}

// Display, sound and touch

@Composable
private fun DisplayRows() {
    val context = LocalContext.current
    var dots by remember { mutableStateOf(!NoopPrefs.numeralStyleTabular(context)) }
    var contrast by remember { mutableStateOf(NoopPrefs.highContrast(context)) }
    val companion by rememberCompanion()
    var oneColour by remember { mutableStateOf(NoopPrefs.gooseTwinMono1Bit(context)) }

    SwitchRow("Dot-matrix figures", "Off shows plain numerals", dots) {
        dots = it
        NoopPrefs.setNumeralStyleTabular(context, !it)
    }
    SwitchRow("High contrast", "Brighter text and lines", contrast) {
        contrast = it
        NoopPrefs.setHighContrast(context, it)
    }
    if (companion) {
        SwitchRow("One-colour goose", "Draws the goose in white only", oneColour) {
            oneColour = it
            NoopPrefs.setGooseTwinMono1Bit(context, it)
        }
    } else {
        GooseListRow(title = "One-colour goose", kind = GooseRowKind.NotYet(NEEDS_COMPANION))
    }
    SwitchRow("Silly Goose companion", "The goose lives in the dial on Today", companion) { NoopPrefs.setGooseTwinEnabled(context, it) }
}

@Composable
private fun SoundRow() {
    val context = LocalContext.current
    val sounds by remember(context) { NoopPrefs.gooseTwinSoundEnabledFlow(context) }
        .collectAsStateWithLifecycle(NoopPrefs.gooseTwinSoundEnabled(context))
    val vibration by remember(context) { NoopPrefs.vibrationEnabledFlow(context) }
        .collectAsStateWithLifecycle(NoopPrefs.vibrationEnabled(context))
    SwitchRow("Sounds", GooseFormatter.quietOnSilent, sounds) {
        NoopPrefs.setGooseTwinSoundEnabled(context, it)
    }
    SwitchRow("Vibration", GooseFormatter.whatVibrates, vibration) {
        NoopPrefs.setVibrationEnabled(context, it)
    }
}

private const val NEEDS_COMPANION = "Needs the Silly Goose companion"

@Composable
private fun rememberCompanion() = LocalContext.current.let { context ->
    remember(context) { NoopPrefs.gooseTwinEnabledFlow(context) }.collectAsStateWithLifecycle(NoopPrefs.gooseTwinEnabled(context))
}

// Privacy

@Composable
private fun PrivacyRow(resumes: Int) {
    val context = LocalContext.current
    // Names are hidden in widgets and notices, the lock is the phone's, and the page about health data is outside the sample. Each of
    // them would do nothing there.
    if (inSample()) {
        NotInSampleRows("Hide dose names", "App lock", "Health data")
    } else {
        var hidden by remember(resumes) { mutableStateOf(DoseLoopPrefs.hideCompoundNames(context)) }
        SwitchRow("Hide dose names", GooseFormatter.hidesDoseNames(alerts = true), hidden) {
            hidden = it
            DoseDueLoop.setHideNames(context, it)
        }
        val lock = (context.findComponentActivity() as? com.noop.ui.MainActivity)?.appLock
        var enabled by remember(resumes) { mutableStateOf(NoopPrefs.appLock(context)) }
        if (lock != null && lock.available) {
            SwitchRow("App lock", GooseFormatter.opensWithScreenLock, enabled) { enabled = lock.setEnabled(it) }
        } else {
            GooseListRow(
                title = "App lock", kind = GooseRowKind.Link(GooseFormatter.needsScreenLock),
                open = { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) },
            )
        }
        GooseListRow(
            title = "Health data", kind = GooseRowKind.Link(), detail = "Stays on this phone",
            open = { context.startActivity(Intent(context, GooseSettingsHealthConnectPrivacyActivity::class.java)) },
        )
    }
}

// Alerts

@Composable
private fun AlertRows(
    viewModel: AppViewModel,
    doseNotices: DoseNoticeReach,
    resumes: Int,
    recheck: () -> Unit,
    openWristAlerts: () -> Unit,
) {
    val context = LocalContext.current
    val phoneAlarm by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val wakeTime by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val strapAlarm = rememberStrapAlarm(viewModel)
    val strap by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val wristAlerts = remember(resumes) { NotifPrefs.getBool(context, NotifPrefs.MASTER, false) }
    var reminders by remember { mutableStateOf(DoseLoopPrefs.reminders(context)) }
    var showsReminders by rememberSaveable { mutableStateOf(false) }
    var healthAlerts by remember { mutableStateOf(NoopPrefs.illnessWatch(context) || NoopPrefs.batteryAlerts(context)) }
    val showsNotifications = doseNotices != DoseNoticeReach.AppIsOff
    // While the phone asks, nothing was refused yet.
    var asking by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Once granted it stands until the phone was read again below, or the line would show for a moment.
        if (!granted) asking = false
        recheck()
    }
    LaunchedEffect(showsNotifications) { if (showsNotifications) asking = false }

    GooseListRow(
        title = "Wake alarm", detail = "The days and how it wakes you", open = openWristAlerts,
        // How the strap's stands comes from the strap, and else the phone's time.
        kind = GooseRowKind.Link(if (!strapAlarm.isOff) strapAlarm.value else if (phoneAlarm) GooseFormatter.time(wakeTime) else "Off"),
    )
    if (strap.paired) {
        GooseListRow(
            title = "Wrist alerts", kind = GooseRowKind.Link(onOrOff(wristAlerts)),
            detail = "The strap buzzes for calls and more", open = openWristAlerts,
        )
    } else {
        GooseListRow(title = "Wrist alerts", kind = GooseRowKind.NotYet("Needs a strap"))
    }
    val noReminders = remindersDoNotShow(doseNotices)?.let { text -> notAllowed(text, "Allow notifications") { openNotificationSettings(context) } }?.takeIf { reminders }
    GooseListRow(
        title = "Reminders", kind = GooseRowKind.Link(onOrOff(reminders)), detail = "When a dose is due",
        problem = noReminders?.text, retry = noReminders?.retry, retryOpensPage = true, open = { showsReminders = true },
    )
    val noAlerts = notAllowed("Alerts do not show. Notifications are off for Goose.", "Allow notifications") {
        openNotificationSettings(context)
    }
    SwitchRow(
        "Health and strap alerts", "Signs of illness, and the strap's battery", healthAlerts,
        noAlerts.takeIf { healthAlerts && !showsNotifications && !asking },
    ) { on ->
        healthAlerts = on
        viewModel.setIllnessWatchEnabled(on)
        viewModel.setBatteryAlertsEnabled(on)
        // Asked at the tap: the page may not have heard from the phone yet.
        if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && DoseDueNotifier.reach(context) == DoseNoticeReach.AppIsOff) {
            asking = true
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    if (showsReminders) {
        DoseReminderSettings(onDismiss = {
            showsReminders = false
            reminders = DoseLoopPrefs.reminders(context)
            recheck()
        })
    }
}

internal fun openNotificationSettings(context: Context) {
    val page = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    runCatching { context.startActivity(page) }.onFailure {
        runCatching { context.startActivity(BackgroundHealth.appBatterySettingsIntent(context)) }
    }
}

// Connections

@Composable
private fun ConnectionRows(
    viewModel: AppViewModel,
    limitsGoose: Boolean,
    resumes: Int,
    openDataSources: () -> Unit,
) {
    val context = LocalContext.current
    var staysConnected by remember { mutableStateOf(NoopPrefs.backgroundConnection(context)) }
    SwitchRow("Stay connected in the background", "Keeps syncing while the app is closed", staysConnected) {
        staysConnected = it
        viewModel.setBackgroundConnection(it)
    }
    if (limitsGoose) {
        GooseListRow(
            title = "Battery limits", kind = GooseRowKind.Link(), detail = "This phone may stop Goose in the background",
            open = { openOsReadinessFix(context) },
        )
    }
    GooseListRow(
        title = "Data sources", kind = GooseRowKind.Link(), detail = GooseFormatter.whereDaysComeFrom, open = openDataSources,
    )
    if (remember(context) { HealthConnectImporter.sdkStatus(context) } == HealthConnectClient.SDK_AVAILABLE) {
        HealthConnectRow(viewModel, resumes)
    } else {
        GooseListRow(title = "Save to Health Connect", kind = GooseRowKind.NotYet("Needs Health Connect"))
    }
}

/** How far turning Health Connect on has come: what is allowed is being read, the dialog is open, or it has closed. */
private enum class TurningOn { Asks, AtHealthConnect, Answered }

private fun nameOf(group: HealthConnectGroup) = when (group) {
    HealthConnectGroup.Recovery -> "recovery"
    HealthConnectGroup.Sleep -> "sleep"
    HealthConnectGroup.Workouts -> "workouts"
    HealthConnectGroup.Vo2Max -> "VO2 max"
    HealthConnectGroup.Meals -> "logged meals"
}

/** What is left out of a group that goes only in part. */
private fun restOf(group: HealthConnectGroup) =
    if (group == HealthConnectGroup.Workouts) "the distance of workouts" else "some of ${nameOf(group)}"

/** The line under the name: what goes out now, or what would while nothing does. */
internal fun healthConnectDetail(saves: HealthConnectSaves): String = GooseFormatter.savedThere(
    // VO2 max is named when it goes. It is not promised, because Goose asks for it only once.
    saves.going.ifEmpty { HealthConnectGroup.entries - HealthConnectGroup.Vo2Max }.map(::nameOf),
)

/**
 * What is switched on and held back, or null. While nothing goes out the switch is off and says so itself, unless the user switched
 * something on: [refused] just now, or the body before. The meals' setting is on from the start, so it alone is no reason for a line.
 */
internal fun healthConnectProblem(saves: HealthConnectSaves, refused: Boolean): String? {
    if (!saves.goesOut) return GooseFormatter.notSavedThere(emptyList(), "Health Connect").takeIf { refused || saves.bodyIsOn }
    val missing = saves.heldBack(HealthConnectShare.NotAllowed).map(::nameOf) + saves.heldBack(HealthConnectShare.Part).map(::restOf)
    return if (missing.isEmpty()) null else GooseFormatter.notSavedThere(missing, "Health Connect")
}

/**
 * One switch over the two settings that the writers read. What goes out now is one answer, [HealthConnectSaves]: the switch is on while
 * anything can, and the line under its name and the one that says what is wrong read the same answer.
 *
 * It is made in one place, the effect below, from what Health Connect allows and from the settings as they are after that read. A tap in
 * the meantime starts a new read, and the older one changes nothing. Without an answer the tap stands, and the next read goes on with it.
 */
@Composable
private fun HealthConnectRow(viewModel: AppViewModel, resumes: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val food = remember(context) { FoodDataPrefs(context) }
    val lastWrite by viewModel.hcWritebackStatus.collectAsStateWithLifecycle()
    // Null until the first answer.
    var saves by remember { mutableStateOf<HealthConnectSaves?>(null) }
    var gaveNoAnswer by remember { mutableStateOf(false) }
    var turning by rememberSaveable { mutableStateOf<TurningOn?>(null) }
    var refused by rememberSaveable { mutableStateOf(false) }
    var reads by remember { mutableIntStateOf(0) }

    // Observe meal write-back changes made on FoodSettingsPage (`DC-P3FBW-177`) while body write-back stays distinct.
    DisposableEffect(context) {
        val prefs = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == FoodHealthConnect.PREF_WRITE) reads++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun set(body: Boolean, meals: Boolean) {
        viewModel.setHcWriteback(body)
        food.writeHealth = meals
        scope.launch { com.noop.syncMealWriteBackPreference(context, meals) }
    }

    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        // The dialog names only what it asked about, so the answer is read again as a whole.
        if (turning == TurningOn.AtHealthConnect) turning = TurningOn.Answered
    }

    LaunchedEffect(resumes, reads, turning) {
        val step = turning
        val allowed = HealthConnectSaves.allowed(context)
        // Nothing waits from here on.
        if (turning != step) return@LaunchedEffect
        if (allowed != null) {
            val could = HealthConnectSaves.of(bodyIsOn = true, mealsAreOn = true, allowed)
            val missing = if (step == TurningOn.Asks) missingForAll(context, allowed) else emptySet()
            if (missing.isNotEmpty()) {
                turning = TurningOn.AtHealthConnect
                NoopPrefs.setHcVo2MaxAsked(context, true)
                NoopPrefs.setHcRouteAsked(context, true)
                ask.launch(missing)
            } else if (step == TurningOn.Asks || step == TurningOn.Answered) {
                turning = null
                set(could.bodyGoesOut, could[HealthConnectGroup.Meals].goesOut)
                refused = !could.goesOut
                if (could.bodyGoesOut) viewModel.writebackHealthConnectNow()
            }
            if (could.goesOut) refused = false
        }
        gaveNoAnswer = allowed == null
        saves = HealthConnectSaves.of(context, allowed)
        viewModel.refreshHcWritebackStatus()
    }

    val now = saves ?: return GooseListRow(title = "Save to Health Connect", kind = GooseRowKind.Reading(GooseShown.Loading))
    val problem = healthConnectProblem(now, refused)
    SwitchRow(
        "Save to Health Connect",
        healthConnectDetail(now),
        now.goesOut,
        when {
            gaveNoAnswer -> Trouble("Health Connect did not answer, so this can be out of date.", GooseAction("Try again") { reads++ })
            problem != null -> notAllowed(problem, "Allow in Health Connect") {
                runCatching { context.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) }
            }
            now.bodyGoesOut && lastWrite.code !in setOf("", NoopPrefs.HC_WB_OK) ->
                Trouble("Not all of it was saved the last time.", GooseAction("Try again") { viewModel.writebackHealthConnectNow() })
            else -> null
        },
    ) { on ->
        refused = false
        if (on) {
            turning = TurningOn.Asks
        } else {
            turning = null
            set(body = false, meals = false)
            saves = HealthConnectSaves.of(bodyIsOn = false, mealsAreOn = false, allowed = null)
        }
        reads++
    }
}

/** Everything the row names that [now] does not have yet, for one dialog. VO2 max and routes are asked for once, as Data sources does. */
private fun missingForAll(context: Context, now: Set<String>): Set<String> {
    val once = (if (NoopPrefs.hcVo2MaxAsked(context)) emptySet() else HealthConnectWriter.VO2MAX_PERMISSIONS) +
        (if (NoopPrefs.hcRouteAsked(context)) emptySet() else HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS)
    return HealthConnectWriter.PERMISSIONS + HealthConnectWriter.EXERCISE_PERMISSIONS + FoodHealthConnect.WRITE + once - now
}

// If something goes wrong

/** The date and time of [ms], or null when nothing happened. */
private fun moment(ms: Long): String? =
    if (ms <= 0) null else GooseFormatter.dateTime(ms / 1_000, GooseSessionClocks.current().zone, today = logicalDayNow())

/** The last crash and when it was. */
private class LastCrash(val log: CrashLog, val atMs: Long?)

@Composable
private fun CrashRows(onOpenBackupSync: () -> Unit, onOpenDiagnostics: () -> Unit) {
    val context = LocalContext.current
    var safeMode by remember { mutableStateOf(CrashCapture.isSafeMode(context)) }
    var reads by remember { mutableIntStateOf(0) }
    // Null while it is read.
    val crash by produceState<LastCrash?>(null, reads) {
        value = withContext(Dispatchers.IO) { LastCrash(CrashCapture.read(context), CrashCapture.lastCrashMs(context)) }
    }
    var showsCrash by rememberSaveable { mutableStateOf(false) }

    if (safeMode) {
        GooseSafeModeStatus(onOpenBackupSync, { showsCrash = true }, {
            exitGooseSafeMode(context)
            safeMode = CrashCapture.isSafeMode(context)
        }, onOpenDiagnostics)
    } else {
        GooseListRow(title = "Safe mode", kind = GooseRowKind.Fact(onOrOff(false)),
            detail = "Comes on by itself after repeated crashes")
    }
    val log = crash?.log
    GooseListRow(
        title = "Crash logs",
        kind = when (log) {
            null -> GooseRowKind.Reading(GooseShown.Loading)
            CrashLog.None -> GooseRowKind.Fact("None")
            // The dash brings its reason, "Not loaded".
            CrashLog.Unreadable -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
            is CrashLog.Text -> GooseRowKind.Link(crash?.atMs?.let(::moment))
        },
        detail = "What stopped Goose the last time".takeUnless { log == CrashLog.Unreadable },
        open = { showsCrash = true },
    )
    if (showsCrash && log != null) {
        GooseCrashLogSheet(log) {
            showsCrash = false
            reads++
        }
    }
}

@Composable
private fun WayOutRows(openBackup: () -> Unit, openDiagnostics: () -> Unit) {
    val context = LocalContext.current
    GooseListRow(
        title = "Backup", kind = GooseRowKind.Link(moment(BackupSyncPrefs.lastBackupMs(context)) ?: "None"),
        detail = "Save your data, or bring it back", open = openBackup,
    )
    GooseListRow(
        title = "Diagnostics", kind = GooseRowKind.Link(), detail = GooseFormatter.strapAndItsLogs, open = openDiagnostics,
    )
}
