package com.noop.ui.biohack

import com.noop.biohack.pk.PkSteadyStateView
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkForecast
import com.noop.ui.biohack.*
import java.time.Instant
import java.time.ZoneId
import com.noop.ui.journal.JournalFormat
import kotlin.math.abs
import kotlin.math.max

/**
 * Builds the 30d/90d longitudinal accumulation + nocturnal RHR/HRV overlay model from [snapshot].
 * Clearly separates confirmed historical doses (`x <= historyEndXFraction`) from optional
 * 14-day dashed future forecast tail (`"Projected if adherent"`).
 */
internal fun buildPkOverlayChartModel(
    snapshot: PkOverlaySnapshot,
    metric: PkBiometricMetric,
    showForecast: Boolean,
    dayContextTagsByIso: Map<String, Set<String>> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(),
): PkOverlayChartModel {
    val overlayDays = snapshot.overlay.days
    val forecastTail = if (showForecast) snapshot.forecastTail else null
    val hasForecast = forecastTail != null && forecastTail.points.size >= 2
    val forecastDaysCount = if (hasForecast && forecastTail != null) {
        max(1, ((forecastTail.endEpochSec - forecastTail.startEpochSec) / 86_400L).toInt())
    } else {
        0
    }

    val historySpan = max(1, overlayDays.size - 1)
    val totalSpan = (historySpan + forecastDaysCount).coerceAtLeast(1).toFloat()
    val historyEndX = if (hasForecast) (historySpan.toFloat() / totalSpan).coerceIn(0.4f, 0.92f) else 1f

    val ssPeak = (snapshot.compound.model as? KineticModel.Bateman1Comp)?.let { m ->
        val interval = m.typicalIntervalHours ?: return@let null
        val latestDose = snapshot.confirmedDoses
            .filter { !it.doseUnknown && it.doseAmount > 0.0 }
            .maxByOrNull { it.takenAtEpochSec }
            ?: return@let null
        PkSteadyStateView.evaluate(
            doseCanonical = latestDose.toPkDoseInput().quantity.toCanonical(),
            bioavailability = m.bioavailability,
            halfLifeHours = m.halfLifeHours,
            timeToPeakHours = m.timeToPeakHours,
            intervalHours = interval,
        ).steadyStatePeakCanonical
    }

    val daySlots = overlayDays.mapIndexed { idx, pt ->
        val xFrac = if (overlayDays.size <= 1) {
            0f
        } else {
            (idx.toFloat() / (overlayDays.size - 1).toFloat()) * historyEndX
        }
        val bio = when (metric) {
            PkBiometricMetric.RHR -> pt.restingHrBpm
            PkBiometricMetric.HRV -> pt.hrvMs
        }
        val pctSs = if (ssPeak != null && ssPeak > 1e-6) {
            ((pt.pkPeakCanonical / ssPeak) * 100.0).coerceIn(0.0, 150.0)
        } else {
            null
        }
        PkOverlayDaySlot(
            index = idx,
            dayIso = pt.dayIso,
            xFraction = xFrac,
            pkPeakCanonical = pt.pkPeakCanonical,
            pkMeanCanonical = pt.pkMeanCanonical,
            pkTroughCanonical = pt.pkTroughCanonical,
            pkPctOfSteadyState = pctSs,
            biometricValue = bio,
            titrationStepLabel = pt.titrationStepLabel,
            contextTags = dayContextTagsByIso[pt.dayIso].orEmpty(),
        )
    }

    val forecastPlotPoints = if (hasForecast && forecastTail != null) {
        val fSpan = (forecastTail.endEpochSec - forecastTail.startEpochSec).coerceAtLeast(1L).toDouble()
        val plannedSet = forecastTail.plannedDoseEpochsSec.toSet()
        forecastTail.points.map { pt ->
            val rel = ((pt.epochSec - forecastTail.startEpochSec).toDouble() / fSpan).toFloat().coerceIn(0f, 1f)
            val x = historyEndX + rel * (1f - historyEndX)
            val dayIso = Instant.ofEpochSecond(pt.epochSec).atZone(zone).toLocalDate().toString()
            val nearPlanned = plannedSet.any { abs(it - pt.epochSec) <= 3_600L }
            PkForecastPlotPoint(
                epochSec = pt.epochSec,
                dayIso = dayIso,
                xFraction = x,
                centralCanonical = pt.centralCanonical,
                isPlannedDoseEpoch = nearPlanned,
            )
        }
    } else {
        emptyList()
    }

    val preBase = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.preStartBaselineRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.preStartBaselineHrvMs
    }
    val cur14d = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.recent14dMeanRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.recent14dMeanHrvMs
    }
    val delta = when (metric) {
        PkBiometricMetric.RHR -> snapshot.overlay.deltaRhrBpm
        PkBiometricMetric.HRV -> snapshot.overlay.deltaHrvMs
    }

    val measuredBioValues = daySlots.mapNotNull { it.biometricValue?.takeIf { v -> v.isFinite() } }
    val bioDomain = if (measuredBioValues.isNotEmpty()) {
        val minV = measuredBioValues.minOrNull()!!
        val maxV = measuredBioValues.maxOrNull()!!
        val pad = max(if (metric == PkBiometricMetric.RHR) 2.5 else 6.0, (maxV - minV) * 0.18)
        (minV - pad).coerceAtLeast(0.0) to (maxV + pad)
    } else {
        null
    }
    val bioTicks = bioDomain?.let { (lo, hi) ->
        listOf(lo, (lo + hi) * 0.5, hi)
    }.orEmpty()

    val baselineBand = preBase?.let { base ->
        val halfBand = if (metric == PkBiometricMetric.RHR) 1.5 else 5.0
        (base - halfBand).coerceAtLeast(0.0) to (base + halfBand)
    }

    val pkMax = maxOf(
        daySlots.maxOfOrNull { it.pkPeakCanonical } ?: 0.0,
        forecastPlotPoints.maxOfOrNull { it.centralCanonical } ?: 0.0,
        1e-6,
    ) * 1.12

    val markers = daySlots.mapIndexedNotNull { idx, slot ->
        val step = slot.titrationStepLabel ?: return@mapIndexedNotNull null
        val weekNum = (idx / 7) + 1
        val deltaNote = delta?.let { d ->
            " · ${metric.label} ${formatBiometricDelta(d, metric.unit)} vs base"
        }.orEmpty()
        PkTitrationMarker(
            dayIso = slot.dayIso,
            xFraction = slot.xFraction,
            stepLabel = step,
            summary = "W$weekNum · $step$deltaNote",
        )
    }

    val labelRefNote = when (snapshot.compound.category) {
        PkCompoundCategory.GLP1_INCRETIN -> "FDA label trial mean: +1–4 bpm RHR · Reference telemetry only"
        else -> snapshot.compound.qualitativeNotes.takeIf { it.isNotBlank() }?.substringBefore(".")
    }

    val displayUnit = resolvePreferredDisplayUnit(snapshot.compound.defaultDose.unit, pkMax)
    val leftEdgePeak = daySlots.firstOrNull()?.pkPeakCanonical ?: 0.0
    val leftEdgeTrough = daySlots.firstOrNull()?.pkTroughCanonical ?: 0.0

    return PkOverlayChartModel(
        compoundId = snapshot.compound.id,
        compoundName = snapshot.compound.name,
        displayUnit = displayUnit,
        metric = metric,
        windowDays = snapshot.windowDays,
        days = daySlots,
        forecastPoints = forecastPlotPoints,
        historyEndXFraction = historyEndX,
        showForecastTail = hasForecast,
        forecastLabel = forecastTail?.label ?: PkForecast.PROJECTED_ADHERENT_LABEL,
        biometricDomain = bioDomain,
        biometricTicks = bioTicks,
        pkMaxCanonical = pkMax,
        preStartBaselineMean = preBase,
        preStartBaselineBand = baselineBand,
        preStartBaseFormatted = formatBiometricStat(preBase, metric.unit),
        current14dFormatted = formatBiometricStat(cur14d, metric.unit),
        deltaFormatted = formatBiometricDelta(delta, metric.unit),
        titrationMarkers = markers,
        labelReferenceNote = labelRefNote,
        hasSteadyStateCarryoverAtStart = leftEdgeTrough > 1e-4 || leftEdgePeak > 1e-4,
    )
}

internal fun formatBiometricStat(value: Double?, unit: String): String {
    if (value == null || !value.isFinite()) return "—"
    return "${JournalFormat.number(value, 1)} $unit"
}

internal fun formatBiometricDelta(delta: Double?, unit: String): String {
    if (delta == null || !delta.isFinite()) return "—"
    val sign = if (delta >= 0.0) "+" else ""
    return "$sign${JournalFormat.number(delta, 1)} $unit"
}

/** The `UTC wall` instant of a zoned instant: the day axis of the composite is drawn in UTC, one tick per local day. */
private fun wallMs(epochSec: Long, zone: ZoneId): Long =
    java.time.LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSec), zone).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()

private fun dayMs(dayIso: String): Long =
    java.time.LocalDate.parse(dayIso).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()

/**
 * The substance overlay on the shared composite engine (Door 3): an exposure lane (the daily mean as a share of the
 * window's own peak, the trough–peak envelope around it, and the dashed `Projected if adherent` tail when shown) over
 * the overnight biometric in its own units. A night without a reading is a `null` sample, so the line breaks and the
 * hole is hatched; nothing is bridged and nothing reads `0`. [color] is the compound's.
 */
internal fun buildSubstanceOverlayComposite(
    model: PkOverlayChartModel,
    color: androidx.compose.ui.graphics.Color,
    zone: ZoneId,
    cursor: Long? = null,
): com.noop.ui.designsystem.CompositePlotSpec? {
    if (model.days.isEmpty()) return null
    val peak = model.days.maxOfOrNull { it.pkPeakCanonical }?.takeIf { it > 1e-9 } ?: 1.0
    fun pct(v: Double) = (v / peak * 100.0).coerceIn(0.0, 100.0)
    val mean = model.days.map { com.noop.ui.designsystem.PlotSpec.Sample(dayMs(it.dayIso), pct(it.pkMeanCanonical), model.compoundName, "%") }
    val band = model.days.map {
        com.noop.ui.designsystem.PlotSpec.BandPoint(dayMs(it.dayIso), pct(it.pkTroughCanonical), pct(it.pkPeakCanonical))
    }
    val forecast = if (model.showForecastTail) {
        model.forecastPoints.map {
            com.noop.ui.designsystem.PlotSpec.Sample(wallMs(it.epochSec, zone), pct(it.centralCanonical), "Projected if adherent", "%")
        }
    } else {
        emptyList()
    }
    val bio = model.days.map {
        com.noop.ui.designsystem.PlotSpec.Sample(dayMs(it.dayIso), it.biometricValue?.takeIf { v -> v.isFinite() && v > 0 }, model.metric.label, model.metric.unit)
    }
    val finite = bio.mapNotNull { it.value }
    val lo = finite.minOrNull()
    val hi = finite.maxOrNull()
    val bioRange = if (lo == null || hi == null) 0.0..1.0 else {
        val pad = maxOf((hi - lo) * 0.15, 1.0)
        (lo - pad)..(hi + pad)
    }
    val start = mean.first().epochMs
    val end = maxOf(mean.last().epochMs, forecast.lastOrNull()?.epochMs ?: Long.MIN_VALUE, start + 86_400_000L)
    val lanes = listOf(
        com.noop.ui.designsystem.CompositeLaneSpec(
            id = "exposure",
            kind = com.noop.ui.designsystem.CompositeLaneSpec.Kind.PkEnvelope,
            label = model.compoundName,
            series = listOfNotNull(
                com.noop.ui.designsystem.CompositeLaneSpec.Series(model.compoundId, com.noop.ui.designsystem.Signal.Neutral, mean, colorOverride = color),
                forecast.takeIf { it.isNotEmpty() }?.let {
                    com.noop.ui.designsystem.CompositeLaneSpec.Series("forecast", com.noop.ui.designsystem.Signal.Neutral, it, dashed = true, colorOverride = color)
                },
            ),
            unit = "%",
            values = 0.0..105.0,
            band = band,
        ),
        com.noop.ui.designsystem.CompositeLaneSpec(
            id = "bio",
            kind = com.noop.ui.designsystem.CompositeLaneSpec.Kind.Line,
            label = model.metric.label,
            series = listOf(com.noop.ui.designsystem.CompositeLaneSpec.Series(model.metric.name, if (model.metric == PkBiometricMetric.HRV) com.noop.ui.designsystem.Signal.Neutral else com.noop.ui.designsystem.Signal.Strain, bio)),
            unit = model.metric.unit,
            values = bioRange,
        ),
    )
    return com.noop.ui.designsystem.CompositePlotSpec(
        id = "substance_overlay_${model.compoundId}",
        domain = start..end,
        lanes = lanes,
        spoken = "${model.windowDays}-day ${model.metric.label} with ${model.compoundName} exposure",
        scale = if (model.windowDays <= 35) com.noop.ui.designsystem.RulerScale.Days21 else com.noop.ui.designsystem.RulerScale.Days90,
        cursor = cursor,
        snapMs = 86_400_000L,
        zone = java.time.ZoneOffset.UTC,
    )
}
