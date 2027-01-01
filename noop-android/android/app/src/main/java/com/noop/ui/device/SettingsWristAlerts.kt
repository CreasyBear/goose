package com.noop.ui.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.alarm.SmartAlarmReceiver
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseStrapState
import com.noop.domain.GooseSessionClocks
import com.noop.notif.DoseDueNotifier
import com.noop.notif.DoseNoticeReach
import com.noop.prefs.InactivityPrefs
import com.noop.prefs.NotifPrefs
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.answerStrapAlarm
import com.noop.ui.biohack.DoseReminderSettings
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetLeading
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.ui.sleep.openExactAlarmPermissionSettings
import com.noop.widget.DoseLoopPrefs
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Locale

/** What the phone itself allows. The user changes it outside Goose, so it is read again whenever the page comes back. */
private data class PhoneAllows(
    val apps: Boolean, val calls: Boolean, val exactAlarms: Boolean, val alarmIsHeard: Boolean, val notices: DoseNoticeReach,
) {
    companion object {
        fun read(context: Context, viewModel: AppViewModel): PhoneAllows {
            val sound = SmartAlarmReceiver.soundStatus(context)
            return PhoneAllows(
                apps = notificationAccessGranted(context), calls = phoneStateGranted(context), exactAlarms = viewModel.canScheduleExactAlarms(),
                // The receiver's own two answers that are fine.
                alarmIsHeard = sound.startsWith("Alarm sound follows") || sound.startsWith("The phone alarm channel allows"),
                notices = DoseDueNotifier.reach(context),
            )
        }
    }
}

/** The sheets of this page. */
private enum class WristSheet { SittingStill, QuietHours, Days, DoseReminders, Bedtime }

/**
 * Wrist alerts: the wake alarm on the phone and on the strap, what else the strap buzzes for, and the reminders of the phone. The twin of
 * `WristAlertsScreen.swift`, which has fewer of them.
 *
 * What is sent to the strap for its alarm is the core's to decide. This page passes the taps on ([WakeAlarm]), says what the strap said, and
 * asks what the core wants to know before it sends anything.
 */
@Composable
fun SettingsWristAlertsScreen(onBack: () -> Unit, viewModel: AppViewModel, onOpenSleepPlanner: () -> Unit = {}, onOpenStress: (() -> Unit)? = null) {
    val header = GooseHeader(title = "Wrist alerts", back = GooseAction("Back", run = onBack))
    val planned by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val wakeTime: @Composable () -> Unit = {
        GooseListRow(
            title = "Wake time", kind = GooseRowKind.Link(GooseFormatter.time(planned)), detail = "From Sleep planner",
            modifier = Modifier.testTag("wrist.wakeTime"), open = onOpenSleepPlanner,
        )
    }
    if (inSample()) {
        SamplePage(header, wakeTime)
        return
    }

    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    // Counts the taps that changed a stored setting, so the rows are drawn from what is stored.
    var changes by remember { mutableIntStateOf(0) }
    val allows = remember(resumes, changes) { PhoneAllows.read(context, viewModel) }

    val chrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val hasStrap = chrome.state(sample = false) != GooseStrapState.NonePaired
    val link = rememberStrapLink(viewModel)

    val wake = remember(viewModel) { WakeAlarm(viewModel) }
    val strapAlarm = rememberStrapAlarm(viewModel)
    var asked by remember { mutableStateOf<StrapAlarmQuestion?>(null) }
    // The way the strap's switch went at the last tap, until the question of that tap has come up.
    var justTurned by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(strapAlarm.question, justTurned) {
        // Only the tap that needs the answer brings the question up. The one about which strap never comes by itself.
        val about = when (justTurned) {
            true -> StrapAlarmQuestion.About.SET
            false -> StrapAlarmQuestion.About.CLEAR
            null -> return@LaunchedEffect
        }
        strapAlarm.question?.takeIf { it.about == about }?.let {
            justTurned = null
            asked = it
        }
    }
    var sheet by rememberSaveable { mutableStateOf<WristSheet?>(null) }

    GooseQuestionOver(asked?.let { question -> alarmQuestion(question) { yes ->
        asked = null
        viewModel.answerStrapAlarm(question, yes)
    } }) {
        GooseSettingsPage(
            header = header,
            modifier = Modifier.testTag("screen.wristAlerts"),
            card = if (!hasStrap || link.connected) null else ({
                GooseText("The strap is not connected. What you change here reaches it when it connects.", GooseType.Body)
            }),
            sections = listOfNotNull(
                GooseSection("Wake alarm") {
                    if (hasStrap) {
                        BuzzAtWake(viewModel, wake) { justTurned = it }
                        wakeTime()
                        OnTheStrap(viewModel, strapAlarm, link.bonded) { asked = strapAlarm.question }
                        OwnTime(viewModel, wake)
                    } else {
                        GooseListRow(title = "Buzz at the wake time", kind = GooseRowKind.NotYet(NEEDS_STRAP))
                        wakeTime()
                    }
                    PhoneAlarm(viewModel, wake, allows, changed = { changes++ }) { sheet = WristSheet.Days }
                },
                GooseSection("Buzz for") {
                    if (hasStrap) {
                        BuzzFor(allows, changes, changed = { changes++ }) { sheet = WristSheet.SittingStill }
                    } else {
                        for (title in ALERTS) GooseListRow(title = title, kind = GooseRowKind.NotYet(NEEDS_STRAP))
                    }
                },
                if (!hasStrap) null else GooseSection("Quiet hours") {
                    val isOn = remember(changes) { NotifPrefs.getBool(context, NotifPrefs.QUIET, false) }
                    GooseListRow(
                        title = "Quiet hours", kind = GooseRowKind.Link(onOrOff(isOn)), detail = "No buzz from the strap. The wake alarm still comes",
                        modifier = Modifier.testTag("wrist.quiet"),
                    ) { sheet = WristSheet.QuietHours }
                },
                GooseSection("On this phone") {
                    OnThisPhone(viewModel, allows, changes, onOpenStress) { sheet = it }
                },
                if (!hasStrap) null else GooseSection(
                    "Try it",
                    below = {
                        val isReady = link.connected && link.bonded
                        GooseButton(
                            if (isReady) "Buzz the strap" else "Connect strap to try", GooseButtonKind.Secondary, Modifier.testTag("wrist.try"), enabled = isReady,
                        ) { viewModel.buzzStrapOnce() }
                    },
                ) {},
            ),
        )
    }

    val close: () -> Unit = {
        sheet = null
        changes++
    }
    when (sheet) {
        WristSheet.SittingStill -> SittingStillSheet(close)
        WristSheet.QuietHours -> QuietHoursSheet(close)
        WristSheet.Days -> DaysSheet(viewModel, wake, close)
        WristSheet.DoseReminders -> DoseReminderSettings(onDismiss = close)
        WristSheet.Bedtime -> BedtimeSheet(viewModel, allows, close)
        null -> Unit
    }
}

private const val NEEDS_STRAP = "Needs a strap"
private const val NOT_YET = "Goose cannot buzz the strap for this yet"
private val ALERTS = listOf("Doses that are due", "Calls", "Messages and other apps", "Low battery", "Sitting still", "Stress")

private fun onOrOff(on: Boolean) = if (on) "On" else "Off"

@Composable
private fun SamplePage(header: GooseHeader, wakeTime: @Composable () -> Unit) = GooseSettingsPage(
    header = header,
    modifier = Modifier.testTag("screen.wristAlerts"),
    sections = listOf(
        GooseSection("Wake alarm") {
            GooseListRow(title = "Buzz at the wake time", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
            wakeTime()
            GooseListRow(title = "Ring on this phone", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
        },
        GooseSection("Buzz for") { for (title in ALERTS) GooseListRow(title = title, kind = GooseRowKind.NotYet(NOT_IN_SAMPLE)) },
        GooseSection("On this phone") {
            GooseListRow(title = "Dose reminders", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
            GooseListRow(title = "Bedtime reminder", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
        },
    ),
)

// Wake alarm

@Composable
private fun BuzzAtWake(viewModel: AppViewModel, wake: WakeAlarm, turned: (Boolean) -> Unit) {
    val own by viewModel.smartAlarmEnabled.collectAsStateWithLifecycle()
    val withPhone by viewModel.buzzWhoop4Enabled.collectAsStateWithLifecycle()
    val phoneRings by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    GooseListRow(
        title = "Buzz at the wake time", detail = "Set on the strap, so it works without the phone", modifier = Modifier.testTag("wrist.alarm"),
        kind = GooseRowKind.Toggle(WakeAlarm.buzzes(own, withPhone, phoneRings)) { on ->
            turned(on)
            wake.turnStrap(on)
        },
    )
}

/** Never "On": it says what the strap said, and what it did not. */
@Composable
private fun OnTheStrap(viewModel: AppViewModel, alarm: StrapAlarmShown, isBonded: Boolean, ask: () -> Unit) {
    val tag = Modifier.testTag("wrist.onStrap")
    if (alarm.question != null) {
        GooseListRow(title = "On the strap", kind = GooseRowKind.Link(alarm.value), detail = alarm.text.line, modifier = tag, open = ask)
    } else {
        GooseListRow(
            title = "On the strap", kind = GooseRowKind.Fact(alarm.text.value, tone = if (alarm.text.needsLook) GooseTone.Middle else GooseTone.None),
            detail = alarm.text.line, modifier = tag,
            action = if (alarm.canBeChecked && isBonded) GooseAction("Check") { viewModel.ble.askStrapAlarm() } else null,
        )
    }
}

/** An alarm of the strap's own that is not at the wake time. It was set before there was one wake time, or the wake time changed since. */
@Composable
private fun OwnTime(viewModel: AppViewModel, wake: WakeAlarm) {
    val isOn by viewModel.smartAlarmEnabled.collectAsStateWithLifecycle()
    val minutes by viewModel.smartAlarmMinutes.collectAsStateWithLifecycle()
    val days by viewModel.smartAlarmWeekdays.collectAsStateWithLifecycle()
    val byDay by viewModel.smartAlarmDayOverrides.collectAsStateWithLifecycle()
    val planned by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val plannedDays by viewModel.phoneAlarmWeekdays.collectAsStateWithLifecycle()
    val plannedByDay by viewModel.phoneAlarmDayOverrides.collectAsStateWithLifecycle()
    if (!isOn || (minutes == planned && days == plannedDays && byDay == plannedByDay)) return
    GooseListRow(
        title = "The strap has its own time", kind = GooseRowKind.Fact(GooseFormatter.time(minutes)), detail = GooseSleepPlannerLogic.weekdaySummary(days),
        modifier = Modifier.testTag("wrist.ownTime"), action = GooseAction("Use wake time", run = wake::useWakeTime),
    )
}

/** The phone's own alarm. It rings at the end of its window at the latest, and does not need the strap. */
@Composable
private fun PhoneAlarm(viewModel: AppViewModel, wake: WakeAlarm, allows: PhoneAllows, changed: () -> Unit, openDays: () -> Unit) {
    val context = LocalContext.current
    val isOn by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val window by viewModel.phoneAlarmWindowMinutes.collectAsStateWithLifecycle()
    val days by viewModel.phoneAlarmWeekdays.collectAsStateWithLifecycle()
    // The user wanted it on, and the phone did not allow it.
    var refused by rememberSaveable { mutableStateOf(false) }
    val cannotRing = (isOn || refused) && !allows.exactAlarms
    GooseListRow(
        title = "Ring on this phone", detail = "Also when the strap is away", modifier = Modifier.testTag("wrist.phoneAlarm"),
        kind = GooseRowKind.Toggle(isOn) { on ->
            refused = !wake.turnPhone(on)
            if (refused) openExactAlarmPermissionSettings(context)
            changed()
        },
        problem = when {
            cannotRing -> "The phone cannot ring. Goose may not set alarms."
            isOn && !allows.alarmIsHeard -> "The phone's alarm may be silent. Its sound is off for Goose."
            else -> null
        },
        retry = GooseAction("Allow", spoken = if (cannotRing) "Allow alarms" else "Allow the sound") {
            if (cannotRing) openExactAlarmPermissionSettings(context) else openNotificationSettings(context)
        },
        retryOpensPage = true,
    )
    if (isOn) {
        GooseListRow(
            title = "Wake window", detail = "The phone rings by the end of it, and earlier only in light sleep",
            kind = GooseRowKind.Count(window, lowest = SmartAlarmStore.WINDOW_MIN, step = 5, unit = "min") { viewModel.setPhoneAlarmWindowMinutes(it) },
        )
    }
    GooseListRow(
        title = "Days", kind = GooseRowKind.Link(GooseSleepPlannerLogic.weekdaySummary(days)), modifier = Modifier.testTag("wrist.days"), open = openDays,
    )
}

private fun alarmQuestion(question: StrapAlarmQuestion, answer: (Boolean) -> Unit) = GooseSheetQuestion(
    title = question.title,
    sentences = listOf(question.text),
    buttons = listOf(
        GooseSheetButton(
            GooseAction(question.yes) { answer(true) },
            if (question.about == StrapAlarmQuestion.About.STRAP) GooseButtonKind.Secondary else GooseButtonKind.Destructive,
        ),
        GooseSheetButton(GooseAction(question.no) { answer(false) }, GooseButtonKind.Main),
    ),
)

// Buzz for

@Composable
private fun BuzzFor(allows: PhoneAllows, changes: Int, changed: () -> Unit, openSittingStill: () -> Unit) {
    val context = LocalContext.current
    val isOn = remember(changes) { WristAlert.entries.associateWith { it.isOn(context) } }
    val askForCalls = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { changed() }
    fun turn(alert: WristAlert, on: Boolean) {
        alert.turn(context, on)
        changed()
    }
    // Nothing in the app buzzes the strap for these two.
    GooseListRow(title = "Doses that are due", kind = GooseRowKind.NotYet(NOT_YET))
    GooseListRow(
        title = "Calls", detail = "While the phone rings", modifier = Modifier.testTag("wrist.calls"),
        kind = GooseRowKind.Toggle(isOn[WristAlert.Calls] == true) { on ->
            turn(WristAlert.Calls, on)
            if (on && !allows.calls) askForCalls.launch(Manifest.permission.READ_PHONE_STATE)
        },
        problem = "Calls do not buzz. Goose may not see that the phone rings.".takeIf { isOn[WristAlert.Calls] == true && !allows.calls },
        retry = GooseAction("Allow", spoken = "Allow Goose to see calls") { askForCalls.launch(Manifest.permission.READ_PHONE_STATE) },
    )
    GooseListRow(
        title = "Messages and other apps", detail = "Every notice that another app shows", modifier = Modifier.testTag("wrist.apps"),
        kind = GooseRowKind.Toggle(isOn[WristAlert.Apps] == true) { on ->
            turn(WristAlert.Apps, on)
            if (on && !allows.apps) openNotificationAccess(context)
        },
        problem = "Other apps do not buzz. Goose may not see their notices.".takeIf { isOn[WristAlert.Apps] == true && !allows.apps },
        retry = GooseAction("Allow", spoken = "Allow Goose to see notices") { openNotificationAccess(context) }, retryOpensPage = true,
    )
    GooseListRow(title = "Low battery", kind = GooseRowKind.NotYet(NOT_YET))
    GooseListRow(
        title = "Sitting still", kind = GooseRowKind.Link(onOrOff(isOn[WristAlert.SittingStill] == true)), modifier = Modifier.testTag("wrist.sitting"),
        open = openSittingStill,
    )
    GooseListRow(
        title = "Stress", detail = "When it rises. This also turns on the stress check-ins", modifier = Modifier.testTag("wrist.stress"),
        kind = GooseRowKind.Toggle(isOn[WristAlert.Stress] == true) { turn(WristAlert.Stress, it) },
    )
}

@Composable
private fun SittingStillSheet(close: () -> Unit) {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(WristAlert.SittingStill.isOn(context)) }
    var threshold by remember { mutableIntStateOf(InactivityPrefs.thresholdMinutes(context)) }
    var byDay by remember { mutableStateOf(InactivityPrefs.activeHoursEnabled(context)) }
    ChoicesSheet("Sitting still", close) {
        GooseListRow(
            title = "Buzz when I sit still", inSheet = true,
            kind = GooseRowKind.Toggle(isOn) {
                isOn = it
                WristAlert.SittingStill.turn(context, it)
            },
        )
        GooseListRow(
            title = "After", inSheet = true, enabled = isOn,
            kind = GooseRowKind.Count(threshold, lowest = INACTIVITY_MIN, step = INACTIVITY_STEP, unit = "min") {
                threshold = stepInactivity(threshold, it - threshold)
                InactivityPrefs.setInt(context, InactivityPrefs.THRESHOLD_MIN, threshold)
            },
        )
        GooseListRow(
            title = "Only in my active hours", inSheet = true, enabled = isOn,
            kind = GooseRowKind.Toggle(byDay) {
                byDay = it
                InactivityPrefs.setBool(context, InactivityPrefs.ACTIVE_HOURS_ENABLED, it)
            },
        )
        if (byDay) {
            GooseListRow(title = "From", inSheet = true, kind = GooseRowKind.Fact(GooseFormatter.time(InactivityPrefs.activeStartMinutes(context))))
            GooseListRow(title = "To", inSheet = true, kind = GooseRowKind.Fact(GooseFormatter.time(InactivityPrefs.activeEndMinutes(context))))
        }
    }
}

@Composable
private fun QuietHoursSheet(close: () -> Unit) {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(NotifPrefs.getBool(context, NotifPrefs.QUIET, false)) }
    ChoicesSheet("Quiet hours", close) {
        GooseListRow(
            title = "Quiet hours", inSheet = true, detail = "No buzz from the strap. The wake alarm still comes",
            kind = GooseRowKind.Toggle(isOn) {
                isOn = it
                NotifPrefs.setBool(context, NotifPrefs.QUIET, it)
            },
        )
        GooseListRow(title = "From", inSheet = true, kind = GooseRowKind.Fact(GooseFormatter.time(NotifPrefs.getInt(context, NotifPrefs.QUIET_START, 22 * 60))))
        GooseListRow(title = "To", inSheet = true, kind = GooseRowKind.Fact(GooseFormatter.time(NotifPrefs.getInt(context, NotifPrefs.QUIET_END, 7 * 60))))
    }
}

/** A sheet of choices that act at once, so it has nothing to save. */
@Composable
private fun ChoicesSheet(title: String, close: () -> Unit, rows: @Composable () -> Unit) = GooseSheet(
    title = title, dismiss = close,
    footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(GooseSheetButton(GooseAction("Done", run = close), GooseButtonKind.Main))) },
) { GooseRows(inSheet = true, rows = rows) }

// Days

/** On which days the alarm comes, and the days that have another time. Both alarms go by them. */
@Composable
private fun DaysSheet(viewModel: AppViewModel, wake: WakeAlarm, close: () -> Unit) {
    val days by viewModel.phoneAlarmWeekdays.collectAsStateWithLifecycle()
    val planned by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val byDay by viewModel.phoneAlarmDayOverrides.collectAsStateWithLifecycle()
    var opened by rememberSaveable { mutableStateOf<Int?>(null) }
    val day = opened
    if (day != null) {
        DayPane(
            day = day, isOn = GooseSleepPlannerLogic.isWeekdaySelected(day, days), isOnly = days == setOf(day), own = byDay[day], planned = planned, back = { opened = null },
            toggle = { wake.change { viewModel.setPhoneAlarmWeekdays(GooseSleepPlannerLogic.toggleWeekday(day, days)) } },
            setTime = { minutes -> wake.change { viewModel.setPhoneAlarmDayOverride(day, minutes) } },
        )
        return
    }
    ChoicesSheet("Days", close) {
        for (each in GooseSleepPlannerLogic.WEEKDAY_ORDER) {
            val isOn = GooseSleepPlannerLogic.isWeekdaySelected(each, days)
            GooseListRow(
                title = nameOf(each), inSheet = true, kind = GooseRowKind.Link(if (isOn) GooseFormatter.time(byDay[each] ?: planned) else "Off"),
                detail = "Its own time".takeIf { isOn && each in byDay },
            ) { opened = each }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayPane(
    day: Int, isOn: Boolean, isOnly: Boolean, own: Int?, planned: Int, back: () -> Unit, toggle: () -> Unit, setTime: (Int?) -> Unit,
) {
    val start = own ?: planned
    val clock = rememberTimePickerState(initialHour = start / 60, initialMinute = start % 60, is24Hour = true)
    val chosen = clock.hour * 60 + clock.minute
    val leave = {
        // The clock is kept when the user goes back, as every choice of these sheets.
        if (own != null && chosen != own) setTime(chosen)
        back()
    }
    GooseSheet(
        title = nameOf(day), dismiss = leave, leading = GooseSheetLeading.Back(leave),
        footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(GooseSheetButton(GooseAction("Done", run = leave), GooseButtonKind.Main))) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24)) {
            GooseRows(inSheet = true) {
                GooseListRow(
                    title = "Alarm on this day", inSheet = true, kind = GooseRowKind.Toggle(isOn) { toggle() },
                    // Without a day the stored days mean every day.
                    enabled = !isOnly, detail = "The only day it comes. Turn the alarm off instead".takeIf { isOnly },
                )
                if (isOn) {
                    GooseListRow(
                        title = "Another time than the wake time", inSheet = true, kind = GooseRowKind.Toggle(own != null) { setTime(if (it) chosen else null) },
                    )
                }
            }
            if (isOn && own != null) {
                val tokens = GooseTheme.tokens
                TimePicker(
                    state = clock,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    colors = TimePickerDefaults.colors(
                        clockDialColor = tokens.raised, clockDialSelectedContentColor = tokens.textOnMain, clockDialUnselectedContentColor = tokens.textPrimary,
                        selectorColor = tokens.textPrimary, containerColor = tokens.sheet, timeSelectorSelectedContainerColor = tokens.textPrimary,
                        timeSelectorUnselectedContainerColor = tokens.raised, timeSelectorSelectedContentColor = tokens.textOnMain,
                        timeSelectorUnselectedContentColor = tokens.textPrimary,
                    ),
                )
            }
        }
    }
}

/** `Monday`, for a day as [Calendar] counts them: 1 is Sunday. */
private fun nameOf(day: Int): String = DayOfWeek.of(if (day == Calendar.SUNDAY) 7 else day - 1).getDisplayName(TextStyle.FULL, Locale.ENGLISH)

// On this phone

@Composable
private fun OnThisPhone(viewModel: AppViewModel, allows: PhoneAllows, changes: Int, openStress: (() -> Unit)?, open: (WristSheet) -> Unit) {
    val context = LocalContext.current
    val doses = remember(changes) { DoseLoopPrefs.remindersAnswer(context) }
    val bedtime by viewModel.windDownEnabled.collectAsStateWithLifecycle()
    val allow = GooseAction("Allow", spoken = "Allow notifications") { openNotificationSettings(context) }
    GooseListRow(
        title = "Dose reminders", kind = GooseRowKind.Link(doses?.let(::onOrOff)), modifier = Modifier.testTag("wrist.doseReminders"),
        problem = remindersDoNotShow(allows.notices).takeIf { doses == true }, retry = allow, retryOpensPage = true,
    ) { open(WristSheet.DoseReminders) }
    GooseListRow(
        title = "Bedtime reminder", kind = GooseRowKind.Link(onOrOff(bedtime)), modifier = Modifier.testTag("wrist.bedtime"),
        problem = NO_NOTICES.takeIf { bedtime && allows.notices == DoseNoticeReach.AppIsOff }, retry = allow, retryOpensPage = true,
    ) { open(WristSheet.Bedtime) }
    openStress?.let { GooseListRow(title = "Stress check-ins", kind = GooseRowKind.Link(), open = it) }
}

private const val NO_NOTICES = "Reminders do not show. Notifications are off for Goose."

/** Null when they do. */
internal fun remindersDoNotShow(reach: DoseNoticeReach): String? = when (reach) {
    DoseNoticeReach.Reaches, DoseNoticeReach.NotInSample -> null
    DoseNoticeReach.AppIsOff -> NO_NOTICES
    DoseNoticeReach.KindIsOff -> "Reminders do not show. This phone hides Goose's notices about doses."
}

/** The phone says when it is time to get ready for bed. The bedtime is the Sleep planner's. */
@Composable
private fun BedtimeSheet(viewModel: AppViewModel, allows: PhoneAllows, close: () -> Unit) {
    val context = LocalContext.current
    val isOn by viewModel.windDownEnabled.collectAsStateWithLifecycle()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val tonight = remember(isOn) {
        val reading = GooseSessionClocks.current().capture()
        val plan = GooseSleepPlannerLogic.tonight(context, reading.epochMs, reading.zone)
        com.noop.alarm.WindDownPlan.reminder(plan.bedBy, WindDownStore.from(context).leadMinutes).toLocalTime()
    }
    ChoicesSheet("Bedtime reminder", close) {
        GooseListRow(
            title = "Remind me before bed", inSheet = true,
            kind = GooseRowKind.Toggle(isOn) { on ->
                viewModel.setWindDownEnabled(on)
                if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && allows.notices == DoseNoticeReach.AppIsOff) {
                    ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
        )
        GooseListRow(
            title = "Tonight", inSheet = true, kind = GooseRowKind.Fact(GooseFormatter.time(tonight.hour * 60 + tonight.minute)),
            detail = "From the bedtime in Sleep planner",
        )
    }
}

// Shared small parts

private const val INACTIVITY_MIN = 30
private const val INACTIVITY_MAX = 120
private const val INACTIVITY_STEP = 15

internal fun stepInactivity(current: Int, delta: Int): Int = (current + delta).coerceIn(INACTIVITY_MIN, INACTIVITY_MAX)

private fun phoneStateGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

internal fun notificationAccessGranted(context: Context): Boolean =
    context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

private fun openNotificationAccess(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
