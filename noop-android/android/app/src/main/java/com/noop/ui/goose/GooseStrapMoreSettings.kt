package com.noop.ui.goose

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Biotech
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.Sailing
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.ai.AiKeyStore
import com.noop.ble.BackgroundHealth
import com.noop.ble.redactStrapLogPii
import com.noop.food.FoodDataPrefs
import com.noop.notif.StaleBatteryWorker
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthProbe
import com.noop.stability.SystemHealthReport
import com.noop.ui.AppViewModel
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.UnitFormatter
import com.noop.widget.StressWidgetRefresh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.roundToInt

private val PROFILE_DOB_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val PROFILE_SEX_OPTIONS: List<Pair<String, String>> = listOf(
    "male" to "Male",
    "female" to "Female",
    "nonbinary" to "Other",
)

internal data class MoreStrapStatusSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val batteryPctRounded: Int?,
    val linkState: String,
)

internal fun formatMoreStrapSubtitle(slice: MoreStrapStatusSlice): String = when {
    slice.connected && slice.batteryPctRounded != null ->
        "Connected · ${slice.batteryPctRounded}% · ${slice.linkState}"
    slice.connected -> "Connected · ${slice.linkState}"
    slice.scanning -> "Scanning · Connect or sync strap"
    else -> "Offline · Connect or sync strap"
}

/**
 * Authoritative catalog of the primary human choices exposed on [GooseSettingsScreen].
 *
 * Enforced by `GooseZeroConfigSettingsTest`: primary Settings holds `<= 10` calm human choices
 * (hard ceiling `<= 12`). Units, 12h/24h clock, HR max/zones, sleep need, power saving, and
 * algorithm defaults are auto-inferred or canonical; fail-closed hardware/protocol gates live
 * exclusively inside [GooseEngineeringLabScreen].
 */
enum class GoosePrimarySettingId {
    PROFILE,
    REST_MODE,
    SMART_ALARM,
    BACKGROUND_CONNECTION,
    COMPANION_PRESENCE,
    HEALTH_AND_STRAP_ALERTS,
    DAILY_CHECK_IN_REMINDER,
    CYCLE_TRACKING,
    PRIVATE_COACH,
    HEALTH_CONNECT_SYNC,
}

// =============================================================================
// 2. MORE TAB — LAYER C CLEAN OBSIDIAN LIST (ZERO BOXES, ZERO ICON SQUARES)
// =============================================================================

@Composable
fun GooseMoreScreen(
    viewModel: AppViewModel,
    @Suppress("UNUSED_PARAMETER")
    scrollState: ScrollState = rememberScrollState(),
    onOpenStrapHub: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenFoodEnergy: () -> Unit = {},
    onOpenCoach: () -> Unit = {},
    onOpenSleepPlanner: () -> Unit,
    onOpenDataExports: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBloodworkVault: () -> Unit = {},
    onOpenSailingBiomarkers: () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    @Suppress("UNUSED_VARIABLE")
    val barCoachFlag = BottomBarStyleStore.coachEnabled
    var coachStatusSubtitle by remember { mutableStateOf("Off") }
    LaunchedEffect(context, barCoachFlag) {
        coachStatusSubtitle = withContext(Dispatchers.IO) {
            val provider = AiKeyStore.readProvider(context)
            formatCoachStatusSubtitle(
                coachEnabled = NoopPrefs.coachEnabled(context),
                provider = provider,
                customConnected = AiKeyStore.readCustomConnected(context),
                hasKey = hasProviderKey(context, provider),
            )
        }
    }

    val tokens = GooseTheme.tokens
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas),
        contentPadding = PaddingValues(top = 8.dp, start = 20.dp, end = 20.dp),
    ) {
        item(key = "header_hardware", contentType = "section_header") {
            GooseSectionHeader(title = "HARDWARE")
        }
        item(key = "row_strap_hub", contentType = "hairline_row") {
            MoreStrapHubRow(
                viewModel = viewModel,
                onOpenStrapHub = onOpenStrapHub,
            )
            GooseHairlineDivider()
        }

        item(key = "header_insights", contentType = "section_header") {
            Spacer(Modifier.height(14.dp))
            GooseSectionHeader(title = "INSIGHTS & LOGS")
        }
        item(key = "row_journal", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.EditNote,
                iconTint = tokens.contentSecondary,
                title = "Daily Journal",
                subtitle = "Voice or sentence check-in & impact",
                onClick = onOpenJournal,
            )
            GooseHairlineDivider()
        }
        item(key = "row_food_energy", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Restaurant,
                iconTint = tokens.contentSecondary,
                title = "Food & Energy",
                subtitle = "Meals, macros & adaptive energy",
                onClick = onOpenFoodEnergy,
            )
            GooseHairlineDivider()
        }
        item(key = "row_coach", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.AutoAwesome,
                iconTint = tokens.contentSecondary,
                title = "Private Coach",
                subtitle = coachStatusSubtitle,
                onClick = onOpenCoach,
            )
            GooseHairlineDivider()
        }
        item(key = "row_bloodwork_vault", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Biotech,
                iconTint = tokens.contentSecondary,
                title = "Bloodwork Vault",
                subtitle = "Labs, optimal bands & 14d strap pairing",
                onClick = onOpenBloodworkVault,
            )
            GooseHairlineDivider()
        }
        item(key = "row_sailing_telemetry", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Sailing,
                iconTint = tokens.contentSecondary,
                title = "Sailing Telemetry",
                subtitle = "On-water cardiac drift, tack bursts & bunk mode",
                onClick = onOpenSailingBiomarkers,
            )
            GooseHairlineDivider()
        }
        item(key = "row_sleep_planner", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Alarm,
                iconTint = tokens.contentSecondary,
                title = "Sleep Planner & Smart Alarm",
                subtitle = "Bedtime target, wake window & strap haptic alarm",
                onClick = onOpenSleepPlanner,
            )
            GooseHairlineDivider()
        }

        item(key = "header_data_system", contentType = "section_header") {
            Spacer(Modifier.height(14.dp))
            GooseSectionHeader(title = "DATA & SYSTEM")
        }
        item(key = "row_local_backup", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Storage,
                iconTint = tokens.contentSecondary,
                title = "Local Backup & Export",
                subtitle = "Offline .noopbak, Biohack Vault .json & WHOOP CSV",
                onClick = onOpenDataExports,
            )
            GooseHairlineDivider()
        }
        item(key = "row_app_settings", contentType = "hairline_row") {
            GooseHairlineRow(
                icon = Icons.Rounded.Settings,
                iconTint = tokens.contentSecondary,
                title = "App Settings",
                subtitle = "Profile, alerts, coach, Health Connect & hardware lab",
                onClick = onOpenSettings,
            )
            GooseHairlineDivider()
        }

        item(key = "more_footer", contentType = "footer") {
            Column {
                Spacer(Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Goose · Offline companion", style = GooseType.MonoCaption)
                    Text("v${com.noop.BuildIdentity.uiVersion}", style = GooseType.MonoCaption)
                }
                Spacer(Modifier.height(112.dp))
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }
}

@Composable
private fun MoreStrapHubRow(
    viewModel: AppViewModel,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val strapStatus by remember(viewModel) {
        viewModel.live.map { l ->
            MoreStrapStatusSlice(
                connected = l.connected,
                scanning = l.scanning,
                batteryPctRounded = l.batteryPct?.roundToInt(),
                linkState = l.linkState,
            )
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = viewModel.live.value.let { l ->
            MoreStrapStatusSlice(
                connected = l.connected,
                scanning = l.scanning,
                batteryPctRounded = l.batteryPct?.roundToInt(),
                linkState = l.linkState,
            )
        },
    )
    GooseHairlineRow(
        icon = Icons.Rounded.Watch,
        iconTint = tokens.contentSecondary,
        title = "Strap Hub",
        subtitle = formatMoreStrapSubtitle(strapStatus),
        trailingText = if (strapStatus.connected) "LIVE" else null,
        trailingColor = tokens.signalRecoveryHigh,
        onClick = onOpenStrapHub,
    )
}

// =============================================================================
// 3. APP SETTINGS — CALM ZERO-CONFIG SURFACE (<= 10 PRIMARY HUMAN CHOICES)
// =============================================================================

@Composable
fun GooseSettingsScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenSleepPlanner: () -> Unit,
    onOpenCoachSettings: () -> Unit = {},
    onOpenDataSources: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onOpenTestCentre: () -> Unit,
    onOpenBiohackLab: () -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val strapConnected by remember(viewModel) {
        viewModel.live.map { it.connected }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.live.value.connected)
    val bridge by viewModel.whoopBridgeState.collectAsStateWithLifecycle()
    val companionStatus by viewModel.companionStatus.collectAsStateWithLifecycle()
    val activeWhoopPeripheralId by viewModel.activeWhoopPeripheralId.collectAsStateWithLifecycle()
    val activeIsWhoop by viewModel.activeIsWhoop.collectAsStateWithLifecycle()
    val connectedAddress by viewModel.ble.connectedPeripheralAddress.collectAsStateWithLifecycle()

    var showEngineeringLab by rememberSaveable { mutableStateOf(false) }
    var safeModeActive by remember { mutableStateOf(CrashCapture.isSafeMode(context)) }
    var healthReport by remember { mutableStateOf<SystemHealthReport?>(null) }
    var healthRefreshing by remember { mutableStateOf(false) }
    var crashLogDialogText by remember { mutableStateOf<String?>(null) }
    var prefsRevision by remember { mutableIntStateOf(0) }
    var showDobPicker by remember { mutableStateOf(false) }

    val profile = remember(context) { ProfileStore.from(context) }
    val foodPrefs = remember(context) { FoodDataPrefs(context) }
    val unitSystem = remember(context, prefsRevision) { UnitPrefs.system(context) }

    var backgroundConnection by remember { mutableStateOf(NoopPrefs.backgroundConnection(context)) }
    var healthStrapAlerts by remember {
        mutableStateOf(NoopPrefs.illnessWatch(context) || NoopPrefs.batteryAlerts(context))
    }
    var journalReminder by remember { mutableStateOf(NoopPrefs.journalReminderEnabled(context)) }
    var cycleTracking by remember { mutableStateOf(NoopPrefs.cycleTracking(context)) }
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
        GooseEngineeringLabScreen(
            viewModel = viewModel,
            onBack = { showEngineeringLab = false },
            onOpenBiohackLab = {
                showEngineeringLab = false
                onOpenBiohackLab()
            },
            onOpenTestCentre = {
                showEngineeringLab = false
                onOpenTestCentre()
            },
        )
        return
    }

    val hasCompanionTarget = remember(activeWhoopPeripheralId, activeIsWhoop, connectedAddress, strapConnected) {
        viewModel.hasCompanionTarget()
    }
    val companionReadout = remember(companionStatus, hasCompanionTarget) {
        GooseLogic.strapCompanionReadout(
            status = companionStatus,
            hasStrap = hasCompanionTarget,
        )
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

    val whoopImportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importWhoopHistory(uri)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "App Settings",
            subtitle = "GOOSE · ZERO-CONFIG COMPANION",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                if (safeModeActive) {
                    item(key = "safe_mode_banner", contentType = "banner") {
                        Box(modifier = Modifier.padding(16.dp)) {
                            GooseSafeModeBanner(
                                onOpenBackup = onOpenBackupSync,
                                onViewCrashLog = {
                                    scope.launch {
                                        crashLogDialogText = withContext(Dispatchers.IO) {
                                            CrashCapture.lastCrash(context) ?: "No crash trace recorded."
                                        }
                                    }
                                },
                                onExitSafeMode = {
                                    exitGooseSafeMode(context)
                                    safeModeActive = false
                                    val snap = viewModel.live.value
                                    scope.launch {
                                        healthReport = withContext(Dispatchers.IO) {
                                            SystemHealthProbe.collect(
                                                context,
                                                snap.lastSyncAt,
                                                snap.connected,
                                                lastHistoryPeekAtSec = snap.lastPeekAt,
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }

                // Choice #1: Profile (Sex, DOB, Height, Weight; HRmax & units auto-inferred)
                item(key = "profile_panel", contentType = "panel") {
                    key(prefsRevision) {
                        GooseProfileSettingsPanel(
                            profile = profile,
                            unitSystem = unitSystem,
                            onPickDob = { showDobPicker = true },
                            onMutate = { block ->
                                block()
                                prefsRevision++
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Choices #2–#10: Calm Primary Human Choices (strictly <= 10 total)
                item(key = "daily_companion_panel", contentType = "panel") {
                    GooseInstrumentPanel(
                        title = "DAILY COMPANION",
                        trailing = "AUTO-CONFIGURED",
                        trailingColor = tokens.contentTertiary,
                    ) {
                        // Choice #2: Rest Mode
                        GooseRestModeControl(toggle = true)
                        GooseHairlineDivider()

                        // Choice #3: Smart Alarm & Wake Window
                        GooseHairlineRow(
                            icon = Icons.Rounded.Alarm,
                            iconTint = tokens.contentSecondary,
                            title = "Smart Alarm & Wake Window",
                            subtitle = "Wake window, weekdays & strap haptic buzz",
                            onClick = onOpenSleepPlanner,
                        )
                        GooseHairlineDivider()

                        // Choice #4: Keep Strap Connected in Background
                        GooseSettingsSwitchRow(
                            title = "Keep Strap Connected in Background",
                            subtitle = "Maintains foreground BLE sync; stops automatically when Bluetooth turns off",
                            checked = backgroundConnection,
                            onCheckedChange = { enabled ->
                                backgroundConnection = enabled
                                viewModel.setBackgroundConnection(enabled)
                            },
                        )
                        if (SamsungBackgroundSettings.visible()) {
                            TextButton(onClick = { SamsungBackgroundSettings.open(context) }) {
                                Text("Never sleeping apps", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                            }
                        }

                        // Choice #5: Companion Presence (API 31+ only; hidden on API < 31)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            GooseHairlineDivider()
                            GooseSettingsSwitchRow(
                                title = "Companion Presence",
                                subtitle = companionReadout.label,
                                checked = companionReadout.checked,
                                enabled = companionReadout.switchEnabled,
                                onCheckedChange = { enable ->
                                    if (!enable) {
                                        viewModel.disableCompanion()
                                    } else {
                                        context.findSettingsActivity()?.let(viewModel::requestCompanionEnable)
                                    }
                                },
                            )
                        }

                        GooseHairlineDivider()

                        // Choice #6: Health & Strap Alerts (unified Illness Watch + Battery Alerts)
                        GooseSettingsSwitchRow(
                            title = "Health & Strap Alerts",
                            subtitle = "Local illness watch & low/full strap battery alerts",
                            checked = healthStrapAlerts,
                            onCheckedChange = { enabled ->
                                healthStrapAlerts = enabled
                                viewModel.setIllnessWatchEnabled(enabled)
                                viewModel.setBatteryAlertsEnabled(enabled)
                            },
                        )
                        GooseHairlineDivider()

                        // Choice #7: Daily Check-In Reminder
                        GooseSettingsSwitchRow(
                            title = "Daily Check-In Reminder",
                            subtitle = "Quiet daily reflection card on Today",
                            checked = journalReminder,
                            onCheckedChange = { enabled ->
                                journalReminder = enabled
                                NoopPrefs.setJournalReminderEnabled(context, enabled)
                            },
                        )
                        GooseHairlineDivider()

                        // Choice #8: Cycle Tracking
                        GooseSettingsSwitchRow(
                            title = "Cycle Tracking",
                            subtitle = "Opt-in temperature-shift cycle awareness on Health",
                            checked = cycleTracking,
                            onCheckedChange = { enabled ->
                                cycleTracking = enabled
                                viewModel.setCycleTrackingEnabled(enabled)
                            },
                        )
                        GooseHairlineDivider()

                        // Choice #9: Private Coach & AI Access
                        GooseHairlineRow(
                            icon = Icons.Rounded.AutoAwesome,
                            iconTint = tokens.contentSecondary,
                            title = "Private Coach & AI Access",
                            subtitle = settingsCoachSub,
                            onClick = onOpenCoachSettings,
                        )
                        GooseHairlineDivider()

                        // Choice #10: Health Connect Sync (Connect/Sync + unified Writeback)
                        GooseHairlineRow(
                            icon = Icons.Rounded.Storage,
                            iconTint = tokens.contentSecondary,
                            title = "Health Connect Sync",
                            subtitle = "Connect, import workouts/weight & manage permissions",
                            onClick = onOpenDataSources,
                        )
                        GooseSettingsSwitchRow(
                            title = "Write Goose metrics & meals to Health Connect",
                            subtitle = "Default off · Syncs computed recovery, sleep & logged meals",
                            checked = hcWriteback,
                            onCheckedChange = { enabled ->
                                hcWriteback = enabled
                                viewModel.setHcWriteback(enabled)
                                foodPrefs.writeHealth = enabled
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Utility 1: Local Backup, Exports, WHOOP History Import & System Health (read-only)
                item(key = "system_health_card", contentType = "panel") {
                    GooseSystemHealthCard(
                        report = healthReport,
                        refreshing = healthRefreshing,
                        onRunCheck = {
                            if (!healthRefreshing) {
                                healthRefreshing = true
                                val snap = viewModel.live.value
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        runCatching { GooseMaintenanceWorker.runNow(context) }
                                    }
                                    healthReport = withContext(Dispatchers.IO) {
                                        SystemHealthProbe.collect(
                                            context,
                                            snap.lastSyncAt,
                                            snap.connected,
                                            lastHistoryPeekAtSec = snap.lastPeekAt,
                                        )
                                    }
                                    healthRefreshing = false
                                }
                            }
                        },
                        onOpenStrapHub = onOpenStrapHub,
                        onOpenBackupSync = onOpenBackupSync,
                        onViewCrashLog = {
                            scope.launch {
                                crashLogDialogText = withContext(Dispatchers.IO) {
                                    CrashCapture.lastCrash(context) ?: "No crash trace recorded."
                                }
                            }
                        },
                        onExitSafeMode = {
                            exitGooseSafeMode(context)
                            safeModeActive = false
                            val snap = viewModel.live.value
                            scope.launch {
                                healthReport = withContext(Dispatchers.IO) {
                                    SystemHealthProbe.collect(
                                        context,
                                        snap.lastSyncAt,
                                        snap.connected,
                                        lastHistoryPeekAtSec = snap.lastPeekAt,
                                    )
                                }
                            }
                        },
                        onFixOsReadiness = {
                            val batteryExempt = runCatching { BackgroundHealth.isBatteryExempt(context) }.getOrDefault(true)
                            val target = if (!batteryExempt) {
                                BackgroundHealth.batteryExemptionIntent(context)
                            } else {
                                BackgroundHealth.appBatterySettingsIntent(context)
                            }
                            runCatching { context.startActivity(target) }.onFailure {
                                runCatching { context.startActivity(BackgroundHealth.appBatterySettingsIntent(context)) }
                            }
                        },
                    )
                    Spacer(Modifier.height(10.dp))
                }

                // Utility rows: Local Backup & WHOOP Import + Fail-Closed Hardware & Engineering Lab
                item(key = "data_hardware_lab", contentType = "utilities") {
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        GooseSectionHeader(title = "DATA & HARDWARE LAB")
                        GooseHairlineRow(
                            icon = Icons.Rounded.Download,
                            iconTint = tokens.contentSecondary,
                            title = "Local Backup, Exports & Import",
                            subtitle = if (bridge.importedWhoopCsvDays > 0) {
                                "${bridge.importedWhoopCsvDays}d WHOOP archive · .noopbak & Biohack Vault"
                            } else {
                                "Offline .noopbak, Biohack Vault .json & WHOOP CSV"
                            },
                            onClick = onOpenBackupSync,
                        )
                        GooseHairlineDivider()
                        GooseHairlineRow(
                            icon = Icons.Rounded.FileUpload,
                            iconTint = tokens.contentSecondary,
                            title = if (bridge.importing) "Importing WHOOP History…" else "Import 900-Day WHOOP Export (.zip / .csv)",
                            subtitle = GooseLogic.formatBridgeStatus(bridge),
                            onClick = if (!bridge.importing) {
                                { whoopImportPicker.launch(arrayOf("*/*")) }
                            } else null,
                        )
                        GooseHairlineDivider()
                        GooseHairlineRow(
                            icon = Icons.Rounded.Science,
                            iconTint = tokens.contentSecondary,
                            title = "Hardware & Engineering Lab",
                            subtitle = "Fail-closed BLE safety gates, probes & N-of-1 research (all OFF)",
                            onClick = { showEngineeringLab = true },
                        )
                        GooseHairlineDivider()
                        GooseAboutAndLegalRow()

                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "${BuildConfig.APPLICATION_ID} · v${com.noop.BuildIdentity.uiVersion} · Zero cloud telemetry",
                            style = GooseType.MonoCaption,
                        )
                    }
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    crashLogDialogText?.let { rawCrash ->
        GooseCrashLogDialog(
            rawCrashText = rawCrash,
            onDismiss = { crashLogDialogText = null },
        )
    }

    if (showDobPicker) {
        GooseBirthdayPickerDialog(
            currentMillis = profile.dateOfBirthMillis,
            onPick = { ms ->
                profile.dateOfBirthMillis = ms
                prefsRevision++
            },
            onDismiss = { showDobPicker = false },
        )
    }
}

private tailrec fun Context.findSettingsActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findSettingsActivity()
    else -> null
}

@Composable
private fun GooseSettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = gooseSwitchColors(),
        )
    }
}

@Composable
private fun GooseProfileSettingsPanel(
    profile: ProfileStore,
    unitSystem: UnitSystem,
    onPickDob: () -> Unit,
    onMutate: (() -> Unit) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val imperial = unitSystem == UnitSystem.IMPERIAL
    val dobFormatted = remember(profile.dateOfBirthMillis) {
        PROFILE_DOB_FORMATTER
            .withLocale(Locale.getDefault())
            .format(Instant.ofEpochMilli(profile.dateOfBirthMillis).atZone(ZoneId.systemDefault()).toLocalDate())
    }
    GooseInstrumentPanel(
        title = "PROFILE",
        trailing = "AUTO HRMAX ${profile.hrMax}",
        trailingColor = tokens.contentSecondary,
    ) {
        GoosePreferenceSegmentRow(
            title = "Sex",
            options = PROFILE_SEX_OPTIONS,
            selected = profile.sex,
            onSelect = { tag -> onMutate { profile.sex = tag } },
        )
        GooseHairlineDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onPickDob)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Date of Birth", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                Text("Age ${profile.age} yr", style = GooseType.Caption.copy(color = tokens.contentTertiary))
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(dobFormatted, style = GooseType.MonoValue.copy(color = tokens.contentPrimary))
            }
        }
        GooseHairlineDivider()

        val heightLabel = if (imperial) {
            val (ft, inch) = UnitFormatter.cmToFeetInches(profile.heightCm)
            "$ft′ $inch″"
        } else {
            String.format(Locale.US, "%.0f cm", profile.heightCm)
        }
        GooseSettingsStepperRow(
            title = "Height",
            subtitle = null,
            valueText = heightLabel,
            enabled = true,
            onDecrement = {
                onMutate {
                    if (imperial) {
                        val inches = UnitFormatter.cmToInches(profile.heightCm).roundToInt()
                        profile.heightCm = (inches - 1) * UnitFormatter.CENTIMETERS_PER_INCH
                    } else {
                        profile.heightCm -= 1.0
                    }
                }
            },
            onIncrement = {
                onMutate {
                    if (imperial) {
                        val inches = UnitFormatter.cmToInches(profile.heightCm).roundToInt()
                        profile.heightCm = (inches + 1) * UnitFormatter.CENTIMETERS_PER_INCH
                    } else {
                        profile.heightCm += 1.0
                    }
                }
            },
        )
        GooseHairlineDivider()

        val fromHc = profile.useHealthConnectWeight
        val weightLabel = if (imperial) {
            String.format(Locale.US, "%.0f lb", UnitFormatter.kgToPounds(profile.weightKg))
        } else {
            String.format(Locale.US, "%.1f kg", profile.weightKg)
        }
        GooseSettingsStepperRow(
            title = "Weight",
            subtitle = if (fromHc) {
                profile.healthConnectWeightDay?.let { "From Health Connect ($it) · editable" }
                    ?: "From Health Connect · editable"
            } else {
                "Units & clock follow your device locale automatically"
            },
            valueText = weightLabel,
            enabled = true,
            onDecrement = {
                onMutate {
                    profile.manualWeightOverride = true
                    profile.useHealthConnectWeight = false
                    if (imperial) {
                        val lb = UnitFormatter.kgToPounds(profile.weightKg)
                        profile.weightKg = (lb - 1.0) / UnitFormatter.POUNDS_PER_KILOGRAM
                    } else {
                        profile.weightKg -= 0.5
                    }
                }
            },
            onIncrement = {
                onMutate {
                    profile.manualWeightOverride = true
                    profile.useHealthConnectWeight = false
                    if (imperial) {
                        val lb = UnitFormatter.kgToPounds(profile.weightKg)
                        profile.weightKg = (lb + 1.0) / UnitFormatter.POUNDS_PER_KILOGRAM
                    } else {
                        profile.weightKg += 0.5
                    }
                }
            },
        )
    }
}

@Composable
private fun <T> GoosePreferenceSegmentRow(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(GooseShapes.Card)
                .background(tokens.surfaceElevated)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            options.forEach { (value, label) ->
                val isSelected = value == selected
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .background(if (isSelected) tokens.surfaceActionPrimary else Color.Transparent)
                        .goosePressable(pressedScale = 0.96f, role = Role.RadioButton) {
                            if (!isSelected) onSelect(value)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = GooseType.MonoLabel.copy(
                            color = if (isSelected) tokens.contentOnActionPrimary else tokens.contentSecondary,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun GooseSettingsStepperRow(
    title: String,
    subtitle: String?,
    valueText: String,
    enabled: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GooseStepButton(
                symbol = "−",
                description = "Decrease $title",
                enabled = enabled,
                onClick = onDecrement,
            )
            Text(
                text = valueText,
                style = GooseType.MonoValue.copy(
                    color = if (enabled) tokens.contentPrimary else tokens.contentTertiary,
                ),
                modifier = Modifier.defaultMinSize(minWidth = 64.dp),
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            GooseStepButton(
                symbol = "+",
                description = "Increase $title",
                enabled = enabled,
                onClick = onIncrement,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseBirthdayPickerDialog(
    currentMillis: Long,
    onPick: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val utc = ZoneOffset.UTC
    val local = ZoneId.systemDefault()
    val initial = Instant.ofEpochMilli(currentMillis).atZone(local).toLocalDate()
        .atStartOfDay(utc).toInstant().toEpochMilli()
    val state = rememberDatePickerState(
        initialSelectedDateMillis = initial,
        yearRange = 1900..LocalDate.now().year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= System.currentTimeMillis()
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    state.selectedDateMillis?.let { ms ->
                        val day = Instant.ofEpochMilli(ms).atZone(utc).toLocalDate()
                        onPick(day.atStartOfDay(local).toInstant().toEpochMilli())
                    }
                    onDismiss()
                },
            ) {
                Text("Save", color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = tokens.contentTertiary)
            }
        },
    ) {
        DatePicker(state = state)
    }
}

internal fun exitGooseSafeMode(context: Context) {
    CrashCapture.clearSafeMode(context)
    GooseMaintenanceWorker.ensureScheduled(context)
    StaleBatteryWorker.ensureScheduled(context)
    StressWidgetRefresh.reconcileSchedule(context)
}

@Composable
internal fun GooseSafeModeBanner(
    onOpenBackup: () -> Unit,
    onViewCrashLog: () -> Unit,
    onExitSafeMode: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.75.dp, tokens.signalWarning.copy(alpha = 0.65f), GooseShapes.Panel)
            .padding(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(tokens.signalWarning))
                Text("SAFE MODE RECOVERY", style = GooseType.MonoLabel.copy(color = tokens.signalWarning))
            }
            Text("ACTIVE", style = GooseType.MonoLabel.copy(color = tokens.signalWarning))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Repeated crashes were detected within 60 s. Optional background workers are paused while your local data remains intact.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GooseGhostButton(text = "Local Backup", onClick = onOpenBackup, modifier = Modifier.weight(1f))
            GooseGhostButton(text = "Crash Log", onClick = onViewCrashLog, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        GoosePrimaryButton(
            text = "Exit Safe Mode",
            onClick = onExitSafeMode,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun GooseCrashLogDialog(
    rawCrashText: String,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val clipboard = LocalClipboardManager.current
    val shown = remember(rawCrashText) { redactStrapLogPii(rawCrashText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Last Captured Crash Log", style = GooseType.CardTitle) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        text = shown,
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(shown)) }) {
                Text("Copy Redacted", color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = tokens.contentTertiary)
            }
        },
    )
}

@Composable
private fun GooseSystemHealthCard(
    report: SystemHealthReport?,
    refreshing: Boolean,
    onRunCheck: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onViewCrashLog: () -> Unit,
    onExitSafeMode: () -> Unit,
    onFixOsReadiness: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val overall = report?.overall ?: HealthStatus.OK
    val overallColor = when (overall) {
        HealthStatus.OK -> tokens.signalRecoveryHigh
        HealthStatus.WARN -> tokens.signalWarning
        HealthStatus.CRITICAL -> tokens.signalRecoveryLow
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "SYSTEM HEALTH",
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    )
                    if (report != null) {
                        val total = report.checks.size
                        val crit = report.checks.count { it.status == HealthStatus.CRITICAL }
                        val warn = report.checks.count { it.status == HealthStatus.WARN }
                        val statusPart = when {
                            crit > 0 -> "$crit CRITICAL"
                            warn > 0 -> "$warn WARN"
                            else -> "ALL OK"
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(overallColor))
                            Text(
                                text = "$total CHECKS ·",
                                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                            )
                            Text(
                                text = statusPart,
                                style = GooseType.MonoLabel.copy(color = overallColor),
                            )
                        }
                    }
                }
                HealthOutlinedPillButton(
                    text = if (refreshing) "CHECKING…" else "RUN CHECK",
                    enabled = !refreshing,
                    onClick = onRunCheck,
                )
            }

            if (report == null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Checking local databases & OS readiness…",
                    style = GooseType.MonoCaption,
                )
            } else {
                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                report.checks.forEachIndexed { idx, item ->
                    if (idx > 0) GooseHairlineDivider()
                    val dotColor = when (GooseLogic.systemHealthDotTone(item)) {
                        GooseHealthDotTone.Ok -> tokens.signalRecoveryHigh
                        GooseHealthDotTone.Warn -> tokens.signalWarning
                        GooseHealthDotTone.Critical -> tokens.signalRecoveryLow
                        GooseHealthDotTone.Neutral -> tokens.contentTertiary
                    }
                    val actionClick: (() -> Unit)? = if (item.status == HealthStatus.OK) null else when (item.id) {
                        HealthCheckId.SYNC_FRESHNESS -> onOpenStrapHub
                        HealthCheckId.DB_INTEGRITY_STORAGE -> onOpenBackupSync
                        HealthCheckId.BACKUP_FRESHNESS -> onOpenBackupSync
                        HealthCheckId.CRASH_SAFE_MODE -> if (item.status == HealthStatus.CRITICAL) onExitSafeMode else onViewCrashLog
                        HealthCheckId.OS_READINESS -> onFixOsReadiness
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .then(
                                if (actionClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = actionClick)
                                else Modifier,
                            )
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.width(18.dp), contentAlignment = Alignment.CenterStart) {
                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = GooseType.TabularSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = GooseLogic.formatDbStorageSummary(item, report.combinedDbMb, report.freeDiskMb),
                                style = GooseType.MonoCaption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (item.actionHint != null && actionClick != null) {
                            Spacer(Modifier.width(8.dp))
                            HealthOutlinedPillButton(
                                text = item.actionHint,
                                onClick = actionClick,
                            )
                        }
                    }
                }
            }
        }
        GooseGridRule()
    }
}

@Composable
private fun HealthOutlinedPillButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .goosePressable(enabled = enabled, pressedScale = 0.96f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(GooseShapes.Card)
                .background(tokens.surfaceElevated)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = GooseType.MonoLabel.copy(
                    color = if (enabled) tokens.contentPrimary else tokens.contentTertiary,
                ),
                maxLines = 1,
            )
        }
    }
}
