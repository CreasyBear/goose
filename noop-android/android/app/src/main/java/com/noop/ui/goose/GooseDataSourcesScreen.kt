package com.noop.ui.goose

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.noop.R
import com.noop.ble.PuffinExperiment
import com.noop.data.DeviceStatus
import com.noop.data.ImportSummary
import com.noop.data.Metric
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.ingest.ActivityFileImporter
import com.noop.ingest.AppleHealthImporter
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.HealthConnectWriter
import com.noop.ingest.ImportProgress
import com.noop.ingest.LiftingImporter
import com.noop.ingest.NutritionCsvImporter
import com.noop.ingest.WearableExportImporter
import com.noop.ingest.WhoopCsvImporter
import com.noop.ingest.XiaomiBandImporter
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import com.noop.ui.emitImportTrace
import com.noop.ui.rememberRequestAdvertise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native Editorial Dawn / Braun-Leica Data Sources & Imports screen (retires legacy
 * `UtilityRoute.DataSources`). All ingestion stays strictly on-device via `com.noop.ingest.*`.
 */
@Composable
fun GooseDataSourcesScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val live by viewModel.live.collectAsStateWithLifecycle()
    val puffinExperiment = remember { PuffinExperiment.from(context) }
    var strapHrBroadcast by remember { mutableStateOf(puffinExperiment.broadcastHr) }
    val hrBroadcast by viewModel.hrBroadcast.collectAsStateWithLifecycle()
    val hrBroadcastAdvertising by viewModel.hrBroadcastAdvertising.collectAsStateWithLifecycle()
    val hrBroadcastSubscribers by viewModel.hrBroadcastSubscribers.collectAsStateWithLifecycle()
    val hrBroadcastStatus by viewModel.hrBroadcastStatus.collectAsStateWithLifecycle()

    val hcAutoSync by viewModel.hcAutoSync.collectAsStateWithLifecycle()
    val hcSyncHours by viewModel.hcSyncHours.collectAsStateWithLifecycle()
    val hcLastSync by viewModel.hcLastSync.collectAsStateWithLifecycle()
    val hcWriteback by viewModel.hcWriteback.collectAsStateWithLifecycle()
    val hcWbStatus by viewModel.hcWritebackStatus.collectAsStateWithLifecycle()

    val importProgress by ImportProgress.state.collectAsStateWithLifecycle()
    val importProblems by ImportProgress.problems.collectAsStateWithLifecycle()
    var startedHere by remember { mutableStateOf(false) }
    val busy = startedHere || importProgress != null

    var hcReadTypes by remember { mutableStateOf(HealthConnectImporter.selectedTypes(context)) }
    var hcNote by remember { mutableStateOf<String?>(null) }
    var confirmDeleteApple by remember { mutableStateOf(false) }

    var whoopDays by remember { mutableStateOf<Int?>(null) }
    var whoopWorkouts by remember { mutableStateOf<Int?>(null) }
    var appleDays by remember { mutableStateOf<Int?>(null) }
    var appleWorkouts by remember { mutableStateOf<Int?>(null) }
    var hcDays by remember { mutableStateOf<Int?>(null) }
    var hcWorkouts by remember { mutableStateOf<Int?>(null) }
    var nutritionDays by remember { mutableStateOf<Int?>(null) }
    var liftingWorkouts by remember { mutableStateOf<Int?>(null) }
    var activityFiles by remember { mutableStateOf<Int?>(null) }
    var xiaomiDays by remember { mutableStateOf<Int?>(null) }
    var wearableDays by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(live.linkEstablished, live.connected) {
        if (live.connected && live.linkEstablished) viewModel.ble.readStrapSharingState()
    }
    DisposableEffect(Unit) {
        val prefs = context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == PuffinExperiment.KEY_BROADCAST_HR) {
                strapHrBroadcast = puffinExperiment.broadcastHr
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(Unit) { viewModel.refreshHcWritebackStatus() }

    suspend fun refreshCounts() {
        val counts = withContext(Dispatchers.IO) {
            val nowS = System.currentTimeMillis() / 1000L
            DataSourceCounts(
                whoopDays = viewModel.mergedDays(viewModel.activeStrapId).size,
                whoopWorkouts = viewModel.repo.workoutsUnion(viewModel.activeStrapId, 0L, nowS).size,
                appleDays = viewModel.repo.appleDailyCount("apple-health", "0000-01-01", "9999-12-31"),
                appleWorkouts = viewModel.repo.workoutsCount("apple-health", 0L, nowS),
                hcDays = viewModel.repo.appleDailyCount("health-connect", "0000-01-01", "9999-12-31"),
                hcWorkouts = viewModel.repo.workoutsCount("health-connect", 0L, nowS),
                nutritionDays = viewModel.repo.metricSeriesKeyCount(NutritionCsvImporter.SOURCE_ID, "calories_in"),
                liftingWorkouts = viewModel.repo.workoutsCount(LiftingImporter.SOURCE_ID, 0L, nowS),
                activityFiles = viewModel.repo.workoutsCount(ActivityFileImporter.SOURCE_ID, 0L, nowS),
                xiaomiDays = viewModel.repo.metricSeriesKeyCount(XiaomiBandImporter.DEFAULT_DEVICE_ID, "steps"),
                wearableDays = WearableExportImporter.Brand.entries.sumOf {
                    viewModel.repo.metricSeriesKeyCount(it.sourceId, "rhr") +
                        viewModel.repo.metricSeriesKeyCount(it.sourceId, "sleep_total_min")
                },
            )
        }
        whoopDays = counts.whoopDays
        whoopWorkouts = counts.whoopWorkouts
        appleDays = counts.appleDays
        appleWorkouts = counts.appleWorkouts
        hcDays = counts.hcDays
        hcWorkouts = counts.hcWorkouts
        nutritionDays = counts.nutritionDays
        liftingWorkouts = counts.liftingWorkouts
        activityFiles = counts.activityFiles
        xiaomiDays = counts.xiaomiDays
        wearableDays = counts.wearableDays
    }

    LaunchedEffect(Unit) { refreshCounts() }

    fun runImport(block: suspend () -> ImportSummary) {
        startedHere = true
        viewModel.viewModelScope.launch {
            val summary = withContext(Dispatchers.IO) {
                try {
                    try {
                        block()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        ImportSummary.failure("Import", t.message ?: "failed")
                    }
                } finally {
                    ImportProgress.end(context)
                }
            }
            if (summary.totalRows > 0) {
                val countsText = summary.counts.entries.joinToString(", ") { "${it.key}=${it.value}" }
                viewModel.ble.externalLog("Import ${summary.source}: $countsText")
            } else {
                viewModel.ble.externalLog("Import ${summary.source} failed: ${summary.message}")
            }
            emitImportTrace(context, viewModel, summary)
            refreshCounts()
            startedHere = false
            Toast.makeText(context, summary.message, Toast.LENGTH_LONG).show()
        }
    }

    val whoopImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { WhoopCsvImporter.importZip(context, uri, viewModel.repo) } }

    val appleImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { AppleHealthImporter.importExport(context, uri, viewModel.repo) } }

    val nutritionImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { NutritionCsvImporter.importCsv(context, uri, viewModel.repo) } }

    val liftingImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) runImport {
            LiftingImporter.importExport(context, uri, viewModel.repo).also { viewModel.loadWorkouts() }
        }
    }

    val wearableImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { WearableExportImporter.importExport(context, uri, viewModel.repo) } }

    val xiaomiImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { XiaomiBandImporter.importExport(context, uri, viewModel.repo) } }

    val activityFileImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) runImport {
            ActivityFileImporter.importExport(context, uri, viewModel.repo).also { summary ->
                viewModel.loadWorkouts()
                if (summary.totalRows > 0) {
                    val now = System.currentTimeMillis() / 1000L
                    viewModel.registerDevice(
                        PairedDeviceRow(
                            id = ActivityFileImporter.SOURCE_ID,
                            brand = "Workout files",
                            model = "",
                            nickname = null,
                            peripheralId = null,
                            sourceKind = SourceKind.activityFile.name,
                            capabilities = Metric.hr.name,
                            status = DeviceStatus.paired.name,
                            addedAt = now,
                            lastSeenAt = now,
                        ),
                        makeActive = false,
                    )
                }
            }
        }
    }

    fun importWithCurrentGrants(afterDialog: Boolean) {
        scope.launch {
            val granted = HealthConnectImporter.grantedPermissions(context)
            val selectedPermissions = HealthConnectImporter.permissionsFor(hcReadTypes)
            val hit = granted.count { it in selectedPermissions }
            val without = HealthConnectImporter.categoriesWithoutGrant(hcReadTypes, granted)
            viewModel.ble.externalLog(
                "Health Connect: ${if (afterDialog) "after the permission request " else ""}" +
                    "$hit of ${selectedPermissions.size} selected permission(s) granted" +
                    if (without.isEmpty()) "" else ", still without a grant: ${without.joinToString(",")}",
            )
            if (HealthConnectImporter.anySelectedGranted(hcReadTypes, granted)) {
                hcNote = null
                runImport { HealthConnectImporter.import(context, viewModel.repo, ProfileStore.from(context).heightCm) }
            } else {
                hcNote = context.getString(R.string.cx_hc_not_granted)
                Toast.makeText(context, context.getString(R.string.cx_hc_not_granted), Toast.LENGTH_LONG).show()
            }
        }
    }

    val hcPermissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { _ ->
        HealthConnectImporter.markPermissionsAsked(context, hcReadTypes)
        importWithCurrentGrants(afterDialog = true)
    }

    val healthConnectAvailable = remember {
        HealthConnectImporter.sdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
    }

    val requestAdvertise = rememberRequestAdvertise(onGranted = { viewModel.setHrBroadcast(true) })

    fun startHealthConnect() {
        scope.launch {
            val granted = HealthConnectImporter.grantedPermissions(context)
            HealthConnectImporter.migrateSelectionFromGrants(context, granted)
            hcReadTypes = HealthConnectImporter.selectedTypes(context)
            if (hcReadTypes.isEmpty()) return@launch
            val request = HealthConnectImporter.permissionsToRequest(context, hcReadTypes, granted)
            if (request.isEmpty()) {
                importWithCurrentGrants(afterDialog = false)
            } else {
                hcPermissionLauncher.launch(request)
            }
        }
    }

    fun openHealthConnectSettings() {
        try {
            context.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
        } catch (_: Throwable) {
            Toast.makeText(context, context.getString(R.string.cx_hc_not_granted), Toast.LENGTH_LONG).show()
        }
    }

    val hcWritePermissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        NoopPrefs.setHcVo2MaxAsked(context, true)
        if (granted.containsAll(HealthConnectWriter.PERMISSIONS)) {
            viewModel.writebackHealthConnectNow()
        } else {
            viewModel.setHcWriteback(false)
            Toast.makeText(context, "Health Connect write access not granted.", Toast.LENGTH_LONG).show()
        }
    }

    val hcVo2MaxPermissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { _ ->
        NoopPrefs.setHcVo2MaxAsked(context, true)
        NoopPrefs.setHcRouteAsked(context, true)
        viewModel.writebackHealthConnectNow()
    }

    fun startWriteback() {
        scope.launch {
            val granted = try {
                HealthConnectImporter.client(context).permissionController.getGrantedPermissions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptySet()
            }
            if (granted.containsAll(HealthConnectWriter.PERMISSIONS + HealthConnectWriter.EXERCISE_PERMISSIONS)) {
                val askVo2 = !granted.containsAll(HealthConnectWriter.VO2MAX_PERMISSIONS) &&
                    !NoopPrefs.hcVo2MaxAsked(context)
                val askRoute = !granted.containsAll(HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS) &&
                    !NoopPrefs.hcRouteAsked(context)
                if (askVo2 || askRoute) {
                    hcVo2MaxPermissionLauncher.launch(
                        (if (askVo2) HealthConnectWriter.VO2MAX_PERMISSIONS else emptySet()) +
                            (if (askRoute) HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS else emptySet()),
                    )
                } else {
                    viewModel.writebackHealthConnectNow()
                }
            } else {
                hcWritePermissionLauncher.launch(
                    HealthConnectWriter.PERMISSIONS + HealthConnectWriter.EXERCISE_PERMISSIONS +
                        HealthConnectWriter.VO2MAX_PERMISSIONS + HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS,
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Data Sources",
            subtitle = "ON-DEVICE IMPORTS & HEALTH CONNECT",
            onBack = onBack,
            instrumentMode = true,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            importProgress?.let { progress ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.signalStrain, GooseShapes.Card)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("IMPORT IN PROGRESS", style = GooseType.MonoLabel.copy(color = tokens.signalStrain))
                    Text("${progress.step.name} · ${progress.records} records", style = GooseType.TabularSmall)
                    val detailLine = progress.detail
                    if (!detailLine.isNullOrBlank()) {
                        Text(detailLine, style = GooseType.Caption)
                    }
                }
            }

            if (importProblems.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.signalWarning, GooseShapes.Card)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("LAST IMPORT NOTES", style = GooseType.MonoLabel.copy(color = tokens.signalWarning))
                    importProblems.take(4).forEach { problem ->
                        val prefix = problem.kindKey?.let { "$it: " }.orEmpty()
                        Text("· $prefix${problem.reason}", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }
                }
            }

            GooseInstrumentPanel(
                title = "ANDROID HEALTH CONNECT",
                trailing = if (healthConnectAvailable) "AVAILABLE" else "UNAVAILABLE",
                trailingColor = if (healthConnectAvailable) tokens.signalRecoveryHigh else tokens.contentTertiary,
            ) {
                Text(
                    text = "${hcDays ?: 0} days · ${hcWorkouts ?: 0} workouts imported",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
                if (hcLastSync > 0L) {
                    val rel = DateUtils.getRelativeTimeSpanString(
                        hcLastSync,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                    )
                    Text(
                        text = "Last sync $rel",
                        style = GooseType.Caption,
                    )
                }
                hcNote?.let { note ->
                    Spacer(Modifier.height(6.dp))
                    Text(note, style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
                Spacer(Modifier.height(10.dp))

                HealthConnectImporter.ImportCategory.entries.forEach { category ->
                    val enabled = category.types.any { it in hcReadTypes }
                    GooseDataToggleRow(
                        title = category.name.lowercase().replaceFirstChar { it.uppercase() },
                        detail = "${category.types.count { it in hcReadTypes }}/${category.types.size} metrics selected",
                        checked = enabled,
                        onCheckedChange = { on ->
                            val next = if (on) hcReadTypes + category.types else hcReadTypes - category.types.toSet()
                            hcReadTypes = next
                            HealthConnectImporter.setSelectedTypes(context, next)
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GoosePrimaryButton(
                        text = "Import Health Connect",
                        enabled = healthConnectAvailable && !busy && hcReadTypes.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        onClick = { startHealthConnect() },
                    )
                    GooseGhostButton(
                        text = "Permissions",
                        enabled = healthConnectAvailable,
                        onClick = { openHealthConnectSettings() },
                    )
                }

                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(8.dp))

                GooseDataToggleRow(
                    title = "Background auto-sync",
                    detail = if (hcAutoSync) "Every ${hcSyncHours}h when available" else "Manual import",
                    checked = hcAutoSync,
                    onCheckedChange = { viewModel.setHcAutoSync(it) },
                )
                if (hcAutoSync) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(6, 12, 24).forEach { hours ->
                            val selected = hcSyncHours == hours
                            GooseGhostButton(
                                text = "${hours}h",
                                modifier = Modifier.weight(1f),
                                containerColor = if (selected) tokens.surfaceActionPrimary else tokens.surfaceElevated,
                                accent = if (selected) tokens.contentOnActionPrimary else tokens.contentPrimary,
                                onClick = { viewModel.setHcSyncHours(hours) },
                            )
                        }
                    }
                }

                val wbDetail = when {
                    hcWbStatus.code.isBlank() -> "Opt-in writeback to Android Health Connect"
                    hcWbStatus.written > 0 -> "Last writeback: ${hcWbStatus.code} (${hcWbStatus.written} records)"
                    else -> "Last writeback: ${hcWbStatus.code}"
                }
                GooseDataToggleRow(
                    title = "Write computed metrics back",
                    detail = wbDetail,
                    checked = hcWriteback,
                    onCheckedChange = { on ->
                        viewModel.setHcWriteback(on)
                        if (on) startWriteback()
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            GooseInstrumentPanel(
                title = "FILE IMPORTS",
                trailing = "OFFLINE",
            ) {
                GooseHairlineRow(
                    title = "WHOOP Export (.zip / .csv)",
                    subtitle = "${whoopDays ?: 0} days · ${whoopWorkouts ?: 0} workouts",
                    icon = Icons.Rounded.MonitorHeart,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { whoopImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*")) }
                    } else null,
                )
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Apple Health (export.zip / .xml)",
                    subtitle = "${appleDays ?: 0} days · ${appleWorkouts ?: 0} workouts",
                    icon = Icons.Rounded.FileUpload,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { appleImportLauncher.launch(arrayOf("application/zip", "text/xml", "*/*")) }
                    } else null,
                )
                if ((appleDays ?: 0) > 0 || (appleWorkouts ?: 0) > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        GooseGhostButton(
                            text = "Remove Apple Health Data",
                            icon = Icons.Rounded.DeleteOutline,
                            accent = tokens.signalRecoveryLow,
                            enabled = !busy,
                            onClick = { confirmDeleteApple = true },
                        )
                    }
                }
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Nutrition CSV",
                    subtitle = "${nutritionDays ?: 0} days with calories",
                    icon = Icons.Rounded.Restaurant,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { nutritionImportLauncher.launch(arrayOf("text/*", "*/*")) }
                    } else null,
                )
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Lifting CSV (Hevy / Liftosaur)",
                    subtitle = "${liftingWorkouts ?: 0} lifting sessions",
                    icon = Icons.Rounded.FitnessCenter,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { liftingImportLauncher.launch(arrayOf("text/*", "*/*")) }
                    } else null,
                )
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Workout Files (GPX / TCX / FIT)",
                    subtitle = "${activityFiles ?: 0} imported tracks",
                    icon = Icons.Rounded.Map,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { activityFileImportLauncher.launch(arrayOf("*/*")) }
                    } else null,
                )
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Oura / Fitbit / Garmin Export",
                    subtitle = "${wearableDays ?: 0} imported metric days",
                    icon = Icons.Rounded.Watch,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { wearableImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*")) }
                    } else null,
                )
                GooseHairlineDivider()
                GooseHairlineRow(
                    title = "Xiaomi / Mi Band Export",
                    subtitle = "${xiaomiDays ?: 0} step days",
                    icon = Icons.Rounded.Watch,
                    trailingText = "IMPORT",
                    onClick = if (!busy) {
                        { xiaomiImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*")) }
                    } else null,
                )
            }

            Spacer(Modifier.height(12.dp))

            GooseInstrumentPanel(
                title = "HEART RATE BROADCAST",
                trailing = if (hrBroadcastAdvertising) "$hrBroadcastSubscribers SUBS" else "OFF",
            ) {
                GooseDataToggleRow(
                    title = "Phone BLE HR peripheral",
                    detail = hrBroadcastStatus?.takeIf { it.isNotBlank() }
                        ?: "Re-broadcast live HR to bike computers or treadmills",
                    checked = hrBroadcast,
                    onCheckedChange = { on ->
                        if (on) requestAdvertise() else viewModel.setHrBroadcast(false)
                    },
                )
                GooseHairlineDivider()
                GooseDataToggleRow(
                    title = "Strap native HR broadcast",
                    detail = "Writes the reversible WHOOP 5/MG advertising flag",
                    checked = strapHrBroadcast,
                    onCheckedChange = { on ->
                        strapHrBroadcast = on
                        puffinExperiment.broadcastHr = on
                        viewModel.ble.setBroadcastHr(on)
                    },
                )
            }

            Spacer(Modifier.height(28.dp))
        }
    }

    if (confirmDeleteApple) {
        AlertDialog(
            onDismissRequest = { confirmDeleteApple = false },
            containerColor = tokens.surfaceSlab,
            title = { Text("Remove Apple Health data", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "Deletes all rows imported under the apple-health source. Your WHOOP strap data is untouched.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteApple = false
                        startedHere = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { viewModel.deletePairedDeviceData("apple-health") }
                                refreshCounts()
                                Toast.makeText(context, "Apple Health data removed.", Toast.LENGTH_SHORT).show()
                            } catch (e: CancellationException) {
                                throw e
                            } finally {
                                startedHere = false
                            }
                        }
                    },
                ) {
                    Text("Remove", style = GooseType.TabularSmall.copy(color = tokens.signalRecoveryLow))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteApple = false }) {
                    Text("Cancel", style = GooseType.Body)
                }
            },
        )
    }
}

private data class DataSourceCounts(
    val whoopDays: Int,
    val whoopWorkouts: Int,
    val appleDays: Int,
    val appleWorkouts: Int,
    val hcDays: Int,
    val hcWorkouts: Int,
    val nutritionDays: Int,
    val liftingWorkouts: Int,
    val activityFiles: Int,
    val xiaomiDays: Int,
    val wearableDays: Int,
)

@Composable
private fun GooseDataToggleRow(
    title: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = GooseType.CardTitle)
            Text(detail, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.contentOnActionPrimary,
                checkedTrackColor = tokens.surfaceActionPrimary,
                uncheckedThumbColor = tokens.contentSecondary,
                uncheckedTrackColor = tokens.surfaceElevated,
                uncheckedBorderColor = tokens.borderGridRule,
            ),
        )
    }
}
