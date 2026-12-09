package com.noop.ui.recovery

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import com.noop.analytics.ChargeTermProvenance
import com.noop.prefs.TemperatureUnit
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSparkline
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.trends.GooseMetricKey

/** The usual range sits on the middle two thirds of the track: the marker is centred on the baseline, ±2 SD to the band's ends. */
private val UsualBand = 0.167f..0.833f

/**
 * Whether last night's vitals sit in the person's usual range: one plain sentence, then one usual-range track per
 * vital. A vital with scoring working expands in place to show it ([terms], keyed by term id); the rest open their page.
 */
@Composable
internal fun VitalsInRange(
    model: GooseDeviationRadarMath.DeviationRadarUiModel,
    isToday: Boolean = true,
    savingRestMode: Boolean = false,
    onToggleRestMode: () -> Unit,
    onToggleSickTag: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
    terms: Map<String, ChargeTermProvenance> = emptyMap(),
    temp: TemperatureUnit = TemperatureUnit.CELSIUS,
) {
    val tokens = GooseTheme.tokens
    val statusColor = when (model.statusTier) {
        GooseDeviationRadarMath.StatusTier.ALL_IN_RANGE -> tokens.signalRecoveryHigh
        GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED -> tokens.signalRecoveryMid
        GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH ->
            if (model.shiftedCount >= 2 || model.feverFlagged) tokens.signalRecoveryLow else tokens.signalWarning
        GooseDeviationRadarMath.StatusTier.PROTECTIVE_REST_ACTIVE -> tokens.signalStrain
    }
    var openKey by rememberSaveable(model.selectedDate.toEpochDay()) { mutableStateOf<String?>(null) }
    RecoveryExpandable(
        title = "Vitals", subtitle = vitalsRangeSummary(model), modifier = modifier,
        leadingDotColor = statusColor, trailingText = model.statusBadge, initiallyOpen = model.autoExpanded,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
            model.lanes.forEach { lane ->
                val term = terms[lane.key]
                val open = term != null && openKey == lane.key
                GooseRecordRow(
                    title = lane.label,
                    subtitle = listOfNotNull(lane.deltaText, lane.provenanceBadge).joinToString(" · "),
                    subtitleColor = tokens.signalWarning.takeIf { lane.isOutsideBand },
                    trailingText = lane.currentText,
                    trailingColor = if (lane.hasData) tokens.contentPrimary else tokens.contentTertiary,
                    expanded = if (term != null) open else null,
                    onClick = if (term != null) { { openKey = if (open) null else lane.key } } else { { onOpenMetric(lane.metricKey) } },
                    belowContent = {
                        GooseProportionTrack(
                            band = UsualBand,
                            marker = lane.normalizedPosition.takeIf { lane.hasData },
                            markerColor = if (lane.isOutsideBand) tokens.signalWarning else tokens.signalRecoveryHigh,
                        )
                    },
                )
                if (term != null && open) {
                    val working = GooseMethodWorking.recoveryDriver(term, temp)
                    Text(working.summary, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    working.rows.forEach { (key, value) -> GooseKeyValueRow(key = key, value = value, showRule = false) }
                    GooseTextDoor("Open ${lane.label} history", onClick = { onOpenMetric(lane.metricKey) })
                }
                GooseHairlineDivider()
            }
            if (model.trajectory7d.size >= 2) {
                GooseRecordRow(
                    title = "Last 7 days", subtitle = model.trajectoryHeadline, subtitleMaxLines = 2, showChevron = false,
                    trailingContent = { GooseSparkline(values = model.trajectory7d.map { it.distance }, accent = statusColor) },
                )
                GooseHairlineDivider()
            }
            if (isToday) {
                GooseSwitchRow(
                    title = "Rest mode", subtitle = null, checked = model.restModeActive,
                    onCheckedChange = { onToggleRestMode() }, enabled = !savingRestMode,
                )
                GooseHairlineDivider()
            }
            GooseSwitchRow(
                title = sickToggleLabel(model.taggedSickToday, isToday), subtitle = null, checked = model.taggedSickToday,
                onCheckedChange = { onToggleSickTag() },
            )
        }
        GooseHairlineDivider()
    }
}

/** "All 4 vitals in your usual range", "2 of 4 vitals outside usual range", or the alert headline when one applies. */
internal fun vitalsRangeSummary(model: GooseDeviationRadarMath.DeviationRadarUiModel): String =
    GooseDeviationRadarMath.formatRangeSummary(
        statusTier = model.statusTier,
        statusHeadline = model.statusHeadline,
        measuredCount = model.measuredCount,
        shiftedCount = model.shiftedCount,
    )
