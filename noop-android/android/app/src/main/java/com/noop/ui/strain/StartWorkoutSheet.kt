package com.noop.ui.strain

import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.WorkoutSport
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.WorkoutEditing
import com.noop.ui.WorkoutVoicePrefs
import androidx.compose.ui.platform.LocalContext
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme

internal val QUICK_SPORT_NAMES = listOf(
    "Running",
    "Strength Training",
    "Cycling",
    "Walking",
    "HIIT",
    "Rowing",
    "Swimming",
    "Sailing",
    "Yoga",
    "Hiking",
)

/**
 * The sport choice for both activity sheets: one row that carries the current sport and opens a vertical list,
 * recent sports first, every sport reachable. Replaces the two private sideways chip strips (each cut off at 16 sports).
 */
@Composable
internal fun WorkoutSportList(
    sports: List<com.noop.analytics.Sport>,
    selectedName: String,
    recentNames: List<String>,
    enabled: Boolean = true,
    onSelect: (com.noop.analytics.Sport) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var open by rememberSaveable { mutableStateOf(false) }
    GooseRecordRow(
        title = "Sport", trailingText = selectedName, trailingColor = tokens.contentPrimary,
        expanded = open, onClick = if (enabled) ({ open = !open }) else null,
    )
    if (!open) return
    val ordered = remember(sports, recentNames) {
        val recents = recentNames.mapNotNull { n -> sports.firstOrNull { it.name.equals(n, ignoreCase = true) } }
        recents + sports.filter { it !in recents }
    }
    LazyColumn(Modifier.fillMaxWidth().height(GooseSpacing.SheetPickerHeight)) {
        items(ordered, key = { it.name }) { sport ->
            GooseRecordRow(
                title = sport.name,
                leadingDotColor = if (sport.name.equals(selectedName, ignoreCase = true)) tokens.signalStrain else null,
                onClick = { onSelect(sport); open = false },
            )
        }
    }
}

/** The sports a person logged most recently, newest first, for the picker's first rows. */
internal fun recentSportNames(workouts: List<WorkoutRow>, limit: Int = 4): List<String> =
    workouts.sortedByDescending { it.startTs }.map { WorkoutEditing.displaySport(it.sport) }.distinct().take(limit)

internal fun isStrengthSportName(sportName: String): Boolean {
    val s = sportName.lowercase()
    return s.contains("strength") || s.contains("weight") || s.contains("lift") ||
        s.contains("functional") || s.contains("crossfit")
}

/** Start a live session: the sport, an optional target zone, and GPS for a distance sport. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StartWorkoutSheet(
    viewModel: AppViewModel,
    onDismiss: () -> Unit,
    onStarted: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sports = remember {
        val quick = QUICK_SPORT_NAMES.mapNotNull { q ->
            WorkoutSport.all.firstOrNull { it.name.equals(q, ignoreCase = true) }
        }
        val rest = WorkoutSport.all.filter { it !in quick }
        quick + rest
    }
    var selectedSport by remember { mutableStateOf(sports.firstOrNull() ?: WorkoutSport.default) }
    var gpsEnabled by remember { mutableStateOf(false) }
    var targetZone by remember { mutableStateOf<Int?>(null) }

    val recents = recentSportNames(viewModel.workouts.collectAsStateWithLifecycle().value)

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = "Start activity",
        subtitle = selectedSport.name,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        ) {
            WorkoutSportList(sports, selectedSport.name, recents) { sport ->
                selectedSport = sport
                if (!sport.isDistanceSport) gpsEnabled = false
            }
            GooseHairlineDivider()
            // Optional target heart-rate zone: one stepper; none is the default.
            GooseStepperRow(
                title = "Target zone",
                subtitle = null,
                valueText = targetZone?.let { "Zone $it" } ?: "None",
                onDecrement = { targetZone = targetZone?.let { if (it > 1) it - 1 else null } },
                onIncrement = { targetZone = ((targetZone ?: 0) + 1).coerceAtMost(5) },
                canDecrement = targetZone != null,
                canIncrement = (targetZone ?: 0) < 5,
            )

            if (selectedSport.isDistanceSport) {
                GooseHairlineDivider()
                GooseSwitchRow(
                    title = "Track route with GPS", subtitle = "Distance and pace on this phone",
                    checked = gpsEnabled, onCheckedChange = { gpsEnabled = it },
                )
            }
            GooseHairlineDivider()
            WorkoutVoiceCues()

            Spacer(Modifier.height(GooseSpacing.S16))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = "Start session",
                    icon = Icons.Rounded.PlayArrow,
                    onClick = {
                        viewModel.startWorkout(
                            sport = selectedSport,
                            gpsEnabled = gpsEnabled,
                            targetZone = targetZone,
                        )
                        onStarted()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(GooseSpacing.S16))
        }
    }
}

/** Workout voice cues (H8): one switch over the existing [WorkoutVoicePrefs], on the Start sheet and the live `⋯`. */
@Composable
internal fun WorkoutVoiceCues() {
    val context = LocalContext.current
    var on by remember(context) { mutableStateOf(WorkoutVoicePrefs.enabled(context)) }
    GooseSwitchRow(
        title = "Workout voice cues",
        subtitle = "Splits and zone alerts, spoken in headphones",
        checked = on,
        onCheckedChange = {
            on = it
            WorkoutVoicePrefs.setBool(context, WorkoutVoicePrefs.ENABLED, it)
        },
    )
}
