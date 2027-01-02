package com.noop.ui.device

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.ImportProgress
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.DataSettingsRead
import com.noop.ui.SourcesPage
import com.noop.ui.SourcesPageIntent
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUtilityScreen
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash

/**
 * Data sources: Health Connect (what to read, import now, background sync, writing computed metrics back), file
 * imports from other apps and devices, and broadcasting live heart rate. Every import runs on this phone.
 */
@Composable
fun GooseDataSourcesScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    GooseDataSourcesScreenContent(viewModel = viewModel, onBack = onBack, initialCounts = null)
}

@Composable
internal fun GooseDataSourcesScreenContent(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    initialCounts: DataSourceCounts? = null,
) {
    val restriction = transferRestriction(inSample() || viewModel.sampleSandbox.isActive)
    if (restriction != null) {
        GooseUtilityScreen(title = "Data sources", subtitle = restriction, onBack = onBack) {
            item { SourcesPage(DataSettingsRead(restriction = restriction)) {} }
        }
        return
    }
    val colors = GooseTheme.colors
    val state = rememberDataSourcesState(viewModel)
    val counts = initialCounts ?: state.counts
    var confirmDeleteApple by remember(counts, state.busy) { mutableStateOf(false) }

    GooseUtilityScreen(title = "Data sources", subtitle = "Imports run on this phone", onBack = onBack) {
        item(key = "sources_hero") {
            SourcesPage(DataSettingsRead(
                status = when {
                    counts != null -> "Combined history · ${counts.whoopDays} days · ${counts.whoopWorkouts} workouts"
                    state.countsFailed -> "Could not read source counts."
                    else -> "Reading source counts…"
                },
                detail = state.accessLabel, enabled = state.healthConnectAvailable,
                retry = counts == null && state.countsFailed,
            )) { intent ->
                when (intent) {
                    SourcesPageIntent.Permissions -> state.openHealthConnectSettings()
                    SourcesPageIntent.Retry -> state.retryCounts()
                }
            }
        }
        state.importProgress?.let { progress ->
            item(key = "import_progress") {
                GooseSurface(Tier.Slab, Wash.Active(Signal.Strain), false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    GooseCoreStatusRow(
                        title = "Import in progress",
                        detail = listOfNotNull(
                            "${progress.step.name.lowercase().replaceFirstChar { it.uppercase() }} · ${progress.records} records",
                            progress.detail?.takeIf { it.isNotBlank() },
                        ).joinToString(" · "),
                        dotColor = colors.signalStrain,
                    )
                }}
            }
        }
        if (state.importProblems.isNotEmpty()) {
            item(key = "import_problems") {
                GooseSurface(Tier.Slab, Wash.Active(Signal.Warning), false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText("Last import notes", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                    state.importProblems.take(4).forEach { problem ->
                        CoreText(
                            "${problem.kindKey?.let { "$it: " }.orEmpty()}${problem.reason}",
                            size = 12,
                            color = colors.contentSecondary,
                            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                        )
                    }
                }}
            }
        }
        item(key = "health_connect") {
            GooseSurface(Tier.Slab, if (state.healthConnectAvailable) Wash.Active(Signal.Sleep) else Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText("Health Connect", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); (if (state.healthConnectAvailable) "Available" else "Unavailable")?.takeIf { it.isNotBlank() }?.let { t -> CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) } }
                GooseCoreNavRow(
                    title = "Imported",
                    subtitle = if (state.hcLastSync > 0L) {
                        "Last sync ${DateUtils.getRelativeTimeSpanString(state.hcLastSync, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}"
                    } else null,
                    valueText = counts?.let { "${it.hcDays} days · ${it.hcWorkouts} workouts" } ?: "—",
                )
                state.hcNote?.let {
                    CoreText(
                        it,
                        size = 12,
                        color = colors.signalWarning,
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    )
                }
                HealthConnectImporter.ImportCategory.entries.forEach { category ->
                    val selected = category.types.filter { it in state.hcReadTypes }
                    val granted = state.permissions?.let { grants -> selected.count { it.permission in grants } }
                    GooseCoreSwitchRow(
                        title = category.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() },
                        subtitle = "${selected.size} of ${category.types.size} metrics selected" +
                            if (granted == null || selected.isEmpty()) "" else " · $granted allowed",
                        checked = category.types.any { it in state.hcReadTypes },
                        onCheckedChange = { on -> state.setHcReadTypes(if (on) state.hcReadTypes + category.types else state.hcReadTypes - category.types.toSet()) },
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseCoreActionPill(
                        label = "Import from Health Connect",
                        solid = true,
                        enabled = state.healthConnectAvailable && !state.busy && state.hcReadTypes.isNotEmpty(),
                        onClick = state.startHealthConnect,
                    )
                }
                GooseCoreSwitchRow(
                    title = "Background auto-sync",
                    subtitle = when {
                        !state.hcAutoSync -> "Manual import"
                        !state.canReadHealth -> "Waiting for access to selected metrics"
                        else -> "Every ${state.hcSyncHours} h when available"
                    },
                    enabled = state.hcAutoSync || state.canReadHealth,
                    checked = state.hcAutoSync,
                    onCheckedChange = { viewModel.setHcAutoSync(it) },
                )
                GooseCoreSwitchRow(
                    title = "Write computed metrics back",
                    subtitle = state.hcWritebackDetail,
                    checked = state.hcWriteback,
                    enabled = state.healthConnectAvailable || state.hcWriteback,
                    onCheckedChange = { on ->
                        if (on) state.startWriteback() else viewModel.setHcWriteback(false)
                    },
                )
            }}
        }
        item(key = "file_imports") {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("Import from a file", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                listOf(
                    Triple("Import historical archive", "Your WHOOP export (.zip or .csv)", DataFileImport.WhoopExport),
                    Triple("Apple Health", "export.zip or .xml · ${counts?.appleDays ?: "—"} days · ${counts?.appleWorkouts ?: "—"} workouts", DataFileImport.AppleHealth),
                    Triple("Nutrition CSV", "${counts?.nutritionDays ?: "—"} days with calories", DataFileImport.Nutrition),
                    Triple("Lifting CSV (Strong / Liftosaur)", "${counts?.liftingWorkouts ?: "—"} lifting sessions", DataFileImport.Lifting),
                    Triple("Workout files (GPX / TCX / FIT)", "${counts?.activityFiles ?: "—"} imported tracks", DataFileImport.ActivityFiles),
                    Triple("Fitbit / Garmin export", "${counts?.wearableDays ?: "—"} imported metric values", DataFileImport.WearableExport),
                ).forEachIndexed { i, (title, subtitle, kind) ->
                    GooseCoreNavRow(
                        title = title,
                        subtitle = subtitle,
                        valueText = "Import",
                        enabled = !state.busy,
                        onClick = if (!state.busy) ({ state.importFile(kind) }) else null,
                    )
                    if (kind == DataFileImport.AppleHealth && ((counts?.appleDays ?: 0) > 0 || (counts?.appleWorkouts ?: 0) > 0)) {
                        Row(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                            GooseCoreActionPill(
                                label = "Remove Apple Health data",
                                destructive = true,
                                enabled = !state.busy,
                                onClick = { confirmDeleteApple = true },
                            )
                        }
                    }
                }
            }}
        }
        item(key = "hr_broadcast") {
            GooseSurface(Tier.Slab, if (state.hrBroadcastAdvertising) Wash.Active(Signal.Recovery) else Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText("Heart rate broadcast", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); (if (state.hrBroadcastAdvertising) "${state.hrBroadcastSubscribers} listening" else "Off")?.takeIf { it.isNotBlank() }?.let { t -> CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) } }
                GooseCoreSwitchRow(
                    title = "Broadcast from this phone",
                    subtitle = state.hrBroadcastStatus?.takeIf { it.isNotBlank() } ?: "Sends live heart rate to bike computers or treadmills",
                    checked = state.hrBroadcast,
                    onCheckedChange = { on -> if (on) state.requestAdvertise() else viewModel.setHrBroadcast(false) },
                )
            }}
        }
    }

    if (confirmDeleteApple && counts != null && !state.busy) {
        GooseConfirmModal(
            title = "Remove Apple Health data",
            message = "Removes all Apple Health imports, including ${counts.appleDays} days and ${counts.appleWorkouts} workouts. Your WHOOP strap data stays. ${LossQuestion.CANNOT_UNDO}",
            confirmLabel = "Remove",
            dismissLabel = LossQuestion.KEEP,
            destructive = true,
            onConfirm = {
                confirmDeleteApple = false
                state.removeAppleHealth()
            },
            onDismiss = { confirmDeleteApple = false },
        )
    }
}

/** Everything the Data sources page reads and can start; the page below only lays it out. */
internal class DataSourcesState(
    val counts: DataSourceCounts?,
    val countsFailed: Boolean,
    val retryCounts: () -> Unit,
    val accessLabel: String,
    val permissions: Set<String>?,
    val busy: Boolean,
    val importProgress: ImportProgress.State?,
    val importProblems: List<ImportProgress.Problem>,
    val healthConnectAvailable: Boolean,
    val canReadHealth: Boolean,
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
internal enum class DataFileImport { WhoopExport, AppleHealth, Nutrition, Lifting, ActivityFiles, WearableExport }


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
    val wearableDays: Int,
)
