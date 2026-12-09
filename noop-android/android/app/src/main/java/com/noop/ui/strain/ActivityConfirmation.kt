package com.noop.ui.strain

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.designsystem.*

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.ActivitySuggestions
import com.noop.core.CoreActivity
import com.noop.core.titleOf
import com.noop.core.whenLine
import com.noop.data.WorkoutRow
import com.noop.ui.device.collectCurrentSnapshot
import com.noop.ui.device.ActivitySubmission
import com.noop.ui.AppViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch

@Composable
internal fun ActivityConfirmation(viewModel: AppViewModel, date: LocalDate, origin: String, matchDate: Boolean = false) {
    val controller = ActivitySuggestions.from(LocalContext.current)
    val result = controller.collectCurrentSnapshot()
    val notice by controller.notice.collectAsStateWithLifecycle()
    notice?.let { GooseStatusStrip(title = it, dotColor = GooseTheme.tokens.signalWarning) }
    val snapshot = result ?: return
    val list = snapshot.rows
    val owner = snapshot.scope
    var adjustment by remember(owner) { mutableStateOf<CoreActivity.Item?>(null) }
    val candidate = list.toAsk.firstOrNull {
        !matchDate || Instant.ofEpochSecond(it.start).atZone(ZoneId.systemDefault()).toLocalDate() == date
    }
    val opened = adjustment
    val editing = opened?.takeIf { original -> list.findItem(original.id)?.state == "open" }
    if (opened != null && editing == null) LaunchedEffect(owner, opened.id) { adjustment = null }
    if (candidate != null) ActivitySuggestion(controller, owner, list, candidate, origin) { adjustment = candidate }
    if (editing != null) {
        val row = WorkoutRow(deviceId = owner.owner, startTs = editing.start, endTs = editing.end,
            sport = CoreActivity.sportToken(editing.likelyKind), source = "manual", avgHr = editing.avgBpm)
        ManualWorkoutSheet(date, row, viewModel, suggestionId = editing.id, onConfirmSuggestion = { edit ->
            controller.answer(owner, editing, if (edit.sport.equals("Walking", true)) "walk" else "sport", origin,
                edit.sport, edit.startTs, edit.endTs)
        }, onDismiss = { adjustment = null })
    }
}

@Composable
private fun ActivitySuggestion(
    controller: ActivitySuggestions, owner: ActivitySuggestions.Scope, list: CoreActivity.Result,
    item: CoreActivity.Item, origin: String, onAdjust: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val submission = remember(owner, item.id) { ActivitySubmission() }
    LaunchedEffect(owner, item.id) { controller.markShown(owner, item) }
    fun save(answer: String, sport: String? = null) {
        scope.launch {
            submission.submit(onSaved = {}) { controller.answer(owner, item, answer, origin, sport) }
        }
    }
    val idle = !submission.busy
    GooseStatusStrip(title = titleOf(list, item), detail = whenLine(list, item, withMinutes = true), dotColor = GooseTheme.tokens.signalStrain)
    Row {
        GooseTextDoor("Save", onClick = { save(if (item.likelyKind == "walk") "walk" else "sport", CoreActivity.sportToken(item.likelyKind)) }.takeIf { idle })
        GooseTextDoor("Adjust", onClick = onAdjust.takeIf { idle })
    }
    Row {
        GooseTextDoor("Not training", onClick = { save("everyday") }.takeIf { idle })
        GooseTextDoor("Later", onClick = { scope.launch { controller.later(owner, item) }; Unit }.takeIf { idle })
    }
    submission.error?.let { GooseStatusStrip(title = it, dotColor = GooseTheme.tokens.signalWarning) }
}
