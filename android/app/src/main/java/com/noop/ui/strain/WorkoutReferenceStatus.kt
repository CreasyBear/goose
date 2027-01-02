package com.noop.ui.strain

import androidx.compose.runtime.Composable
import com.noop.biohack.format.GooseMissing
import com.noop.data.WorkoutRow
import com.noop.domain.WorkoutEditing
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.presenter.GooseRoute
import kotlinx.coroutines.CancellationException

internal sealed interface WorkoutResolution {
    data object Loading : WorkoutResolution
    data object Missing : WorkoutResolution
    data object Failed : WorkoutResolution
    data class Found(val row: WorkoutRow) : WorkoutResolution
}

internal fun GooseRoute.Workout.matches(row: WorkoutRow): Boolean =
    deviceId == row.deviceId && source == row.source && sport == row.sport && startTs == row.startTs && endTs == row.endTs

internal fun GooseRoute.Workout.findIn(rows: List<WorkoutRow>): WorkoutRow? {
    rows.firstOrNull(::matches)?.let { return it }
    // Core rows use their source as the device key until joined to Room. Accept only an unambiguous join.
    if (deviceId != source) return null
    return rows.singleOrNull { it.source == source && it.sport == sport && it.startTs == startTs && it.endTs == endTs }
}

internal suspend fun resolveWorkout(target: GooseRoute.Workout, read: suspend () -> List<WorkoutRow>): WorkoutResolution =
    try {
        target.findIn(read())?.let(WorkoutResolution::Found) ?: WorkoutResolution.Missing
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        WorkoutResolution.Failed
    }

/** The page of a session while it is looked for, and when it is not there. The same scaffold, so nothing moves when it comes. */
@Composable
internal fun WorkoutReferenceStatus(
    state: WorkoutResolution,
    target: GooseRoute.Workout,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val card: (@Composable () -> Unit)? = when (state) {
        WorkoutResolution.Loading, is WorkoutResolution.Found -> null
        WorkoutResolution.Failed -> ({
            GooseCard(
                title = "This session did not load", lines = listOf("Goose could not read it from the phone."),
                buttons = listOf(GooseSheetButton(GooseAction("Try again", run = onRetry), GooseButtonKind.Main)),
            )
        })
        WorkoutResolution.Missing -> ({
            GooseCard(
                title = "This session is not here any more", lines = listOf("It was deleted, or changed on another page."),
                buttons = listOf(GooseSheetButton(GooseAction("Back", run = onBack), GooseButtonKind.Main)),
            )
        })
    }
    GooseDetailPage(
        header = GooseHeader(title = WorkoutEditing.displaySport(target.sport), back = GooseAction("Back", run = onBack)),
        card = card,
        figure = {
            GooseFigure(
                shown = if (card == null) GooseShown.Loading else GooseShown.Missing(GooseMissing.NotLoaded), size = GooseFigureSize.Medium, label = "Strain",
            )
        },
    )
}
