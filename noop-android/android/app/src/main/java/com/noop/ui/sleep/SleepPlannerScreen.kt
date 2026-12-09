package com.noop.ui.sleep

import com.noop.ui.AppViewModel
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.LaunchedEffect
import com.noop.alarm.WindDownPlan
import com.noop.alarm.WindDownScheduler
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GooseUnderlineTabs
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import com.noop.ui.logicalDayNow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material3.ExperimentalMaterial3Api
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Modifier
import com.noop.alarm.strapAlarmReadbackLine
import com.noop.core.CoreSleepDebt
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Row
import com.noop.alarm.SmartAlarmReceiver
import com.noop.alarm.SmartAlarmStore
import androidx.compose.material3.Text
import com.noop.alarm.WindDownStore
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState

/**
 * The sleep planner (DESIGN-SPEC-R5 §1): the major answers "when do I have to be in bed" for the chosen tier, from the
 * same [WindDownPlan] the wind-down nudge fires from; the minors are the phone alarm, the strap alarm (every strap write
 * lives there) and the wind-down. Every time shown is on the phone's clock.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseSleepPlannerScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    val dates = rememberGooseDateFormats()
    val use24Hour = dates.is24Hour

    val phoneEnabled by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val targetMinutes by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val windowMinutes by viewModel.phoneAlarmWindowMinutes.collectAsStateWithLifecycle()
    val phoneWeekdays by viewModel.phoneAlarmWeekdays.collectAsStateWithLifecycle()
    val phoneOverrides by viewModel.phoneAlarmDayOverrides.collectAsStateWithLifecycle()
    val buzzStrapWithPhone by viewModel.buzzWhoop4Enabled.collectAsStateWithLifecycle()

    val strapAlarmEnabled by viewModel.smartAlarmEnabled.collectAsStateWithLifecycle()
    val strapAlarmMinutes by viewModel.smartAlarmMinutes.collectAsStateWithLifecycle()
    val strapAlarmWeekdays by viewModel.smartAlarmWeekdays.collectAsStateWithLifecycle()
    val strapAlarmOverrides by viewModel.smartAlarmDayOverrides.collectAsStateWithLifecycle()

    val windDownEnabled by viewModel.windDownEnabled.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()

    val windDownStore = remember(context) { WindDownStore.from(context) }
    val plannerNeedMinutes = remember(windDownStore) { windDownStore.sleepNeedMinutes }
    val leadMinutes = remember(windDownStore) { windDownStore.leadMinutes }
    // Persisted, so the screen and the scheduler agree on the tier after process death.
    var tierPercent by remember(windDownStore) { mutableIntStateOf(windDownStore.tierPercent) }

    var soundStatus by remember { mutableStateOf(SmartAlarmReceiver.soundStatus(context)) }
    var canScheduleExact by remember { mutableStateOf(viewModel.canScheduleExactAlarms()) }
    // #205: the 5/MG strap alarm (66/69) waits for the owner's one-time confirmation, not Protocol Probes.
    var mgAlarmConfirmed by remember { mutableStateOf(NoopPrefs.mgStrapAlarmConfirmed(context)) }
    var pendingStrapWrite by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun guardStrapWrite(want: Boolean, apply: () -> Unit) {
        if (want && live.whoop5Detected && !mgAlarmConfirmed) pendingStrapWrite = apply else apply()
    }
    // Bumped when the strap answers a read-back (or an arm is recorded), so the line updates without leaving the page.
    var alarmPrefsRev by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = NoopPrefs.of(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key?.startsWith("alarm.last") == true) alarmPrefsRev++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    // Null until read: the major shows no number while the ledger loads, and says so.
    // The same logical day (04:00 roll) as Today and Sleep night, so before 04:00 all three read one debt (A-R2-01).
    val zone = remember { ZoneId.systemDefault() }
    val logicalDay = logicalDayNow(zone)
    val ledgerRead by produceState<Pair<CoreSleepDebt.Ledger?, Boolean>>(initialValue = null to false, key1 = context, key2 = logicalDay) {
        value = withContext(Dispatchers.IO) { runCatchingCancellable { CoreSleepDebt.read(from = logicalDay)?.asOf(logicalDay) }.getOrNull() } to true
    }
    val ledgerLoaded = ledgerRead.second

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canScheduleExact = viewModel.canScheduleExactAlarms()
                soundStatus = SmartAlarmReceiver.soundStatus(context)
                mgAlarmConfirmed = NoopPrefs.mgStrapAlarmConfirmed(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val strapName = if (live.whoop5Detected) "WHOOP 5/MG" else "WHOOP 4.0"
    val nowMs by produceState(initialValue = System.currentTimeMillis(), key1 = lifecycleOwner) {
        runPeriodicClockWhenStarted(lifecycleOwner.lifecycle) { value = it }
    }
    val nextWindow = remember(nowMs, phoneEnabled, canScheduleExact, phoneWeekdays, targetMinutes, windowMinutes, phoneOverrides, dates) {
        GooseSleepPlannerLogic.resolveNextWindow(
            nowMs = nowMs,
            armed = phoneEnabled && canScheduleExact,
            weekdays = phoneWeekdays,
            targetMinutes = targetMinutes,
            windowMinutes = windowMinutes,
            overrides = phoneOverrides,
            dates = dates,
        )
    }
    fun clock(minutes: Int) = GooseSleepPlannerLogic.formatClockMinutes(minutes, use24Hour)
    val time: (LocalTime) -> String = { dates.time(it) }
    val needBreakdown = remember(ledgerRead) { GooseSleepPlannerLogic.sleepNeedBreakdown(ledgerRead.first) }
    // B10: one tonight, one formula; the scheduler reads the same minutes back from the store.
    val tonightMinutes = WindDownPlan.tonightMinutes(needBreakdown?.tonightMinutes, plannerNeedMinutes)
    LaunchedEffect(ledgerLoaded, needBreakdown?.tonightMinutes) {
        if (ledgerLoaded) GooseSleepPlannerLogic.syncLedgerTonight(context, ledgerRead.first)
    }
    fun selectTier(percent: Int) {
        tierPercent = percent
        windDownStore.tierPercent = percent
        if (windDownEnabled) WindDownScheduler.schedule(context, windDownStore, targetMinutes, phoneOverrides)
    }
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    // After a smart early fire the window has rung: the planner moves on to the next one rather than "rings by 07:00".
    val lastFiredDeadlineMs = remember(nowMs) { SmartAlarmStore.from(context).lastFiredDeadlineMs }
    val windowStart = (if (phoneEnabled) GooseSleepPlannerLogic.openWindowStart(now, windowMinutes, phoneWeekdays) { phoneOverrides[it] ?: targetMinutes } else null)
        ?.takeUnless { GooseSleepPlannerLogic.rang(it, windowMinutes, lastFiredDeadlineMs) }
        ?: GooseSleepPlannerLogic.nextWakeAt(nowMs, nextWindow.startMinutes, zone)
    val deadline = windowStart.plusMinutes(windowMinutes.toLong())
    val bed = WindDownPlan.bedBy(windowStart, tonightMinutes, tierPercent)
    val windDown = WindDownPlan.windDownAt(windowStart, tonightMinutes, tierPercent, leadMinutes)
    val exactAllowed = canScheduleExact
    val ruler = remember(nowMs, windowStart, deadline, tonightMinutes, tierPercent, leadMinutes, phoneEnabled, use24Hour) {
        GooseSleepPlannerLogic.nightRuler(now, windowStart, deadline, tonightMinutes, tierPercent, leadMinutes, phoneEnabled, time)
    }
    val tierName = GooseSleepPlannerLogic.tierName(tierPercent)

    // The time being picked: its title, the minute it starts on, and what to do with the choice.
    var timePicker by remember { mutableStateOf<Triple<String, Int, (Int) -> Unit>?>(null) }
    // Which alarm's days the sheet edits: true the phone's, false the strap's.
    var daysSheetForPhone by remember { mutableStateOf<Boolean?>(null) }

    GoosePageShell(
        title = "Sleep planner",
        subtitle = "${dates.weekdayDayMonth(now.toLocalDate())} · wake ${clock(nextWindow.startMinutes)}",
        onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = "Bed by",
                statusRight = when {
                    !ledgerLoaded -> null
                    needBreakdown != null -> "From ledger"
                    else -> "Planner need"
                },
                // No number and no spinner while the ledger is read: an empty Monument box, then the time.
                value = if (ledgerLoaded) time(bed.toLocalTime()) else "",
                comparison = if (!ledgerLoaded) null
                    else if (bed.toLocalDate() == windowStart.toLocalDate()) "after midnight"
                    else "to wake$NB${time(windowStart.toLocalTime())}",
                contextLine = GooseSleepPlannerLogic.plannerContext(tierPercent, needBreakdown, plannerNeedMinutes, ledgerLoaded),
                useMonumentOdometer = true,
                // The ruler keeps its own height when the comparison drops a line (A-01), so no lane is squeezed into the axis.
                allowIntrinsicPlotHeight = true,
                tabs = {
                    GooseUnderlineTabs(
                        items = WindDownPlan.TIERS.map { it to "$it%$NB${GooseSleepPlannerLogic.tierName(it)}" },
                        selected = tierPercent,
                        onSelect = ::selectTier,
                    )
                },
                plot = { slot ->
                    NightRulerPlot(
                        ruler = ruler,
                        selectedPercent = tierPercent,
                        windowOutlined = phoneEnabled && !exactAllowed,
                        onSelect = ::selectTier,
                        modifier = slot,
                    )
                },
                readout = {
                    Text(
                        GooseSleepPlannerLogic.plannerReadout(
                            now = now, windowStart = windowStart, deadline = deadline, windDown = windDown, bed = bed,
                            sleepMinutes = WindDownPlan.sleepMinutes(tonightMinutes, tierPercent),
                            phoneOn = phoneEnabled, exactAllowed = exactAllowed,
                            clockChange = GooseSleepPlannerLogic.clockChangeBetween(bed, deadline), clock = time,
                        ),
                        style = GooseType.Caption.copy(color = tokens.contentPrimary),
                        maxLines = 2,
                    )
                },
                source = GooseSleepPlannerLogic.plannerSource(tierPercent, needBreakdown, ledgerLoaded),
            )
        },
    ) {
        item(key = "wake") {
            GooseSection(
                title = "Wake",
                trailingDoor = when {
                    phoneEnabled && canScheduleExact -> "Phone alarm · on"
                    phoneEnabled -> "Phone alarm · needs permission"
                    else -> "Phone alarm · off"
                },
            ) {
                GooseSwitchRow(
                    title = "Smart wake window",
                    subtitle = when {
                        !phoneEnabled -> "Off · no phone alarm tonight"
                        !canScheduleExact -> "Window set for ${clock(nextWindow.startMinutes)}–$WJ${clock(nextWindow.deadlineMinutes)} · " +
                            "can't ring until exact alarms are allowed"
                        else -> "Rings by$NB${clock(nextWindow.deadlineMinutes)} at the latest · earlier only in lighter sleep"
                    },
                    checked = phoneEnabled,
                    onCheckedChange = { want ->
                        if (want && !viewModel.canScheduleExactAlarms()) {
                            openExactAlarmPermissionSettings(context)
                            canScheduleExact = viewModel.canScheduleExactAlarms()
                        } else {
                            val ok = viewModel.setPhoneAlarmEnabled(want)
                            canScheduleExact = viewModel.canScheduleExactAlarms()
                            if (!ok) openExactAlarmPermissionSettings(context)
                        }
                    },
                )
                if (phoneEnabled && !canScheduleExact) {
                    GooseStatusStrip(
                        title = "Exact alarms are not allowed",
                        detail = "Allow them so the phone can ring at the end of your wake window.",
                        detailMaxLines = 3,
                        dotColor = tokens.signalWarning,
                        actionLabel = "Allow",
                        onAction = {
                            openExactAlarmPermissionSettings(context)
                            canScheduleExact = viewModel.canScheduleExactAlarms()
                        },
                    )
                }
                if (phoneEnabled && soundProblem(soundStatus)) {
                    GooseStatusStrip(title = "The phone alarm may be silent", detail = soundStatus, dotColor = tokens.signalWarning, detailMaxLines = 2)
                }
                GooseRecordRow(title = "Earliest wake", subtitle = "The window opens at this time",
                    trailingText = clock(targetMinutes), showChevron = false,
                    onClick = { timePicker = Triple("Earliest wake", targetMinutes) { viewModel.setPhoneAlarmTargetMinutes(it) } })
                if (phoneEnabled) {
                    GooseStepperRow(
                        title = "Window",
                        subtitle = "${SmartAlarmStore.WINDOW_MIN}–$WJ${SmartAlarmStore.WINDOW_MAX}${NB}min after earliest wake",
                        valueText = "$windowMinutes${NB}min",
                        canDecrement = windowMinutes > SmartAlarmStore.WINDOW_MIN,
                        canIncrement = windowMinutes < SmartAlarmStore.WINDOW_MAX,
                        onDecrement = { viewModel.setPhoneAlarmWindowMinutes(GooseSleepPlannerLogic.stepWindowMinutes(windowMinutes, -5)) },
                        onIncrement = { viewModel.setPhoneAlarmWindowMinutes(GooseSleepPlannerLogic.stepWindowMinutes(windowMinutes, 5)) },
                    )
                    GooseRecordRow(title = "Days", trailingText = GooseSleepPlannerLogic.weekdaySummary(phoneWeekdays),
                        onClick = { daysSheetForPhone = true })
                }
            }
        }
        item(key = "strap_alarm") {
            val gateBlocked = live.whoop5Detected && !mgAlarmConfirmed
            GooseSection(
                title = "Strap alarm",
                trailingDoor = when {
                    !strapAlarmEnabled && !buzzStrapWithPhone -> "Off"
                    gateBlocked -> "$strapName · not allowed"
                    else -> "$strapName · on"
                },
            ) {
                if (gateBlocked) {
                    // Neutral: nothing is wrong, the owner has simply not said yes yet (#205, default off).
                    GooseStatusStrip(
                        title = "Strap alarm not allowed yet",
                        detail = "Writing an alarm to the WHOOP 5/MG uses commands 66 and 69. Allow it once; the phone alarm is unaffected.",
                        detailMaxLines = 3,
                        dotColor = tokens.contentTertiary,
                        actionLabel = "Allow…",
                        onAction = { pendingStrapWrite = {} },
                    )
                }
                GooseSwitchRow(
                    title = "Buzz the strap at earliest wake",
                    subtitle = if (!live.bonded) "Strap not connected · it is set once it connects"
                        else GooseSleepPlannerLogic.strapBuzzSubtitle(strapName, clock(targetMinutes), clock(nextWindow.deadlineMinutes),
                            phoneOn = phoneEnabled, exactAllowed = canScheduleExact),
                    checked = buzzStrapWithPhone,
                    onCheckedChange = { want -> guardStrapWrite(want) { viewModel.setBuzzWhoop4Enabled(want) } },
                )
                GooseSwitchRow(
                    title = "Strap-only alarm",
                    subtitle = "The $strapName buzzes on its own, phone alarm or not",
                    checked = strapAlarmEnabled,
                    onCheckedChange = { want -> guardStrapWrite(want) { viewModel.setSmartAlarmEnabled(want) } },
                )
                if (strapAlarmEnabled) {
                    GooseRecordRow(title = "Strap wake time", subtitle = "When the strap buzzes",
                        trailingText = clock(strapAlarmMinutes), showChevron = false,
                        onClick = { timePicker = Triple("Strap wake time", strapAlarmMinutes) { viewModel.setSmartAlarmMinutes(it) } })
                    GooseRecordRow(title = "Days", trailingText = GooseSleepPlannerLogic.weekdaySummary(strapAlarmWeekdays),
                        onClick = { daysSheetForPhone = false })
                }
                val activeDeviceId = (context.applicationContext as? com.noop.NoopApplication)?.activeDeviceId
                val p = NoopPrefs.of(context)
                // B7: an alarm written to this 5/MG before consent existed stays on the strap until 69 clears it.
                val staleMgAlarm = remember(gateBlocked, activeDeviceId, alarmPrefsRev) {
                    gateBlocked && activeDeviceId != null && p.getLong("alarm.lastArmSentEpoch", 0L) > 0L &&
                        p.getString("alarm.lastArmDeviceId", null) == activeDeviceId
                }
                if (staleMgAlarm && live.bonded) {
                    GooseRecordRow(
                        title = "Clear the alarm already on this strap",
                        subtitle = "Written before strap alarms needed your OK · sends 69",
                        showChevron = false,
                        onClick = {
                            viewModel.ble.disableStrapAlarm()
                            p.edit().remove("alarm.lastArmSentEpoch").apply()
                        },
                    )
                }
                if (strapAlarmEnabled || buzzStrapWithPhone) {
                    val readback = remember(live.whoop5Detected, live.bonded, strapAlarmMinutes, use24Hour, alarmPrefsRev) {
                        strapAlarmReadbackLine(
                            isWhoop5 = live.whoop5Detected,
                            activeDeviceId = activeDeviceId,
                            sentEpoch = p.getLong("alarm.lastArmSentEpoch", 0L),
                            sentDeviceId = p.getString("alarm.lastArmDeviceId", null),
                            sentAt = p.getLong("alarm.lastArmAt", 0L),
                            reportedEpoch = p.getLong("alarm.lastReportedEpoch", 0L),
                            reportedDeviceId = p.getString("alarm.lastReportedDeviceId", null),
                            reportedAt = p.getLong("alarm.lastReportedAt", 0L),
                            clock = { ms -> dates.time(Instant.ofEpochMilli(ms), zone) },
                        )
                    }
                    readback?.let { Text(it, Modifier.padding(vertical = GooseSpacing.S8), style = GooseType.Caption) }
                    if (live.bonded && !live.whoop5Detected) {
                        GooseGhostButton(text = "Check strap alarm", onClick = { viewModel.ble.getStrapAlarm() }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        item(key = "wind_down") {
            val fires = time(windDown.toLocalTime())
            GooseSection(title = "Wind-down", trailingDoor = if (windDownEnabled) fires else "Off", showBottomRule = false) {
                GooseSwitchRow(
                    title = "Wind-down reminder",
                    subtitle = "$leadMinutes${NB}min before the bed-by you chose above",
                    checked = windDownEnabled,
                    onCheckedChange = { viewModel.setWindDownEnabled(it) },
                )
                GooseKeyValueRow(key = "Fires", value = fires, delta = "for $tierName · bed ${time(bed.toLocalTime())}", showRule = false)
            }
        }
    }

    pendingStrapWrite?.let { apply ->
        GooseConfirmDialog(
            onDismissRequest = { pendingStrapWrite = null },
            confirmButton = {
                GooseTextDoor(text = "Allow", onClick = {
                    NoopPrefs.setMgStrapAlarmConfirmed(context, true)
                    mgAlarmConfirmed = true
                    pendingStrapWrite = null
                    apply()
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { pendingStrapWrite = null }) },
            title = { Text("Write the alarm to the strap?", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
            text = {
                Text(
                    "Goose sends your wake time to the WHOOP 5/MG with command 66, and the strap stores it and buzzes " +
                        "on its own. Turning the strap alarm off sends command 69, which clears it. This alarm is " +
                        "experimental on 5/MG: keep the phone alarm as your backup. You are asked once.",
                    style = GooseType.Body,
                )
            },
        )
    }

    daysSheetForPhone?.let { phone ->
        GooseModalSheet(
            onDismissRequest = { daysSheetForPhone = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            title = if (phone) "Phone alarm days" else "Strap alarm days",
        ) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                if (phone) {
                    SleepAlarmDays(
                        selected = phoneWeekdays, defaultMinutes = targetMinutes, overrides = phoneOverrides, clock = ::clock,
                        onToggle = { dow -> viewModel.setPhoneAlarmWeekdays(GooseSleepPlannerLogic.toggleWeekday(dow, phoneWeekdays)) },
                        onPickDay = { dow, current ->
                            timePicker = Triple("${GooseSleepPlannerLogic.weekdayShortName(dow)} wake", current) { viewModel.setPhoneAlarmDayOverride(dow, it) }
                        },
                        onResetDay = { dow -> viewModel.setPhoneAlarmDayOverride(dow, null) },
                    )
                } else {
                    SleepAlarmDays(
                        selected = strapAlarmWeekdays, defaultMinutes = strapAlarmMinutes, overrides = strapAlarmOverrides, clock = ::clock,
                        onToggle = { dow -> viewModel.setSmartAlarmWeekdays(GooseSleepPlannerLogic.toggleWeekday(dow, strapAlarmWeekdays)) },
                        onPickDay = { dow, current ->
                            timePicker = Triple("${GooseSleepPlannerLogic.weekdayShortName(dow)} strap wake", current) { viewModel.setSmartAlarmDayOverride(dow, it) }
                        },
                        onResetDay = { dow -> viewModel.setSmartAlarmDayOverride(dow, null) },
                    )
                }
            }
        }
    }

    timePicker?.let { (title, initialMinutes, onPicked) ->
        GooseTimePickerDialog(
            title = title,
            initialMinutes = initialMinutes,
            is24Hour = use24Hour,
            onConfirm = { picked ->
                timePicker = null
                onPicked(picked)
            },
            onDismiss = { timePicker = null },
        )
    }
}

/** The receiver's sound check, when it says the alarm may not be heard (the last two answers are fine). */
private fun soundProblem(status: String): Boolean =
    !status.startsWith("Alarm sound follows") && !status.startsWith("The phone alarm channel allows")

/** The one time picker: the phone's clock face in the app's confirm dialog. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseTimePickerDialog(
    title: String,
    initialMinutes: Int,
    is24Hour: Boolean,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val normalized = ((initialMinutes % SmartAlarmStore.MINUTES_PER_DAY) + SmartAlarmStore.MINUTES_PER_DAY) %
        SmartAlarmStore.MINUTES_PER_DAY
    val state = rememberTimePickerState(initialHour = normalized / 60, initialMinute = normalized % 60, is24Hour = is24Hour)
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        confirmButton = { GooseTextDoor(text = "Save", onClick = { onConfirm(state.hour * 60 + state.minute) }) },
        dismissButton = { GooseTextDoor(text = "Cancel", onClick = onDismiss) },
        title = { Text(title, style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
        text = {
            TimePicker(
                state = state,
                colors = TimePickerDefaults.colors(
                    clockDialColor = tokens.surfaceElevated,
                    clockDialSelectedContentColor = tokens.contentOnActionPrimary,
                    clockDialUnselectedContentColor = tokens.contentPrimary,
                    selectorColor = tokens.surfaceActionPrimary,
                    containerColor = tokens.surfaceSlab,
                    periodSelectorBorderColor = tokens.borderGridRule,
                    periodSelectorSelectedContainerColor = tokens.surfaceActionPrimary,
                    periodSelectorUnselectedContainerColor = tokens.surfaceElevated,
                    periodSelectorSelectedContentColor = tokens.contentOnActionPrimary,
                    periodSelectorUnselectedContentColor = tokens.contentSecondary,
                    timeSelectorSelectedContainerColor = tokens.surfaceElevated,
                    timeSelectorUnselectedContainerColor = tokens.surfaceInstrument,
                    timeSelectorSelectedContentColor = tokens.contentPrimary,
                    timeSelectorUnselectedContentColor = tokens.contentSecondary,
                ),
            )
        },
    )
}

/**
 * The days an alarm is on, inside the Days sheet: one switch a day; a day that is on shows its wake time, which a tap
 * changes for that day alone and Reset returns to the default.
 */
@Composable
private fun SleepAlarmDays(
    selected: Set<Int>,
    defaultMinutes: Int,
    overrides: Map<Int, Int>,
    clock: (Int) -> String,
    onToggle: (Int) -> Unit,
    onPickDay: (Int, Int) -> Unit,
    onResetDay: (Int) -> Unit,
) {
    GooseSectionLabel(title = "Days", trailing = GooseSleepPlannerLogic.weekdaySummary(selected))
    for (dow in GooseSleepPlannerLogic.WEEKDAY_ORDER) {
        val active = GooseSleepPlannerLogic.isWeekdaySelected(dow, selected)
        val effective = overrides[dow] ?: defaultMinutes
        val custom = dow in overrides
        GooseSwitchRow(
            title = GooseSleepPlannerLogic.weekdayShortName(dow),
            subtitle = if (active) clock(effective) + if (custom) " · custom" else "" else null,
            checked = active,
            onCheckedChange = { onToggle(dow) },
        )
        if (active) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (custom) GooseTextDoor(text = "Reset", onClick = { onResetDay(dow) })
                GooseTextDoor(text = "Set time ›", onClick = { onPickDay(dow, effective) })
            }
        }
    }
}
