package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.pk.DoseNight
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkSimilarDayMatch
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseOdometer
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.field.AdjustedInterferometerEffect
import com.noop.ui.designsystem.field.CausalInterferometer
import com.noop.ui.designsystem.field.EffectSignalTone
import com.noop.ui.designsystem.field.INTERFEROMETER_MIN_NIGHTS
import com.noop.ui.designsystem.field.InterferometerTabSeries
import com.noop.ui.designsystem.field.MetricPolarity
import com.noop.ui.designsystem.field.WelchEffectSummary
import com.noop.ui.designsystem.field.computeAdjustedInterferometerEffects
import com.noop.ui.designsystem.field.computeWelchEffect
import com.noop.ui.designsystem.field.resolveEffectToneColor
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.GooseLogic
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.formatDayLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class PkSevenDayUsualBaseline(
    val deepMinutes: Double? = null,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val recoveryPct: Double? = null,
) {
    val hasAny: Boolean
        get() = deepMinutes != null || restingHrBpm != null || hrvMs != null || recoveryPct != null
}

internal fun partitionSimilarDaysCleanFirst(matches: List<PkSimilarDayMatch>): Pair<List<PkSimilarDayMatch>, List<PkSimilarDayMatch>> =
    matches.partition { it.outcome.confounders.isEmpty() }

internal fun computeBaselineDotPosition(value: Double?, baseline: Double?, halfSpan: Double): Float? {
    if (value == null || baseline == null || !value.isFinite() || !baseline.isFinite() || halfSpan <= 0.0) return null
    return (0.5 + (value - baseline) / (2.0 * halfSpan)).toFloat().coerceIn(0.08f, 0.92f)
}

private fun formatSevenDayUsualSegments(baseline: PkSevenDayUsualBaseline): List<String> = buildList {
    baseline.deepMinutes?.let { add("Deep sleep ${it.roundToInt()}m") }
    baseline.restingHrBpm?.let { add("Resting HR ${it.roundToInt()}") }
    baseline.hrvMs?.let { add("HRV ${it.roundToInt()} ms") }
    baseline.recoveryPct?.let { add("${GooseGlossary.RECOVERY} ${it.roundToInt()}%") }
}

internal fun formatSevenDayUsualLine(baseline: PkSevenDayUsualBaseline): String? {
    val parts = formatSevenDayUsualSegments(baseline)
    return if (parts.isEmpty()) null else "Usual: ${parts.joinToString(" · ")}"
}

/** Pairs 7-day usual metrics across clean multi-line strings with zero trailing middots at 1.3x. */
internal fun formatSevenDayUsualLines(baseline: PkSevenDayUsualBaseline): List<String> =
    formatSevenDayUsualSegments(baseline).chunked(2).map { it.joinToString(" · ") }

internal fun isDoseNightPending(night: PkDoseNightContext): Boolean =
    night.sleepPerfPct == null && night.asleepMinutes == null && night.deepMinutes == null &&
        night.remMinutes == null && night.restingHrBpm == null && night.hrvMs == null && night.recoveryPct == null

internal fun formatNightEndingLabel(wakeDate: LocalDate): String =
    "Night ending ${formatDayLabel(wakeDate, today = wakeDate)}"

internal fun formatDoseWhen(takenAtEpochSec: Long, zone: ZoneId): String {
    val date = Instant.ofEpochSecond(takenAtEpochSec).atZone(zone).toLocalDate()
    val hm = formatEpochHm(takenAtEpochSec, zone)
    return "${formatDayLabel(date, today = date)} · $hm"
}

internal fun doseNightWakeDate(snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId): LocalDate =
    snapshot.thatNight.wakeDate ?: DoseNight.wakeDate(snapshot.dose.takenAtEpochSec, zone)

internal fun DoseEvent.recordedQuantity(): String? = journalQuantity?.toString()
    ?: if (doseUnknown) null else DoseQuantity(doseAmount, doseUnit).formatCompact()

internal fun DoseEvent.recordedUnit(): String = journalQuantity?.unit ?: doseUnit.symbol
internal fun DoseEvent.recordedAmount(): String? = recordedQuantity()?.substringBefore(' ')

internal fun formatOnsetRowKey(night: PkDoseNightContext): String = when (night.onsetSource) {
    DoseNightOnsetSource.MEASURED -> "At sleep onset"
    DoseNightOnsetSource.LOGGED_BEDTIME -> "At bedtime"
    DoseNightOnsetSource.PLANNED, null -> "Planned bedtime"
}

/** A dose's active window: clock times within a day, start plus length once it runs a day or more (never "8:00 AM–8:00 AM"). */
internal fun formatDoseWindow(startSec: Long, endSec: Long, time: (Long) -> String): String {
    val hours = (endSec - startSec) / 3_600L
    return when {
        hours < 24 -> "${time(startSec)}–${time(endSec)}"
        hours % 24 == 0L -> "${time(startSec)} · ${hours / 24} ${if (hours == 24L) "day" else "days"}"
        else -> "${time(startSec)} · $hours h"
    }
}

internal fun formatSleepOnsetParts(snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId): Pair<String, String?>? {
    val n = snapshot.thatNight
    val lo = n.estimatedAtSleepOnsetLow ?: return null
    val nom = n.estimatedAtSleepOnsetNominal ?: return null
    val hi = n.estimatedAtSleepOnsetHigh ?: return null
    return when (val curve = snapshot.curve) {
        is PkCurveResult.EthanolBacCurve -> {
            val cleared = n.ethanolClearedSlowEpochSec?.let { formatEpochHm(it, zone) }
            if (hi >= 0.005) formatBacRange2Dec(lo, nom, hi) to cleared?.let { "clears ~$it" }
            else (cleared?.let { "Cleared ~$it" } ?: "Below 0.01 g/dL") to null
        }
        is PkCurveResult.SystemicMassCurve -> {
            val f = curve.displayUnit.toCanonicalFactor
            pkBedtimeFigure(lo * f, nom * f, hi * f, curve.displayUnit, curve.isRibbonCollapsed).let { it.nominal to it.range?.let { r -> "range $r" } }
        }
        is PkCurveResult.PhaseEnvelopeCurve -> {
            val loP = (lo * 100.0).roundToInt().coerceIn(0, 100)
            val hiP = (hi * 100.0).roundToInt().coerceIn(0, 100)
            (if (loP == hiP) "$hiP% phase" else "$loP–$hiP% phase") to null
        }
        else -> null
    }
}

internal fun formatPkWorkoutBorgStrain(storedEffort: Double?): String =
    storedEffort?.takeIf { it.isFinite() }?.let { "STR ${GooseLogic.formatStrainFromEffort(it)}/21" } ?: "Session"

internal fun buildWeekSeries(
    snapshot: PkDoseActivityDetailSnapshot,
    zone: ZoneId,
    locale: Locale = ModelClock.formats.locale,
): GooseChartSeries? {
    if (!snapshot.isLongActingWeekly) return null
    val curve = snapshot.curve as? PkCurveResult.SystemicMassCurve ?: return null
    val start = snapshot.windowStartEpochSec
    val span = (snapshot.windowEndEpochSec - start).toDouble().takeIf { it > 0.0 } ?: return null
    val inWindow = curve.points.filter { it.epochSec in start..snapshot.windowEndEpochSec }.ifEmpty { return null }
    val factor = curve.displayUnit.toCanonicalFactor
    val stride = (inWindow.size / 28).coerceAtLeast(1)
    val points = inWindow.filterIndexed { i, _ -> i % stride == 0 || i == inWindow.lastIndex }.map {
        ChartPoint(xKey = formatEpochHm(it.epochSec, zone), xFraction = (it.epochSec - start) / span, epochS = it.epochSec, value = it.centralCanonical / factor)
    }
    val firstDay = Instant.ofEpochSecond(start).atZone(zone).toLocalDate()
    val lastDay = Instant.ofEpochSecond(snapshot.windowEndEpochSec).atZone(zone).toLocalDate()
    val ticks = generateSequence(firstDay.plusDays(1)) { it.plusDays(1) }.takeWhile { !it.isAfter(lastDay) }.map { day ->
        val epoch = day.atStartOfDay(zone).toEpochSecond()
        PositionedXTick((epoch - start) / span, day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale), epoch)
    }.toList()
    fun level(epoch: Long) = points.minByOrNull { abs((it.epochS ?: 0L) - epoch) }?.value
    val unit = curve.displayUnit.symbol
    val markers = listOfNotNull(
        snapshot.dose.takenAtEpochSec.takeIf { it in start..snapshot.windowEndEpochSec }?.let { ChartMarker((it - start) / span, it, "Dose", level(it)) },
        snapshot.thatNight.sleepStartEpochSec?.takeIf { it in start..snapshot.windowEndEpochSec }?.let {
            ChartMarker((it - start) / span, it, "Sleep ${level(it)?.let { v -> String.format(Locale.US, "%.1f", v) } ?: ""}".trim(), level(it))
        },
    )
    val end = snapshot.windowEndEpochSec
    return GooseChartSeries(
        datasetKey = DatasetKey("dose-week", snapshot.compound.id, "$start-$end", zone.id, 0L),
        kicker = "ESTIMATED LEVEL", title = formatConsumerCompoundName(snapshot.compound.id, snapshot.compound.name), unit = unit,
        markStyle = ChartMarkStyle.LINE, colorRole = GooseChartColorRole.LAB, points = points, xTicks = ticks, markers = markers,
        explicitYDomain = points.maxOf { it.value ?: 0.0 }.takeIf { it > 0.0 }?.let { YAxisDomain(0.0, it * 1.12) },
        yFormatter = { String.format(Locale.US, "%.1f $unit", it) }, valueFormatter = { String.format(Locale.US, "%.2f", it) },
    )
}

internal enum class DoseImpactMetric(
    val tabLabel: String,
    val metricLabel: String,
    val unit: String,
    val polarity: MetricPolarity,
) {
    HRV(
        tabLabel = "HRV",
        metricLabel = GooseGlossary.HRV,
        unit = "ms",
        polarity = MetricPolarity.HIGHER_IS_FAVORABLE,
    ),
    RHR(
        tabLabel = "RHR",
        metricLabel = GooseGlossary.RESTING_HR,
        unit = "bpm",
        polarity = MetricPolarity.LOWER_IS_FAVORABLE,
    ),
    DEEP_SLEEP(
        tabLabel = "Deep sleep",
        metricLabel = "Deep sleep",
        unit = "m",
        polarity = MetricPolarity.HIGHER_IS_FAVORABLE,
    ),
}

/** Extracts `with` vs `without` sample arrays and Welch `95% CI` statistics for [metric]. */
internal fun extractDoseImpactSamples(
    metric: DoseImpactMetric,
    withOutcomes: List<PkDayBodyOutcome>,
    withoutOutcomes: List<PkDayBodyOutcome>,
): Triple<FloatArray, FloatArray, WelchEffectSummary> {
    fun pick(o: PkDayBodyOutcome): Float? = when (metric) {
        DoseImpactMetric.HRV -> o.hrvMs?.takeIf { it.isFinite() && it > 0.0 }?.toFloat()
        DoseImpactMetric.RHR -> o.restingHrBpm?.takeIf { it.isFinite() && it > 0.0 }?.toFloat()
        DoseImpactMetric.DEEP_SLEEP -> o.deepMinutes?.takeIf { it.isFinite() && it >= 0.0 }?.toFloat()
    }
    val withArr = withOutcomes.mapNotNull(::pick).toFloatArray()
    val withoutArr = withoutOutcomes.mapNotNull(::pick).toFloatArray()
    val effect = computeWelchEffect(withDose = withArr, withoutDose = withoutArr, polarity = metric.polarity)
    return Triple(withArr, withoutArr, effect)
}

/** Extracts chronological `(epochDay, value)` pairs for lag-1 AR(1) autocorrelation inflation. */
internal fun extractDoseImpactChronologicalSeries(
    metric: DoseImpactMetric,
    outcomes: List<PkDayBodyOutcome>,
): List<Pair<Long, Float>> {
    fun pick(o: PkDayBodyOutcome): Float? = when (metric) {
        DoseImpactMetric.HRV -> o.hrvMs?.takeIf { it.isFinite() && it > 0.0 }?.toFloat()
        DoseImpactMetric.RHR -> o.restingHrBpm?.takeIf { it.isFinite() && it > 0.0 }?.toFloat()
        DoseImpactMetric.DEEP_SLEEP -> o.deepMinutes?.takeIf { it.isFinite() && it >= 0.0 }?.toFloat()
    }
    return outcomes.mapNotNull { outcome ->
        val value = pick(outcome) ?: return@mapNotNull null
        val epochDay = runCatching { LocalDate.parse(outcome.dayIso).toEpochDay() }.getOrNull()
            ?: return@mapNotNull null
        epochDay to value
    }.sortedBy { it.first }
        .distinctBy { it.first }
}

/** Computes AR(1)/HAC + Holm-Bonferroni adjusted effects across all 3 [DoseImpactMetric] tabs together. */
internal fun computeDoseAdjustedEffects(
    withOutcomes: List<PkDayBodyOutcome>,
    withoutOutcomes: List<PkDayBodyOutcome>,
): Map<DoseImpactMetric, AdjustedInterferometerEffect> {
    val allChronological = withoutOutcomes + withOutcomes
    val tabs = DoseImpactMetric.entries.map { metric ->
        val (withArr, withoutArr, _) = extractDoseImpactSamples(metric, withOutcomes, withoutOutcomes)
        InterferometerTabSeries(
            metricKey = metric.name,
            withSamples = withArr,
            withoutSamples = withoutArr,
            polarity = metric.polarity,
            chronologicalSeries = extractDoseImpactChronologicalSeries(metric, allChronological),
        )
    }
    val byKey = computeAdjustedInterferometerEffects(
        tabs = tabs,
        minWithNights = INTERFEROMETER_MIN_NIGHTS,
    )
    return DoseImpactMetric.entries.associateWith { metric ->
        byKey.getValue(metric.name)
    }
}

/** Formats signed mean effect (`"+4"`, `"−2.5"`, `"0"`) for Monument [GooseOdometer]. */
internal fun formatSignedImpactDelta(diff: Float): String {
    if (!diff.isFinite()) return "0"
    val tenths = (diff * 10.0).roundToInt()
    if (tenths == 0) return "0"
    val mag = abs(tenths)
    val digits = if (mag % 10 == 0) "${mag / 10}" else "${mag / 10}.${mag % 10}"
    return (if (tenths > 0) "+" else "\u2212") + digits
}

@Composable
internal fun DoseOvernightImpactBlock(
    snapshot: PkDoseActivityDetailSnapshot,
    usual: PkSevenDayUsualBaseline,
    withoutOutcomes: List<PkDayBodyOutcome> = emptyList(),
) {
    val tokens = GooseTheme.tokens
    val withOutcomes = remember(snapshot.impactWithOutcomes) {
        snapshot.impactWithOutcomes
    }
    val seriesByMetric = remember(withOutcomes, withoutOutcomes) {
        DoseImpactMetric.entries.associateWith { metric ->
            extractDoseImpactSamples(metric, withOutcomes, withoutOutcomes)
        }
    }
    val adjustedByMetric = remember(withOutcomes, withoutOutcomes) {
        computeDoseAdjustedEffects(withOutcomes, withoutOutcomes)
    }
    val readyMetrics = remember(seriesByMetric) {
        DoseImpactMetric.entries.filter { m ->
            val triple = seriesByMetric[m]
            triple != null && triple.first.size >= 2 && triple.second.size >= 2
        }
    }
    if (readyMetrics.isEmpty()) return

    var selectedMetric by rememberSaveable(snapshot.dose.id) { mutableStateOf(readyMetrics.first()) }
    if (selectedMetric !in readyMetrics) selectedMetric = readyMetrics.first()
    var workingOpen by rememberSaveable(snapshot.dose.id) { mutableStateOf(false) }

    val (withSamples, withoutSamples, _) = seriesByMetric.getValue(selectedMetric)
    val activeAdjusted = adjustedByMetric.getValue(selectedMetric)
    val isUncertainOrUnderpowered = !activeAdjusted.isPowered || activeAdjusted.tone == EffectSignalTone.NEUTRAL_SILVER
    val toneColor = if (isUncertainOrUnderpowered) {
        resolveEffectToneColor(EffectSignalTone.NEUTRAL_SILVER, tokens)
    } else {
        resolveEffectToneColor(activeAdjusted.tone, tokens)
    }
    val compoundColor = GooseCompoundColors.forCompound(snapshot.compound.id, tokens)
    val deltaText = remember(activeAdjusted.welch.meanDiff) { formatSignedImpactDelta(activeAdjusted.welch.meanDiff) }
    val caveatText = when {
        !activeAdjusted.isPowered -> "Too few nights (${activeAdjusted.welch.nWith} of $INTERFEROMETER_MIN_NIGHTS needed)"
        activeAdjusted.tone == EffectSignalTone.NEUTRAL_SILVER -> "Not enough evidence"
        else -> null
    }
    val working = remember(activeAdjusted, selectedMetric) {
        GooseMethodWorking.journalImpact(
            effect = activeAdjusted.welch.meanDiff.toDouble(),
            ciLow = activeAdjusted.adjustedCiLow.toDouble(),
            ciHigh = activeAdjusted.adjustedCiHigh.toDouble(),
            nWith = activeAdjusted.welch.nWith,
            nWithout = activeAdjusted.welch.nWithout,
            fdrP = activeAdjusted.holmAdjustedP,
            lagDays = 1,
            unit = selectedMetric.unit,
            isAutocorrelationAdjusted = true,
            holmMetricCount = DoseImpactMetric.entries.size,
            minPoweredNights = INTERFEROMETER_MIN_NIGHTS,
        )
    }

    GooseSection(title = GooseGlossary.OVERNIGHT_IMPACT) {
        Text(
            text = "Mornings after vs nights without",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseUnderlineTabs(
            items = DoseImpactMetric.entries.map { it to it.tabLabel },
            selected = selectedMetric,
            onSelect = { selectedMetric = it },
        )
        Spacer(Modifier.height(GooseSpacing.S12))
        if (isUncertainOrUnderpowered) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Text(
                    text = "$deltaText ${selectedMetric.unit}",
                    style = GooseType.Headline.copy(color = toneColor),
                    maxLines = 1,
                )
                if (caveatText != null) {
                    Text(
                        text = caveatText,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        maxLines = 2,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                GooseOdometer(
                    text = deltaText,
                    style = GooseType.Monument,
                    color = toneColor,
                )
                Text(
                    text = selectedMetric.unit,
                    style = GooseType.MonumentUnit.copy(color = tokens.contentSecondary),
                    modifier = Modifier.padding(bottom = GooseSpacing.S8),
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(GooseSpacing.S12))
        CausalInterferometer(
            metricLabel = selectedMetric.metricLabel,
            unit = selectedMetric.unit,
            withSamples = withSamples,
            withoutSamples = withoutSamples,
            compoundColor = compoundColor,
            polarity = selectedMetric.polarity,
            modifier = Modifier.fillMaxWidth(),
            adjustedEffect = activeAdjusted,
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseRecordRow(
            title = working.title,
            showChevron = false,
            expanded = workingOpen,
            onClick = { workingOpen = !workingOpen },
        )
        if (workingOpen) {
            Text(
                text = working.summary,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                modifier = Modifier.padding(vertical = GooseSpacing.S4),
            )
            working.rows.forEachIndexed { idx, (k, v) ->
                GooseKeyValueRow(key = k, value = v, showRule = idx < working.rows.lastIndex)
            }
        }
    }
}

@Composable
internal fun DoseTakenBlock(snapshot: PkDoseActivityDetailSnapshot) {
    val dose = snapshot.dose
    var open by rememberSaveable(dose.id) { mutableStateOf(false) }
    val source = formatDoseSourceBadge(dose.sourceKind, dose.userModified)
    val summary = if (dose.journalQuantity == null) "${dose.route.label} · ${dose.formulation.label}" else source
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        GooseKeyValueRow(key = "Details", value = summary, expanded = open, showRule = open, onClick = { open = !open })
        if (open) {
            if (dose.journalQuantity == null) {
                GooseKeyValueRow(key = "ROUTE", value = dose.route.label)
                GooseKeyValueRow(key = "FORM", value = dose.formulation.label)
            }
            GooseKeyValueRow(key = "SOURCE", value = source, showRule = false)
        }
        if (dose.note.isNotBlank()) {
            Text(dose.note, style = GooseType.Body.copy(color = GooseTheme.tokens.contentPrimary), modifier = Modifier.padding(vertical = GooseSpacing.S8))
        }
    }
}

@Composable
internal fun DoseAboutCompoundBlock(snapshot: PkDoseActivityDetailSnapshot, waterfall: PkVerticalWaterfallModel) {
    val spec = snapshot.compound
    val tokens = GooseTheme.tokens
    GooseSection(title = "Reference", trailingDoor = GooseSourceLabel.pkFooterLabel(spec.provenance.sourceTier.name)) {
        if (snapshot.dose.doseUnknown) Text("The amount was unrecorded and is excluded from estimated levels.", style = GooseType.Caption)
        val reason = when (val curve = snapshot.curve) {
            is PkCurveResult.NonKinetic -> curve.reason
            is PkCurveResult.SaturationTimeline -> "Estimated muscle saturation over multiple weeks."
            else -> null
        }
        listOfNotNull(reason, waterfall.rangeLegend, waterfall.provenanceSummary, waterfall.disclaimer)
            .filter(String::isNotBlank).distinct().forEach { Text(it, style = GooseType.Caption) }
        GooseKeyValueRow(key = "USUAL ROUTE", value = spec.defaultRoute.label)
        GooseKeyValueRow(key = "REFERENCE AMOUNT", value = spec.defaultDose.formatCompact())
        val bio = when (val m = spec.model) {
            is KineticModel.Bateman1Comp -> "${(m.bioavailability * 100.0).roundToInt()}%"
            is KineticModel.BimodalRelease -> "${(m.bioavailability * 100.0).roundToInt()}%"
            else -> null
        }
        if (bio != null) GooseKeyValueRow(key = "BIOAVAILABILITY", value = bio)
        GooseKeyValueRow(key = "HALF-LIFE", value = formatHalfLifeSummary(spec))
        GooseKeyValueRow(key = "PEAK TIMING", value = formatPeakTimingSummary(spec))
        val personal = snapshot.dose.overrideHalfLifeHours ?: spec.halfLifeHours?.takeIf { spec.isUserOverride }
        if (personal != null) {
            GooseKeyValueRow(key = "YOUR HALF-LIFE", value = "${String.format(Locale.US, "%.1f", personal)} h", valueColor = tokens.signalWarning)
        }
        GooseKeyValueRow(key = "MODEL", value = formatKineticModelName(spec.model), showRule = false)
        if (spec.qualitativeNotes.isNotBlank()) {
            Spacer(Modifier.height(GooseSpacing.S8))
            Text(spec.qualitativeNotes, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        Spacer(Modifier.height(GooseSpacing.S8))
        Text(spec.provenance.citation, style = GooseType.Caption.copy(color = tokens.contentTertiary))
    }
}

private fun formatKineticModelName(model: KineticModel): String = when (model) {
    is KineticModel.Bateman1Comp -> "One-compartment oral"
    is KineticModel.BimodalRelease -> "Two-phase release"
    is KineticModel.SaturableEthanol -> "Saturable (alcohol)"
    is KineticModel.PhaseEnvelope -> "Effect phases"
    is KineticModel.TissueSaturation -> "Tissue saturation"
    is KineticModel.TissueStore -> "Tissue store"
    is KineticModel.HomeostaticIntake -> "Not modelled (regulated intake)"
}
