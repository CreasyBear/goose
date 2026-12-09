package com.noop.ui.today

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUndoSnackbar
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class CaptureSaveFailure(val receipt: UndoableCommitReceipt, cause: Throwable) :
    IllegalStateException(receipt.recoveryMessage ?: "The intake was not saved. Retry when ready.", cause) {
    fun retryDraft(state: IntakeStagingState): IntakeStagingState {
        if (state !is IntakeStagingState.Staging || receipt.recoveryMessage != null) return state
        return state.copy(items = state.items.map { item ->
            if (item is StagedIntakeItem.Dose && item.occurrenceId in receipt.insertedDoseIds) {
                item.copy(occurrenceId = "dose_${UUID.randomUUID()}")
            } else item
        })
    }
}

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
                        if (receipt.undo(enforceWindow = false) is IntakeUndoResult.Undone) onCompensated()
                    } finally {
                        busy = false
                    }
                }
            }
        },
    )
}

@Composable
internal fun UndoReceiptPrompt(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onExpired: () -> Unit,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
    LaunchedEffect(receipt.receiptId, undoInFlight) {
        if (undoInFlight || receipt.recoveryMessage != null) return@LaunchedEffect
        val remainMs = (receipt.committedAtEpochMs + receipt.undoWindowMs - System.currentTimeMillis()).coerceAtLeast(0L)
        delay(remainMs)
        if (!undoInFlight) onExpired()
    }
    GooseUndoSnackbar(
        message = receipt.recoveryMessage ?: receipt.summaryLabel,
        undoLabel = if (undoInFlight) "Undoing…" else "Undo",
        onUndo = { if (!undoInFlight) onUndo() },
        modifier = modifier,
    )
}

@Composable
internal fun FoodEditorWriteStatus(state: DoseWriteState, onDismiss: () -> Unit) {
    if (state == DoseWriteState.Ready) return
    val failed = state is DoseWriteState.Failed
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (failed) "Meal change incomplete" else "Saving meal…", style = GooseType.CardTitle) },
        text = { if (state is DoseWriteState.Failed) Text(state.reason, style = GooseType.Body) },
        confirmButton = {
            if (failed) TextButton(onClick = onDismiss) { Text("Back to meal") }
        },
    )
}
