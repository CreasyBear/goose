package com.noop.ui.nutrition

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.noop.NoopApplication
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository
import com.noop.food.FoodDataPrefs
import com.noop.ingest.FoodHealthConnect
import com.noop.ingest.NutritionCsvImporter
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class HealthConnectNutritionState {
    CHECKING,
    UNAVAILABLE,
    NEEDS_PERMISSION,
    GRANTED,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FoodSettingsSheet(
    onDismiss: () -> Unit,
    onMutated: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val prefs = remember(context) { FoodDataPrefs(context) }
    var writeHealth by remember {
        mutableStateOf(NoopPrefs.hcWriteback(context) || prefs.writeHealth)
    }

    var hcState by remember { mutableStateOf(HealthConnectNutritionState.CHECKING) }
    var hcNotice by remember { mutableStateOf<String?>(null) }
    var hcNoticeIsError by remember { mutableStateOf(false) }

    var importingCsv by remember { mutableStateOf(false) }
    var csvResultText by remember { mutableStateOf<String?>(null) }
    var csvResultIsError by remember { mutableStateOf(false) }

    suspend fun refreshHealthConnectState() {
        hcState = withContext(Dispatchers.IO) {
            val status = runCatchingCancellable {
                HealthConnectClient.getSdkStatus(context)
            }.getOrDefault(HealthConnectClient.SDK_UNAVAILABLE)
            if (status != HealthConnectClient.SDK_AVAILABLE) {
                HealthConnectNutritionState.UNAVAILABLE
            } else {
                val granted = runCatchingCancellable {
                    HealthConnectClient.getOrCreate(context)
                        .permissionController
                        .getGrantedPermissions()
                }.getOrDefault(emptySet())
                val required = FoodHealthConnect.READ + FoodHealthConnect.WRITE
                if (granted.containsAll(required)) HealthConnectNutritionState.GRANTED else HealthConnectNutritionState.NEEDS_PERMISSION
            }
        }
    }

    LaunchedEffect(Unit) { refreshHealthConnectState() }

    val hcPermissionLauncher = rememberLauncherForActivityResult(
        contract = PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        scope.launch {
            val required = FoodHealthConnect.READ + FoodHealthConnect.WRITE
            if (granted.containsAll(required)) {
                hcState = HealthConnectNutritionState.GRANTED
                val importResult = withContext(Dispatchers.IO) {
                    runCatchingCancellable {
                        CoreRead.open(context)
                        FoodHealthConnect.importDays(context)
                    }
                }
                if (importResult.isSuccess) {
                    hcNoticeIsError = false
                    hcNotice = "Health Connect nutrition permissions granted"
                    CoreReaderState.noteDataChanged()
                    onMutated()
                } else {
                    hcNoticeIsError = true
                    hcNotice = "Health Connect permissions granted; sync failed"
                }
            } else {
                refreshHealthConnectState()
                hcNoticeIsError = true
                hcNotice = "Health Connect permissions not granted"
            }
        }
    }

    val csvPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            importingCsv = true
            csvResultText = null
            csvResultIsError = false
            try {
                val summary = withContext(Dispatchers.IO) {
                    runCatchingCancellable {
                        CoreRead.open(context)
                        val repo = (context.applicationContext as? NoopApplication)?.repository ?: WhoopRepository.from(context)
                        NutritionCsvImporter.importCsv(context, uri, repo)
                    }.getOrElse { err ->
                        ImportSummary.failure("Nutrition", err.message ?: "CSV import failed")
                    }
                }
                val importedCount = summary.counts["metricSeries"] ?: 0
                csvResultIsError = importedCount <= 0
                csvResultText = summary.message
                if (importedCount > 0) {
                    CoreReaderState.noteDataChanged()
                    onMutated()
                }
            } finally {
                importingCsv = false
            }
        }
    }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = "Sync & import",
        subtitle = "Food & nutrition",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseSection(title = "Offline food catalog") {
                Text(
                    text = "18,982 reference foods, custom items & saved meals stored locally on device.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }

            val hcLabel = when (hcState) {
                HealthConnectNutritionState.GRANTED -> "Connected"
                HealthConnectNutritionState.NEEDS_PERMISSION -> "Permission needed"
                HealthConnectNutritionState.UNAVAILABLE -> "Unavailable"
                HealthConnectNutritionState.CHECKING -> "Checking"
            }
            GooseSection(title = "Health Connect nutrition", trailingDoor = hcLabel) {
                GooseSwitchRow(
                    title = "Write meals & metrics to Health Connect",
                    subtitle = "Mirrors App Settings Health Connect writeback",
                    checked = writeHealth,
                    onCheckedChange = { enabled ->
                        writeHealth = enabled
                        prefs.writeHealth = enabled
                        NoopPrefs.setHcWriteback(context, enabled)
                        onMutated()
                    },
                )
                if (hcState == HealthConnectNutritionState.NEEDS_PERMISSION || hcState == HealthConnectNutritionState.GRANTED) {
                    GooseGhostButton(
                        text = if (hcState == HealthConnectNutritionState.GRANTED) "Sync Health Connect now" else "Grant nutrition permissions",
                        onClick = {
                            if (hcState == HealthConnectNutritionState.GRANTED) {
                                scope.launch {
                                    val syncResult = withContext(Dispatchers.IO) {
                                        runCatchingCancellable {
                                            CoreRead.open(context)
                                            FoodHealthConnect.importDays(context)
                                        }
                                    }
                                    if (syncResult.isSuccess) {
                                        hcNoticeIsError = false
                                        hcNotice = "Health Connect nutrition synced"
                                        CoreReaderState.noteDataChanged()
                                        onMutated()
                                    } else {
                                        hcNoticeIsError = true
                                        hcNotice = syncResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "Health Connect sync failed"
                                    }
                                }
                            } else {
                                runCatchingCancellable {
                                    hcPermissionLauncher.launch(FoodHealthConnect.READ + FoodHealthConnect.WRITE)
                                }.onFailure {
                                    hcNoticeIsError = true
                                    hcNotice = "Health Connect permission screen unavailable"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                hcNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = GooseType.Caption.copy(color = if (hcNoticeIsError) tokens.signalWarning else tokens.contentSecondary),
                    )
                }
            }

            GooseSection(title = "Import nutrition CSV", showBottomRule = false) {
                Text(
                    text = "Supports MyFitnessPal, Cronometer, and standard daily or per-meal CSV exports.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
                GooseGhostButton(
                    text = if (importingCsv) "Importing CSV…" else "Import nutrition CSV",
                    icon = Icons.Rounded.UploadFile,
                    enabled = !importingCsv,
                    onClick = { csvPickerLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                csvResultText?.let { msg ->
                    Text(
                        text = msg,
                        style = GooseType.Caption.copy(color = if (csvResultIsError) tokens.signalWarning else tokens.contentSecondary),
                    )
                }
                GooseTextDoor("Done", onClick = onDismiss)
            }
        }
    }
}
