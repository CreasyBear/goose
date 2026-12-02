package com.noop.ui.goose

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.alarm.SmartAlarmReceiver
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.ble.PuffinExperiment
import com.noop.ui.AppViewModel
import com.noop.ui.ClockPrefs
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

internal data class GooseNextWakeWindow(
    val startMinutes: Int,
    val deadlineMinutes: Int,
    val countdownLabel: String?,
    val dayLabel: String?,
)

internal data class GooseWindDownReadout(
    val minuteOfDay: Int,
    val formattedTime: String,
    val dayShift: Int,
)

/**
 * Pure schedule, weekday, countdown, and wind-down arithmetic for [GooseSleepPlannerScreen].
 *
 * Uses [SmartAlarmScheduler.nextWindowStartMinutes], [SmartAlarmScheduler.nextDeadline], and
 * [WindDownStore.nudgeDayShift] directly so the UI cannot drift from the OS AlarmManager schedule.
 */
internal object GooseSleepPlannerLogic {
    /** Calendar.DAY_OF_WEEK laid out Monday-first (Mon..Sun -> 2,3,4,5,6,7,1). */
    val WEEKDAY_ORDER = intArrayOf(2, 3, 4, 5, 6, 7, 1)

    fun isWeekdaySelected(dow: Int, days: Set<Int>): Boolean =
        days.isEmpty() || dow in days

    /** Toggle one weekday while preserving empty-set == every day semantics. */
    fun toggleWeekday(dow: Int, days: Set<Int>): Set<Int> {
        if (dow !in 1..7) return days
        val next = when {
            days.isEmpty() -> (1..7).toMutableSet().also { it.remove(dow) }
            dow in days -> days.toMutableSet().also { it.remove(dow) }
            else -> days.toMutableSet().also { it.add(dow) }
        }
        return if (next.size == 7) emptySet() else next
    }

    fun weekdaySummary(days: Set<Int>): String = when {
        days.isEmpty() || days.size == 7 -> "Every day"
        days == setOf(2, 3, 4, 5, 6) -> "Weekdays"
        days == setOf(1, 7) -> "Weekends"
        else -> WEEKDAY_ORDER.filter { it in days }.joinToString(", ") { weekdayShortName(it) }
    }

    fun weekdayInitial(dow: Int): String = when (dow) {
        Calendar.SUNDAY -> "S"
        Calendar.MONDAY -> "M"
        Calendar.TUESDAY -> "T"
        Calendar.WEDNESDAY -> "W"
        Calendar.THURSDAY -> "T"
        Calendar.FRIDAY -> "F"
        Calendar.SATURDAY -> "S"
        else -> "?"
    }

    fun weekdayShortName(dow: Int): String = when (dow) {
        Calendar.SUNDAY -> "Sun"
        Calendar.MONDAY -> "Mon"
        Calendar.TUESDAY -> "Tue"
        Calendar.WEDNESDAY -> "Wed"
        Calendar.THURSDAY -> "Thu"
        Calendar.FRIDAY -> "Fri"
        Calendar.SATURDAY -> "Sat"
        else -> ""
    }

    fun deadlineMinutes(targetMinutes: Int, windowMinutes: Int): Int =
        ((targetMinutes + windowMinutes) % SmartAlarmStore.MINUTES_PER_DAY + SmartAlarmStore.MINUTES_PER_DAY) %
            SmartAlarmStore.MINUTES_PER_DAY

    fun formatClockMinutes(minutes: Int, use24Hour: Boolean): String {
        val m = ((minutes % SmartAlarmStore.MINUTES_PER_DAY) + SmartAlarmStore.MINUTES_PER_DAY) %
            SmartAlarmStore.MINUTES_PER_DAY
        val h = m / 60
        val min = m % 60
        return if (use24Hour) {
            String.format(Locale.US, "%02d:%02d", h, min)
        } else {
            val h12 = when {
                h == 0 -> 12
                h > 12 -> h - 12
                else -> h
            }
            val amPm = if (h < 12) "AM" else "PM"
            String.format(Locale.US, "%d:%02d %s", h12, min, amPm)
        }
    }

    fun formatCountdown(deltaMs: Long): String {
        val totalMinutes = (deltaMs / 60_000L).toInt()
        if (totalMinutes < 1) return "In <1m"
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        val parts = buildList {
            if (days > 0) add("${days}d")
            if (hours > 0) add("${hours}h")
            if (mins > 0) add("${mins}m")
        }
        return if (parts.isEmpty()) "In <1m" else "In ${parts.joinToString(" ")}"
    }

    /**
     * Resolves the next wake window start, hard deadline, and countdown from ONE [nowMs] clock
     * instant. When [armed] is false (disabled or missing exact-alarm permission), countdown and
     * day stamp are null so the UI never promises an alarm the OS will not fire.
     */
    fun resolveNextWindow(
        nowMs: Long,
        armed: Boolean,
        weekdays: Set<Int>,
        targetMinutes: Int,
        windowMinutes: Int,
        overrides: Map<Int, Int>,
        locale: Locale = Locale.getDefault(),
    ): GooseNextWakeWindow {
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        val targetForDay: (Int) -> Int = { dow -> overrides[dow] ?: targetMinutes }
        val startMin = SmartAlarmScheduler.nextWindowStartMinutes(
            now = now,
            weekdays = weekdays,
            windowMinutes = windowMinutes,
            defaultTarget = targetMinutes,
            targetForDay = targetForDay,
        )
        val deadlineMin = deadlineMinutes(startMin, windowMinutes)
        if (!armed) {
            return GooseNextWakeWindow(
                startMinutes = startMin,
                deadlineMinutes = deadlineMin,
                countdownLabel = null,
                dayLabel = null,
            )
        }
        val next = SmartAlarmScheduler.nextDeadline(
            now = now,
            weekdays = weekdays,
            windowMinutes = windowMinutes,
            afterFire = false,
            targetForDay = targetForDay,
        ) ?: return GooseNextWakeWindow(
            startMinutes = startMin,
            deadlineMinutes = deadlineMin,
            countdownLabel = null,
            dayLabel = null,
        )
        val dayStamp = SimpleDateFormat("EEE d MMM", locale).format(next.time)
        val countdown = formatCountdown(next.timeInMillis - nowMs)
        return GooseNextWakeWindow(
            startMinutes = startMin,
            deadlineMinutes = deadlineMin,
            countdownLabel = countdown,
            dayLabel = dayStamp,
        )
    }

    fun derivedWindDown(
        wakeMinutes: Int,
        sleepNeedMinutes: Int,
        leadMinutes: Int,
        use24Hour: Boolean,
    ): GooseWindDownReadout {
        val raw = wakeMinutes - sleepNeedMinutes - leadMinutes
        val minuteOfDay = ((raw % SmartAlarmStore.MINUTES_PER_DAY) + SmartAlarmStore.MINUTES_PER_DAY) %
            SmartAlarmStore.MINUTES_PER_DAY
        val shift = WindDownStore.nudgeDayShift(wakeMinutes, sleepNeedMinutes, leadMinutes)
        return GooseWindDownReadout(
            minuteOfDay = minuteOfDay,
            formattedTime = formatClockMinutes(minuteOfDay, use24Hour),
            dayShift = shift,
        )
    }

    fun stepWindowMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(SmartAlarmStore.WINDOW_MIN, SmartAlarmStore.WINDOW_MAX)

    fun stepSleepNeedMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(WindDownStore.SLEEP_MIN, WindDownStore.SLEEP_MAX)

    fun stepLeadMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(WindDownStore.LEAD_MIN, WindDownStore.LEAD_MAX)

    fun formatDurationHoursMinutes(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}

/**
 * Layer B native Sleep Planner & Smart Alarm instrument screen.
 *
 * Binds directly to [AppViewModel], [SmartAlarmStore], [SmartAlarmScheduler], and [WindDownStore]
 * without bouncing through any Forge or Classic host.
 */
@Composable
fun GooseSleepPlannerScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    val use24Hour = remember(context) { ClockPrefs.uses24Hour(context) }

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
    val sleepNeedMinutes = remember(windDownStore) { windDownStore.sleepNeedMinutes }
    val windDownLeadMinutes = WindDownStore.DEFAULT_LEAD

    var soundStatus by remember { mutableStateOf(SmartAlarmReceiver.soundStatus(context)) }
    var canScheduleExact by remember { mutableStateOf(viewModel.canScheduleExactAlarms()) }
    var protocolProbesOn by remember { mutableStateOf(PuffinExperiment.from(context).isEnabled) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canScheduleExact = viewModel.canScheduleExactAlarms()
                soundStatus = SmartAlarmReceiver.soundStatus(context)
                protocolProbesOn = PuffinExperiment.from(context).isEnabled
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val strapName = if (live.whoop5Detected) "WHOOP 5/MG" else "WHOOP 4.0"

    val nowMs by produceState(initialValue = System.currentTimeMillis(), key1 = lifecycleOwner) {
        runPeriodicClockWhenStarted(lifecycleOwner.lifecycle) { value = it }
    }

    val nextWindow = remember(
        nowMs, phoneEnabled, canScheduleExact, phoneWeekdays, targetMinutes, windowMinutes, phoneOverrides,
    ) {
        GooseSleepPlannerLogic.resolveNextWindow(
            nowMs = nowMs,
            armed = phoneEnabled && canScheduleExact,
            weekdays = phoneWeekdays,
            targetMinutes = targetMinutes,
            windowMinutes = windowMinutes,
            overrides = phoneOverrides,
        )
    }

    val windDownReadout = remember(nextWindow.startMinutes, sleepNeedMinutes, windDownLeadMinutes, use24Hour) {
        GooseSleepPlannerLogic.derivedWindDown(
            wakeMinutes = nextWindow.startMinutes,
            sleepNeedMinutes = sleepNeedMinutes,
            leadMinutes = windDownLeadMinutes,
            use24Hour = use24Hour,
        )
    }

    // Time picker modal state
    var timePickerSpec by remember { mutableStateOf<Pair<String, Pair<Int, (Int) -> Unit>>?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Sleep Planner",
            subtitle = "WAKE WINDOW & ALARMS",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                // 1. Guaranteed OS Wake Window Hero Panel
                val heroBadge = when {
                    phoneEnabled && canScheduleExact -> "ARMED"
                    phoneEnabled && !canScheduleExact -> "PERMISSION"
                    else -> "OFF"
                }
                val heroBadgeColor = when {
                    phoneEnabled && canScheduleExact -> tokens.signalRecoveryHigh
                    phoneEnabled && !canScheduleExact -> tokens.signalWarning
                    else -> tokens.contentTertiary
                }
                GooseInstrumentPanel(
                    title = "WAKE WINDOW",
                    trailing = heroBadge,
                    trailingColor = heroBadgeColor,
                ) {
                    val startLabel = GooseSleepPlannerLogic.formatClockMinutes(nextWindow.startMinutes, use24Hour)
                    val endLabel = GooseSleepPlannerLogic.formatClockMinutes(nextWindow.deadlineMinutes, use24Hour)
                    if (phoneEnabled) {
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = startLabel,
                                style = GooseType.MonoMetric.copy(color = tokens.signalSleep),
                            )
                            Text(
                                text = "→",
                                style = GooseType.MonoMetric.copy(color = tokens.contentTertiary),
                            )
                            Text(
                                text = endLabel,
                                style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
                            )
                        }
                        if (nextWindow.countdownLabel != null && nextWindow.dayLabel != null) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = nextWindow.countdownLabel,
                                    style = GooseType.MonoValue.copy(color = tokens.signalRecoveryHigh),
                                )
                                Text(
                                    text = "· ${nextWindow.dayLabel}",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Exact OS alarm fires at $endLabel. Light-sleep detection may only advance earlier.",
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        )
                    } else {
                        Text(
                            text = "OFF",
                            style = GooseType.MonoMetric.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Enable Phone Smart Alarm to schedule a wake deadline.",
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // 2. Phone Smart Alarm Controls
                GooseInstrumentPanel(
                    title = "PHONE SMART ALARM",
                    trailing = if (phoneEnabled) "${windowMinutes} MIN WINDOW" else "DISABLED",
                    trailingColor = if (phoneEnabled) tokens.signalSleep else tokens.contentTertiary,
                ) {
                    GoosePlannerToggleRow(
                        title = "Schedule wake window",
                        subtitle = soundStatus,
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
                        GooseHairlineDivider()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "Allow exact alarms to schedule the end of your wake window.",
                            style = GooseType.Caption.copy(color = tokens.signalWarning),
                        )
                        Spacer(Modifier.height(8.dp))
                        GooseGhostButton(
                            text = "Allow Exact Alarms",
                            accent = tokens.signalWarning,
                            onClick = {
                                openExactAlarmPermissionSettings(context)
                                canScheduleExact = viewModel.canScheduleExactAlarms()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                    }

                    if (phoneEnabled) {
                        GooseHairlineDivider()
                        GoosePlannerActionRow(
                            title = "Earliest wake",
                            subtitle = "Window opens at this time",
                            value = GooseSleepPlannerLogic.formatClockMinutes(targetMinutes, use24Hour),
                            onClick = {
                                timePickerSpec = "Earliest wake" to (targetMinutes to { picked ->
                                    viewModel.setPhoneAlarmTargetMinutes(picked)
                                })
                            },
                        )

                        GooseHairlineDivider()
                        GoosePlannerStepperRow(
                            title = "Window length",
                            subtitle = "Hard deadline offset (${SmartAlarmStore.WINDOW_MIN}–${SmartAlarmStore.WINDOW_MAX} min)",
                            valueText = "$windowMinutes min",
                            canDecrement = windowMinutes > SmartAlarmStore.WINDOW_MIN,
                            canIncrement = windowMinutes < SmartAlarmStore.WINDOW_MAX,
                            onDecrement = {
                                viewModel.setPhoneAlarmWindowMinutes(
                                    GooseSleepPlannerLogic.stepWindowMinutes(windowMinutes, -5),
                                )
                            },
                            onIncrement = {
                                viewModel.setPhoneAlarmWindowMinutes(
                                    GooseSleepPlannerLogic.stepWindowMinutes(windowMinutes, 5),
                                )
                            },
                        )

                        GooseHairlineDivider()
                        GooseWeekdaySelector(
                            selected = phoneWeekdays,
                            onToggle = { dow ->
                                viewModel.setPhoneAlarmWeekdays(
                                    GooseSleepPlannerLogic.toggleWeekday(dow, phoneWeekdays),
                                )
                            },
                        )

                        GooseHairlineDivider()
                        GoosePerDayOverrideSection(
                            defaultMinutes = targetMinutes,
                            enabledDays = phoneWeekdays,
                            overrides = phoneOverrides,
                            use24Hour = use24Hour,
                            onPickDay = { dow, currentMin ->
                                val dayName = GooseSleepPlannerLogic.weekdayShortName(dow)
                                timePickerSpec = "$dayName wake" to (currentMin to { picked ->
                                    viewModel.setPhoneAlarmDayOverride(dow, picked)
                                })
                            },
                            onResetDay = { dow ->
                                viewModel.setPhoneAlarmDayOverride(dow, null)
                            },
                        )
                    }

                    GooseHairlineDivider()
                    GoosePlannerToggleRow(
                        title = "Companion $strapName buzz",
                        subtitle = if (live.bonded) {
                            "Arms $strapName at earliest wake; phone alarm remains fallback"
                        } else {
                            "Strap offline; arms automatically once connected"
                        },
                        checked = buzzStrapWithPhone,
                        onCheckedChange = { viewModel.setBuzzWhoop4Enabled(it) },
                    )
                }

                Spacer(Modifier.height(10.dp))

                // 3. Standalone Strap Firmware Wake-Alarm (respects safety gates)
                val strapGateBlocked = live.whoop5Detected && !protocolProbesOn
                val strapStatusBadge = when {
                    !strapAlarmEnabled -> "OFF"
                    strapGateBlocked -> "GATE OFF"
                    live.bonded -> "ARMED"
                    else -> "STANDBY"
                }
                val strapStatusColor = when {
                    !strapAlarmEnabled -> tokens.contentTertiary
                    strapGateBlocked -> tokens.signalWarning
                    live.bonded -> tokens.signalLabActive
                    else -> tokens.contentSecondary
                }
                GooseInstrumentPanel(
                    title = "STRAP FIRMWARE ALARM",
                    trailing = strapStatusBadge,
                    trailingColor = strapStatusColor,
                ) {
                    GoosePlannerToggleRow(
                        title = "Standalone strap haptic wake",
                        subtitle = "Arms strap firmware directly ($strapName); independent of phone alarm",
                        checked = strapAlarmEnabled,
                        onCheckedChange = { viewModel.setSmartAlarmEnabled(it) },
                    )

                    if (strapAlarmEnabled) {
                        GooseHairlineDivider()
                        GoosePlannerActionRow(
                            title = "Strap wake time",
                            subtitle = "Default haptic alarm time",
                            value = GooseSleepPlannerLogic.formatClockMinutes(strapAlarmMinutes, use24Hour),
                            onClick = {
                                timePickerSpec = "Strap wake time" to (strapAlarmMinutes to { picked ->
                                    viewModel.setSmartAlarmMinutes(picked)
                                })
                            },
                        )

                        GooseHairlineDivider()
                        GooseWeekdaySelector(
                            selected = strapAlarmWeekdays,
                            onToggle = { dow ->
                                viewModel.setSmartAlarmWeekdays(
                                    GooseSleepPlannerLogic.toggleWeekday(dow, strapAlarmWeekdays),
                                )
                            },
                        )

                        GooseHairlineDivider()
                        GoosePerDayOverrideSection(
                            defaultMinutes = strapAlarmMinutes,
                            enabledDays = strapAlarmWeekdays,
                            overrides = strapAlarmOverrides,
                            use24Hour = use24Hour,
                            onPickDay = { dow, currentMin ->
                                val dayName = GooseSleepPlannerLogic.weekdayShortName(dow)
                                timePickerSpec = "$dayName strap wake" to (currentMin to { picked ->
                                    viewModel.setSmartAlarmDayOverride(dow, picked)
                                })
                            },
                            onResetDay = { dow ->
                                viewModel.setSmartAlarmDayOverride(dow, null)
                            },
                        )

                        GooseHairlineDivider()
                        Spacer(Modifier.height(10.dp))
                        val statusText = when {
                            strapGateBlocked ->
                                "WHOOP 5/MG firmware wake alarm is gated behind Protocol Probes (default OFF). Phone alarm remains unaffected."
                            live.whoop5Detected && live.bonded ->
                                "Experimental WHOOP 5/MG firmware command active with Protocol Probes enabled. Keep a phone backup alarm."
                            live.bonded ->
                                "Armed on WHOOP 4.0 firmware. Keep a phone backup alarm for critical mornings."
                            else ->
                                "Strap disconnected. Schedule will arm over BLE on next connection."
                        }
                        Text(
                            text = statusText,
                            style = GooseType.Caption.copy(
                                color = if (strapGateBlocked) tokens.signalWarning else tokens.contentSecondary,
                            ),
                        )

                        if (live.bonded && !live.whoop5Detected) {
                            Spacer(Modifier.height(10.dp))
                            GooseGhostButton(
                                text = "Check Strap Alarm",
                                onClick = { viewModel.ble.getStrapAlarm() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // 4. Evening Wind-Down Nudge (sleep need & 45m lead auto-inferred; zero manual steppers)
                GooseInstrumentPanel(
                    title = "EVENING WIND-DOWN",
                    trailing = if (windDownEnabled) windDownReadout.formattedTime else "OFF",
                    trailingColor = if (windDownEnabled) tokens.signalSleep else tokens.contentTertiary,
                ) {
                    GoosePlannerToggleRow(
                        title = "Evening wind-down nudge",
                        subtitle = "Auto-derived from wake time, inferred sleep need & 45 min lead",
                        checked = windDownEnabled,
                        onCheckedChange = { viewModel.setWindDownEnabled(it) },
                    )
                    GooseHairlineDivider()
                    GooseInstrumentKvRow(
                        key = "NEXT NUDGE",
                        value = windDownReadout.formattedTime,
                        delta = if (windDownReadout.dayShift < 0) "PRIOR EVE" else "SAME DAY",
                        deltaColor = tokens.contentSecondary,
                        showRule = true,
                    )
                    GooseInstrumentKvRow(
                        key = "SLEEP NEED",
                        value = GooseSleepPlannerLogic.formatDurationHoursMinutes(sleepNeedMinutes),
                        delta = if (windDownStore.isSleepNeedAutoInferred) "AUTO · 45M LEAD" else "45M LEAD",
                        deltaColor = tokens.contentTertiary,
                        showRule = false,
                    )
                }

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    timePickerSpec?.let { (title, spec) ->
        val (initialMinutes, onPicked) = spec
        GooseTimePickerDialog(
            title = title,
            initialMinutes = initialMinutes,
            is24Hour = use24Hour,
            onConfirm = { picked ->
                timePickerSpec = null
                onPicked(picked)
            },
            onDismiss = { timePickerSpec = null },
        )
    }
}

@Composable
internal fun gooseSwitchColors(): SwitchColors {
    val tokens = GooseTheme.tokens
    return SwitchDefaults.colors(
        checkedThumbColor = tokens.contentOnActionPrimary,
        checkedTrackColor = tokens.surfaceActionPrimary,
        uncheckedThumbColor = tokens.contentSecondary,
        uncheckedTrackColor = tokens.surfaceElevated,
        uncheckedBorderColor = tokens.borderGridRule,
        disabledCheckedThumbColor = tokens.contentTertiary,
        disabledCheckedTrackColor = tokens.surfaceSlab,
        disabledUncheckedThumbColor = tokens.contentTertiary,
        disabledUncheckedTrackColor = tokens.surfaceSlab,
        disabledUncheckedBorderColor = tokens.borderHairline,
    )
}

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
    val state = rememberTimePickerState(
        initialHour = normalized / 60,
        initialMinute = normalized % 60,
        is24Hour = is24Hour,
    )
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(tokens.surfaceSlab)
                .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(14.dp))
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                modifier = Modifier.fillMaxWidth(),
            )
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onConfirm(state.hour * 60 + state.minute) }) {
                    Text("Save", color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun GoosePlannerToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = gooseSwitchColors(),
        )
    }
}

@Composable
private fun GoosePlannerActionRow(
    title: String,
    subtitle: String,
    value: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(tokens.surfaceElevated)
                .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = value,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun GoosePlannerStepperRow(
    title: String,
    subtitle: String,
    valueText: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GooseStepButton(
                symbol = "−",
                description = "Decrease $title",
                enabled = canDecrement,
                onClick = onDecrement,
            )
            Text(
                text = valueText,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                modifier = Modifier.defaultMinSize(minWidth = 54.dp),
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            GooseStepButton(
                symbol = "+",
                description = "Increase $title",
                enabled = canIncrement,
                onClick = onIncrement,
            )
        }
    }
}

@Composable
internal fun GooseStepButton(
    symbol: String,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) tokens.surfaceElevated else tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
            .goosePressable(enabled = enabled, pressedScale = 0.94f, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            style = GooseType.CardTitle.copy(
                color = if (enabled) tokens.contentPrimary else tokens.contentTertiary,
            ),
        )
    }
}

@Composable
private fun GooseWeekdaySelector(
    selected: Set<Int>,
    onToggle: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ACTIVE DAYS",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = GooseSleepPlannerLogic.weekdaySummary(selected),
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (dow in GooseSleepPlannerLogic.WEEKDAY_ORDER) {
                val active = GooseSleepPlannerLogic.isWeekdaySelected(dow, selected)
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (active) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                        .border(
                            0.5.dp,
                            if (active) tokens.surfaceActionPrimary else tokens.borderGridRule,
                            CircleShape,
                        )
                        .goosePressable(pressedScale = 0.94f, role = Role.Checkbox) { onToggle(dow) }
                        .semantics { contentDescription = GooseSleepPlannerLogic.weekdayShortName(dow) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = GooseSleepPlannerLogic.weekdayInitial(dow),
                        style = GooseType.MonoCaption.copy(
                            color = if (active) tokens.contentOnActionPrimary else tokens.contentSecondary,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun GoosePerDayOverrideSection(
    defaultMinutes: Int,
    enabledDays: Set<Int>,
    overrides: Map<Int, Int>,
    use24Hour: Boolean,
    onPickDay: (Int, Int) -> Unit,
    onResetDay: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val activeDays = GooseSleepPlannerLogic.WEEKDAY_ORDER.filter {
        GooseSleepPlannerLogic.isWeekdaySelected(it, enabledDays)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "PER-WEEKDAY OVERRIDES",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        activeDays.forEach { dow ->
            val effective = overrides[dow] ?: defaultMinutes
            val hasOverride = dow in overrides
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = GooseSleepPlannerLogic.weekdayShortName(dow),
                    style = GooseType.MonoValue.copy(
                        color = if (hasOverride) tokens.contentPrimary else tokens.contentSecondary,
                    ),
                    modifier = Modifier.weight(1f),
                )
                if (hasOverride) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .goosePressable(pressedScale = 0.95f, role = Role.Button) { onResetDay(dow) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "RESET",
                            style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(tokens.surfaceElevated)
                        .border(
                            0.5.dp,
                            if (hasOverride) tokens.signalSleep else tokens.borderGridRule,
                            RoundedCornerShape(8.dp),
                        )
                        .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                            onPickDay(dow, effective)
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = GooseSleepPlannerLogic.formatClockMinutes(effective, use24Hour),
                        style = GooseType.MonoValue.copy(
                            color = if (hasOverride) tokens.signalSleep else tokens.contentPrimary,
                        ),
                    )
                }
            }
        }
    }
}

private fun openExactAlarmPermissionSettings(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

internal suspend fun runPeriodicClockWhenStarted(
    lifecycle: Lifecycle,
    intervalMs: Long = 60_000L,
    clockMs: () -> Long = System::currentTimeMillis,
    onTick: (Long) -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            onTick(clockMs())
            delay(intervalMs)
        }
    }
}
