package com.noop.ui.recovery

import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.analytics.ChargeProvenance
import com.noop.prefs.UnitPrefs
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSparkline
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.trendsFigureCells
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

private fun ms(value: Double) = "${value.roundToInt()} ms"
private fun bpm(value: Double) = "${value.roundToInt()} bpm"
private fun pct(value: Double) = "${value.roundToInt()}%"

/** The window's Lowest / Highest / Usual, worded as on Trends, then the selected day's three driver vitals. */
@Composable
internal fun RecoveryFigures(
    state: RecoveryHistoryState,
    selectedDate: LocalDate,
    onOpenMetric: (GooseMetricKey, GooseChartRange, LocalDate) -> Unit,
) {
    val context = LocalContext.current
    val loaded = state.payload
    val range = state.range
    val window = remember(loaded) {
        loaded?.series?.let { trendsFigureCells(GooseMetricKey.Charge, it, UnitPrefs.system(context), UnitPrefs.temperature(context)) }.orEmpty()
    }
    if (window.size >= 2) GooseStatStrip(window, showTopRule = false)
    val index = loaded?.days?.indexOf(selectedDate)?.takeIf { it >= 0 } ?: loaded?.days?.lastIndex
    fun day(values: List<Double?>?, format: (Double) -> String) = index?.let { values?.getOrNull(it) }?.let(format) ?: "—"
    GooseStatStrip(
        listOf(
            GooseStatCell(GooseGlossary.HRV, day(loaded?.hrvValues, ::ms), onClick = { onOpenMetric(GooseMetricKey.Hrv, range, selectedDate) }),
            GooseStatCell(GooseGlossary.RESTING_HR, day(loaded?.rhrValues, ::bpm), onClick = { onOpenMetric(GooseMetricKey.RestingHr, range, selectedDate) }),
            GooseStatCell(GooseGlossary.SLEEP, day(loaded?.sleepValues, ::pct), onClick = { onOpenMetric(GooseMetricKey.SleepMinutes, range, selectedDate) }),
        ),
        showTopRule = false,
    )
}

/** "62–78 ms": a driver's usual range that night (its baseline ± one spread), or null without a baseline. */
private fun usualRange(provenance: ChargeProvenance?, termId: String, format: (Double) -> String): String? {
    val b = provenance?.terms?.firstOrNull { it.id == termId }?.baseline ?: return null
    if (!b.meanDisplay.isFinite() || !b.sigmaDisplayPlus.isFinite() || b.nightsUsed <= 0) return null
    return "Usual ${format(b.meanDisplay - b.sigmaDisplayPlus)}–${format(b.meanDisplay + b.sigmaDisplayPlus)}"
}

/** The value a driver row shows: the scrubbed day's while scrubbing ("—" when that day has none), else the latest. */
internal fun driverTrendValue(values: List<Double?>, activeIndex: Int?, format: (Double) -> String): String {
    if (activeIndex != null && activeIndex in values.indices) return values[activeIndex]?.takeIf { it.isFinite() }?.let(format) ?: "—"
    return values.lastOrNull { it != null }?.let(format) ?: "—"
}

/**
 * Each driver over the window as one row: its trend, the value on the day the Recovery chart is scrubbed to (the
 * latest otherwise) and that night's usual range. A row opens the driver's own page.
 */
@Composable
internal fun RecoveryDriverTrends(
    payload: RecoveryTrendsPayload,
    scrubbedDay: LocalDate?,
    onOpenMetric: (GooseMetricKey) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val temp = remember(context) { UnitPrefs.temperature(context) }
    val system = remember(context) { UnitPrefs.system(context) }
    val dates = rememberGooseDateFormats()
    val index = scrubbedDay?.let(payload.days::indexOf)?.takeIf { it >= 0 }
    val provenance = payload.provByDay[scrubbedDay ?: payload.days.lastOrNull()]
    val skin = { v: Double -> GooseMetricKey.SkinTemp.formatValue(v, system = system, temp = temp) }
    GooseSection(title = "Driver trends", trailingDoor = scrubbedDay?.let(dates::weekdayDayMonth) ?: payload.range.label) {
        listOf(
            DriverTrend(GooseGlossary.HRV, "hrv", GooseMetricKey.Hrv, payload.hrvValues, tokens.contentPrimary, ::ms),
            DriverTrend(GooseGlossary.RESTING_HR, "rhr", GooseMetricKey.RestingHr, payload.rhrValues, tokens.signalStrain, ::bpm),
            DriverTrend(GooseGlossary.SLEEP, "rest", GooseMetricKey.SleepMinutes, payload.sleepValues, tokens.signalSleep, ::pct),
            DriverTrend(GooseGlossary.SKIN_TEMP, "skin", GooseMetricKey.SkinTemp, payload.tempValues, tokens.trackTrace, skin),
        ).forEachIndexed { i, driver ->
            GooseRecordRow(
                title = driver.title,
                subtitle = usualRange(provenance, driver.termId, driver.format),
                trailingText = driverTrendValue(driver.values, index, driver.format),
                trailingContent = { GooseSparkline(values = driver.values, accent = driver.color) },
                onClick = { onOpenMetric(driver.metric) },
            )
            if (i < 3) GooseHairlineDivider()
        }
    }
}

private class DriverTrend(
    val title: String,
    val termId: String,
    val metric: GooseMetricKey,
    val values: List<Double?>,
    val color: androidx.compose.ui.graphics.Color,
    val format: (Double) -> String,
)

/** How [day] was scored, one tap down: confidence, anything that lowered it, then each driver's working. */
@Composable
internal fun RecoveryDayScoring(day: LocalDate, selectedDate: LocalDate, provenance: ChargeProvenance) {
    val tokens = GooseTheme.tokens
    val temp = UnitPrefs.temperature(LocalContext.current)
    val lowCauses = remember(provenance) { GooseChargeProvenanceText.lowConfidenceCauseLines(provenance) }
    val unscored = remember(provenance) { GooseChargeProvenanceText.shadowStripRows(provenance) }
    val scored = remember(provenance) { provenance.terms.filter { it.effectiveWeight != null } }
    RecoveryExpandable("How this day was scored", dayScoringSummary(day, selectedDate, provenance)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseKeyValueRow(key = "Confidence", value = provenance.confidence.replaceFirstChar { it.titlecase(Locale.US) })
            if (lowCauses.isNotEmpty()) {
                GooseKeyValueRow(key = "Lowered by", value = lowCauses.joinToString(" · "), valueColor = tokens.signalWarning)
            }
            scored.forEach { term ->
                val working = GooseMethodWorking.recoveryDriver(term, temp)
                Text(GooseChargeProvenanceText.termLabel(term.id), Modifier.padding(top = GooseSpacing.S12), style = GooseType.Overline)
                working.rows.forEach { (key, value) -> GooseKeyValueRow(key = key, value = value, showRule = false) }
            }
            unscored.forEach { row ->
                GooseKeyValueRow(key = "${row.label} (not scored)", value = row.status, delta = row.sigmaText, showRule = false)
            }
        }
        GooseHairlineDivider()
    }
}

/** The closed "how this day was scored" row's value: the day when it is not the page's day, then confidence and version. */
internal fun dayScoringSummary(inspectedDay: LocalDate, selectedDate: LocalDate, provenance: ChargeProvenance): String =
    listOfNotNull(
        formatGrammarDay(inspectedDay).takeIf { inspectedDay != selectedDate },
        provenance.confidence.takeIf { it.isNotBlank() }?.let { "${it.lowercase(Locale.US)} confidence" },
        GooseChargeProvenanceText.versionTag(provenance),
    ).joinToString(" · ").ifBlank { "Inputs and weights" }
