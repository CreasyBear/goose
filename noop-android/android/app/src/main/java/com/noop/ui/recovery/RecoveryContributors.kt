package com.noop.ui.recovery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseConfidence
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseTemperatureUnit
import com.noop.biohack.format.confidence
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.Apart
import com.noop.ui.designsystem.components.GooseContributorRow
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSectionHeader
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.trends.GooseMetricKey

/** The five things that move the score, each against its usual range and the nights before. */
internal fun recoveryContributors(
    read: RecoveryRead<RecoveryDay>, scoring: RecoveryRead<RecoveryScoring>, temperature: GooseTemperatureUnit,
    isToday: Boolean, open: (GooseMetricKey) -> Unit,
): GooseSection {
    val day = read.answer
    if (day != null && RecoveryWords.hasNoNight(day)) {
        return recoverySays("Contributors", "HRV, resting heart rate, sleep performance, respiratory rate and skin temperature all need a night of sleep.")
    }
    return GooseSection(
        title = "Contributors",
        note = { TrackKey(if (isToday) "Last night" else "This night") },
    ) {
        for (part in RecoveryPart.entries) {
            val words = if (day == null || scoring is RecoveryRead.Loading) null else RecoveryPartWords(part, day, scoring.answer, temperature)
            GooseContributorRow(
                name = part.title,
                shown = words?.shown ?: if (read is RecoveryRead.NotLoaded) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading,
                track = words?.track ?: part.track(), note = words?.note.orEmpty(), points = words?.points,
                domain = if (part == RecoveryPart.Sleep) GooseTheme.tokens.sleep else null, open = { open(part.history) },
            )
        }
    }
}

/** The three things on a wide track, under the last of them. Its marks are those of `GooseRangeTrack`. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackKey(night: String) {
    val tokens = GooseTheme.tokens
    FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        KeyEntry(night, 3.dp, 12.dp, tokens.nowBeam)
        KeyEntry("Six nights before", 1.5.dp, 12.dp, tokens.textPrimary.copy(alpha = 0.6f))
        KeyEntry("Usual range", 16.dp, 6.dp, tokens.textSecondary.copy(alpha = 0.6f))
    }
}

@Composable
private fun KeyEntry(words: String, width: Dp, height: Dp, colour: Color) =
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width, height).background(colour, CircleShape))
        GooseText(words, GooseType.Detail)
    }

/** How sure the score is and how many nights it rests on. Nothing while it is read. */
internal fun recoveryHowSure(scoring: RecoveryRead<RecoveryScoring>): String? = when (scoring) {
    RecoveryRead.Loading -> null
    RecoveryRead.NotLoaded -> GooseMissing.NotLoaded.text
    is RecoveryRead.Done -> scoring.value.drivers?.let { drivers ->
        when (drivers.confidence) {
            "building" -> GooseConfidence.Building
            "solid" -> GooseConfidence.Solid
            else -> null
        }?.let { GooseFormatter.confidence(it, drivers.baselineNights) }
    }
}

/** A sheet that only reads: what the score is, what each part did to it, and what it was held against. */
@Composable
internal fun RecoveryScoringSheet(day: RecoveryDay, scoring: RecoveryRead<RecoveryScoring>, temperature: GooseTemperatureUnit, dismiss: () -> Unit) {
    GooseSheet(title = "How it was scored", dismiss = dismiss, footer = {}) {
        Apart(GooseSpacing.S40) {
            GooseRows(inSheet = true) {
                GooseListRow(
                    title = "Recovery", kind = GooseRowKind.Reading(RecoveryWords.score(day)), detail = recoveryHowSure(scoring), inSheet = true,
                )
                RecoveryWords.source(day)?.let { GooseListRow(title = "Where this came from", kind = GooseRowKind.Fact(), detail = it, inSheet = true) }
            }
            scoring.answer?.let { answer ->
                SheetPart("What each part did") {
                    for (part in RecoveryPart.entries) {
                        val words = RecoveryPartWords(part, day, answer, temperature)
                        GooseListRow(title = part.title, kind = GooseRowKind.Reading(words.pointsShown), inSheet = true)
                    }
                }
            }
            val terms = day.scored[day.date]?.terms.orEmpty()
            val held = RecoveryPart.entries.mapNotNull { part ->
                val baseline = terms.firstOrNull { part.term != null && it.id == part.term }?.baseline ?: return@mapNotNull null
                part to part.readout(baseline.meanDisplay, temperature)
            }
            if (held.isNotEmpty()) {
                SheetPart("Your baseline") {
                    for ((part, baseline) in held) {
                        GooseListRow(title = part.title, kind = GooseRowKind.Reading(GooseShown.Value(baseline)), inSheet = true)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseText(
                    "HRV counts most, then resting heart rate and sleep performance, then respiratory rate and skin temperature.",
                    GooseType.Body,
                )
                GooseText(
                    "Points say how far a part moved the score from where your baseline would have left it. Sleep performance is held against " +
                        "a good night, and skin temperature against no change.",
                    GooseType.Body,
                )
                if (day.row?.chargeSource == "imported") {
                    GooseText("WHOOP worked this score out. The points are what Goose finds in the same night.", GooseType.Body)
                }
            }
        }
    }
}

@Composable
private fun SheetPart(title: String, rows: @Composable () -> Unit) {
    Column {
        GooseSectionHeader(title)
        GooseRows(inSheet = true, rows = rows)
    }
}
