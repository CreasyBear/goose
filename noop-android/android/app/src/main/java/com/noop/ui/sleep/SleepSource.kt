package com.noop.ui.sleep

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.GooseDayProvenance
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.Instant
import java.util.Locale
import androidx.compose.ui.Modifier
import com.noop.analytics.SleepProvenance
import com.noop.analytics.SleepProvenanceState
import androidx.compose.material3.Text
import java.time.ZoneId
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.glossary.GooseSourceLabel

/** The night's source page: the one source line, then how the night was recorded. */
@Composable
internal fun SleepSourcePage(matchedData: GooseSleepSnapshot?, edited: Boolean) {
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        val source = GooseSourceLabel.sleepFooterLabel(
            isImported = matchedData?.provenance == GooseDayProvenance.WhoopCsvImport, isEdited = edited)
        GooseKeyValueRow(key = "Source", value = source ?: "Strap")
        matchedData?.sleepProvenance?.let { GooseSleepTelemetryDrawer(it) }
    }
}

/**
 * How the night was recorded, opening in place: where the times came from, how much of the night each sensor
 * covered, and how much of it the scorer left unscored or was unsure of.
 */
@Composable
internal fun GooseSleepTelemetryDrawer(provenance: SleepProvenance) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    var expanded by rememberSaveable(provenance.day) { mutableStateOf(true) }
    Column(Modifier.fillMaxWidth()) {
        GooseRecordRow(
            title = "How this night was recorded",
            trailingText = GooseSleepProvenanceText.headerTag(provenance),
            showChevron = false,
            expanded = expanded,
            onClick = { expanded = !expanded },
        )
        if (!expanded) return@Column
        val state = provenance.state
        if (state == SleepProvenanceState.LEGACY || state == SleepProvenanceState.IMPORTED ||
            state == SleepProvenanceState.STALE || state == SleepProvenanceState.NONE
        ) {
            GooseKeyValueRow(key = "Sensor detail", value = "—")
            return@Column
        }
        GooseSleepProvenanceText.sourceLine(provenance)?.let { GooseKeyValueRow(key = "Entry", value = it) }
        val detS = provenance.detectorStartTs
        val detE = provenance.detectorEndTs
        if (detS != null && detE != null) {
            GooseKeyValueRow(key = "Detected window", value = dates.timeRange(Instant.ofEpochSecond(detS), Instant.ofEpochSecond(detE), zone))
        }
        provenance.coverage?.let { cov ->
            listOf(
                "Heart rate" to cov.hrSeconds,
                "Movement" to cov.gravitySeconds,
                "Heartbeat timing" to cov.rrSeconds,
                GooseGlossary.SKIN_TEMP to cov.skinTempSeconds,
                "Wear sensing" to cov.bandSeconds,
            ).forEach { (label, present) ->
                val fraction = GooseSleepProvenanceText.coverageFraction(present, cov.expectedSeconds)
                GooseKeyValueRow(key = label, value = GooseSleepProvenanceText.coveragePercentText(present, cov.expectedSeconds), showRule = false)
                GooseProportionTrack(shares = listOf(GooseProportionShare(
                    fraction ?: 0f, if (GooseSleepProvenanceText.isCoveragePartial(fraction)) tokens.signalWarning else tokens.signalSleep)))
            }
            val notes = listOfNotNull(
                "Movement data was sparse".takeIf { provenance.isGravitySparse },
                "The strap clock could not be verified".takeIf { GooseSleepProvenanceText.hasClockWarning(provenance) },
            )
            if (notes.isNotEmpty()) Text(notes.joinToString(" · "), Modifier.padding(vertical = GooseSpacing.S8), style = GooseType.Caption)
        }
        val leftOut = provenance.excludedEpochs
        if (leftOut > 0) {
            val breakdown = GooseSleepProvenanceText.excludedBreakdown(provenance)
            val minutes = "${(leftOut * 30) / 60}m"
            GooseKeyValueRow(key = "Not scored", value = if (breakdown.isNotEmpty()) "$minutes · $breakdown" else minutes)
        }
        if (provenance.epochsUnscored > 0) {
            GooseKeyValueRow(key = "Unscored", value = GooseSleepProvenanceText.unscoredRowValue(provenance.epochsUnscored))
        }
        GooseKeyValueRow(key = "Low confidence", value = GooseSleepProvenanceText.unsureRowValue(provenance))
        provenance.method?.let { GooseKeyValueRow(key = "Method", value = it.replaceFirstChar { c -> c.uppercase(Locale.US) }) }
        GooseKeyValueRow(key = "Clock", value = GooseSleepProvenanceText.clockText(provenance.clock, provenance.clockOffsetS))
        GooseKeyValueRow(key = "Wear check", value = GooseSleepProvenanceText.bandVetoText(provenance.bandVeto))
    }
}
