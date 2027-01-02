package com.noop.ui.device

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseStrapAlarm
import com.noop.biohack.format.GooseStrapAlarmText
import com.noop.biohack.format.strapAlarm
import com.noop.domain.GooseSessionClocks
import com.noop.sample.inSample
import com.noop.ble.StrapAlarmSaid
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.ui.sleep.WJ
import com.noop.ui.sleep.runPeriodicClockWhenStarted
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * What a page shows of the strap's alarm. [text] is the formatter's, and [question] is what waits for the user's word before anything is sent
 * to the strap. [canBeChecked] is whether asking the strap once more can lead to something.
 */
internal data class StrapAlarmShown(
    val text: GooseStrapAlarmText, val question: StrapAlarmQuestion?, val isOff: Boolean, val canBeChecked: Boolean,
) {
    /** With the dot where the strap may stay silent, or buzz although it is off. */
    val value: String get() = (if (text.needsLook) "• " else "") + text.value

    /** For a row about more than the strap. Null when no alarm is wanted and none can buzz. */
    val row: String? get() = "Strap · $value".takeUnless { isOff }
}

internal fun strapAlarmShown(said: StrapAlarmSaid?, nowSec: Long, zone: ZoneId, today: LocalDate): StrapAlarmShown {
    val last = said ?: StrapAlarmSaid.UNKNOWN
    val question = StrapAlarmQuestion.of(last)
    val isOff = last.alarm.state == GooseStrapAlarm.State.Off
    return StrapAlarmShown(
        GooseFormatter.strapAlarm(last.alarm, nowSec, zone, today), question, isOff,
        canBeChecked = question == null && !isOff && last.alarm.state != GooseStrapAlarm.State.ForAnotherStrap &&
            last.alarm.state != GooseStrapAlarm.State.ForNoStrapYet,
    )
}

/**
 * What Goose asks about [strap], the one in hand, before it sends anything there. The skill has the words (`states.md`, "The wrist alarm").
 */
internal data class StrapAlarmQuestion(val strap: String?, val about: About) {
    enum class About {
        /** Before Goose sets, or clears, an alarm on a strap that cannot say whose alarm it holds. One yes is for both. */
        SET, CLEAR,

        /** An alarm is on, and nobody has said which strap it is for. */
        STRAP,
    }

    val title: String get() = when (about) {
        About.SET -> "Set an alarm on this strap?"
        About.CLEAR -> "Clear the alarm on this strap?"
        About.STRAP -> "Is your alarm for this strap?"
    }
    val text: String get() = when (about) {
        About.SET -> "The strap holds one alarm and cannot say whose it is. Goose's takes the place of any other, such as one from the WHOOP app. " +
            "Turning it off here clears what is there. Goose asks once for this strap."
        About.CLEAR -> "The strap holds one alarm and cannot say whose it is. Goose clears what is there, also one from the WHOOP app. " +
            "From then on Goose sets and clears it here without asking."
        About.STRAP -> "The alarm is on, and Goose does not know which strap you set it for. So it goes to none. " +
            "Say yes, and it goes to this strap and to no other."
    }
    val yes: String get() = when (about) {
        About.SET -> "Set alarm"
        About.CLEAR -> "Clear alarm"
        About.STRAP -> "Use this strap"
    }
    val no: String get() = when (about) {
        About.SET -> "Keep off"
        About.CLEAR -> "Leave it"
        About.STRAP -> "Not now"
    }

    companion object {
        fun of(said: StrapAlarmSaid): StrapAlarmQuestion? {
            val state = said.alarm.state
            val about = when {
                state == GooseStrapAlarm.State.NeedsPermission -> About.SET
                state == GooseStrapAlarm.State.NotConfirmed(GooseStrapAlarm.Doubt.AnotherAlarm(null)) -> About.SET
                // A yes is still taken after a no.
                state is GooseStrapAlarm.State.ClearQuestion || state is GooseStrapAlarm.State.LeftOnStrap -> About.CLEAR
                // Without a strap in hand there is none to say yes to.
                said.alarm.isOneWithoutStrap && said.strap != null -> About.STRAP
                else -> return null
            }
            return StrapAlarmQuestion(said.strap, about)
        }
    }
}

/** The one line about all of Goose's alarms. [phone] speaks of the phone's own, and is null while that one is off. */
internal fun alarmsLine(phone: String?, strap: StrapAlarmShown): String =
    listOfNotNull(phone, strap.row).joinToString(" · ").ifEmpty { "Alarms off" }

/** Under the switch "Buzz the strap at earliest wake": [on] is that switch, [phoneOn] the phone's alarm that it belongs to. */
internal fun strapBuzzLine(on: Boolean, phoneOn: Boolean, strap: StrapAlarmShown): String = when {
    !on -> "Together with the phone's alarm, when its window opens"
    !phoneOn -> "Off while the phone's alarm is off"
    else -> "Strap · ${strap.value}"
}

/** How long a page can still say what stood before an alarm's time came. */
private const val ALARM_WORDS_AGAIN_MS = 15_000L

/**
 * What the core says about the strap's alarm, for every page that shows it. It is asked again when a setting of an alarm changes, the
 * phone's or the strap's, when the link changes, and with the clock, because the time of an alarm passes by itself.
 */
@Composable
internal fun rememberStrapAlarm(viewModel: AppViewModel): StrapAlarmShown {
    val context = LocalContext.current
    if (inSample()) {
        val read = GooseSessionClocks.current().capture()
        return strapAlarmShown(null, read.epochSec, read.zone, read.logicalDay)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var timesAsked by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // Not for the core's own notes: each answer writes one.
            if (key == null || (key.contains("alarm", ignoreCase = true) && !key.startsWith("strap."))) timesAsked++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(lifecycleOwner) {
        runPeriodicClockWhenStarted(lifecycleOwner.lifecycle, ALARM_WORDS_AGAIN_MS) { timesAsked++ }
    }
    val phone by remember(context) { SmartAlarmStore.from(context).observeSchedule() }.collectAsStateWithLifecycle(initialValue = null)
    val link by remember(viewModel) {
        viewModel.live.map { it.bonded to it.whoop5Detected }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.live.value.let { it.bonded to it.whoop5Detected })
    LaunchedEffect(viewModel, timesAsked, phone, link) { viewModel.ble.lookAtStrapAlarm() }
    val said by viewModel.ble.strapAlarmSaid.collectAsStateWithLifecycle()
    // Also with the clock: a word about an alarm whose time is over is old.
    return remember(said, timesAsked) {
        val read = GooseSessionClocks.current().capture()
        strapAlarmShown(said, read.epochSec, read.zone, read.logicalDay)
    }
}

/**
 * The line about all of Goose's alarms, for the night page's door and the planner's row. The phone's part goes by what is stored,
 * with the time of a day that has its own. [strap] comes from [rememberStrapAlarm], which draws the page again when either
 * alarm changes.
 */
@Composable
internal fun alarmsLineNow(strap: StrapAlarmShown): String {
    val context = LocalContext.current
    val phone = SmartAlarmStore.from(context)
    // Only its two times are used, so it need not count down to them.
    val window = GooseSleepPlannerLogic.resolveNextWindow(
        nowMs = GooseSessionClocks.current().nowMs(), armed = false, weekdays = phone.weekdays, targetMinutes = phone.targetMinutes,
        windowMinutes = phone.windowMinutes, overrides = phone.targetOverrides,
    )
    return alarmsLine(
        phone = when {
            !phone.enabled -> null
            !SmartAlarmScheduler.canScheduleExact(context) -> "Phone alarm needs permission"
            else -> "Phone ${GooseSleepPlannerLogic.formatClockMinutes(window.startMinutes)}–$WJ" +
                GooseSleepPlannerLogic.formatClockMinutes(window.deadlineMinutes)
        },
        strap = strap,
    )
}
