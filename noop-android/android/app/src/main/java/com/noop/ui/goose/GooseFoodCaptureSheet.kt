package com.noop.ui.goose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

enum class FoodCaptureSubView {
    Main,
    Barcode,
    LabelOcr,
    QuickMacro,
    CoachDescribe,
}

/**
 * Resolves per-line provenance tags forwarded into [StagedIntakeItem.Food] and `CoreFood.logCart` /
 * `CoreFood.quick` so barcode, label OCR, voice, Coach/photo, online, and quick entries never
 * flatten to a hardcoded `"search"` origin.
 */
internal fun resolveFoodCaptureProvenanceOrigin(
    subView: FoodCaptureSubView,
    voiceQueryActive: Boolean = false,
    isOnlineHit: Boolean = false,
    hasPhotoAttachment: Boolean = false,
): String = when (subView) {
    FoodCaptureSubView.Barcode -> {
        val tagged = StagedIntakeItem.Food(key = "barcode", label = "Barcode", origin = "barcode")
        tagged.origin
    }
    FoodCaptureSubView.LabelOcr -> {
        val tagged = StagedIntakeItem.Food(key = "label", label = "Label", origin = "label")
        tagged.origin
    }
    FoodCaptureSubView.QuickMacro -> {
        val quickOrigin = if (voiceQueryActive) "voice" else "quick"
        val tagged = StagedIntakeItem.Food(key = "quick", label = "Quick", origin = quickOrigin)
        tagged.origin
    }
    FoodCaptureSubView.CoachDescribe -> if (hasPhotoAttachment) "photo" else "coach"
    FoodCaptureSubView.Main -> when {
        isOnlineHit -> "online"
        voiceQueryActive -> "voice"
        else -> "search"
    }
}

internal enum class PostCommitOverlayDisposition {
    SHOW_UNDO,
    FINISH_IMMEDIATELY,
    SHOW_CAPTURE_OR_MENU,
}

internal tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

internal fun resolvePostCommitOverlayDisposition(
    waitingUndoFinish: Boolean,
    pendingReceipt: UndoableCommitReceipt?,
    activeDayKey: String,
    nowEpochMs: Long = System.currentTimeMillis(),
    delegatesReceiptToCaller: Boolean = false,
    undoInFlight: Boolean = false,
    reopenNonce: Int = 0,
    lastHandledReopenNonce: Int = 0,
): Pair<PostCommitOverlayDisposition, UndoableCommitReceipt?> {
    if (delegatesReceiptToCaller || reopenNonce > lastHandledReopenNonce || !waitingUndoFinish) {
        return PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU to null
    }
    val activeReceipt = resolveActiveDayUndoReceipt(pendingReceipt, activeDayKey)
        ?.takeIf { undoInFlight || it.isUndoWindowOpen(nowEpochMs) }
    if (activeReceipt != null) {
        return PostCommitOverlayDisposition.SHOW_UNDO to activeReceipt
    }
    return PostCommitOverlayDisposition.FINISH_IMMEDIATELY to null
}

internal abstract class TransientUndoReceiptViewModel : ViewModel() {
    var pendingReceipt by mutableStateOf<UndoableCommitReceipt?>(null)
        private set

    var undoInFlight by mutableStateOf(false)
        private set

    private var expiryJob: Job? = null

    fun publishReceipt(
        receipt: UndoableCommitReceipt,
        expiryScope: CoroutineScope = viewModelScope,
        nowEpochMs: () -> Long = System::currentTimeMillis,
    ) {
        expiryJob?.cancel()
        undoInFlight = false
        pendingReceipt = receipt
        expiryJob = expiryScope.launch {
            val remainingMs = receipt.expiresAtMs - nowEpochMs()
            if (remainingMs > 0L) {
                delay(remainingMs)
            }
            if (!undoInFlight && pendingReceipt?.receiptId == receipt.receiptId) {
                pendingReceipt = null
            }
        }
    }

    fun clearReceipt() {
        expiryJob?.cancel()
        expiryJob = null
        undoInFlight = false
        pendingReceipt = null
    }

    fun pruneIfOrphanedOrExpired(
        waitingUndoFinish: Boolean,
        delegatesReceiptToCaller: Boolean = false,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val current = pendingReceipt ?: return false
        if (delegatesReceiptToCaller || !waitingUndoFinish || (!undoInFlight && !current.isUndoWindowOpen(nowEpochMs))) {
            clearReceipt()
            return true
        }
        return false
    }

    fun onDisposedFromComposition(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations && !undoInFlight) {
            clearReceipt()
        }
    }

    fun performUndo(
        receipt: UndoableCommitReceipt,
        undoScope: CoroutineScope = viewModelScope,
        nowEpochMs: Long = System.currentTimeMillis(),
        onDataMutated: () -> Unit = CoreReaderState::noteDataChanged,
    ) {
        if (undoInFlight || pendingReceipt?.receiptId != receipt.receiptId) return
        expiryJob?.cancel()
        expiryJob = null
        undoInFlight = true
        undoScope.launch {
            try {
                val result = runCatchingCancellable { receipt.undo(nowEpochMs = nowEpochMs) }.getOrNull()
                if (result is IntakeUndoResult.Undone) {
                    onDataMutated()
                }
            } finally {
                if (pendingReceipt?.receiptId == receipt.receiptId) {
                    clearReceipt()
                }
            }
        }
    }
}

internal class FoodCaptureUndoViewModel : TransientUndoReceiptViewModel()

/**
 * Full-screen Layer B Nutrition Capture entry point (`GooseFoodCaptureSheet`), preserving exact
 * binary and source compatibility with `GooseRoot.kt`, `GooseTodayScreen.kt`, and `GooseConciergeComposer.kt`
 * while delegating 100% to [GooseFoodLoggerScreen] + [IntakeCommitExecutor] (`PkFoodSyncEngine.reconcileDay`)
 * + 5-second [IntakeUndoSnackbar].
 */
@Composable
fun GooseFoodCaptureSheet(
    selectedDate: LocalDate,
    onDismiss: () -> Unit,
    onLogged: () -> Unit = onDismiss,
    zone: ZoneId = ZoneId.systemDefault(),
    initialSubView: FoodCaptureSubView = FoodCaptureSubView.Main,
    initialMealSlot: String? = null,
    initialAtEpochSec: Long? = null,
    onCommittedReceipt: ((UndoableCommitReceipt) -> Unit)? = null,
    reopenNonce: Int = 0,
) {
    val context = LocalContext.current
    val undoVm = screenViewModel<FoodCaptureUndoViewModel>()
    var waitingUndoFinish by rememberSaveable { mutableStateOf(false) }
    var handledReopenNonce by rememberSaveable { mutableIntStateOf(reopenNonce) }
    val delegatesReceiptToCaller = onCommittedReceipt != null

    val (disposition, activeReceipt) = resolvePostCommitOverlayDisposition(
        waitingUndoFinish = waitingUndoFinish,
        pendingReceipt = undoVm.pendingReceipt,
        activeDayKey = selectedDate.toString(),
        delegatesReceiptToCaller = delegatesReceiptToCaller,
        undoInFlight = undoVm.undoInFlight,
        reopenNonce = reopenNonce,
        lastHandledReopenNonce = handledReopenNonce,
    )

    LaunchedEffect(waitingUndoFinish, undoVm.pendingReceipt, delegatesReceiptToCaller) {
        undoVm.pruneIfOrphanedOrExpired(
            waitingUndoFinish = waitingUndoFinish,
            delegatesReceiptToCaller = delegatesReceiptToCaller,
        )
    }

    DisposableEffect(undoVm, context, delegatesReceiptToCaller) {
        val hostActivity = context.findHostActivity()
        onDispose {
            if (!delegatesReceiptToCaller) {
                undoVm.onDisposedFromComposition(
                    isChangingConfigurations = hostActivity?.isChangingConfigurations == true,
                )
            }
        }
    }

    LaunchedEffect(reopenNonce) {
        if (reopenNonce > handledReopenNonce) {
            handledReopenNonce = reopenNonce
            undoVm.clearReceipt()
            waitingUndoFinish = false
        }
    }

    LaunchedEffect(disposition) {
        if (disposition == PostCommitOverlayDisposition.FINISH_IMMEDIATELY) {
            undoVm.clearReceipt()
            waitingUndoFinish = false
            onLogged()
        }
    }

    when (disposition) {
        PostCommitOverlayDisposition.SHOW_UNDO -> {
            if (activeReceipt != null) {
                FoodCaptureUndoOverlay(
                    receipt = activeReceipt,
                    undoInFlight = undoVm.undoInFlight,
                    onUndo = { undoVm.performUndo(activeReceipt) },
                    onReopenCapture = {
                        undoVm.clearReceipt()
                        waitingUndoFinish = false
                    },
                    onFinished = {
                        undoVm.clearReceipt()
                        waitingUndoFinish = false
                        onLogged()
                    },
                )
            }
            return
        }
        PostCommitOverlayDisposition.FINISH_IMMEDIATELY -> return
        PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU -> Unit
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        GooseFoodLoggerScreen(
            selectedDate = selectedDate,
            onDismiss = onDismiss,
            onCommitted = { receipt ->
                if (onCommittedReceipt != null) {
                    onCommittedReceipt(receipt)
                    onLogged()
                } else {
                    undoVm.publishReceipt(receipt)
                    waitingUndoFinish = true
                }
            },
            zone = zone,
            initialSubView = initialSubView,
            initialMealSlot = initialMealSlot,
            initialAtEpochSec = initialAtEpochSec,
            showTopChrome = true,
        )
    }
}

@Composable
private fun FoodCaptureUndoOverlay(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onReopenCapture: () -> Unit,
    onFinished: () -> Unit,
) {
    Popup(
        alignment = Alignment.BottomCenter,
        properties = PopupProperties(focusable = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                PkSmallOptionChip(
                    label = "+ LOG MORE",
                    selected = false,
                    onClick = onReopenCapture,
                )
            }
            IntakeUndoSnackbar(
                receipt = receipt,
                undoInFlight = undoInFlight,
                onUndo = onUndo,
                onExpired = onFinished,
            )
        }
    }
}
