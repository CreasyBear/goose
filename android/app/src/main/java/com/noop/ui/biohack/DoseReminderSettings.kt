package com.noop.ui.biohack

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.ui.designsystem.GooseUndoSnackbar
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.noop.R
import com.noop.widget.DoseDueLoop
import com.noop.widget.UndoToken
import com.noop.domain.GooseSessionClocks
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.sayNothingDone
import com.noop.widget.whyNot

/**
 * Stores the wearer's reminder answer (first schedule, or the settings switch) and reconciles the loop. Returns true
 * when the caller should ask for `POST_NOTIFICATIONS`: only when they said yes, on Android 13+, and it is not granted.
 */
internal fun saveDoseReminderAnswer(context: Context, remind: Boolean, sdk: Int = Build.VERSION.SDK_INT): Boolean {
    DoseLoopPrefs.setReminders(context, remind)
    DoseDueLoop.requestReconcile(context)
    return remind && sdk >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
}

/** The notification permission request the reminder answer may need; a grant reconciles so a due dose posts now. */
@Composable
internal fun rememberDoseReminderAnswer(): (Boolean) -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) DoseDueLoop.requestReconcile(context)
    }
    return { remind -> if (saveDoseReminderAnswer(context, remind)) ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
}

/**
 * The reminders of doses that are due, and whether they and the widget name the compound. Each choice acts at once. The page behind it says
 * when the phone does not let the reminders through.
 */
@Composable
internal fun DoseReminderSettings(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val answer = rememberDoseReminderAnswer()
    var reminders by remember { mutableStateOf(DoseLoopPrefs.reminders(context)) }
    var hideNames by remember { mutableStateOf(DoseLoopPrefs.hideCompoundNames(context)) }
    GooseSheet(
        title = stringResource(R.string.doses_s_title), dismiss = onDismiss,
        footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(GooseSheetButton(GooseAction("Done", run = onDismiss), GooseButtonKind.Main))) },
    ) {
        GooseRows(inSheet = true) {
            GooseListRow(
                title = stringResource(R.string.doses_s_reminders), detail = stringResource(R.string.doses_s_reminders_sub), inSheet = true,
                kind = GooseRowKind.Toggle(reminders) {
                    reminders = it
                    answer(it)
                },
            )
            GooseListRow(
                title = stringResource(R.string.doses_s_hide_names), detail = stringResource(R.string.doses_s_hide_names_sub), inSheet = true,
                kind = GooseRowKind.Toggle(hideNames) {
                    hideNames = it
                    DoseDueLoop.setHideNames(context, it)
                },
            )
        }
    }
}

/** The in-app line for a Taken logged from the doses widget or the dose notification (R5-04 §4). */
internal fun doseTakenUndoLine(loggedAt: String): String = "Dose logged $loggedAt from the widget or notification"

/**
 * R5-04 §4: a Taken from the doses widget or the dose notification is undoable in the app for its 15 min window, with
 * the same [DoseDueLoop.undo] the widget and notification use. Re-read on resume and on every dose write, so it
 * shows when the app opens after a tap outside it and goes when the window closes or the dose is undone.
 */
@Composable
internal fun DoseTakenUndo(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dates = rememberGooseDateFormats()
    val generation by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var receipt by remember { mutableStateOf<UndoToken?>(null) }
    LaunchedEffect(generation, resumes) {
        DoseDueLoop.recoverPending(context)
        // Assigned even when null: an Undo on the widget or notification clears the bar on the next resume.
        receipt = DoseLoopPrefs.issued(context, GooseSessionClocks.current().nowMs())?.token
        val at = receipt?.atMs ?: return@LaunchedEffect
        delay((at + DoseLoopPrefs.UNDO_WINDOW_MS - GooseSessionClocks.current().nowMs()).coerceAtLeast(0L))
        receipt = null
    }
    val token = receipt?.takeIf { DoseLoopPrefs.issued(context, GooseSessionClocks.current().nowMs())?.token == it } ?: return
    val at = token.atMs
    var hasFailed by remember(token) { mutableStateOf(false) }
    GooseUndoSnackbar(
        message = if (hasFailed) "Undo did not finish. The dose is still logged." else doseTakenUndoLine(dates.time(at / 1_000L, ZoneId.systemDefault())),
        onUndo = {
            // The bar goes when the dose is gone, not before, or when it was changed since: that Undo would be refused every time.
            scope.launch {
                val answer = DoseDueLoop.undo(context, token)
                if (receipt != token || com.noop.widget.widgetSourceUnavailable(context)) return@launch
                if (answer is IntakeUndoResult.Failed && !answer.isChangedSince) {
                    hasFailed = true
                } else {
                    receipt = null
                    answer.whyNot?.let { (what, why) -> sayNothingDone(context, what, why) }
                }
            }
        },
        modifier = modifier,
    )
}
