package com.noop.ui.designsystem.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.flow.drop
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** When something was taken, eaten or done. */
@Immutable
sealed interface GooseTimeChoice {
    /** The moment of saving. Read the clock at the tap that saves, never before. */
    data object Now : GooseTimeChoice

    /** A time the user set. */
    data class At(val moment: Long) : GooseTimeChoice

    /**
     * The user is setting a time, and there is not one moment yet. Nothing can be saved, and [asks] is what the button says
     * while it is off.
     */
    data class Unset(val asks: String) : GooseTimeChoice

    companion object {
        /** No time yet: `Choose a time`. A missed dose that is logged later starts here. */
        val Empty: GooseTimeChoice = Unset("Choose a time")
    }
}

private const val NOW = "time.now"
private const val SET = "time.set"

/**
 * The pane "Taken": "Now", or a time set by hand. The twin of `GooseTimePicker.swift`.
 *
 * - [day]: the day the sheet is open for, and [today] the day that began at 04:00. On another day than today there is no
 *   "Now", and a time falls on the day of the sheet.
 * - [listedUnder]: the day a moment is listed under, from the core.
 * - [offersNow]: false when the dose cannot be from now, as one already taken from an expired vial. Then there are no tabs.
 * - [savesWith]: only for a dose: the button of its sheet that saves it, `Log`. "Now" then says "The moment you tap Log", and that the
 *   dose gets the right time however long the sheet stays open. Without it "Now" says "Now".
 * - [problem]: why the caller cannot use the time that is set: `Vial A was mixed Fri 18 Dec, after this dose`.
 * - [change]: every new choice. The button that uses it belongs to the caller: `Use Wed 23 Dec, 01:00`, from the formatter.
 *
 * **The picker sets nothing until the user turns it,** so no time is saved that nobody chose. Until the user picks a date,
 * the date follows the time: the last time that hour happened, so 01:00 set at 02:00 is an hour ago.
 *
 * It keeps what is on the clock itself. [choice] is where it starts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseTimePicker(
    choice: GooseTimeChoice,
    day: LocalDate,
    today: LocalDate,
    zone: ZoneId,
    now: Long,
    listedUnder: (Long) -> LocalDate,
    change: (GooseTimeChoice) -> Unit,
    modifier: Modifier = Modifier,
    problem: String? = null,
    offersNow: Boolean = true,
    savesWith: String? = null,
    formatMoment: (Long) -> String = { GooseFormatter.dateTime(it, zone, today) },
) {
    val showsNow = offersNow && day == today
    val set = (choice as? GooseTimeChoice.At)?.moment
    val start = Instant.ofEpochSecond(set ?: now).atZone(zone)
    var setsTime by rememberSaveable { mutableStateOf(choice != GooseTimeChoice.Now || !showsNow) }
    var dateDay by rememberSaveable { mutableLongStateOf((if (set == null && day != today) day else start.toLocalDate()).toEpochDay()) }
    var minute by rememberSaveable { mutableIntStateOf(start.hour * 60 + start.minute) }
    // The user turned the clock.
    var isSet by rememberSaveable { mutableStateOf(set != null) }
    // The user picked the date, so it no longer follows the time.
    var dateIsSet by rememberSaveable { mutableStateOf(set != null) }
    // Which of the two, when the time happened twice.
    var which by rememberSaveable { mutableStateOf(set?.let { it - it % 60 }) }
    // The moment it opened with, down to the second, until the user changes something. Looking changes no record.
    var untouched by rememberSaveable { mutableStateOf(set) }

    val date = LocalDate.ofEpochDay(dateDay)
    val reading = GooseWallTime.read(date, minute, zone, now)
    val opened = untouched
    val result: GooseTimeChoice = when {
        !setsTime -> GooseTimeChoice.Now
        !isSet -> GooseTimeChoice.Empty
        opened != null -> GooseTimeChoice.At(opened)
        else -> when (reading) {
            is GooseWallTime.Once -> GooseTimeChoice.At(reading.moment)
            is GooseWallTime.Twice -> which?.takeIf { it == reading.first || it == reading.second }?.let { GooseTimeChoice.At(it) }
                ?: GooseTimeChoice.Unset("Choose which one")
            GooseWallTime.Never, is GooseWallTime.Ahead -> GooseTimeChoice.Unset("Choose another time")
        }
    }
    val latestChange by rememberUpdatedState(change)
    val told = remember { mutableStateOf(choice) }
    LaunchedEffect(result) {
        if (told.value != result) {
            told.value = result
            latestChange(result)
        }
    }

    /** Where the date stands while the user has not picked one. */
    fun dateFollowing(minute: Int): LocalDate {
        if (day == today) return GooseWallTime.lastDate(minute, zone, now)
        // A day runs to 04:00, so 01:00 on the sheet of Saturday is on Sunday's date.
        val next = day.plusDays(1)
        val own = GooseWallTime.moments(day, minute, zone).firstOrNull()
        if (own != null) return if (listedUnder(own) == day) day else next
        val later = GooseWallTime.moments(next, minute, zone).firstOrNull() ?: return day
        return if (listedUnder(later) == day) next else day
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        if (showsNow) {
            GooseChoice(
                options = listOf(GooseChoiceOption(NOW, "Now"), GooseChoiceOption(SET, "Set a time")),
                selected = if (setsTime) SET else NOW,
                select = { setsTime = it == SET },
                layout = GooseChoiceLayout.Tabs,
            )
        }
        if (setsTime) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GooseText(GooseFormatter.shortDate(date, today), GooseType.Choice, Modifier.weight(1f), digits = true)
                val step: (Long) -> Unit = { days ->
                    dateDay += days
                    dateIsSet = true
                    which = null
                    untouched = null
                }
                DayStep(GooseIcon.Back, "Previous day", enabled = true) { step(-1L) }
                DayStep(GooseIcon.Forward, "Next day", enabled = date < Instant.ofEpochSecond(now).atZone(zone).toLocalDate()) { step(1L) }
            }
            // The phone's own picker, fixed to 24 hours. It knows no date, so it can show an hour that did not happen, and the
            // line under it says so.
            val clock = rememberTimePickerState(initialHour = minute / 60, initialMinute = minute % 60, is24Hour = true)
            val turn by rememberUpdatedState(newValue = { next: Int ->
                minute = next
                isSet = true
                which = null
                untouched = null
                if (!dateIsSet) dateDay = dateFollowing(next).toEpochDay()
            })
            LaunchedEffect(clock) { snapshotFlow { clock.hour * 60 + clock.minute }.drop(1).collect { turn(it) } }
            val tokens = GooseTheme.tokens
            TimePicker(
                state = clock,
                modifier = Modifier.align(Alignment.CenterHorizontally),
                colors = TimePickerDefaults.colors(
                    clockDialColor = tokens.raised,
                    clockDialSelectedContentColor = tokens.textOnMain,
                    clockDialUnselectedContentColor = tokens.textPrimary,
                    selectorColor = tokens.textPrimary,
                    containerColor = tokens.sheet,
                    timeSelectorSelectedContainerColor = tokens.textPrimary,
                    timeSelectorUnselectedContainerColor = tokens.raised,
                    timeSelectorSelectedContentColor = tokens.textOnMain,
                    timeSelectorUnselectedContentColor = tokens.textPrimary,
                ),
            )
            if (isSet) {
                Reason(reading, GooseFormatter.time(minutesAfterMidnight = minute), GooseFormatter.shortDate(date, today), which) {
                    which = it
                    untouched = null
                }
            }
        }
        if (problem != null) GooseProblemLine(text = problem)
        // One statement of when, and separately the day it is listed under. Nothing while there is no moment.
        when (result) {
            GooseTimeChoice.Now -> Statement(
                if (savesWith == null) "Now" else "The moment you tap $savesWith", under = GooseFormatter.shortDate(listedUnder(now), today),
            ) {
                if (savesWith != null) GooseText("If this stays open for ten minutes, the dose still gets the right time.", GooseType.Detail)
            }
            is GooseTimeChoice.At -> Statement(
                formatMoment(result.moment),
                under = GooseFormatter.shortDate(listedUnder(result.moment), today),
            ) { GooseText(GooseFormatter.ago(result.moment, now), GooseType.Body) }
            is GooseTimeChoice.Unset -> Unit
        }
    }
}

@Composable
private fun DayStep(icon: GooseIcon, label: String, enabled: Boolean, press: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val tokens = GooseTheme.tokens
    Box(
        Modifier
            .size(GooseSpacing.TouchTarget)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = press)
            .semantics { contentDescription = label }
            .goosePress(source),
        contentAlignment = Alignment.Center,
    ) {
        GooseIconView(icon = icon, color = if (enabled) tokens.textPrimary else tokens.textTertiary)
    }
}

/** Why the time on the clock is not one moment, and the choice when it is two. */
@Composable
private fun Reason(reading: GooseWallTime, time: String, date: String, which: Long?, choose: (Long) -> Unit) {
    when (reading) {
        is GooseWallTime.Once -> Unit
        is GooseWallTime.Ahead -> Look("$time has not happened yet")
        GooseWallTime.Never -> Look("$time did not happen on $date. The clocks went forward")
        is GooseWallTime.Twice -> Column {
            Look("$time happened twice on $date. Choose which one")
            GooseListRow(
                title = GooseFormatter.firstTime,
                kind = GooseRowKind.Pick(chosen = which == reading.first),
                detail = "Before the clocks went back",
                inSheet = true,
                open = { choose(reading.first) },
            )
            GooseRowLine(inSheet = true)
            GooseListRow(
                title = GooseFormatter.secondTime,
                kind = GooseRowKind.Pick(chosen = which == reading.second),
                detail = "After the clocks went back",
                inSheet = true,
                open = { choose(reading.second) },
            )
        }
    }
}

@Composable
private fun Look(words: String) {
    Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseToneDot(tone = GooseTone.Middle, role = GooseType.Body)
        GooseText(words, GooseType.Body, color = GooseTheme.tokens.textPrimary)
    }
}

@Composable
private fun Statement(at: String, under: String, below: @Composable () -> Unit) {
    Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText("Will be saved as", GooseType.Detail)
        GooseText(at, GooseType.Value)
        below()
    }
    GooseListRow(title = "Listed under", kind = GooseRowKind.Fact(under), detail = "A Goose day runs from 04:00 to 04:00", inSheet = true)
}

/** What a time on the clock is on one date. Twice a year it is not simply one moment. */
internal sealed interface GooseWallTime {
    data class Once(val moment: Long) : GooseWallTime

    /** The clocks went back over it, and both have passed. */
    data class Twice(val first: Long, val second: Long) : GooseWallTime

    /** The clocks went forward over it. */
    data object Never : GooseWallTime

    data class Ahead(val moment: Long) : GooseWallTime

    companion object {
        /** Every moment at which the clock showed [minute] on [day], the earlier first: one, or none or two when it changed. */
        fun moments(day: LocalDate, minute: Int, zone: ZoneId): List<Long> {
            val local = day.atTime(LocalTime.of(minute / 60, minute % 60))
            return zone.rules.getValidOffsets(local).map { local.toEpochSecond(it) }.sorted()
        }

        fun read(day: LocalDate, minute: Int, zone: ZoneId, now: Long): GooseWallTime {
            val all = moments(day, minute, zone)
            val past = all.filter { it <= now }
            return when (past.size) {
                0 -> all.firstOrNull()?.let { Ahead(it) } ?: Never
                1 -> Once(past[0])
                else -> Twice(past[0], past[1])
            }
        }

        /**
         * The date of the last time the clock showed [minute]. A time that the clocks left out today stays on today, so that
         * the picker says so and does not quietly go a day back.
         */
        fun lastDate(minute: Int, zone: ZoneId, now: Long): LocalDate {
            val date = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
            return if (read(date, minute, zone, now) is Ahead) date.minusDays(1) else date
        }
    }
}
