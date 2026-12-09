package com.noop.ui.recovery

import androidx.compose.ui.graphics.Color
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.analytics.ChargeProvenance
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreChargeRange
import com.noop.core.CoreRead
import com.noop.prefs.UnitPrefs
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.RecoveryUiState

/** A usual range as a track: the band and where today sits, both as fractions of the track. */
@Composable
private fun UsualRange(range: CoreChargeRange.Range, color: androidx.compose.ui.graphics.Color) {
    val low = (range.bandLow / 100.0).coerceIn(0.0, 1.0).toFloat()
    val high = (range.bandHigh / 100.0).coerceIn(0.0, 1.0).toFloat()
    GooseProportionTrack(
        band = (low..high).takeIf { high > low },
        marker = (range.position / 100.0).coerceIn(0.0, 1.0).toFloat(),
        markerColor = color,
    )
}

/**
 * What moved today's Recovery: each driver with its value, its points and its usual range. A driver with scoring
 * working expands in place (the working, then a door to its page); one without opens its page.
 */
@Composable
internal fun RecoveryContributors(
    recoveryState: RecoveryUiState,
    day: CoreRead.Day?,
    drivers: CoreChargeDrivers.Output?,
    usualRanges: Map<String, CoreChargeRange.Range>,
    baselines: Map<CoreRead.Metric, Double>,
    provenance: ChargeProvenance?,
    onOpenMetric: (GooseMetricKey) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val temp = UnitPrefs.temperature(LocalContext.current)
    var expandedTermId by rememberSaveable(day?.day) { mutableStateOf<String?>(null) }
    val termsById = remember(provenance) { provenance?.terms?.associateBy { it.id }.orEmpty() }
    val lowCauseLines = remember(provenance) { provenance?.let { GooseChargeProvenanceText.lowConfidenceCauseLines(it) }.orEmpty() }
    val missing = remember(provenance, recoveryState) {
        if (recoveryState is RecoveryUiState.Scored) null else provenance?.let { GooseChargeProvenanceText.missingChargeRow(it) }
    }
    val driverList = drivers?.drivers.orEmpty()
    val omitted = remember(provenance) { provenance?.terms?.filter { it.effectiveWeight == null && it.quality != "absent" }.orEmpty() }
    val unscored = remember(provenance) { provenance?.let { GooseChargeProvenanceText.shadowStripRows(it) }.orEmpty() }

    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        if (lowCauseLines.isNotEmpty()) {
            GooseStatusStrip(
                title = "Low confidence", detail = lowCauseLines.joinToString("\n"),
                detailMaxLines = lowCauseLines.size + 1, dotColor = tokens.signalWarning,
            )
            GooseHairlineDivider()
        }
        if (missing != null) GooseKeyValueRow(key = missing.first, value = missing.second)

        if (driverList.isNotEmpty()) {
            driverList.forEach { d ->
                val termId = GooseChargeProvenanceText.termIdForDriverLabel(d.label)
                val rangeKey = GooseChargeProvenanceText.usualRangeKeyForTermId(termId)
                val term = termsById[termId]
                val open = term != null && expandedTermId == termId
                val metric = metricKeyForContributorTerm(termId)
                val color = when {
                    d.deltaPoints > 0 -> tokens.signalRecoveryHigh
                    d.deltaPoints < 0 -> tokens.signalRecoveryLow
                    else -> tokens.contentSecondary
                }
                val value = d.valueText.replace("-0.0 ", "0.0 ")
                val baseline = d.baselineText.trim()
                GooseRecordRow(
                    title = d.label,
                    subtitle = when {
                        baseline.isEmpty() -> value
                        baseline.contains("base", ignoreCase = true) -> "$value · $baseline"
                        else -> "$value · base $baseline"
                    },
                    subtitleMaxLines = 2,
                    trailingText = formatDriverPoints(d.deltaPoints), trailingColor = color,
                    expanded = if (term != null) open else null,
                    onClick = if (term != null) { { expandedTermId = if (open) null else termId } } else { { onOpenMetric(metric) } },
                    belowContent = usualRanges[rangeKey]?.let { range -> { UsualRange(range, color) } },
                )
                if (term != null && open) {
                    val working = GooseMethodWorking.recoveryDriver(term, temp)
                    Text(working.summary, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    working.rows.forEach { (key, text) -> GooseKeyValueRow(key = key, value = text, showRule = false) }
                    GooseTextDoor("Open ${d.label} history", onClick = { onOpenMetric(metric) })
                }
                GooseHairlineDivider()
            }
        } else {
            // No scored drivers: the four inputs against their 7-day means, each a door to its page.
            listOf(
                Fallback(GooseGlossary.HRV, GooseLogic.formatHrvMs(day?.hrv), GooseLogic.formatSignedDelta(day?.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms"), "hrv", GooseMetricKey.Hrv),
                Fallback(GooseGlossary.RESTING_HR, GooseLogic.formatBpm(day?.restingHr), GooseLogic.formatSignedDelta(day?.restingHr?.toDouble(), baselines[CoreRead.Metric.RestingHr], 0, "bpm"), "rhr", GooseMetricKey.RestingHr),
                Fallback(GooseGlossary.RESPIRATORY_RATE, GooseLogic.formatRespRate(day?.respRate), GooseLogic.formatSignedDelta(day?.respRate, baselines[CoreRead.Metric.RespRate], 1, GooseGlossary.BREATHS_PER_MIN_UNIT), "resp", GooseMetricKey.RespRate),
                Fallback(GooseGlossary.SLEEP, GooseLogic.formatPercent(day?.rest), day?.sleepMinutes?.let { GooseLogic.formatDurationMinutes(it) }, "sleep", GooseMetricKey.SleepMinutes),
            ).forEach { row ->
                GooseRecordRow(
                    title = row.label, subtitle = row.delta, trailingText = row.value, onClick = { onOpenMetric(row.metric) },
                    belowContent = usualRanges[row.rangeKey]?.let { range -> { UsualRange(range, tokens.contentSecondary) } },
                )
                GooseHairlineDivider()
            }
        }

        if (driverList.isNotEmpty()) omitted.forEach { term ->
            val (label, status) = GooseChargeProvenanceText.omittedTermRow(term)
            GooseKeyValueRow(key = label, value = status, valueColor = tokens.contentTertiary, showRule = false)
        }
        if (unscored.isNotEmpty()) {
            Text("Not in your score", Modifier.padding(top = GooseSpacing.S12), style = GooseType.Overline)
            unscored.forEachIndexed { i, row ->
                GooseKeyValueRow(key = row.label, value = row.status, delta = row.sigmaText, showRule = i < unscored.lastIndex)
            }
        }
    }
    GooseHairlineDivider()
}

private class Fallback(val label: String, val value: String, val delta: String?, val rangeKey: String, val metric: GooseMetricKey)
