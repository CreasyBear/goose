package com.noop.ui.biohack

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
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
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseLoopPrefs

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

/** Doses › ⋯ › Reminders & widget: a settings list, no major (DESIGN-SPEC-R5 §3.6). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DoseReminderSettings(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val answer = rememberDoseReminderAnswer()
    var reminders by remember { mutableStateOf(DoseLoopPrefs.reminders(context)) }
    var hideNames by remember { mutableStateOf(DoseLoopPrefs.hideCompoundNames(context)) }
    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = stringResource(R.string.doses_s_title),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseSwitchRow(
                title = stringResource(R.string.doses_s_reminders),
                subtitle = stringResource(R.string.doses_s_reminders_sub),
                checked = reminders,
                onCheckedChange = { reminders = it; answer(it) },
            )
            GooseSwitchRow(
                title = stringResource(R.string.doses_s_hide_names),
                subtitle = stringResource(R.string.doses_s_hide_names_sub),
                checked = hideNames,
                onCheckedChange = {
                    hideNames = it
                    DoseLoopPrefs.setHideCompoundNames(context, it)
                    DoseDueLoop.requestReconcile(context)
                },
            )
        }
    }
}

/** The in-app line for a Taken logged from the doses widget or the dose notification (R5-04 §4). */
internal fun doseTakenUndoLine(loggedAt: String): String = "Dose logged $loggedAt from the widget or notification"

/**
 * R5-04 §4: a Taken from the doses widget or the dose notification is undoable in the app for its 15 min window, with
 * the same [DoseDueLoop.undoLast] the widget and notification use. Re-read on resume and on every dose write, so it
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
    var receiptAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(generation, resumes) {
        // Assigned even when null: an Undo on the widget or notification clears the bar on the next resume.
        receiptAt = DoseLoopPrefs.receipt(context, System.currentTimeMillis())?.second
        val at = receiptAt ?: return@LaunchedEffect
        delay((at + DoseLoopPrefs.UNDO_WINDOW_MS - System.currentTimeMillis()).coerceAtLeast(0L))
        receiptAt = null
    }
    val at = receiptAt ?: return
    GooseUndoSnackbar(
        message = doseTakenUndoLine(dates.time(at / 1_000L, ZoneId.systemDefault())),
        onUndo = {
            receiptAt = null
            scope.launch { DoseDueLoop.undoLast(context) }
        },
        modifier = modifier,
    )
}
