package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import java.util.Locale

private fun toneColor(tone: CorridorBandTone, tokens: GooseTokens): Color = when (tone) {
    CorridorBandTone.BELOW -> tokens.contentSecondary
    CorridorBandTone.USUAL -> tokens.signalRecoveryHigh
    CorridorBandTone.HIGHER -> tokens.signalStrain
    CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
    CorridorBandTone.CALIBRATING -> tokens.contentTertiary
}

/** One kind of load against its usual 8-week range: the figure, where this week sits on the range, and what to do. */
@Composable
private fun LoadAgainstUsual(load: LaneCorridorUiModel, markerColor: Color) {
    val tokens = GooseTheme.tokens
    GooseRecordRow(
        title = load.title,
        subtitle = listOf(load.statusBadge.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }, load.guidanceLine).joinToString(" · "),
        subtitleMaxLines = 2,
        trailingText = listOfNotNull(load.primaryMetric, load.percentDeltaText).joinToString("  "),
        trailingColor = toneColor(load.track.tone, tokens),
        showChevron = false,
        belowContent = {
            GooseProportionTrack(band = load.track.usualStartFrac..load.track.usualEndFrac, marker = load.track.markerFrac, markerColor = markerColor)
        },
    )
}

/** The last eight weeks, oldest first, one equal share per week coloured by where that week sat against usual. */
@Composable
private fun EightWeeks(title: String, weeks: List<CorridorBandTone>) {
    val tokens = GooseTheme.tokens
    if (weeks.isEmpty()) return
    GooseRecordRow(
        title = title, subtitle = "Oldest to this week", showChevron = false,
        belowContent = { GooseProportionTrack(shares = weeks.map { GooseProportionShare(1f / weeks.size, toneColor(it, tokens)) }) },
    )
}

/**
 * Training load, the last 7 days against the person's usual 8 weeks: cardio and muscular load each on its usual
 * range, the eight-week rhythm, how the body is adapting, and a duplicate-workout question when one is open.
 */
@Composable
internal fun TrainingLoadBalance(
    model: DualLaneLoadUiModel,
    onDecideAmbiguousPair: ((ids: List<String>, merge: Boolean) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "Training load · 7 days vs usual", trailingDoor = model.trailingVerdict.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }) {
        LoadAgainstUsual(model.cardioLane, tokens.signalStrain)
        GooseHairlineDivider()
        val muscular = model.muscularLane
        val fallback = model.sessionRpeFallback
        when {
            muscular != null -> LoadAgainstUsual(
                muscular,
                when {
                    muscular.track.tone == CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
                    muscular.isRisingAdaptation -> tokens.signalLabActive
                    else -> tokens.contentPrimary
                },
            )
            fallback != null -> GooseRecordRow(title = fallback.title, subtitle = fallback.subtitle, subtitleMaxLines = 2, showChevron = false)
            model.unloggedStrengthHint != null -> Text(model.unloggedStrengthHint, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        EightWeeks("Cardio, 8 weeks", model.cardioLane.weekBands)
        EightWeeks("Muscular, 8 weeks", model.muscularLane?.weekBands.orEmpty())
        model.adaptationCells.chunked(4).forEach { figures ->
            if (figures.size >= 2) {
                GooseStatStrip(figures.map { GooseStatCell(it.label.lowercase(Locale.US).replaceFirstChar { c -> c.titlecase(Locale.US) }, it.value, it.subtitle, toneColor(it.tone, tokens).takeIf { _ -> it.tone != CorridorBandTone.USUAL }) })
            } else figures.forEach { GooseRecordRow(title = it.label, subtitle = it.subtitle, trailingText = it.value, showChevron = false) }
        }
        val pair = model.ambiguousPair
        if (pair != null && onDecideAmbiguousPair != null) {
            GooseStatusStrip(title = "Possible duplicate workout", detail = pair.summary, detailMaxLines = 2, dotColor = tokens.signalWarning)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseGhostButton(text = "Merge", onClick = { onDecideAmbiguousPair(pair.ids, true) }, modifier = Modifier.weight(1f))
                GooseGhostButton(text = "Keep separate", onClick = { onDecideAmbiguousPair(pair.ids, false) }, modifier = Modifier.weight(1f))
            }
        }
    }
}
