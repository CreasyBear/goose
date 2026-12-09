package com.noop.ui.today

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.biohack.GooseIntakeCaptureTab
import com.noop.ui.nutrition.PostCommitOverlayDisposition
import com.noop.ui.nutrition.TransientUndoReceiptViewModel
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.nutrition.findHostActivity
import com.noop.ui.nutrition.resolvePostCommitOverlayDisposition
import com.noop.ui.biohack.IntakeCaptureSheet
import com.noop.ui.logicalDayNow
import java.time.LocalDate

internal val UndoOverlayBottomClearance = GooseSpacing.UndoBottomClearance

enum class GooseQuickAction {
    StartActivity,
    LogMeal,
    LogDoseBodyLoad,
    AddPastActivity,
    AddNap,
    DailyJournal,
    PrivateCoach,
    LiveHrStress,
}

internal sealed interface GooseQuickActionDisposition {
    data class OpenInPlaceIntakeCapture(val tab: GooseIntakeCaptureTab) : GooseQuickActionDisposition
    data class DelegateToHost(val action: GooseQuickAction) : GooseQuickActionDisposition
}

internal fun resolveGooseQuickActionDisposition(
    action: GooseQuickAction,
): GooseQuickActionDisposition = when (action) {
    GooseQuickAction.LogDoseBodyLoad ->
        GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.DOSE_AND_STACK)
    GooseQuickAction.LogMeal ->
        GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.FOOD_AND_DRINK)
    GooseQuickAction.StartActivity,
    GooseQuickAction.AddPastActivity,
    GooseQuickAction.AddNap,
    GooseQuickAction.DailyJournal,
    GooseQuickAction.PrivateCoach,
    GooseQuickAction.LiveHrStress,
    -> GooseQuickActionDisposition.DelegateToHost(action)
}

internal class ActionSheetUndoViewModel : TransientUndoReceiptViewModel()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseActionSheet(
    onDismiss: () -> Unit,
    onAction: (GooseQuickAction) -> Unit,
    selectedDate: LocalDate = logicalDayNow(),
    onOpenIntakeCapture: ((GooseIntakeCaptureTab) -> Unit)? = null,
    reopenNonce: Int = 0,
    initialCaptureTab: GooseIntakeCaptureTab? = null,
    onOpenDose: ((String, Long) -> Unit)? = null,
    intakeCaptureSlot: (@Composable (
        selectedDate: LocalDate,
        initialTab: GooseIntakeCaptureTab,
        onDismiss: () -> Unit,
        onCommitted: (UndoableCommitReceipt) -> Unit,
        onOpenAnalytics: () -> Unit,
        onOpenFullFoodScanner: () -> Unit,
    ) -> Unit)? = { date, tab, dismiss, committed, openAnalytics, openScanner ->
        IntakeCaptureSheet(
            selectedDate = date, initialTab = tab, onDismiss = dismiss,
            onCommitted = committed, onOpenAnalytics = openAnalytics, onOpenFullFoodScanner = openScanner,
        )
    },
) {
    val context = LocalContext.current
    val coachEnabled = remember(context) { NoopPrefs.coachEnabled(context) }
    val undoVm = screenViewModel<ActionSheetUndoViewModel>()
    var activeCaptureTabName by rememberSaveable { mutableStateOf(initialCaptureTab?.name) }
    val activeCaptureTab = activeCaptureTabName?.let { raw ->
        GooseIntakeCaptureTab.entries.firstOrNull { it.name == raw }
    }
    var waitingUndoFinish by rememberSaveable { mutableStateOf(false) }
    var handledReopenNonce by rememberSaveable { mutableIntStateOf(reopenNonce) }

    val (undoDisposition, activeUndoReceipt) = resolvePostCommitOverlayDisposition(
        waitingUndoFinish = waitingUndoFinish,
        pendingReceipt = undoVm.pendingReceipt,
        activeDayKey = selectedDate.toString(),
        undoInFlight = undoVm.undoInFlight,
        reopenNonce = reopenNonce,
        lastHandledReopenNonce = handledReopenNonce,
    )

    LaunchedEffect(waitingUndoFinish, undoVm.pendingReceipt) {
        undoVm.pruneIfOrphanedOrExpired(waitingUndoFinish = waitingUndoFinish)
    }

    DisposableEffect(undoVm, context) {
        val hostActivity = context.findHostActivity()
        onDispose {
            undoVm.onDisposedFromComposition(
                isChangingConfigurations = hostActivity?.isChangingConfigurations == true,
            )
        }
    }

    LaunchedEffect(reopenNonce) {
        if (reopenNonce > handledReopenNonce) {
            handledReopenNonce = reopenNonce
            undoVm.clearReceipt()
            waitingUndoFinish = false
        }
    }

    LaunchedEffect(activeCaptureTab, undoDisposition) {
        if (activeCaptureTab == null && undoDisposition == PostCommitOverlayDisposition.FINISH_IMMEDIATELY) {
            undoVm.clearReceipt()
            waitingUndoFinish = false
            onDismiss()
        }
    }

    fun handleQuickAction(action: GooseQuickAction) {
        when (val disp = resolveGooseQuickActionDisposition(action)) {
            is GooseQuickActionDisposition.OpenInPlaceIntakeCapture -> {
                if (onOpenIntakeCapture != null) {
                    onDismiss()
                    onOpenIntakeCapture(disp.tab)
                } else {
                    activeCaptureTabName = disp.tab.name
                }
            }
            is GooseQuickActionDisposition.DelegateToHost -> onAction(disp.action)
        }
    }

    when {
        activeCaptureTab != null && intakeCaptureSlot != null -> {
            intakeCaptureSlot(
                selectedDate,
                activeCaptureTab,
                {
                    activeCaptureTabName = null
                    onDismiss()
                },
                { receipt ->
                    activeCaptureTabName = null
                    receipt.originDayKey = selectedDate.toString()
                    undoVm.publishReceipt(receipt)
                    waitingUndoFinish = true
                },
                {
                    activeCaptureTabName = null
                    onAction(GooseQuickAction.LogDoseBodyLoad)
                },
                {
                    activeCaptureTabName = null
                    onAction(GooseQuickAction.LogMeal)
                },
            )
        }
        undoDisposition == PostCommitOverlayDisposition.FINISH_IMMEDIATELY -> Unit
        undoDisposition == PostCommitOverlayDisposition.SHOW_UNDO && activeUndoReceipt != null -> {
            GooseActionUndoOverlay(
                receipt = activeUndoReceipt,
                undoInFlight = undoVm.undoInFlight,
                onUndo = { undoVm.performUndo(activeUndoReceipt) },
                onFinished = {
                    undoVm.clearReceipt()
                    waitingUndoFinish = false
                    onDismiss()
                },
            )
        }
        else -> {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            GooseModalSheet(
                onDismissRequest = onDismiss,
                sheetState = sheetState,
                title = "Quick log",
                subtitle = null,
            ) {
                GooseActionSheetMenuContent(
                    coachEnabled = coachEnabled,
                    onSelect = ::handleQuickAction,
                )
            }
        }
    }
}

@Composable
private fun GooseActionSheetMenuContent(
    coachEnabled: Boolean,
    onSelect: (GooseQuickAction) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = GooseSpacing.PageEdge),
    ) {
        GooseRecordRow(title = "Start Activity", onClick = { onSelect(GooseQuickAction.StartActivity) })
        GooseHairlineDivider()
        GooseRecordRow(title = "Log Meal", onClick = { onSelect(GooseQuickAction.LogMeal) })
        GooseHairlineDivider()
        GooseRecordRow(title = "Log Dose / Stack", onClick = { onSelect(GooseQuickAction.LogDoseBodyLoad) })
        GooseHairlineDivider()
        GooseRecordRow(title = "Add Past Activity", onClick = { onSelect(GooseQuickAction.AddPastActivity) })
        GooseHairlineDivider()
        GooseRecordRow(title = "Add Nap", onClick = { onSelect(GooseQuickAction.AddNap) })
        GooseHairlineDivider()
        GooseRecordRow(title = "Daily Journal", onClick = { onSelect(GooseQuickAction.DailyJournal) })
        GooseHairlineDivider()
        if (coachEnabled) {
            GooseRecordRow(title = "Private Coach", onClick = { onSelect(GooseQuickAction.PrivateCoach) })
            GooseHairlineDivider()
        }
        GooseRecordRow(title = "Live HR & Stress Monitor", onClick = { onSelect(GooseQuickAction.LiveHrStress) })
        Spacer(Modifier.height(GooseSpacing.S16))
    }
}

@Composable
private fun GooseActionUndoOverlay(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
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
                .padding(bottom = UndoOverlayBottomClearance)
                .background(GooseTheme.tokens.surfaceInstrument)
                .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            UndoReceiptPrompt(
                receipt = receipt,
                undoInFlight = undoInFlight,
                onUndo = onUndo,
                onExpired = onFinished,
            )
        }
    }
}
