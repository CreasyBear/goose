package com.noop.ui.biohack

import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.biohack.*
import java.time.ZoneId
import kotlin.math.roundToInt

internal fun resolvePreferredDisplayUnit(defaultUnit: DoseUnit, peakCanonical: Double): DoseUnit {
    if (defaultUnit.family != UnitFamily.MASS) return defaultUnit
    return when {
        defaultUnit == DoseUnit.MCG || (peakCanonical > 0.0 && peakCanonical < 1.0) -> DoseUnit.MCG
        defaultUnit == DoseUnit.G && peakCanonical >= 1_000.0 -> DoseUnit.G
        else -> DoseUnit.MG
    }
}

/** Pure hit math mapping normalized plot fraction `[0, 1]` to canonical sample index. */
internal fun resolve24hScrubIndex(xFraction: Float, sampleCount: Int): Int {
    if (sampleCount <= 1) return 0
    return (xFraction.coerceIn(0f, 1f) * (sampleCount - 1).toFloat()).roundToInt().coerceIn(0, sampleCount - 1)
}

/**
 * Formats the live monospace cursor readout at [index]:
 * - Single systemic: `"14:45 · 173 mg active · 3 mg depot · Clear <50 mg by 00:44"`
 * - Single ethanol: `"20:30 · 0.038 g/dL est. · Cleared by 23:00"`
 * - Multi-compound: `"14:45 · Caffeine 86% · L-Theanine 42%"`
 */
internal fun build24hScrubReadout(
    model: Pk24hChartModel,
    snapshot: Pk24hSnapshot,
    index: Int,
    zone: ZoneId = ZoneId.systemDefault(),
): Pk24hScrubReadout? {
    if (model.sampleEpochs.isEmpty() || model.series.isEmpty()) return null
    val clamped = index.coerceIn(0, model.sampleEpochs.lastIndex)
    val epochSec = model.sampleEpochs[clamped]
    val timeLabel = formatEpochHm(epochSec, zone)
    val xFrac = model.series.first().centralPoints.getOrNull(clamped)?.first
        ?: (clamped.toFloat() / model.sampleEpochs.lastIndex.coerceAtLeast(1).toFloat())

    val activeY = linkedMapOf<String, Double>()
    for (s in model.series) {
        val y = s.centralPoints.getOrNull(clamped)?.second ?: continue
        activeY[s.compoundId] = y
    }

    val line = if (model.yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && model.series.size == 1) {
        val single = model.series.first()
        when (val curve = snapshot.curvesByCompoundId[single.compoundId]) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val unit = single.displayUnit ?: curve.displayUnit
                val activeStr = formatCanonicalForUnit(pt?.centralCanonical ?: 0.0, unit)
                val depotCanonical = pt?.depotCanonical ?: 0.0
                val showDepot = depotCanonical >= 0.005 * (pt?.totalCanonical ?: 0.0) && depotCanonical > 1e-4
                val parts = mutableListOf(timeLabel, "$activeStr active")
                if (!curve.isRibbonCollapsed && pt?.centralLowCanonical != null && pt.centralHighCanonical != null) {
                    val rangeStr = formatRangeForUnit(
                        lowCanonical = pt.centralLowCanonical!!,
                        nominalCanonical = pt.centralCanonical,
                        highCanonical = pt.centralHighCanonical!!,
                        unit = unit,
                        isCollapsed = false,
                    )
                    if (rangeStr != activeStr) {
                        parts.add("pop. $rangeStr")
                    }
                }
                if (showDepot) {
                    val depotStr = formatCanonicalForUnit(depotCanonical, unit)
                    parts.add("$depotStr depot")
                }
                single.clearBelowEpochSec?.let { clearTs ->
                    val hm = formatEpochHm(clearTs, zone)
                    val th = single.clearThresholdLabel
                    parts.add(if (th != null) "Clear $th by $hm" else "Clear by $hm")
                }
                parts.joinToString(" · ")
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val nom = pt?.michaelisMentenGdL ?: 0.0
                val lo = pt?.mmLowGdL ?: nom
                val hi = pt?.mmHighGdL ?: nom
                val parts = mutableListOf(
                    timeLabel,
                    "${formatBacRange2Dec(lo, nom, hi)} est.",
                )
                curve.clearedByEpochSec?.let { clearTs ->
                    parts.add("Cleared by ${formatEpochHm(clearTs, zone)}")
                }
                parts.joinToString(" · ")
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pt = curve.points.getOrNull(clamped)
                val pct = ((pt?.centralCanonical ?: 0.0) * 100.0).roundToInt().coerceIn(0, 100)
                val parts = mutableListOf(timeLabel, "$pct% rel. intensity")
                curve.offsetEndNominalEpochSec?.let { endTs ->
                    parts.add("Ends ~${formatEpochHm(endTs, zone)}")
                }
                parts.joinToString(" · ")
            }
            else -> timeLabel
        }
    } else {
        val segs = model.series.take(3).map { s ->
            val pct = (s.centralPoints.getOrNull(clamped)?.second ?: 0.0).roundToInt()
            val shortName = s.compoundName.substringBefore(" (")
            "$shortName $pct%"
        }
        (listOf(timeLabel) + segs).joinToString(" · ")
    }

    return Pk24hScrubReadout(
        index = clamped,
        xFraction = xFrac,
        epochSec = epochSec,
        timeLabel = timeLabel,
        formattedLine = line,
        activeYByCompoundId = activeY,
    )
}
