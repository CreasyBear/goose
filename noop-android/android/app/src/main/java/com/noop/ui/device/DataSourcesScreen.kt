package com.noop.ui.device

import android.text.format.DateUtils
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.ImportProgress
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs

/**
 * Data sources: Health Connect (what to read, import now, background sync, writing computed metrics back), file
 * imports from other apps and devices, and broadcasting live heart rate. Every import runs on this phone.
 */
@Composable
fun GooseDataSourcesScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val state = rememberDataSourcesState(viewModel)
    val counts = state.counts
    var confirmDeleteApple by remember { mutableStateOf(false) }

    GoosePageShell(title = "Data sources", subtitle = "Imports run on this phone", onBack = onBack) {
        state.importProgress?.let { progress ->
            item(key = "import_progress") {
                GooseStatusStrip(
                    title = "Import in progress",
                    detail = listOfNotNull("${progress.step.name.lowercase().replaceFirstChar { it.uppercase() }} · ${progress.records} records", progress.detail?.takeIf { it.isNotBlank() }).joinToString(" · "),
                    dotColor = tokens.signalStrain,
                    detailMaxLines = 2,
                )
            }
        }
        if (state.importProblems.isNotEmpty()) item(key = "import_problems") {
            GooseSection(title = "Last import notes") {
                state.importProblems.take(4).forEach { problem ->
                    Text("${problem.kindKey?.let { "$it: " }.orEmpty()}${problem.reason}", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
            }
        }
        item(key = "health_connect") {
            GooseSection(title = "Health Connect", trailingDoor = if (state.healthConnectAvailable) "Available" else "Unavailable") {
                GooseKeyValueRow(
                    key = "Imported",
                    value = "${counts?.hcDays ?: 0} days · ${counts?.hcWorkouts ?: 0} workouts",
                    delta = if (state.hcLastSync > 0L) {
                        "Last sync ${DateUtils.getRelativeTimeSpanString(state.hcLastSync, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}"
                    } else null,
                )
                state.hcNote?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
                HealthConnectImporter.ImportCategory.entries.forEach { category ->
                    GooseSwitchRow(
                        title = category.name.lowercase().replaceFirstChar { it.uppercase() },
                        subtitle = "${category.types.count { it in state.hcReadTypes }} of ${category.types.size} metrics selected",
                        checked = category.types.any { it in state.hcReadTypes },
                        onCheckedChange = { on -> state.setHcReadTypes(if (on) state.hcReadTypes + category.types else state.hcReadTypes - category.types.toSet()) },
                    )
                }
                GoosePrimaryButton(
                    text = "Import from Health Connect",
                    enabled = state.healthConnectAvailable && !state.busy && state.hcReadTypes.isNotEmpty(),
                    onClick = state.startHealthConnect,
                    modifier = Modifier.fillMaxWidth(),
                )
                GooseGhostButton(text = "Permissions", enabled = state.healthConnectAvailable, onClick = state.openHealthConnectSettings, modifier = Modifier.fillMaxWidth())
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "Background auto-sync",
                    subtitle = if (state.hcAutoSync) "Every ${state.hcSyncHours} h when available" else "Manual import",
                    checked = state.hcAutoSync,
                    onCheckedChange = { viewModel.setHcAutoSync(it) },
                )
                if (state.hcAutoSync) {
                    GooseUnderlineTabs(items = listOf(6, 12, 24).map { it to "$it h" }, selected = state.hcSyncHours, onSelect = { viewModel.setHcSyncHours(it) })
                }
                GooseSwitchRow(
                    title = "Write computed metrics back",
                    subtitle = state.hcWritebackDetail,
                    checked = state.hcWriteback,
                    onCheckedChange = { on ->
                        viewModel.setHcWriteback(on)
                        if (on) state.startWriteback()
                    },
                )
            }
        }
        item(key = "file_imports") {
            GooseSection(title = "Import from a file") {
                // One row per source; a row is inert while an import is running.
                listOf(
                    Triple("Import historical archive", "Your WHOOP export (.zip or .csv) · ${counts?.whoopDays ?: 0} days · ${counts?.whoopWorkouts ?: 0} workouts", DataFileImport.WhoopExport),
                    Triple("Apple Health", "export.zip or .xml · ${counts?.appleDays ?: 0} days · ${counts?.appleWorkouts ?: 0} workouts", DataFileImport.AppleHealth),
                    Triple("Nutrition CSV", "${counts?.nutritionDays ?: 0} days with calories", DataFileImport.Nutrition),
                    Triple("Lifting CSV (Hevy / Liftosaur)", "${counts?.liftingWorkouts ?: 0} lifting sessions", DataFileImport.Lifting),
                    Triple("Workout files (GPX / TCX / FIT)", "${counts?.activityFiles ?: 0} imported tracks", DataFileImport.ActivityFiles),
                    Triple("Oura / Fitbit / Garmin export", "${counts?.wearableDays ?: 0} imported metric days", DataFileImport.WearableExport),
                    Triple("Xiaomi / Mi Band export", "${counts?.xiaomiDays ?: 0} step days", DataFileImport.Xiaomi),
                ).forEachIndexed { i, (title, subtitle, kind) ->
                    if (i > 0) GooseHairlineDivider()
                    GooseRecordRow(
                        title = title, subtitle = subtitle, subtitleMaxLines = 2, trailingText = "Import", showChevron = false,
                        onClick = if (!state.busy) ({ state.importFile(kind) }) else null,
                    )
                    if (kind == DataFileImport.AppleHealth && ((counts?.appleDays ?: 0) > 0 || (counts?.appleWorkouts ?: 0) > 0)) {
                        GooseTextDoor(text = "Remove Apple Health data", onClick = if (state.busy) null else ({ confirmDeleteApple = true }))
                    }
                }
            }
        }
        item(key = "hr_broadcast") {
            GooseSection(
                title = "Heart rate broadcast",
                trailingDoor = if (state.hrBroadcastAdvertising) "${state.hrBroadcastSubscribers} listening" else "Off",
                showBottomRule = false,
            ) {
                GooseSwitchRow(
                    title = "Broadcast from this phone",
                    subtitle = state.hrBroadcastStatus?.takeIf { it.isNotBlank() } ?: "Sends live heart rate to bike computers or treadmills",
                    checked = state.hrBroadcast,
                    onCheckedChange = { on -> if (on) state.requestAdvertise() else viewModel.setHrBroadcast(false) },
                )
            }
        }
    }

    if (confirmDeleteApple) {
        GooseConfirmDialog(
            onDismissRequest = { confirmDeleteApple = false },
            title = { Text("Remove Apple Health data") },
            text = { Text("Deletes all rows imported from Apple Health. Your WHOOP strap data is untouched.", style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor(text = "Remove", onClick = {
                    confirmDeleteApple = false
                    state.removeAppleHealth()
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { confirmDeleteApple = false }) },
        )
    }
}

/** Everything the Data sources page reads and can start; the page below only lays it out. */
internal class DataSourcesState(
    val counts: DataSourceCounts?,
    val busy: Boolean,
    val importProgress: ImportProgress.State?,
    val importProblems: List<ImportProgress.Problem>,
    val healthConnectAvailable: Boolean,
    val hcReadTypes: Set<HealthConnectImporter.ImportType>,
    val setHcReadTypes: (Set<HealthConnectImporter.ImportType>) -> Unit,
    val hcNote: String?,
    val hcLastSync: Long,
    val hcAutoSync: Boolean,
    val hcSyncHours: Int,
    val hcWriteback: Boolean,
    val hcWritebackDetail: String,
    val startHealthConnect: () -> Unit,
    val openHealthConnectSettings: () -> Unit,
    val startWriteback: () -> Unit,
    val importFile: (DataFileImport) -> Unit,
    val removeAppleHealth: () -> Unit,
    val hrBroadcast: Boolean,
    val hrBroadcastAdvertising: Boolean,
    val hrBroadcastSubscribers: Int,
    val hrBroadcastStatus: String?,
    val requestAdvertise: () -> Unit,
)

/** The file imports the page offers. */
internal enum class DataFileImport { WhoopExport, AppleHealth, Nutrition, Lifting, ActivityFiles, WearableExport, Xiaomi }


internal data class DataSourceCounts(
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
