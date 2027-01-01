package com.noop.ui.strain

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.designsystem.GooseSpacing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.session
import com.noop.core.ActivitySuggestions
import com.noop.core.CoreActivity
import com.noop.core.titleOf
import com.noop.data.WorkoutRow
import com.noop.ui.device.collectCurrentSnapshot
import com.noop.ui.device.ActivitySubmission
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSheetButton
import java.time.LocalDate
import com.noop.domain.GooseSessionClocks
import kotlinx.coroutines.launch

/**
 * What the strap took for a session and nobody has answered yet, as the card of the page. It draws nothing when there is none. With
 * [matchDate] it is one of [date], from 04:00 to 04:00.
 */
@Composable
internal fun ActivityConfirmation(viewModel: AppViewModel, date: LocalDate, origin: String, matchDate: Boolean = false) {
    val controller = ActivitySuggestions.from(LocalContext.current)
    val result = controller.collectCurrentSnapshot()
    val notice by controller.notice.collectAsStateWithLifecycle()
    notice?.let { GooseProblemLine(it) }
    val snapshot = result ?: return
    val list = snapshot.rows
    val owner = snapshot.scope
    var adjustment by remember(owner) { mutableStateOf<CoreActivity.Item?>(null) }
    val zone = GooseSessionClocks.current().zone
    val candidate = list.toAsk.firstOrNull { !matchDate || strainDayOf(it.start, zone) == date }
    val opened = adjustment
    val editing = opened?.takeIf { original -> list.findItem(original.id)?.state == "open" }
    if (opened != null && editing == null) LaunchedEffect(owner, opened.id) { adjustment = null }
    if (candidate != null) ActivitySuggestion(controller, owner, list, candidate, origin) { adjustment = candidate }
    if (editing != null) {
        val row = WorkoutRow(deviceId = owner.owner, startTs = editing.start, endTs = editing.end,
            sport = CoreActivity.sportToken(editing.likelyKind), source = "manual", avgHr = editing.avgBpm)
        // What was typed belongs to the suggestion and not to its row, which the strap may still make longer.
        LogActivitySheet(viewModel, date, onDismiss = { adjustment = null }, editing = row, editingId = editing.id, confirm = { edit ->
            controller.answer(owner, editing, if (edit.sport.equals("Walking", true)) "walk" else "sport", origin,
                edit.sport, edit.startTs, edit.endTs)
        })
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
    val reading = GooseSessionClocks.current().capture()
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseCard(
            title = titleOf(list, item),
            lines = listOf(
                GooseFormatter.session(item.start, minutes = (item.end - item.start) / 60.0, energy = null, zone = reading.zone, today = reading.logicalDay),
            ),
            rows = {
                GooseListRow(
                    title = "Change the type or the times", kind = GooseRowKind.Link(), inSheet = true, enabled = !submission.busy, open = onAdjust,
                )
                GooseListRow(
                    title = "Ask again later", kind = GooseRowKind.Fact(), inSheet = true, enabled = !submission.busy,
                    action = GooseAction("Later") { scope.launch { controller.later(owner, item) } },
                )
            },
            buttons = listOf(
                GooseSheetButton(GooseAction("Not a session") { save("everyday") }, GooseButtonKind.Secondary),
                GooseSheetButton(
                    GooseAction("Save session") { save(if (item.likelyKind == "walk") "walk" else "sport", CoreActivity.sportToken(item.likelyKind)) },
                    GooseButtonKind.Main,
                ),
            ),
            working = submission.busy,
        )
        submission.error?.let { GooseProblemLine(it) }
    }
}
