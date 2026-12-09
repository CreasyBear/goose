package com.noop.ui.device

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-lifetime scope for imports started on Data Sources (REAL-NOOPBAK A6). A Health Connect import advances
 * its change tokens as it goes; run on the screen's scope, leaving the screen mid-import cancelled it (13 times in
 * one real log). The import now outlives the page; only its toast and counts refresh need the page.
 */
internal object DataSourcesImportScope {
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

/**
 * Run one import [block] on [scope], never as a child of the caller's (composition) scope, and hand its summary
 * to [onDone]. A thrown import becomes a failure summary; cancellation of [scope] itself still propagates.
 */
internal fun launchDetachedImport(
    scope: CoroutineScope,
    appContext: Context,
    block: suspend () -> ImportSummary,
    onDone: suspend (ImportSummary) -> Unit,
): Job = scope.launch {
    val summary = try {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ImportSummary.failure("Import", t.message ?: "failed")
        }
    } finally {
        ImportProgress.end(appContext)
    }
    onDone(summary)
}

@Composable
internal fun rememberDataSourcesState(viewModel: AppViewModel): DataSourcesState {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()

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
        launchDetachedImport(DataSourcesImportScope.scope, appContext, block) { summary -> withContext(Dispatchers.Main) {
            if (summary.totalRows > 0) {
                val countsText = summary.counts.entries.joinToString(", ") { "${it.key}=${it.value}" }
                viewModel.ble.externalLog("Import ${summary.source}: $countsText")
            } else {
                viewModel.ble.externalLog("Import ${summary.source} failed: ${summary.message}")
            }
            emitImportTrace(appContext, viewModel, summary)
            refreshCounts()
            startedHere = false
            Toast.makeText(appContext, summary.message, Toast.LENGTH_LONG).show()
        } }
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
        // Off the composition scope too (A6): the grant read is the first step of the import, not of the page.
        DataSourcesImportScope.scope.launch {
            val granted = HealthConnectImporter.grantedPermissions(appContext)
            val selectedPermissions = HealthConnectImporter.permissionsFor(hcReadTypes)
            val hit = granted.count { it in selectedPermissions }
            val without = HealthConnectImporter.categoriesWithoutGrant(hcReadTypes, granted)
            viewModel.ble.externalLog(
                "Health Connect: ${if (afterDialog) "after the permission request " else ""}" +
                    "$hit of ${selectedPermissions.size} selected permission(s) granted" +
                    if (without.isEmpty()) "" else ", still without a grant: ${without.joinToString(",")}",
            )
            withContext(Dispatchers.Main) {
                if (HealthConnectImporter.anySelectedGranted(hcReadTypes, granted)) {
                    hcNote = null
                    runImport { HealthConnectImporter.import(appContext, viewModel.repo, ProfileStore.from(appContext).heightCm) }
                } else {
                    hcNote = appContext.getString(R.string.cx_hc_not_granted)
                    Toast.makeText(appContext, appContext.getString(R.string.cx_hc_not_granted), Toast.LENGTH_LONG).show()
                }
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
            val heightAsk = HealthConnectImporter.heightPermissionToRequest(context, hcReadTypes, granted)
            if (heightAsk.isNotEmpty()) HealthConnectImporter.markHeightAsked(context)
            val request = HealthConnectImporter.permissionsToRequest(context, hcReadTypes, granted) + heightAsk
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

    val allCounts = if (whoopDays == null) null else DataSourceCounts(
        whoopDays = whoopDays ?: 0, whoopWorkouts = whoopWorkouts ?: 0, appleDays = appleDays ?: 0, appleWorkouts = appleWorkouts ?: 0,
        hcDays = hcDays ?: 0, hcWorkouts = hcWorkouts ?: 0, nutritionDays = nutritionDays ?: 0, liftingWorkouts = liftingWorkouts ?: 0,
        activityFiles = activityFiles ?: 0, xiaomiDays = xiaomiDays ?: 0, wearableDays = wearableDays ?: 0,
    )
    return DataSourcesState(
        counts = allCounts, busy = busy, importProgress = importProgress, importProblems = importProblems,
        healthConnectAvailable = healthConnectAvailable, hcReadTypes = hcReadTypes,
        setHcReadTypes = { next ->
            hcReadTypes = next
            HealthConnectImporter.setSelectedTypes(context, next)
        },
        hcNote = hcNote, hcLastSync = hcLastSync, hcAutoSync = hcAutoSync, hcSyncHours = hcSyncHours, hcWriteback = hcWriteback,
        hcWritebackDetail = when {
            hcWbStatus.code.isBlank() -> "Sends heart rate, vitals, sleep, workouts and VO2 max; never steps or active energy"
            hcWbStatus.written > 0 -> "Last writeback: ${hcWbStatus.code} (${hcWbStatus.written} records)"
            else -> "Last writeback: ${hcWbStatus.code}"
        },
        startHealthConnect = ::startHealthConnect, openHealthConnectSettings = ::openHealthConnectSettings, startWriteback = ::startWriteback,
        importFile = { kind ->
            when (kind) {
                DataFileImport.WhoopExport -> whoopImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*"))
                DataFileImport.AppleHealth -> appleImportLauncher.launch(arrayOf("application/zip", "text/xml", "*/*"))
                DataFileImport.Nutrition -> nutritionImportLauncher.launch(arrayOf("text/*", "*/*"))
                DataFileImport.Lifting -> liftingImportLauncher.launch(arrayOf("text/*", "*/*"))
                DataFileImport.ActivityFiles -> activityFileImportLauncher.launch(arrayOf("*/*"))
                DataFileImport.WearableExport -> wearableImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*"))
                DataFileImport.Xiaomi -> xiaomiImportLauncher.launch(arrayOf("application/zip", "text/*", "*/*"))
            }
        },
        removeAppleHealth = {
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
        hrBroadcast = hrBroadcast, hrBroadcastAdvertising = hrBroadcastAdvertising, hrBroadcastSubscribers = hrBroadcastSubscribers,
        hrBroadcastStatus = hrBroadcastStatus, requestAdvertise = requestAdvertise,
    )
}
