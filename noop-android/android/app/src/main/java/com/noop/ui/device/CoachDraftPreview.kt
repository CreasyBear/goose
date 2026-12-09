package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.noop.core.CoreCoachDrafts
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.ProfileStore
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CoachDraftPreviewModal(
    drafts: CoreCoachDrafts.Drafts,
    onDismiss: () -> Unit,
    onAct: (op: String, id: String) -> Unit,
    onRefreshDrafts: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val weightKg = remember(context) { ProfileStore.from(context).toUserProfile().weightKg }
    var goalReview by remember(drafts.goalId) { mutableStateOf<CoreCoachDrafts.Review?>(null) }
    var goalBusy by remember(drafts.goalId) { mutableStateOf(false) }

    LaunchedEffect(drafts.goalId) {
        val goalId = drafts.goalId ?: return@LaunchedEffect
        goalReview = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreCoachDrafts.review("open", JSONObject().put("id", goalId).put("weightKg", weightKg))
            }.getOrNull()
        }
    }

    fun runGoalReviewOp(op: String, args: JSONObject = JSONObject()) {
        if (goalBusy) return
        goalBusy = true
        scope.launch {
            val next = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    CoreRead.open(context)
                    CoreCoachDrafts.review(op, args.put("weightKg", weightKg))
                }.getOrNull()
            }
            goalBusy = false
            if (next != null) goalReview = next
            if (op == "decline" || next?.applied == true) onRefreshDrafts()
        }
    }

    val selectedRoutines = remember(goalReview) { goalReview?.routines?.filter { it.selected }.orEmpty() }
    val selectedPeriods = remember(goalReview) { goalReview?.periods?.filter { it.selected }.orEmpty() }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = "Coach draft preview",
        subtitle = "Read-only preview until you confirm",
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())) {
            drafts.routine?.let { routine ->
                GooseSection(title = routine.header.ifBlank { "Routine draft" }, trailingDoor = routine.counts) {
                    Text(routine.title, style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    if (routine.rationale.isNotBlank()) {
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Text(routine.rationale, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                    routine.exercises.forEachIndexed { idx, ex ->
                        GooseKeyValueRow(key = ex.title, value = ex.sets.joinToString(" · "), showRule = idx < routine.exercises.lastIndex)
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GoosePrimaryButton(text = "Confirm & Send", onClick = { onAct("routine.send", routine.id) }, modifier = Modifier.weight(1f))
                        GooseGhostButton(text = "Decline", onClick = { onAct("routine.decline", routine.id) }, modifier = Modifier.weight(1f))
                    }
                }
            }

            drafts.workout?.let { workout ->
                GooseSection(title = workout.header.ifBlank { "Workout draft" }) {
                    workout.cards.forEachIndexed { idx, c ->
                        GooseKeyValueRow(key = c.title, value = c.volume, delta = c.date, showRule = idx < workout.cards.lastIndex)
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GoosePrimaryButton(text = "Confirm & Send", onClick = { onAct("workout.send", workout.id) }, modifier = Modifier.weight(1f))
                        GooseGhostButton(text = "Decline", onClick = { onAct("workout.decline", workout.id) }, modifier = Modifier.weight(1f))
                    }
                }
            }

            if (drafts.goalId != null) {
                val review = goalReview
                GooseSection(title = review?.title?.takeIf { it.isNotBlank() } ?: "Goal & routine draft") {
                    when {
                        review == null -> Text("Loading proposal…", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                        !review.open -> Text(review.error ?: "Proposal no longer open.", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        else -> {
                            if (review.rationale.isNotBlank()) {
                                Text(review.rationale, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                                Spacer(Modifier.height(GooseSpacing.S8))
                            }
                            review.goal?.let { g ->
                                Text(g.title.ifBlank { g.templateTitle ?: "Goal" }, style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                                if (g.showBaseline && g.baseline.isNotBlank()) GooseKeyValueRow(key = g.baselineLabel, value = g.baseline)
                                if (g.showTarget && g.target.isNotBlank()) {
                                    GooseKeyValueRow(key = g.targetLabel, value = g.target, showRule = selectedRoutines.isNotEmpty() || selectedPeriods.isNotEmpty())
                                }
                                g.safetyWarning?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
                                g.volumeWarning?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
                            }
                            selectedRoutines.forEachIndexed { idx, rt ->
                                GooseKeyValueRow(key = rt.title, value = rt.detail.ifBlank { rt.linked }, showRule = idx < selectedRoutines.lastIndex || selectedPeriods.isNotEmpty())
                            }
                            selectedPeriods.forEachIndexed { idx, p ->
                                GooseKeyValueRow(key = p.title, value = p.amount, showRule = idx < selectedPeriods.lastIndex)
                            }
                            review.error?.takeIf { it.isNotBlank() }?.let { err ->
                                Text(err, style = GooseType.Caption.copy(color = tokens.signalWarning))
                            }
                            Spacer(Modifier.height(GooseSpacing.S8))
                            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                GoosePrimaryButton(
                                    text = review.labels["apply"]?.ifBlank { "Apply" } ?: "Apply",
                                    enabled = review.canApply && !goalBusy,
                                    onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "start")) },
                                    modifier = Modifier.weight(1f),
                                )
                                GooseGhostButton(
                                    text = review.labels["decline"]?.ifBlank { "Decline" } ?: "Decline",
                                    enabled = !goalBusy,
                                    onClick = { runGoalReviewOp("decline") },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
                drafts.error?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(err, style = GooseType.Caption.copy(color = tokens.signalWarning))
                    Spacer(Modifier.height(GooseSpacing.S8))
                }
                GooseGhostButton(text = "Close", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    val pendingReview = goalReview
    if (pendingReview != null && pendingReview.ask == "replace") {
        GooseConfirmDialog(
            onDismissRequest = { goalReview = pendingReview.copy(ask = null) },
            title = { Text(pendingReview.labels["replaceTitle"]?.ifBlank { "Replace existing goal?" } ?: "Replace existing goal?", style = GooseType.RowTitle) },
            text = {
                Text(
                    pendingReview.labels["replaceText"]?.ifBlank { "Choose whether to replace your active goal or keep both." }
                        ?: "Choose whether to replace your active goal or keep both.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    if (pendingReview.keepBoth) {
                        GooseTextDoor(
                            text = pendingReview.labels["keepBoth"]?.ifBlank { "Keep both" } ?: "Keep both",
                            onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "keep")) },
                        )
                    }
                    GooseTextDoor(
                        text = pendingReview.labels["replace"]?.ifBlank { "Replace" } ?: "Replace",
                        onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "replace")) },
                    )
                }
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { goalReview = pendingReview.copy(ask = null) }) },
        )
    }
}
