package com.noop.ui.trends

import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseUnit
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.LongitudinalDepotPoint
import com.noop.ui.goose.LongitudinalExposureOverlay
import com.noop.ui.goose.LongitudinalForecastPoint
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.biohack.PkOverlayChartModel
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.RegimenPhaseSpan
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.biohack.buildPkOverlayChartModel
import com.noop.ui.biohack.formatCanonicalForUnit
import com.noop.ui.biohack.formatDayShort
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM math helpers for [LongitudinalExposureOverlay] — zero Compose or Android imports.
 *
 * Bridges multi-week PK depot bands (`[trough_low, peak_high]`), titration step markers,
 * optional `+14D` adherent forecast tails, and non-kinetic regimen phase spans directly onto
 * [GooseScrubbableChart] across `14D / 30D / 90D` for ANY [GooseMetricKey] and `GoosePkScreen`.
 */
object GooseLongitudinalOverlayMath {

    /**
     * Converts a [PkOverlaySnapshot] (or pre-built [PkOverlayChartModel]) into a normalized
     * hollow-core [LongitudinalExposureOverlay] suitable for Layer 1 (`drawWithCache`) rendering.
     */
    internal fun fromPkOverlayModel(model: PkOverlayChartModel): LongitudinalExposureOverlay? {
        val pkMax = model.pkMaxCanonical.takeIf { it.isFinite() && it > 1e-9 } ?: return null
        val depotPts = model.days.map { slot ->
            val lo = minOf(slot.pkTroughCanonical, slot.pkPeakCanonical).coerceAtLeast(0.0)
            val hi = maxOf(slot.pkTroughCanonical, slot.pkPeakCanonical).coerceAtLeast(lo)
            LongitudinalDepotPoint(
                xFraction = slot.xFraction.coerceIn(0f, 1f),
                troughNorm = (lo / pkMax).toFloat().coerceIn(0f, 1f),
                peakNorm = (hi / pkMax).toFloat().coerceIn(0f, 1f),
                dayIso = slot.dayIso,
                peakDisplayText = formatCanonicalForUnit(hi, model.displayUnit),
                pctSteadyState = slot.pkPctOfSteadyState?.roundToInt(),
            )
        }
        val forecastPts = if (model.showForecastTail) {
            model.forecastPoints.map { pt ->
                LongitudinalForecastPoint(
                    xFraction = pt.xFraction.coerceIn(0f, 1f),
                    centralNorm = (pt.centralCanonical.coerceAtLeast(0.0) / pkMax).toFloat().coerceIn(0f, 1f),
                    dayIso = pt.dayIso,
                    displayText = formatCanonicalForUnit(pt.centralCanonical, model.displayUnit),
                )
            }
        } else {
            emptyList()
        }
        if (depotPts.isEmpty() && forecastPts.isEmpty()) return null
        return LongitudinalExposureOverlay(
            compoundId = model.compoundId,
            compoundName = model.compoundName,
            unitLabel = model.displayUnit.symbol,
            depotPoints = depotPts,
            forecastPoints = forecastPts,
            historyEndXFraction = model.historyEndXFraction.coerceIn(0f, 1f),
            showForecastSeam = model.showForecastTail && forecastPts.size >= 2,
            colorRole = GooseChartColorRole.LAB,
            legendLabel = "${model.compoundName.uppercase(Locale.US)} (${model.displayUnit.symbol})",
        )
    }

    /**
     * Extracts contiguous [RegimenPhaseSpan] segments across [points] from a per-day active
     * regimen summary map (e.g. non-kinetic supplements like Creatine, Vitamin D, Magnesium).
     */
    internal fun extractRegimenPhaseSpans(
        points: List<ChartPoint>,
        activeRegimenSummaryByDayIso: Map<String, String>,
    ): List<RegimenPhaseSpan> {
        if (points.isEmpty() || activeRegimenSummaryByDayIso.isEmpty()) return emptyList()
        val spans = ArrayList<RegimenPhaseSpan>()
        val slotHalf = if (points.size > 1) 0.5f / (points.size - 1).toFloat() else 0.25f

        var runLabel: String? = null
        var runStartX = 0f
        var runEndX = 0f

        fun flush() {
            val lbl = runLabel ?: return
            val s = (runStartX - slotHalf * 0.5f).coerceIn(0f, 1f)
            val e = (runEndX + slotHalf * 0.5f).coerceIn(s, 1f)
            if (e > s + 1e-4f) {
                spans.add(
                    RegimenPhaseSpan(
                        startFraction = s,
                        endFraction = e,
                        label = lbl,
                        colorRole = GooseChartColorRole.LAB,
                    ),
                )
            }
            runLabel = null
        }

        for (pt in points) {
            val dayIso = (pt.endDay ?: pt.day)?.toString()
            val summary = dayIso?.let { activeRegimenSummaryByDayIso[it] }?.trim()?.takeIf { it.isNotEmpty() }
            val x = pt.xFraction.toFloat().coerceIn(0f, 1f)
            if (summary == null) {
                flush()
            } else if (summary == runLabel) {
                runEndX = x
            } else {
                flush()
                runLabel = summary
                runStartX = x
                runEndX = x
            }
        }
        flush()
        return spans
    }

    /**
     * Projects a compound's daily `[trough, peak]` depot band (if kinetic) and/or contiguous
     * non-kinetic regimen phase spans onto ANY multi-week [ChartPoint] list (`14D / 30D / 90D`).
     */
    internal fun buildMetricOverlay(
        points: List<ChartPoint>,
        pkOverlaySnapshot: PkOverlaySnapshot?,
        pkMarkersSnap: PkMultiWeekStepMarkersSnapshot?,
    ): LongitudinalExposureOverlay? {
        if (points.isEmpty()) return null
        val spans = pkMarkersSnap?.let { extractRegimenPhaseSpans(points, it.activeRegimenSummaryByDayIso) }.orEmpty()

        val depotPts = ArrayList<LongitudinalDepotPoint>()
        var compoundId = ""
        var compoundName = ""
        var unitLabel = ""

        if (pkOverlaySnapshot != null &&
            pkOverlaySnapshot.saturationTimeline == null &&
            pkOverlaySnapshot.nonKineticResult == null
        ) {
            val overlayDays = pkOverlaySnapshot.overlay.days
            val byIso = overlayDays.associateBy { it.dayIso }
            val pkMax = (overlayDays.maxOfOrNull { maxOf(it.pkPeakCanonical, it.pkTroughCanonical) } ?: 0.0)
            if (pkMax > 1e-6) {
                val scaledMax = pkMax * 1.12
                val displayUnit = selectDisplayUnit(pkOverlaySnapshot.compound.defaultDose.unit, scaledMax)
                compoundId = pkOverlaySnapshot.compound.id
                compoundName = pkOverlaySnapshot.compound.name
                unitLabel = displayUnit.symbol
                for (pt in points) {
                    val iso = (pt.endDay ?: pt.day)?.toString() ?: continue
                    val daySlot = byIso[iso] ?: continue
                    val lo = minOf(daySlot.pkTroughCanonical, daySlot.pkPeakCanonical).coerceAtLeast(0.0)
                    val hi = maxOf(daySlot.pkTroughCanonical, daySlot.pkPeakCanonical).coerceAtLeast(lo)
                    depotPts.add(
                        LongitudinalDepotPoint(
                            xFraction = pt.xFraction.toFloat().coerceIn(0f, 1f),
                            troughNorm = (lo / scaledMax).toFloat().coerceIn(0f, 1f),
                            peakNorm = (hi / scaledMax).toFloat().coerceIn(0f, 1f),
                            dayIso = iso,
                            peakDisplayText = formatCanonicalForUnit(hi, displayUnit),
                        ),
                    )
                }
            }
        }

        if (depotPts.size < 2 && spans.isEmpty()) return null

        val resolvedName = compoundName.ifBlank {
            pkMarkersSnap?.markers?.lastOrNull()?.compoundName
                ?: spans.lastOrNull()?.label
                ?: "Regimen"
        }
        val resolvedId = compoundId.ifBlank {
            pkMarkersSnap?.markers?.lastOrNull()?.compoundId ?: "regimen"
        }
        val legend = when {
            depotPts.size >= 2 && unitLabel.isNotBlank() -> "${resolvedName.uppercase(Locale.US)} ($unitLabel)"
            depotPts.size >= 2 -> resolvedName.uppercase(Locale.US)
            else -> spans.lastOrNull()?.label?.uppercase(Locale.US).orEmpty()
        }

        return LongitudinalExposureOverlay(
            compoundId = resolvedId,
            compoundName = resolvedName,
            unitLabel = unitLabel,
            depotPoints = if (depotPts.size >= 2) depotPts else emptyList(),
            regimenSpans = spans,
            colorRole = GooseChartColorRole.LAB,
            legendLabel = legend,
        )
    }

    /**
     * Builds a unified [GooseChartSeries] + [PkOverlayChartModel] for `GoosePkScreen`'s
     * `30D–90D` view so it renders natively through [GooseScrubbableChart] +
     * [LongitudinalExposureOverlay] with zero duplicate chart surface.
     */
    internal fun buildPkOverlaySeries(
        snapshot: PkOverlaySnapshot,
        metric: PkBiometricMetric,
        showForecast: Boolean,
        dayContextTagsByIso: Map<String, Set<String>>,
        revision: Long,
        zoneId: String,
    ): Pair<GooseChartSeries, PkOverlayChartModel> {
        val model = buildPkOverlayChartModel(snapshot, metric, showForecast, dayContextTagsByIso)
        val overlay = fromPkOverlayModel(model)
        val metricKey = if (metric == PkBiometricMetric.RHR) GooseMetricKey.RestingHr else GooseMetricKey.Hrv

        val points = model.days.map { slot ->
            val day = parseIsoDateOrNull(slot.dayIso)
            val bv = slot.biometricValue?.takeIf { it.isFinite() }
            ChartPoint(
                xKey = slot.dayIso,
                xFraction = slot.xFraction.toDouble().coerceIn(0.0, 1.0),
                day = day,
                endDay = day,
                value = bv,
                min = bv,
                max = bv,
                quality = if (bv != null) PointQuality.SCORED else PointQuality.GAP,
                qualityTag = if (bv == null) "No data" else null,
            )
        }

        val markers = model.titrationMarkers.map { tm ->
            val epochS = parseIsoDateOrNull(tm.dayIso)
                ?.atStartOfDay(ZoneOffset.UTC)
                ?.toEpochSecond()
                ?: 0L
            ChartMarker(
                fraction = tm.xFraction.toDouble().coerceIn(0.0, 1.0),
                instantS = epochS,
                label = tm.stepLabel,
                detailText = tm.summary,
                isWarning = true,
            )
        }

        val startDayIso = model.days.firstOrNull()?.dayIso
        val midDayIso = model.days.getOrNull(model.days.size / 2)?.dayIso
        val endDayIso = model.days.lastOrNull()?.dayIso
        val forecastEndIso = model.forecastPoints.lastOrNull()?.dayIso

        val xTicks = buildList {
            if (!startDayIso.isNullOrBlank()) {
                add(PositionedXTick(0.0, formatDayShort(startDayIso)))
            }
            if (model.showForecastTail && !forecastEndIso.isNullOrBlank()) {
                add(PositionedXTick(model.historyEndXFraction.toDouble().coerceIn(0.15, 0.88), "TODAY"))
                add(PositionedXTick(1.0, "+14D"))
            } else {
                if (!midDayIso.isNullOrBlank()) {
                    add(PositionedXTick(0.5, formatDayShort(midDayIso)))
                }
                if (!endDayIso.isNullOrBlank()) {
                    add(PositionedXTick(1.0, formatDayShort(endDayIso)))
                }
            }
        }

        val explicitDomain = model.biometricDomain?.let { (lo, hi) -> YAxisDomain(lo, hi) }
        val explicitTicks = model.biometricTicks.takeIf { it.size >= 2 }
        val baselineBand = model.preStartBaselineBand?.let { (lo, hi) ->
            ChartBand(low = lo, high = hi, label = "PRE-START BASE", isPersonalRange = false)
        }
        val baseTag = if (model.hasSteadyStateCarryoverAtStart) "Carryover active" else "Initiation window"

        val series = GooseChartSeries(
            datasetKey = DatasetKey(
                sourceIdentity = "pk_overlay:${model.compoundId}",
                metricKey = metricKey.wireKey,
                windowKey = "${model.windowDays}D:${if (model.showForecastTail) "fc" else "hist"}",
                zoneId = zoneId,
                revision = revision,
            ),
            kicker = "${model.compoundName.uppercase(Locale.US)} · ${metric.label}",
            title = "${model.compoundName} · ${model.windowDays}D",
            unit = metric.unit,
            markStyle = ChartMarkStyle.LINE,
            colorRole = if (metric == PkBiometricMetric.RHR) GooseChartColorRole.STRAIN else GooseChartColorRole.SLEEP,
            points = points,
            baselineBand = baselineBand,
            markers = markers,
            xTicks = xTicks,
            longitudinalOverlay = overlay,
            domainPolicy = metricKey.domainPolicy(),
            explicitYDomain = explicitDomain,
            explicitYTicks = explicitTicks,
            yFormatter = { "${it.roundToInt()}" },
            valueFormatter = { "${it.roundToInt()} ${metric.unit}" },
            restSummaryValue = model.current14dFormatted,
            restSummaryTag = "14D AVG",
            restLegendText = "LOAD (${model.displayUnit.symbol}) · $baseTag",
            supportsDayJump = false,
            supportsNudge = false,
        )
        return series to model
    }

    /** Nearest [LongitudinalDepotPoint] to [xFraction] within a tolerance of `0.08f`. */
    internal fun nearestDepotPoint(
        overlay: LongitudinalExposureOverlay?,
        xFraction: Float,
    ): LongitudinalDepotPoint? = overlay?.nearestDepotPoint(xFraction)

    /** Enriches a [ScrubReadout] with depot exposure level when scrubbing across a longitudinal overlay. */
    internal fun enrichReadoutWithDepot(
        base: ScrubReadout,
        overlay: LongitudinalExposureOverlay?,
        xFraction: Float,
    ): ScrubReadout {
        val pt = nearestDepotPoint(overlay, xFraction) ?: return base
        val loadPart = when {
            pt.pctSteadyState != null -> "${overlay?.compoundName} ${pt.pctSteadyState}% SS"
            !pt.peakDisplayText.isNullOrBlank() -> "${overlay?.compoundName} ${pt.peakDisplayText} peak"
            else -> return base
        }
        val merged = if (base.contextLabel.isBlank()) loadPart else "${base.contextLabel} · $loadPart"
        return base.copy(contextLabel = merged)
    }

    private fun parseIsoDateOrNull(iso: String): LocalDate? = try {
        LocalDate.parse(iso)
    } catch (_: Exception) {
        null
    }

    private fun selectDisplayUnit(defaultUnit: DoseUnit, peakCanonical: Double): DoseUnit = when (defaultUnit) {
        DoseUnit.MG -> if (peakCanonical > 0.0 && peakCanonical < 0.5) DoseUnit.MCG else DoseUnit.MG
        DoseUnit.MCG -> if (peakCanonical >= 1.5) DoseUnit.MG else DoseUnit.MCG
        else -> defaultUnit
    }
}
