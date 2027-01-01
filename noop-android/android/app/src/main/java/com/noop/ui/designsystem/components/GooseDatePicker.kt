package com.noop.ui.designsystem.components

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.flow.drop
import java.time.LocalDate
import java.util.Locale

private const val DAY_MS = 86_400_000L

/**
 * A date that can be years back: a date of birth, a blood result. The phone's own month with its list of years, inside a
 * sheet. For a day of the last months use [GooseMonth]. The twin of `GooseDatePicker.swift`: same name, same parameters.
 *
 * - [label]: what it asks for, read aloud. Nothing draws it: the sheet has the title.
 * - [day]: the chosen date. Null until the user taps one.
 * - [opensAt]: the month that shows while there is no date. It is a likely place and not a choice: the caller's button says
 *   what is missing until [choose] has run.
 * - [latest]: the last day that can be chosen. A [day] after it is not shown as chosen: the month of [latest] shows.
 * - [choose]: the date the user moved to. Keep it and give it back as [day], also when the page refuses it.
 *
 * It needs 360, more than the sheet's margins leave on a small phone, so it runs from edge to edge. See [sevenDaysWide] for a
 * phone narrower than that.
 */
@Composable
fun GooseDatePicker(
    label: String,
    day: LocalDate?,
    opensAt: LocalDate,
    latest: LocalDate,
    choose: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    // The picker takes the first day of its weeks and the names of its months from the configuration, and what TalkBack says
    // for its arrows and its years from the context.
    val phone = LocalConfiguration.current
    val british = remember(phone) { Configuration(phone).apply { setLocale(Locale.UK) } }
    val context = LocalContext.current
    val spoken = remember(context, british) { context.createConfigurationContext(british) }
    CompositionLocalProvider(LocalConfiguration provides british, LocalContext provides spoken) {
        // Its days and years are `bodyLarge`, its month button `labelLarge`. A colour in a style wins over the picker's own
        // colours, so neither has one, and nor has the style they are laid over. With one, a day that is off looks like any
        // other.
        MaterialTheme(
            typography = MaterialTheme.typography.copy(
                // The days stand in columns, so their digits are all as wide.
                bodyLarge = GooseType.Body.copy(color = Color.Unspecified, fontFeatureSettings = "tnum"),
                labelLarge = GooseType.Choice.copy(color = Color.Unspecified),
            ),
        ) {
            CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(color = Color.Unspecified)) {
                Box(modifier.semantics { contentDescription = label }) {
                    edgeToEdge { Box(Modifier.sevenDaysWide()) { PhonePicker(day, opensAt, latest, choose) } }
                }
            }
        }
    }
}

/**
 * Room for seven days of the same width. The picker needs seven days of 48, and has 12 of its own at each side. On a phone
 * with less than that the 12 go over the edge. Under 336 seven times 48 does not fit, and the picker would take all that is
 * missing from the last day. Then it is drawn a little narrower as a whole: each day has a seventh of the screen, and all of
 * its 48 in height.
 */
private fun Modifier.sevenDaysWide(): Modifier = layout { measurable, constraints ->
    val days = 7 * GooseSpacing.TouchTarget.roundToPx()
    val room = constraints.maxWidth
    val width = maxOf(room, days + 2 * GooseSpacing.S12.roundToPx())
    val picker = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(room, picker.height) {
        picker.placeWithLayer((room - width) / 2, 0) { scaleX = minOf(1f, room.toFloat() / days) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhonePicker(day: LocalDate?, opensAt: LocalDate, latest: LocalDate, choose: (LocalDate) -> Unit) {
    val opens = minOf(day ?: opensAt, latest)
    val callersDay = rememberUpdatedState(day?.takeIf { it <= latest })
    val callersChoose = rememberUpdatedState(choose)
    val month = rememberSaveable { mutableLongStateOf(opens.withDayOfMonth(1).midnight()) }
    // When the caller moves the date, the months go there. A date the user tapped is in the month that shows.
    var moved by remember { mutableIntStateOf(0) }
    val place by rememberUpdatedState(opens)
    LaunchedEffect(Unit) {
        // The caller can also choose the very date the picker opened on, so the choice counts and not only the place.
        snapshotFlow { callersDay.value to place }.drop(1).collect { (_, date) ->
            val first = date.withDayOfMonth(1).midnight()
            if (first != month.longValue) {
                month.longValue = first
                moved++
            }
        }
    }
    // The picker reads its limit once for each day it draws, and its place once for all. So it starts anew when one changes.
    key(latest, moved) {
        // Nobody ruled a first year. The picker has to have one: year 1, or the year it opens on if that is earlier.
        val years = minOf(1, opens.year)..latest.year
        val state = remember { CallersDate(years, latest, month, callersDay, callersChoose) }
        PhoneMonth(state, latest)
    }
}

/**
 * What the picker shows and changes, all of it the caller's: the picker keeps no date of its own, so the two cannot differ.
 * Only the month that shows is kept here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Stable
private class CallersDate(
    override val yearRange: IntRange,
    latest: LocalDate,
    private val month: MutableLongState,
    private val day: State<LocalDate?>,
    private val choose: State<(LocalDate) -> Unit>,
) : DatePickerState {
    override var selectedDateMillis: Long?
        get() = day.value?.midnight()
        set(value) {
            val picked = value?.let { LocalDate.ofEpochDay(Math.floorDiv(it, DAY_MS)) }
            if (picked != null && picked != day.value) choose.value(picked)
        }

    /** The picker lists whole years, so months after the last day can be looked at, with every day off. */
    private val firstMonth = LocalDate.of(yearRange.first, 1, 1).midnight()
    private val lastMonth = LocalDate.of(yearRange.last, 12, 1).midnight()

    /** Always the month on the screen: the picker writes its name over the days, and goes to another year from it. */
    override var displayedMonthMillis: Long
        get() = month.longValue.coerceIn(firstMonth, lastMonth)
        set(value) {
            month.longValue = value
        }

    override var displayMode: DisplayMode = DisplayMode.Picker
    private val last = latest.midnight()
    override val selectableDates: SelectableDates = object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= last
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneMonth(state: DatePickerState, latest: LocalDate) {
    val tokens = GooseTheme.tokens
    DatePicker(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        title = null,
        headline = null,
        showModeToggle = false,
        colors = DatePickerDefaults.colors(
            containerColor = tokens.sheet,
            weekdayContentColor = tokens.textTertiary,
            subheadContentColor = tokens.textPrimary,
            navigationContentColor = tokens.textPrimary,
            yearContentColor = tokens.textPrimary,
            currentYearContentColor = tokens.textPrimary,
            selectedYearContentColor = tokens.textPrimary,
            selectedYearContainerColor = tokens.pressed,
            dayContentColor = tokens.textPrimary,
            disabledDayContentColor = tokens.textTertiary,
            selectedDayContentColor = tokens.textPrimary,
            selectedDayContainerColor = tokens.pressed,
            // The picker's own today is the phone's date. Before 04:00 that is a day after the last one, and it is off.
            todayContentColor = if (LocalDate.now() > latest) tokens.textTertiary else tokens.textPrimary,
            todayDateBorderColor = Color.Transparent,
            dividerColor = tokens.line,
        ),
    )
}

/** The picker counts its days from midnight in UTC, so a date stays the date it shows. */
private fun LocalDate.midnight(): Long = toEpochDay() * DAY_MS
