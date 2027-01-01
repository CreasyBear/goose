package com.noop.ui.capture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.noop.ui.biohack.CaptureAction
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.GooseUndoSnackbar
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import java.util.UUID
import kotlinx.coroutines.launch

internal class CaptureSaveFailure(
    val receipt: UndoableCommitReceipt,
    cause: Throwable,
    /** What was being written when it failed, as the tray names it. */
    failedLabel: String? = null,
    /** True when everything written before the failure was taken back, so nothing is saved. */
    val rolledBack: Boolean = false,
    /** The tray ids of the doses that were written and then taken back. */
    private val takenBackItems: Set<String> = emptySet(),
) : IllegalStateException(receipt.recoveryMessage ?: captureFailureMessage(failedLabel), cause) {
    fun retryDraft(state: IntakeStagingState): IntakeStagingState {
        if (state !is IntakeStagingState.Staging || receipt.recoveryMessage != null) return state
        return state.copy(items = state.items.map { item ->
            if (item is StagedIntakeItem.Dose && item.occurrenceId in takenBackItems) {
                item.copy(occurrenceId = "dose_${UUID.randomUUID()}")
            } else item
        })
    }
}

internal fun captureFailureMessage(failedLabel: String?): String =
    if (failedLabel == null) "The intake was not saved. Retry when ready."
    else "$failedLabel could not be saved, so nothing was. Retry when ready."

/** The rows are gone, whether this tap took them back or an earlier one did. */
internal fun captureIsCompensated(result: IntakeUndoResult): Boolean =
    result is IntakeUndoResult.Undone || result == IntakeUndoResult.AlreadyUndone

@Composable
internal fun CaptureSaveRecovery(failure: CaptureSaveFailure?, onCompensated: () -> Unit) {
    val receipt = failure?.receipt ?: return
    val scope = rememberCoroutineScope()
    var busy by remember(receipt.receiptId) { mutableStateOf(false) }
    val message = receipt.recoveryMessage ?: receipt.summaryLabel
    GooseUndoSnackbar(
        message = message,
        undoLabel = if (busy) "Undoing…" else "Undo",
        onUndo = {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        if (captureIsCompensated(receipt.undo(enforceWindow = false))) onCompensated()
                    } finally {
                        busy = false
                    }
                }
            }
        },
    )
}

/**
 * Typed meal write failure line with explicit retry & dismiss actions (`DC-P3FBW-083`).
 * Keeps dose capture recovery ([CaptureSaveFailure], [CaptureSaveRecovery]) untouched.
 */
@Composable
internal fun FoodEditorWriteStatus(
    state: DoseWriteState,
    onDismiss: () -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    when (state) {
        DoseWriteState.Ready -> Unit
        DoseWriteState.Pending -> GooseState(StateSpec(StateSpec.Kind.Loading, "Saving meal"), {})
        is DoseWriteState.Failed -> {
            CoreText(state.reason, size = 14)
            if (onRetry != null) {
                CaptureAction("retry-meal-write", "Retry save", onClick = onRetry)
            }
            CaptureAction("back-to-meal", "Back to meal", onClick = onDismiss)
        }
    }
}
