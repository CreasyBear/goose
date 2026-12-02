package com.noop.ui.goose

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.ActivitySuggestions
import com.noop.core.CoreActivity
import com.noop.core.titleOf
import com.noop.core.whenLine
import com.noop.data.WorkoutRow
import com.noop.ui.collectCurrentSnapshot
import com.noop.ui.ActivitySubmission
import com.noop.ui.AppViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch

@Composable
internal fun GooseActivityConfirmation(viewModel: AppViewModel, date: LocalDate, origin: String, matchDate: Boolean = false) {
    val controller = ActivitySuggestions.from(LocalContext.current)
    val result = controller.collectCurrentSnapshot()
    val notice by controller.notice.collectAsStateWithLifecycle()
    notice?.let { GooseStatusStrip(it, dotColor = GooseTheme.tokens.signalWarning) }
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
    if (candidate != null) GooseSuggestionCard(controller, owner, list, candidate, origin) { adjustment = candidate }
    if (editing != null) {
        val row = WorkoutRow(deviceId = owner.owner, startTs = editing.start, endTs = editing.end,
            sport = CoreActivity.sportToken(editing.likelyKind), source = "manual", avgHr = editing.avgBpm)
        GooseManualWorkoutSheet(date, row, viewModel, suggestionId = editing.id, onConfirmSuggestion = { edit ->
            controller.answer(owner, editing, if (edit.sport.equals("Walking", true)) "walk" else "sport", origin,
                edit.sport, edit.startTs, edit.endTs)
        }, onDismiss = { adjustment = null })
    }
}

@Composable
private fun GooseSuggestionCard(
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
    val colors = ButtonDefaults.textButtonColors(contentColor = GooseTheme.tokens.contentPrimary)
    GooseQuietSlab {
        GooseStatusStrip(titleOf(list, item), whenLine(list, item, withMinutes = true), dotColor = GooseTheme.tokens.signalStrain)
        Row {
            TextButton(colors = colors, enabled = !submission.busy, onClick = {
                save(if (item.likelyKind == "walk") "walk" else "sport", CoreActivity.sportToken(item.likelyKind))
            }) { Text("Save") }
            TextButton(colors = colors, enabled = !submission.busy, onClick = onAdjust) { Text("Adjust") }
        }
        Row {
            TextButton(colors = colors, enabled = !submission.busy, onClick = { save("everyday") }) { Text("Not training") }
            TextButton(colors = colors, enabled = !submission.busy, onClick = { scope.launch { controller.later(owner, item) } }) { Text("Later") }
        }
        submission.error?.let { GooseStatusStrip(it, dotColor = GooseTheme.tokens.signalWarning) }
    }
}
