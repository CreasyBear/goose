package com.noop.ui.strain

import androidx.compose.runtime.Composable
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.GooseDrilldownRoute
import kotlinx.coroutines.CancellationException

internal sealed interface WorkoutResolution {
    data object Loading : WorkoutResolution
    data object Missing : WorkoutResolution
    data object Failed : WorkoutResolution
    data class Found(val row: WorkoutRow) : WorkoutResolution
}

internal fun GooseDrilldownRoute.Workout.matches(row: WorkoutRow): Boolean =
    deviceId == row.deviceId && source == row.source && sport == row.sport && startTs == row.startTs && endTs == row.endTs

internal fun GooseDrilldownRoute.Workout.findIn(rows: List<WorkoutRow>): WorkoutRow? {
    rows.firstOrNull(::matches)?.let { return it }
    // Core rows use their source as the device key until joined to Room. Accept only an unambiguous join.
    if (deviceId != source) return null
    return rows.singleOrNull { it.source == source && it.sport == sport && it.startTs == startTs && it.endTs == endTs }
}

internal suspend fun resolveWorkout(target: GooseDrilldownRoute.Workout, read: suspend () -> List<WorkoutRow>): WorkoutResolution =
    try {
        target.findIn(read())?.let(WorkoutResolution::Found) ?: WorkoutResolution.Missing
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        WorkoutResolution.Failed
    }

@Composable
internal fun WorkoutReferenceStatus(
    state: WorkoutResolution,
    target: GooseDrilldownRoute.Workout,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val title = when (state) {
        WorkoutResolution.Loading -> "Loading workout…"
        WorkoutResolution.Failed -> "Couldn’t read the workout."
        WorkoutResolution.Missing -> "${target.sport} workout is no longer available."
        is WorkoutResolution.Found -> return
    }
    GoosePageShell(
        title = target.sport,
        subtitle = null,
        onBack = onBack,
        major = {
            GooseEmptyState(
                title = title,
                reason = if (state == WorkoutResolution.Loading) "Reading session" else "Return to the previous page",
                actionLabel = if (state == WorkoutResolution.Failed) "Retry" else if (state == WorkoutResolution.Missing) "Back" else null,
                onAction = if (state == WorkoutResolution.Failed) onRetry else if (state == WorkoutResolution.Missing) onBack else null,
            )
        },
    ) {}
}
