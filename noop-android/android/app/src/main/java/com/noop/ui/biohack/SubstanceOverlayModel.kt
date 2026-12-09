package com.noop.ui.biohack

import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkForecast
import com.noop.ui.biohack.*
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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
        com.noop.biohack.pk.PkSteadyState.evaluateSteadyState(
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
            val sign = if (d >= 0.0) "+" else ""
            " · ${metric.label} $sign${String.format(Locale.US, "%.1f", d)} ${metric.unit} vs base"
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
    return "${String.format(Locale.US, "%.1f", value)} $unit"
}

internal fun formatBiometricDelta(delta: Double?, unit: String): String {
    if (delta == null || !delta.isFinite()) return "—"
    val sign = if (delta >= 0.0) "+" else ""
    return "$sign${String.format(Locale.US, "%.1f", delta)} $unit"
}

/** Resolves synchronized scrub readout across historical days and optional 14-day dashed forecast tail. */
internal fun buildOverlayScrubReadout(
    model: PkOverlayChartModel,
    xFraction: Float,
): PkOverlayScrubReadout? {
    val clampedX = xFraction.coerceIn(0f, 1f)
    if (model.showForecastTail && clampedX > model.historyEndXFraction && model.forecastPoints.isNotEmpty()) {
        val nearest = model.forecastPoints.minByOrNull { abs(it.xFraction - clampedX) } ?: return null
        val loadStr = formatOverlayGlossaryValue(nearest.centralCanonical, model.displayUnit)
        return PkOverlayScrubReadout(
            xFraction = nearest.xFraction,
            dayIso = nearest.dayIso,
            dateLabel = formatDayShort(nearest.dayIso),
            isProjected = true,
            primaryLine = "${model.forecastLabel} · $loadStr est.",
            biometricYValue = null,
            pkCanonicalValue = nearest.centralCanonical,
        )
    }

    if (model.days.isEmpty()) return null
    val nearest = model.days.minByOrNull { abs(it.xFraction - clampedX) } ?: return null
    val bioStr = nearest.biometricValue?.let { v ->
        val deltaPart = model.preStartBaselineMean?.let { base ->
            val d = v - base
            val sign = if (d >= 0.0) "+" else ""
            " ($sign${String.format(Locale.US, "%.1f", d)} vs base)"
        }.orEmpty()
        "${model.metric.label} ${String.format(Locale.US, "%.0f", v)} ${model.metric.unit}$deltaPart"
    } ?: "${model.metric.label} —"

    val pkPart = nearest.pkPctOfSteadyState?.let { pct ->
        "${pct.roundToInt()}% SS"
    } ?: "${formatOverlayGlossaryValue(nearest.pkPeakCanonical, model.displayUnit)} peak"

    val stepPart = nearest.titrationStepLabel?.let { " · $it" }.orEmpty()

    val tagPart = if (nearest.contextTags.isNotEmpty()) {
        " · " + nearest.contextTags.take(2).joinToString(" · ") { PkDayContextTag.displayLabel(it) }
    } else {
        ""
    }

    return PkOverlayScrubReadout(
        xFraction = nearest.xFraction,
        dayIso = nearest.dayIso,
        dateLabel = formatDayShort(nearest.dayIso),
        isProjected = false,
        primaryLine = "$bioStr · $pkPart$stepPart$tagPart",
        biometricYValue = nearest.biometricValue,
        pkCanonicalValue = nearest.pkPeakCanonical,
        contextTags = nearest.contextTags,
    )
}
