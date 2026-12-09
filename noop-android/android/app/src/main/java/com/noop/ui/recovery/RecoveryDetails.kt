package com.noop.ui.recovery

import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseMethodWorking
import java.time.LocalDate
import java.util.Locale

private val grammarDates = HashMap<Locale, GooseDateFormats>()

private fun grammarDates(locale: Locale): GooseDateFormats =
    synchronized(grammarDates) { grammarDates.getOrPut(locale) { GooseDateFormats(is24Hour = false, locale = locale) } }

/** "Thu 3 Dec", with the year only when it is not [today]'s year; day and month order follow the phone's locale. */
internal fun formatGrammarDay(day: LocalDate, today: LocalDate = LocalDate.now()): String {
    val text = grammarDates(Locale.getDefault()).weekdayDayMonth(day)
    return if (day.year == today.year) text else "$text ${day.year}"
}

/**
 * A record that expands in place; [initiallyOpen] opens it on the day it matters (an alert). It draws the expand
 * glyph, never the open-a-page chevron, and shows its value in [trailingText] or [subtitle] while closed.
 */
@Composable
internal fun RecoveryExpandable(
    title: String, subtitle: String?, modifier: Modifier = Modifier,
    leadingDotColor: Color? = null, trailingText: String? = null, initiallyOpen: Boolean = false,
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(initiallyOpen) }
    LaunchedEffect(initiallyOpen) { if (initiallyOpen) open = true }
    GooseRecordRow(
        title = title, subtitle = subtitle, onClick = { open = !open },
        leadingDotColor = leadingDotColor, trailingText = trailingText, subtitleMaxLines = 2,
        expanded = open,
        modifier = modifier.padding(horizontal = GooseSpacing.PageEdge),
    )
    GooseHairlineDivider()
    if (open) Column(Modifier.fillMaxWidth()) { content() }
}

/** The statistical working behind a figure, one tap below it: a plain summary, then its key-value rows. */
@Composable
internal fun MethodWorkingDisclosure(working: GooseMethodWorking, modifier: Modifier = Modifier, title: String = working.title) {
    RecoveryExpandable(title = title, subtitle = null, modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            Text(working.summary, style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary))
            working.rows.forEachIndexed { i, (key, value) ->
                GooseKeyValueRow(key = key, value = value, showRule = i < working.rows.lastIndex)
            }
        }
        GooseHairlineDivider()
    }
}
