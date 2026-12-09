package com.noop.ui.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.AppViewModel
import com.noop.ui.BiofeedbackPrefs
import com.noop.ui.InactivityPrefs
import com.noop.ui.NotifPrefs
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.LocalTime

/**
 * Wrist alerts (DESIGN-SPEC-R5 §2.3): every strap buzz and nothing else. The master switch gates every child here and
 * in the readers (`WhoopLiveEffects.strapBuzzAllowed`, `InactivityPrefs.config`), and the one quiet time holds every
 * strap buzz. Phone prompts, voice cues, cycle tracking and the battery forecast live where people look for them.
 * Standalone: the host wires the route and the Settings row.
 */
@Composable
fun SettingsWristAlertsScreen(onBack: () -> Unit, viewModel: AppViewModel, onOpenStress: (() -> Unit)? = null) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    // Hour windows follow the wearer's 12 h / 24 h clock like every other time in the app (B-15).
    val dates = rememberGooseDateFormats()
    fun window(startMin: Int, endMin: Int) =
        "${dates.time(LocalTime.of(startMin / 60 % 24, startMin % 60))}–\u2060${dates.time(LocalTime.of(endMin / 60 % 24, endMin % 60))}"
    val lifecycleOwner = LocalLifecycleOwner.current
    var listenerGranted by remember { mutableStateOf(notificationAccessGranted(context)) }
    var phoneGranted by remember { mutableStateOf(phoneStateGranted(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerGranted = notificationAccessGranted(context)
                phoneGranted = phoneStateGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val phonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { phoneGranted = it }
    var master by remember { mutableStateOf(NotifPrefs.getBool(context, NotifPrefs.MASTER, false)) }
    var calls by remember { mutableStateOf(NotifPrefs.getBool(context, NotifPrefs.CALLS_MASTER, false)) }
    var moveReminder by remember { mutableStateOf(InactivityPrefs.enabled(context)) }
    val live by viewModel.live.collectAsStateWithLifecycle()

    GoosePageShell(title = "Wrist alerts", subtitle = "Strap buzzes", onBack = onBack) {
        item(key = "wrist_master") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseSwitchRow(
                    title = "Wrist alerts",
                    subtitle = wristAlertsMasterSubtitle(master, live.bonded),
                    checked = master,
                    onCheckedChange = {
                        master = it
                        NotifPrefs.setBool(context, NotifPrefs.MASTER, it)
                    },
                )
            }
        }
        item(key = "wrist_phone") {
            GooseSection(title = "From your phone") {
                PrefSwitch("App notifications",
                    if (listenerGranted) "Buzz for notifications from any app" else "Needs notification access", master,
                    { NotifPrefs.getBool(context, NotifPrefs.ALL_OTHER, false) }) { NotifPrefs.setBool(context, NotifPrefs.ALL_OTHER, it) }
                if (!listenerGranted) {
                    GooseStatusStrip(
                        title = "Notification access is off",
                        detail = "Allow it so app notifications can buzz the strap. goose reads which app posted, never the content.",
                        detailMaxLines = 3,
                        dotColor = tokens.signalWarning,
                        actionLabel = "Allow",
                        onAction = { openNotificationAccess(context) },
                    )
                }
                GooseSwitchRow(
                    title = "Calls",
                    subtitle = if (calls && !phoneGranted) "Needs phone permission" else "Buzz while the phone rings",
                    checked = calls,
                    enabled = master,
                    onCheckedChange = { on ->
                        // Phone calls are seen only with this permission; VoIP calls arrive through notification access.
                        if (on && !phoneGranted) phonePermission.launch(Manifest.permission.READ_PHONE_STATE)
                        calls = on
                        NotifPrefs.setBool(context, NotifPrefs.CALLS_MASTER, on)
                        // One switch for both call sources; the controller still checks each.
                        NotifPrefs.setBool(context, NotifPrefs.CALLS_PHONE, on)
                        NotifPrefs.setBool(context, NotifPrefs.CALLS_VOIP, on)
                    },
                )
                if (calls && !phoneGranted) {
                    GooseStatusStrip(
                        title = "Phone permission is off",
                        detail = "Calls cannot buzz the strap until it is allowed.",
                        detailMaxLines = 2,
                        dotColor = tokens.signalWarning,
                        actionLabel = "Allow",
                        onAction = { phonePermission.launch(Manifest.permission.READ_PHONE_STATE) },
                    )
                }
            }
        }
        item(key = "wrist_body") {
            var threshold by remember { mutableIntStateOf(InactivityPrefs.thresholdMinutes(context)) }
            GooseSection(title = "From your body") {
                GooseSwitchRow(title = "Move reminder", subtitle = "Buzz after sitting still", checked = moveReminder, enabled = master,
                    onCheckedChange = { moveReminder = it; InactivityPrefs.setBool(context, InactivityPrefs.ENABLED, it) })
                GooseStepperRow(
                    title = "After",
                    subtitle = "Minutes of sitting before the buzz",
                    valueText = "$threshold\u00A0min",
                    canDecrement = threshold > INACTIVITY_MIN,
                    canIncrement = threshold < INACTIVITY_MAX,
                    enabled = master && moveReminder,
                    onDecrement = { threshold = stepInactivity(threshold, -15); InactivityPrefs.setInt(context, InactivityPrefs.THRESHOLD_MIN, threshold) },
                    onIncrement = { threshold = stepInactivity(threshold, 15); InactivityPrefs.setInt(context, InactivityPrefs.THRESHOLD_MIN, threshold) },
                )
                PrefSwitch("Active hours only", "${window(InactivityPrefs.activeStartMinutes(context), InactivityPrefs.activeEndMinutes(context))} · never overnight", master && moveReminder,
                    { InactivityPrefs.activeHoursEnabled(context) }) { InactivityPrefs.setBool(context, InactivityPrefs.ACTIVE_HOURS_ENABLED, it) }
                // The buzz is the check-in's nudge: the reader needs both prefs, so one switch writes both.
                PrefSwitch("Stress nudge", "Buzz when stress rises", master,
                    { BiofeedbackPrefs.checkInEnabled(context) && BiofeedbackPrefs.autoNudge(context) }) {
                    BiofeedbackPrefs.setAutoNudge(context, it)
                    if (it) BiofeedbackPrefs.setCheckInEnabled(context, true)
                }
            }
        }
        item(key = "wrist_quiet") {
            GooseSection(title = "Quiet hours", showBottomRule = false) {
                PrefSwitch("Quiet hours", "${window(NotifPrefs.getInt(context, NotifPrefs.QUIET_START, 22 * 60), NotifPrefs.getInt(context, NotifPrefs.QUIET_END, 7 * 60))} · no strap buzz at all, stress nudges included", master,
                    { NotifPrefs.getBool(context, NotifPrefs.QUIET, false) }) { NotifPrefs.setBool(context, NotifPrefs.QUIET, it) }
                if (onOpenStress != null) {
                    GooseRecordRow(title = "Stress check-ins", subtitle = "Phone prompts, with their own quiet hours · on the Stress page",
                        onClick = onOpenStress)
                }
            }
        }
    }
}

/** The master's subtitle says its state in words, not only with the switch. */
internal fun wristAlertsMasterSubtitle(master: Boolean, strapBonded: Boolean): String = when {
    !master -> "Off · nothing buzzes"
    !strapBonded -> "On · no strap connected · buzzes start when it connects"
    else -> "Every strap buzz on this page. Off silences all of them."
}

/** A switch over a plain pref: read once, written through on every change. */
@Composable
private fun PrefSwitch(title: String, subtitle: String, enabled: Boolean, read: () -> Boolean, write: (Boolean) -> Unit) {
    var checked by remember { mutableStateOf(read()) }
    GooseSwitchRow(title = title, subtitle = subtitle, checked = checked, enabled = enabled, onCheckedChange = {
        checked = it
        write(it)
    })
}

private const val INACTIVITY_MIN = 30
private const val INACTIVITY_MAX = 120

internal fun stepInactivity(current: Int, delta: Int): Int = (current + delta).coerceIn(INACTIVITY_MIN, INACTIVITY_MAX)

private fun phoneStateGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

internal fun notificationAccessGranted(context: Context): Boolean =
    context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

private fun openNotificationAccess(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
