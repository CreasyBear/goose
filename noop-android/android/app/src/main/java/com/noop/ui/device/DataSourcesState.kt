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
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.R
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.DataAndRecoveryAdapter
import com.noop.corebridge.DataSettingsQuery
import com.noop.corebridge.HealthAccess
import com.noop.data.DeviceStatus
import com.noop.data.ImportSummary
import com.noop.data.Metric
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.domain.GooseSessionClocks
import com.noop.ingest.ActivityFileImporter
import com.noop.ingest.AppleHealthImporter
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.HealthConnectWriter
import com.noop.ingest.ImportProgress
import com.noop.ingest.LiftingImporter
import com.noop.ingest.NutritionCsvImporter
import com.noop.ingest.WearableExportImporter
import com.noop.ingest.WhoopCsvImporter
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.DeviceErasure
import com.noop.ui.emitImportTrace
import com.noop.ui.presenter.ToolsAndMorePresenter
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

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val strap by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    var revision by remember { mutableStateOf(0) }
    fun refreshCounts() { revision++ }
    // Invalidate all columns together. A cancelled read for an old strap or sync
    // must not overwrite a newer snapshot, even when its store ignores cancellation.
    var allCounts by remember(strap, hcLastSync, revision) { mutableStateOf<DataSourceCounts?>(null) }
    var countsFailed by remember(strap, hcLastSync, revision) { mutableStateOf(false) }
    LaunchedEffect(strap, hcLastSync, revision) {
        val result = runCatchingCancellable { ToolsAndMorePresenter.loadDataSourceCounts(viewModel) }
        countsFailed = result.isFailure
        allCounts = result.getOrNull()?.let {
            DataSourceCounts(it.whoopDays, it.whoopWorkouts, it.appleDays, it.appleWorkouts,
                it.hcDays, it.hcWorkouts, it.nutritionDays, it.liftingWorkouts, it.activityFiles, it.wearableDays)
        }
    }

    var healthConnectAvailable by remember { mutableStateOf(false) }
    var permissions by remember { mutableStateOf<Set<String>?>(null) }
    val writes = HealthConnectWriter.PERMISSIONS
    fun healthAccess(grants: Set<String>?) = DataAndRecoveryAdapter.dataSettings(DataSettingsQuery(
        sample = false, held = false, available = healthConnectAvailable, granted = grants,
        selected = HealthConnectImporter.permissionsFor(hcReadTypes), requiredWrites = writes,
    ))
    suspend fun grants(): Set<String>? = runCatchingCancellable {
        HealthConnectImporter.client(appContext).permissionController.getGrantedPermissions()
    }.getOrNull()

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            refreshCounts()
            viewModel.refreshHcWritebackStatus()
            permissions = null
            hcNote = null
            healthConnectAvailable = runCatchingCancellable { HealthConnectImporter.sdkStatus(context) }.getOrNull() == HealthConnectClient.SDK_AVAILABLE
            if (healthConnectAvailable) {
                val current = grants()
                permissions = current
                if (current != null && hcWriteback && !healthAccess(current).canWriteHealth) {
                    viewModel.setHcWriteback(false)
                    hcNote = "Write access was revoked. Allow it in Health Connect to resume."
                }
            }
        }
    }

    fun runImport(block: suspend () -> ImportSummary) {
        if (startedHere || ImportProgress.state.value != null || !transferAccess(appContext).canTransfer) return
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
    ) { uri -> if (uri != null) runImport { WhoopCsvImporter.importZip(context, uri, viewModel.dataRepo()) } }

    val appleImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { AppleHealthImporter.importExport(context, uri, viewModel.dataRepo()) } }

    val nutritionImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { NutritionCsvImporter.importCsv(context, uri, viewModel.dataRepo()) } }

    val liftingImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) runImport {
            LiftingImporter.importExport(context, uri, viewModel.dataRepo()).also { viewModel.loadWorkouts() }
        }
    }

    val wearableImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) runImport { WearableExportImporter.importExport(context, uri, viewModel.dataRepo()) } }

    val activityFileImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) runImport {
            ActivityFileImporter.importExport(context, uri, viewModel.dataRepo()).also { summary ->
                viewModel.loadWorkouts()
                if (summary.totalRows > 0 && viewModel.pairedDevices().none { it.id == ActivityFileImporter.SOURCE_ID }) {
                    val now = GooseSessionClocks.current().nowSec()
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
        val selected = hcReadTypes
        val generation = viewModel.sampleSandbox.currentGeneration
        DataSourcesImportScope.scope.launch {
            val granted = grants()
            if (granted == null) {
                withContext(Dispatchers.Main) {
                    permissions = null
                    hcNote = "Could not check Health Connect permissions. Try again."
                }
                return@launch
            }
            val selectedPermissions = HealthConnectImporter.permissionsFor(selected)
            val hit = granted.count { it in selectedPermissions }
            val without = HealthConnectImporter.categoriesWithoutGrant(selected, granted)
            viewModel.ble.externalLog(
                "Health Connect: ${if (afterDialog) "after the permission request " else ""}" +
                    "$hit of ${selectedPermissions.size} selected permission(s) granted" +
                    if (without.isEmpty()) "" else ", still without a grant: ${without.joinToString(",")}",
            )
            withContext(Dispatchers.Main) {
                if (selected != hcReadTypes || generation != viewModel.sampleSandbox.currentGeneration ||
                    !transferAccess(appContext).canTransfer) return@withContext
                permissions = granted
                if (healthAccess(granted).canReadHealth) {
                    hcNote = null
                    runImport { HealthConnectImporter.import(appContext, viewModel.dataRepo(), com.noop.core.CoreWearerBody.heightCm()) }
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

    val requestAdvertise = rememberRequestAdvertise(onGranted = { viewModel.setHrBroadcast(true) })

    fun startHealthConnect() {
        scope.launch {
            val granted = grants() ?: run {
                permissions = null
                hcNote = "Could not check Health Connect permissions. Try again."
                return@launch
            }
            permissions = granted
            HealthConnectImporter.migrateSelectionFromGrants(context, granted)
            hcReadTypes = HealthConnectImporter.selectedTypes(context)
            if (hcReadTypes.isEmpty()) return@launch
            val heightAsk = HealthConnectImporter.heightPermissionToRequest(context, hcReadTypes, granted)
            if (heightAsk.isNotEmpty()) HealthConnectImporter.markHeightAsked(context)
            val request = HealthConnectImporter.permissionsToRequest(context, hcReadTypes, granted) + heightAsk
            if (request.isEmpty()) {
                importWithCurrentGrants(afterDialog = false)
            } else {
                runCatchingCancellable { hcPermissionLauncher.launch(request) }
                    .onFailure { hcNote = "Could not open Health Connect. Check permissions in Settings." }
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

    fun finishWriteback(current: Set<String>?) {
        permissions = current
        val allowed = healthAccess(current).canWriteHealth && transferAccess(context).canTransfer
        viewModel.setHcWriteback(allowed)
        if (allowed) {
            hcNote = null
            viewModel.writebackHealthConnectNow()
        } else {
            hcNote = if (current == null) "Could not check write access. Try again."
                else "Write access not granted. Review permissions in Health Connect."
        }
    }

    val hcWritePermissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) {
        // The dialog only returns the subset requested this time.
        scope.launch { finishWriteback(grants()) }
    }

    fun startWriteback() {
        scope.launch {
            val current = grants() ?: return@launch finishWriteback(null)
            val missing = buildSet {
                addAll(writes)
                addAll(HealthConnectWriter.EXERCISE_PERMISSIONS)
                if (!NoopPrefs.hcVo2MaxAsked(context)) addAll(HealthConnectWriter.VO2MAX_PERMISSIONS)
                if (!NoopPrefs.hcRouteAsked(context)) addAll(HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS)
            } - current
            if (missing.isEmpty()) {
                finishWriteback(current)
            } else {
                runCatchingCancellable { hcWritePermissionLauncher.launch(missing) }.onSuccess {
                    if (missing.any { it in HealthConnectWriter.VO2MAX_PERMISSIONS }) NoopPrefs.setHcVo2MaxAsked(context, true)
                    if (missing.any { it in HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS }) NoopPrefs.setHcRouteAsked(context, true)
                }.onFailure { hcNote = "Could not open Health Connect. Check permissions in Settings." }
            }
        }
    }

    val access = healthAccess(permissions)
    val accessLabel = when (access.access) {
        HealthAccess.Unavailable -> "Health Connect is unavailable."
        HealthAccess.Unchecked -> "Health Connect permissions have not been verified."
        HealthAccess.NoneSelected -> "Select metrics to import."
        HealthAccess.NoAccess -> "No selected read permissions granted."
        HealthAccess.Partial -> "Some selected read permissions are off."
        HealthAccess.Granted -> "All selected read permissions granted."
    }
    return DataSourcesState(
        counts = allCounts, countsFailed = countsFailed, retryCounts = ::refreshCounts,
        accessLabel = accessLabel, permissions = permissions, busy = busy, importProgress = importProgress, importProblems = importProblems,
        healthConnectAvailable = healthConnectAvailable, hcReadTypes = hcReadTypes,
        canReadHealth = access.canReadHealth,
        setHcReadTypes = { next ->
            hcReadTypes = next
            HealthConnectImporter.setSelectedTypes(context, next)
        },
        hcNote = hcNote, hcLastSync = hcLastSync, hcAutoSync = hcAutoSync, hcSyncHours = hcSyncHours, hcWriteback = hcWriteback && access.canWriteHealth,
        hcWritebackDetail = when {
            hcWriteback && !access.canWriteHealth -> "Write access unavailable. Check permissions."
            hcWbStatus.code.isBlank() -> "Writes only permitted metrics. Workouts, routes and VO₂ max have separate permissions."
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
            }
        },
        removeAppleHealth = remove@{
            if (startedHere || !transferAccess(appContext).canTransfer) return@remove
            startedHere = true
            val generation = viewModel.noopApp.writerAdmission.currentGeneration()
            scope.launch {
                try {
                    val erased = viewModel.deletePairedDeviceData(com.noop.data.WhoopRepository.APPLE_HEALTH_SOURCE, generation)
                    refreshCounts()
                    val message = when (erased) {
                        DeviceErasure.Complete -> "Apple Health data removed."
                        DeviceErasure.MotionPending -> "Apple Health data removed. Check device files in Paired devices."
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                } catch (e: com.noop.core.CoreUserInputs.RestartRequired) {
                    Toast.makeText(context, e.message, Toast.LENGTH_LONG).show()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    refreshCounts()
                    Toast.makeText(context, "Removal was not confirmed. Check the data and Paired devices.", Toast.LENGTH_LONG).show()
                } finally {
                    startedHere = false
                }
            }
        },
        hrBroadcast = hrBroadcast, hrBroadcastAdvertising = hrBroadcastAdvertising, hrBroadcastSubscribers = hrBroadcastSubscribers,
        hrBroadcastStatus = hrBroadcastStatus, requestAdvertise = requestAdvertise,
    )
}
