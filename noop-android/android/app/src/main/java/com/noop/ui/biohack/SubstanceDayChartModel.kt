package com.noop.ui.biohack

import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.ui.daytimeline.GooseUnifiedDayProfileMath
import java.time.ZoneId

internal fun resolveActiveKineticPkEntries(snapshot: Pk24hSnapshot): List<PkActiveKineticEntry> {
    val specsById = snapshot.allCompounds.associateBy { it.id }

    val allKineticEntries = mutableListOf<PkActiveKineticEntry>()
    for ((cid, result) in snapshot.curvesByCompoundId) {
        val spec = specsById[cid] ?: continue
        val isActive = when (result) {
            is PkCurveResult.SystemicMassCurve -> result.peakCanonical > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.EthanolBacCurve -> result.peakMichaelisMentenBacGdL > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.PhaseEnvelopeCurve -> result.peakIntensity > 0.0 && result.points.isNotEmpty()
            is PkCurveResult.SaturationTimeline,
            is PkCurveResult.NonKinetic,
            -> false
        }
        if (isActive) {
            allKineticEntries.add(PkActiveKineticEntry(spec, result,
                GooseUnifiedDayProfileMath.isWeeklyDepotSpec(spec)))
        }
    }
    return allKineticEntries
}

internal fun buildPk24hChartModel(
    snapshot: Pk24hSnapshot,
    selectedCompoundIds: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault(),
): Pk24hChartModel {
    val spanSec = (snapshot.windowEndEpochSec - snapshot.windowStartEpochSec).coerceAtLeast(1L).toDouble()
    fun xFrac(epochSec: Long): Float =
        ((epochSec - snapshot.windowStartEpochSec).toDouble() / spanSec).toFloat().coerceIn(0f, 1f)

    val allKineticEntries = resolveActiveKineticPkEntries(snapshot)

    val availableCompounds = allKineticEntries.map {
        it.spec.id to formatConsumerCompoundName(it.spec.id, it.spec.name)
    }
    val filteredEntries = if (selectedCompoundIds.isEmpty()) {
        allKineticEntries
    } else {
        allKineticEntries.filter { it.spec.id in selectedCompoundIds }.ifEmpty { allKineticEntries }
    }

    val yAxisMode = if (filteredEntries.size <= 1) {
        MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND
    } else {
        MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK
    }

    val sampleEpochs = when (val firstRes = filteredEntries.firstOrNull()?.curve) {
        is PkCurveResult.SystemicMassCurve -> firstRes.points.map { it.epochSec }
        is PkCurveResult.EthanolBacCurve -> firstRes.points.map { it.epochSec }
        is PkCurveResult.PhaseEnvelopeCurve -> firstRes.points.map { it.epochSec }
        else -> emptyList()
    }

    val traceSeries = mutableListOf<Pk24hTraceSeries>()
    val referenceLines = mutableListOf<PkReferenceLine>()
    var yAxisUnitLabel = "mg"
    var rawMaxY = 0.0
    var headerClearBy: String? = null
    var ethanolDisclaimer: String? = null
    var hasUnknown = false

    for (entry in filteredEntries) {
        val spec = entry.spec
        when (val res = entry.curve) {
            is PkCurveResult.SystemicMassCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                val displayUnit = resolvePreferredDisplayUnit(res.displayUnit, res.peakCanonical)
                val factor = displayUnit.toCanonicalFactor
                val peakDisplay = res.peakCanonical / factor

                val centralPts: List<Pair<Float, Double>>
                val lowPts: List<Pair<Float, Double>>
                val highPts: List<Pair<Float, Double>>
                val totalPts: List<Pair<Float, Double>>
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) {
                    yAxisUnitLabel = displayUnit.symbol
                    centralPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.centralCanonical / factor) }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralLowCanonical ?: pt.centralCanonical) / factor)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralHighCanonical ?: pt.centralCanonical) / factor)
                    }
                    val hasMeaningfulDepot = res.points.any { pt ->
                        pt.totalCanonical > 1e-6 && (pt.depotCanonical / pt.totalCanonical) > 0.05
                    }
                    totalPts = if (hasMeaningfulDepot) {
                        res.points.map { pt -> xFrac(pt.epochSec) to (pt.totalCanonical / factor) }
                    } else {
                        emptyList()
                    }
                    val seriesTop = maxOf(
                        centralPts.maxOfOrNull { it.second } ?: 0.0,
                        highPts.maxOfOrNull { it.second } ?: 0.0,
                        totalPts.maxOfOrNull { it.second } ?: 0.0,
                    )
                    if (seriesTop > rawMaxY) rawMaxY = seriesTop

                    spec.bedtimeCautionCanonicalMg?.let { cautionMg ->
                        val v = cautionMg / factor
                        referenceLines.add(
                            PkReferenceLine(
                                value = v,
                                label = formatCanonicalForUnit(cautionMg, displayUnit),
                            ),
                        )
                        if (v * 1.15 > rawMaxY) rawMaxY = v * 1.15
                    }
                    spec.bedtimeHighRiskCanonicalMg?.let { highMg ->
                        val v = highMg / factor
                        if (rawMaxY >= v * 0.8) {
                            referenceLines.add(
                                PkReferenceLine(
                                    value = v,
                                    label = formatCanonicalForUnit(highMg, displayUnit),
                                ),
                            )
                            if (v * 1.05 > rawMaxY) rawMaxY = v * 1.05
                        }
                    }
                } else {
                    yAxisUnitLabel = "% peak"
                    val peakScale = res.peakCanonical.coerceAtLeast(1e-9)
                    centralPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.centralCanonical / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.centralLowCanonical ?: pt.centralCanonical) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.centralHighCanonical ?: pt.centralCanonical) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    totalPts = emptyList()
                    rawMaxY = 100.0
                }

                val thresholdLabel = (spec.clearanceThresholdCanonical ?: spec.bedtimeCautionCanonicalMg)?.let { th ->
                    "<${formatCanonicalForUnit(th, displayUnit)}"
                }
                val clearTs = res.clearBelowThresholdEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && clearTs != null) {
                    val hm = formatEpochHm(clearTs, zone)
                    headerClearBy = if (thresholdLabel != null) "Clear $thresholdLabel by $hm" else "Clear by $hm"
                }

                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        displayUnit = displayUnit,
                        isEthanol = false,
                        isUserOverride = res.provenanceTier == PkProvenanceTier.USER_OVERRIDE || spec.isUserOverride,
                        peakDisplayValue = peakDisplay,
                        centralPoints = centralPts,
                        totalPoints = totalPts,
                        clearBelowEpochSec = clearTs,
                        clearThresholdLabel = thresholdLabel,
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = res.isRibbonCollapsed,
                        isPhaseEnvelope = false,
                        halfLifeRangeHours = res.halfLifeRangeHoursUsed,
                        clearBelowLowEpochSec = res.clearBelowLowEpochSec,
                        clearBelowHighEpochSec = res.clearBelowHighEpochSec,
                    ),
                )
            }
            is PkCurveResult.EthanolBacCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                ethanolDisclaimer = res.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER }
                val peakBac = res.peakMichaelisMentenBacGdL
                val centralPts: List<Pair<Float, Double>>
                val lowPts: List<Pair<Float, Double>>
                val highPts: List<Pair<Float, Double>>
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) {
                    yAxisUnitLabel = "g/dL"
                    val clearThresh = (spec.model as? KineticModel.SaturableEthanol)?.clearThresholdGdL
                        ?: PkEthanolModel.DEFAULT_CLEAR_THRESHOLD_GDL
                    referenceLines.add(
                        PkReferenceLine(
                            value = clearThresh,
                            label = "${formatBac2Dec(clearThresh)} g/dL",
                        ),
                    )
                    centralPts = res.points.map { pt -> xFrac(pt.epochSec) to pt.michaelisMentenGdL }
                    lowPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.mmLowGdL ?: pt.michaelisMentenGdL) }
                    highPts = res.points.map { pt -> xFrac(pt.epochSec) to (pt.mmHighGdL ?: pt.michaelisMentenGdL) }
                    val maxEthY = maxOf(
                        peakBac,
                        highPts.maxOfOrNull { it.second } ?: 0.0,
                        clearThresh * 2.0,
                    )
                    if (maxEthY > rawMaxY) rawMaxY = maxEthY
                } else {
                    yAxisUnitLabel = "% peak"
                    rawMaxY = 100.0
                    val peakScale = peakBac.coerceAtLeast(1e-9)
                    centralPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to ((pt.michaelisMentenGdL / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    lowPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.mmLowGdL ?: pt.michaelisMentenGdL) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                    highPts = res.points.map { pt ->
                        xFrac(pt.epochSec) to (((pt.mmHighGdL ?: pt.michaelisMentenGdL) / peakScale) * 100.0).coerceIn(0.0, 100.0)
                    }
                }
                val clearTs = res.clearedByEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && clearTs != null) {
                    headerClearBy = "Cleared by ${formatEpochHm(clearTs, zone)}"
                }
                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = formatConsumerCompoundName(spec.id, spec.name),
                        displayUnit = null,
                        isEthanol = true,
                        isUserOverride = false,
                        peakDisplayValue = peakBac,
                        centralPoints = centralPts,
                        clearBelowEpochSec = clearTs,
                        clearThresholdLabel = "0.01 g/dL",
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = false,
                        isPhaseEnvelope = false,
                        clearBelowLowEpochSec = res.clearedByFastEpochSec,
                        clearBelowHighEpochSec = res.clearedBySlowEpochSec,
                    ),
                )
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                if (res.hasUnknownDose) hasUnknown = true
                yAxisUnitLabel = if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND) "% intensity" else "% peak"
                rawMaxY = 100.0
                val centralPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to (pt.centralCanonical * 100.0).coerceIn(0.0, 100.0)
                }
                val lowPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to ((pt.centralLowCanonical ?: pt.centralCanonical) * 100.0).coerceIn(0.0, 100.0)
                }
                val highPts = res.points.map { pt ->
                    xFrac(pt.epochSec) to ((pt.centralHighCanonical ?: pt.centralCanonical) * 100.0).coerceIn(0.0, 100.0)
                }
                val endTs = res.offsetEndNominalEpochSec
                if (yAxisMode == MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND && endTs != null) {
                    headerClearBy = "Phase ends ~${formatEpochHm(endTs, zone)}"
                }
                traceSeries.add(
                    Pk24hTraceSeries(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        displayUnit = null,
                        isEthanol = false,
                        isUserOverride = false,
                        peakDisplayValue = (res.peakIntensity * 100.0).coerceIn(0.0, 100.0),
                        centralPoints = centralPts,
                        clearBelowEpochSec = endTs,
                        clearThresholdLabel = "Phase window",
                        hasUnknownDose = res.hasUnknownDose,
                        lowPoints = lowPts,
                        highPoints = highPts,
                        isRibbonCollapsed = false,
                        isPhaseEnvelope = true,
                        clearBelowLowEpochSec = res.offsetEndFastEpochSec,
                        clearBelowHighEpochSec = res.offsetEndSlowEpochSec,
                    ),
                )
            }
            is PkCurveResult.SaturationTimeline,
            is PkCurveResult.NonKinetic,
            -> Unit
        }
    }

    val isPercentAxis = yAxisMode == MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK || yAxisUnitLabel == "% intensity"
    val yMax = if (isPercentAxis) {
        100.0
    } else {
        if (rawMaxY > 0.0) rawMaxY * 1.12 else 100.0
    }
    val yTicks = if (isPercentAxis) {
        listOf(0.0, 50.0, 100.0)
    } else {
        buildNiceLinearTicks(yMax, steps = 3)
    }

    val sleepBlock = snapshot.nocturnalNadir.let { n ->
        val s = n.sleepStartEpochSec
        val e = n.sleepEndEpochSec
        if (s != null && e != null && e > s && e >= snapshot.windowStartEpochSec && s <= snapshot.windowEndEpochSec) {
            val f1 = xFrac(s.coerceIn(snapshot.windowStartEpochSec, snapshot.windowEndEpochSec))
            val f2 = xFrac(e.coerceIn(snapshot.windowStartEpochSec, snapshot.windowEndEpochSec))
            if (f2 > f1 + 0.005f) f1 to f2 else null
        } else null
    }

    val mealTicks = snapshot.mealEpochsSec
        .filter { it in snapshot.windowStartEpochSec..snapshot.windowEndEpochSec }
        .map { xFrac(it) }

    val activeIds = filteredEntries.map { it.spec.id }.toSet()
    val doseTicks = snapshot.todayDoses
        .mapNotNull { ev ->
            val resolvedId = ClinicalCatalog.findByIdOrAlias(ev.compoundId)?.id
                ?: ClinicalCatalog.findByIdOrAlias(snapshot.allCompounds, ev.compoundId)?.id
                ?: ev.compoundId
            if (activeIds.isNotEmpty() && resolvedId !in activeIds) return@mapNotNull null
            val qty = if (ev.unreadable != null) com.noop.biohack.DOSE_CANNOT_BE_READ else if (ev.doseUnknown) "unrecorded" else GooseFormatter.amount(ev.doseAmount, ev.doseUnit).text
            PkDoseTick(
                doseId = ev.id,
                compoundId = resolvedId,
                xFraction = xFrac(ev.takenAtEpochSec),
                label = "${ev.compoundName} $qty",
            )
        }

    return Pk24hChartModel(
        yAxisMode = yAxisMode,
        yAxisUnitLabel = yAxisUnitLabel,
        yMax = yMax,
        yTicks = yTicks,
        sampleEpochs = sampleEpochs,
        series = traceSeries,
        availableKineticCompounds = availableCompounds,
        referenceLines = referenceLines,
        sleepBlockFraction = sleepBlock,
        mealTickFractions = mealTicks,
        doseTicks = doseTicks,
        headerClearByLabel = headerClearBy,
        ethanolDisclaimer = ethanolDisclaimer,
        hasUnknownDose = hasUnknown,
    )
}
