package com.noop.ui.goose

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.noop.NoopApplication
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.WhoopRepository
import com.noop.food.FoodDataPrefs
import com.noop.ingest.FoodHealthConnect
import com.noop.ingest.NutritionCsvImporter
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class HealthConnectNutritionState {
    CHECKING,
    UNAVAILABLE,
    NEEDS_PERMISSION,
    GRANTED,
}

/**
 * Streamlined offline-first Food Settings modal sheet.
 *
 * Strictly preserves `0 0 0 0` default network behavior:
 * - Uses the bundled offline BLS food catalog (7,140 foods) with zero remote food-source radio
 *   or online barcode toggle.
 * - Health Connect Nutrition sync & writeback use local OS IPC only.
 * - Nutrition CSV import launches SAF [ActivityResultContracts.OpenDocument] directly into
 *   [NutritionCsvImporter.importCsv] on `Dispatchers.IO`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseFoodSettingsSheet(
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
                if (granted.containsAll(required)) {
                    HealthConnectNutritionState.GRANTED
                } else {
                    HealthConnectNutritionState.NEEDS_PERMISSION
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshHealthConnectState()
    }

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
                        val repo = (context.applicationContext as? NoopApplication)?.repository
                            ?: WhoopRepository.from(context)
                        NutritionCsvImporter.importCsv(context, uri, repo)
                    }.getOrElse { err ->
                        com.noop.data.ImportSummary.failure(
                            "Nutrition",
                            err.message ?: "CSV import failed",
                        )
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "FOOD & NUTRITION",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = "Sync & Import",
                        style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                    )
                }
                GooseGhostButton(
                    text = "Done",
                    onClick = onDismiss,
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceElevated,
                    borderColor = tokens.borderGridRule,
                )
            }

            // 1. Offline Catalog Posture (read-only zero-config)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "OFFLINE FOOD CATALOG",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "11,842 USDA FoodData Central English foods, 7,140 BLS reference foods, custom items & recipes on device.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }

            GooseHairlineDivider(color = tokens.borderHairline)

            // 2. HEALTH CONNECT NUTRITION SYNC
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "HEALTH CONNECT NUTRITION",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    val (hcLabel, hcColor) = when (hcState) {
                        HealthConnectNutritionState.GRANTED -> "CONNECTED" to tokens.signalRecoveryHigh
                        HealthConnectNutritionState.NEEDS_PERMISSION -> "PERMISSION NEEDED" to tokens.signalWarning
                        HealthConnectNutritionState.UNAVAILABLE -> "UNAVAILABLE" to tokens.contentTertiary
                        HealthConnectNutritionState.CHECKING -> "CHECKING" to tokens.contentTertiary
                    }
                    Text(
                        text = hcLabel,
                        style = GooseType.MonoLabel.copy(color = hcColor),
                    )
                }

                SettingsSwitchRow(
                    title = "Write Goose metrics & meals to Health Connect",
                    subtitle = "Mirrors App Settings Health Connect writeback · Syncs NutritionRecord entries",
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
                        text = if (hcState == HealthConnectNutritionState.GRANTED) {
                            "Sync Health Connect Now"
                        } else {
                            "Grant Nutrition Permissions"
                        },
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
                                        hcNotice = syncResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                                            ?: "Health Connect sync failed"
                                    }
                                }
                            } else {
                                runCatching {
                                    hcPermissionLauncher.launch(FoodHealthConnect.READ + FoodHealthConnect.WRITE)
                                }.onFailure {
                                    hcNoticeIsError = true
                                    hcNotice = "Health Connect permission screen unavailable"
                                }
                            }
                        },
                        accent = tokens.contentPrimary,
                        containerColor = tokens.surfaceElevated,
                        borderColor = tokens.borderGridRule,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                hcNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = GooseType.MonoCaption.copy(
                            color = if (hcNoticeIsError) tokens.signalWarning else tokens.contentSecondary,
                        ),
                    )
                }
            }

            GooseHairlineDivider(color = tokens.borderHairline)

            // 3. IMPORT NUTRITION CSV
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "IMPORT NUTRITION CSV",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "Supports NOOP, MyFitnessPal, and Cronometer daily or per-meal CSV exports.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
                GooseGhostButton(
                    text = if (importingCsv) "Importing CSV…" else "Import Nutrition CSV",
                    icon = Icons.Rounded.UploadFile,
                    enabled = !importingCsv,
                    onClick = {
                        csvPickerLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceElevated,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.fillMaxWidth(),
                )
                csvResultText?.let { msg ->
                    Text(
                        text = msg,
                        style = GooseType.MonoCaption.copy(
                            color = if (csvResultIsError) tokens.signalWarning else tokens.signalRecoveryHigh,
                        ),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
            Text(text = subtitle, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.contentOnPrimarySurface,
                checkedTrackColor = tokens.contentPrimary,
                uncheckedThumbColor = tokens.contentSecondary,
                uncheckedTrackColor = tokens.surfaceInstrument,
                uncheckedBorderColor = tokens.borderGridRule,
            ),
        )
    }
}
