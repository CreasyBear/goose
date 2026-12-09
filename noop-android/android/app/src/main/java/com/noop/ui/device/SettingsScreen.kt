package com.noop.ui.device

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.CrashCapture
import com.noop.ai.AiKeyStore
import com.noop.food.FoodDataPrefs
import com.noop.prefs.NoopPrefs
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.SystemHealthProbe
import com.noop.stability.SystemHealthReport
import com.noop.ui.AppViewModel
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.recovery.GooseRestModeControl
import com.noop.ui.today.formatCoachStatusSubtitle
import com.noop.ui.today.hasProviderKey
import com.noop.ui.biohack.DoseReminderSettings
import com.noop.ui.strain.WorkoutVoiceCues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App settings: the five daily choices (Silly Goose companion, display appearance, rest mode, smart alarm,
 * background connection & alerts), notifications, workouts, integrations, system health, and the doors to backup,
 * raw data donation and Diagnostics. The profile lives on More › Profile; About on More › About. Units, the clock
 * and heart rate zones follow the phone and the profile, so they are not choices here.
 */
@Composable
fun GooseSettingsScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenSleepPlanner: () -> Unit,
    onOpenCoachSettings: () -> Unit = {},
    onOpenDataSources: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onOpenWristAlerts: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridge by viewModel.whoopBridgeState.collectAsStateWithLifecycle()

    var showEngineeringLab by rememberSaveable { mutableStateOf(false) }
    var safeModeActive by remember { mutableStateOf(CrashCapture.isSafeMode(context)) }
    var healthReport by remember { mutableStateOf<SystemHealthReport?>(null) }
    var healthRefreshing by remember { mutableStateOf(false) }
    var crashLogDialogText by remember { mutableStateOf<String?>(null) }
    var doseReminders by rememberSaveable { mutableStateOf(false) }

    val foodPrefs = remember(context) { FoodDataPrefs(context) }

    var gooseTwinEnabled by remember { mutableStateOf(NoopPrefs.gooseTwinEnabled(context)) }
    var twinSound by remember { mutableStateOf(NoopPrefs.gooseTwinSoundEnabled(context)) }
    var twinMono by remember { mutableStateOf(NoopPrefs.gooseTwinMono1Bit(context)) }
    var pureOled by remember { mutableStateOf(NoopPrefs.pureOled(context)) }
    var highContrast by remember { mutableStateOf(NoopPrefs.highContrast(context)) }
    var backgroundConnection by remember { mutableStateOf(NoopPrefs.backgroundConnection(context)) }
    var healthStrapAlerts by remember {
        mutableStateOf(NoopPrefs.illnessWatch(context) || NoopPrefs.batteryAlerts(context))
    }
    var hcWriteback by remember {
        mutableStateOf(NoopPrefs.hcWriteback(context) || foodPrefs.writeHealth)
    }
    @Suppress("UNUSED_VARIABLE")
    val settingsCoachFlag = BottomBarStyleStore.coachEnabled
    var settingsCoachSub by remember { mutableStateOf("Off") }
    LaunchedEffect(context, settingsCoachFlag) {
        settingsCoachSub = withContext(Dispatchers.IO) {
            val provider = AiKeyStore.readProvider(context)
            formatCoachStatusSubtitle(
                coachEnabled = NoopPrefs.coachEnabled(context),
                provider = provider,
                customConnected = AiKeyStore.readCustomConnected(context),
                hasKey = hasProviderKey(context, provider),
            )
        }
    }

    if (showEngineeringLab) {
        BackHandler { showEngineeringLab = false }
        DiagnosticsScreen(viewModel = viewModel, onBack = { showEngineeringLab = false })
        return
    }

    LaunchedEffect(Unit) {
        viewModel.refreshWhoopBridgeStats()
        val snap = viewModel.live.value
        healthReport = withContext(Dispatchers.IO) {
            SystemHealthProbe.collect(
                context = context,
                lastHistorySyncAtSec = snap.lastSyncAt,
                connected = snap.connected,
                lastHistoryPeekAtSec = snap.lastPeekAt,
            )
        }
    }

    fun refreshHealth() {
        val snap = viewModel.live.value
        scope.launch {
            healthReport = withContext(Dispatchers.IO) {
                SystemHealthProbe.collect(context, snap.lastSyncAt, snap.connected, lastHistoryPeekAtSec = snap.lastPeekAt)
            }
        }
    }
    fun viewCrashLog() {
        scope.launch { crashLogDialogText = withContext(Dispatchers.IO) { CrashCapture.lastCrash(context) ?: "No crash trace recorded." } }
    }
    fun exitSafeMode() {
        exitGooseSafeMode(context)
        safeModeActive = false
        refreshHealth()
    }

    GoosePageShell(title = "App settings", onBack = onBack) {
        if (safeModeActive) item(key = "safe_mode") {
            GooseSafeModeStatus(onOpenBackup = onOpenBackupSync, onViewCrashLog = ::viewCrashLog, onExitSafeMode = ::exitSafeMode)
        }
        // The everyday companion & device settings.
        item(key = "daily") {
            GooseSection(title = "Daily companion") {
                GooseSwitchRow(
                    title = "Silly Goose companion",
                    subtitle = "Shows the animated companion inside the Recovery dial on Today",
                    checked = gooseTwinEnabled,
                    onCheckedChange = { enabled ->
                        gooseTwinEnabled = enabled
                        NoopPrefs.setGooseTwinEnabled(context, enabled)
                    },
                )
                // H19: the goose's own sound and look sit with it, not in Diagnostics.
                GooseSwitchRow(
                    title = "Goose honk",
                    subtitle = "Synthesised sound cues, muted when the ringer is silent or on vibrate",
                    checked = twinSound,
                    enabled = gooseTwinEnabled,
                    onCheckedChange = { twinSound = it; NoopPrefs.setGooseTwinSoundEnabled(context, it) },
                )
                GooseSwitchRow(
                    title = "Goose in two tones",
                    subtitle = "Draws the goose in 1-bit mono",
                    checked = twinMono,
                    enabled = gooseTwinEnabled,
                    onCheckedChange = { twinMono = it; NoopPrefs.setGooseTwinMono1Bit(context, it) },
                )
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "Pure OLED void",
                    subtitle = "Uses a flat true-black canvas without ambient field glow",
                    checked = pureOled,
                    onCheckedChange = { enabled ->
                        pureOled = enabled
                        NoopPrefs.setPureOled(context, enabled)
                    },
                )
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "High contrast",
                    subtitle = "Boosts chart line weights, chart gridlines, and muted labels",
                    checked = highContrast,
                    onCheckedChange = { enabled ->
                        highContrast = enabled
                        NoopPrefs.setHighContrast(context, enabled)
                    },
                )
                GooseHairlineDivider()
                GooseRestModeControl(toggle = true)
                GooseHairlineDivider()
                GooseRecordRow(title = "Smart alarm & wake window", subtitle = "Wake window, weekdays and the strap's haptic buzz", onClick = onOpenSleepPlanner)
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "Keep strap connected in background",
                    subtitle = "Keeps syncing while the app is closed; stops when Bluetooth turns off",
                    checked = backgroundConnection,
                    onCheckedChange = { enabled ->
                        backgroundConnection = enabled
                        viewModel.setBackgroundConnection(enabled)
                    },
                )
                if (SamsungBackgroundSettings.visible()) GooseTextDoor(text = "Never sleeping apps", onClick = { SamsungBackgroundSettings.open(context) })
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "Health & strap alerts",
                    subtitle = "Illness watch and low or full strap battery alerts, all on this phone",
                    checked = healthStrapAlerts,
                    onCheckedChange = { enabled ->
                        healthStrapAlerts = enabled
                        viewModel.setIllnessWatchEnabled(enabled)
                        viewModel.setBatteryAlertsEnabled(enabled)
                    },
                )
            }
        }
        item(key = "notifications") {
            GooseSection(title = "Notifications") {
                GooseRecordRow(title = "Wrist alerts", subtitle = "Strap buzz, move reminder, stress, more", onClick = onOpenWristAlerts)
                GooseHairlineDivider()
                GooseRecordRow(title = "Reminders & widget", subtitle = "Due-dose reminders and the doses widget", onClick = { doseReminders = true })
            }
        }
        item(key = "workouts") {
            GooseSection(title = "Workouts") { WorkoutVoiceCues() }
        }
        item(key = "integrations") {
            GooseSection(title = "Integrations") {
                GooseRecordRow(title = "Private Coach & AI access", subtitle = settingsCoachSub, onClick = onOpenCoachSettings)
                GooseHairlineDivider()
                GooseRecordRow(title = "Data sources & broadcast", subtitle = "Health Connect, other wearables, heart-rate broadcast", onClick = onOpenDataSources)
                GooseSwitchRow(
                    title = "Write Goose metrics & meals to Health Connect",
                    subtitle = "Off by default · sends computed recovery, sleep and logged meals",
                    checked = hcWriteback,
                    onCheckedChange = { enabled ->
                        hcWriteback = enabled
                        viewModel.setHcWriteback(enabled)
                        foodPrefs.writeHealth = enabled
                    },
                )
            }
        }
        item(key = "system_health") {
            SystemHealthStatus(
                report = healthReport,
                refreshing = healthRefreshing,
                onRunCheck = {
                    if (!healthRefreshing) {
                        healthRefreshing = true
                        val snap = viewModel.live.value
                        scope.launch {
                            withContext(Dispatchers.IO) { runCatching { GooseMaintenanceWorker.runNow(context) } }
                            healthReport = withContext(Dispatchers.IO) {
                                SystemHealthProbe.collect(context, snap.lastSyncAt, snap.connected, lastHistoryPeekAtSec = snap.lastPeekAt)
                            }
                            healthRefreshing = false
                        }
                    }
                },
                onOpenStrapHub = onOpenStrapHub,
                onOpenBackupSync = onOpenBackupSync,
                onViewCrashLog = ::viewCrashLog,
                onExitSafeMode = ::exitSafeMode,
                onFixOsReadiness = { openOsReadinessFix(context) },
            )
        }
        item(key = "data_and_diagnostics") {
            GooseSection(title = "Data & diagnostics", showBottomRule = false) {
                GooseRecordRow(
                    title = "Backup, exports & import",
                    subtitle = if (bridge.importedWhoopCsvDays > 0) "${bridge.importedWhoopCsvDays} days of imported history · back up and export" else "Back up and export your data",
                    onClick = onOpenBackupSync,
                )
                GooseHairlineDivider()
                GooseRecordRow(title = "Diagnostics", subtitle = "Strap safety gates, probes and research tools, all off by default", subtitleMaxLines = 2, onClick = { showEngineeringLab = true })
                GooseHairlineDivider()
                Text(
                    "goose · v${com.noop.BuildIdentity.displayVersion} · Offline · No cloud telemetry",
                    Modifier.padding(top = GooseSpacing.S8),
                    style = GooseType.Caption,
                )
            }
        }
    }

    crashLogDialogText?.let { rawCrash -> GooseCrashLogDialog(rawCrashText = rawCrash, onDismiss = { crashLogDialogText = null }) }
    if (doseReminders) DoseReminderSettings(onDismiss = { doseReminders = false })
}
