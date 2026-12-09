package com.noop.ui.biohack

import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Builds honest Non-Kinetic, Tissue Saturation, and Saturable Ethanol cards from evaluated curves.
 * Never fabricates exponential plasma half-lives for Creatine, Vitamin D3, Omega-3, Magnesium, or Electrolytes.
 */
internal fun buildPkHonestyCards(
    allCompounds: List<PkCompoundSpec>,
    curvesByCompoundId: Map<String, PkCurveResult>,
    todayDoses: List<DoseEvent>,
    linkedBiomarkersByCompoundId: Map<String, BiomarkerReading> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(),
    loggedCompoundIds: Set<String>? = null,
): List<PkHonestyCardModel> {
    val specsById = allCompounds.associateBy { it.id }
    val normalizedLogged = loggedCompoundIds?.map { it.lowercase(Locale.US) }?.toSet()
    val cards = mutableListOf<PkHonestyCardModel>()

    for ((cid, result) in curvesByCompoundId) {
        val spec = specsById[cid] ?: continue
        val hasLoggedDose = normalizedLogged == null || spec.id.lowercase(Locale.US) in normalizedLogged
        when (result) {
            is PkCurveResult.SaturationTimeline -> {
                if (!hasLoggedDose || result.currentSaturationPct <= 0.0) continue
                val pct = result.currentSaturationPct.roundToInt().coerceIn(0, 100)
                val maintenanceDays = (spec.model as? KineticModel.TissueSaturation)?.maintenanceDaysToSaturation ?: 28
                val estDay = ((result.currentSaturationPct / 100.0) * maintenanceDays).roundToInt().coerceIn(0, maintenanceDays)
                cards.add(
                    PkHonestyCardModel(
                        compoundId = spec.id,
                        compoundName = spec.name,
                        kind = PkHonestyCardKind.CREATINE_SATURATION,
                        headline = "$pct% muscle saturation · Day $estDay/$maintenanceDays",
                        detail = "Intramuscular phosphocreatine saturation model (never acute plasma decay).",
                        footer = "Washout ~${result.estimatedWashoutDays}d · No plasma half-life curve",
                        progressFraction = (result.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f),
                    ),
                )
            }
            is PkCurveResult.NonKinetic -> {
                if (!hasLoggedDose) continue
                val matchingToday = todayDoses.filter { d ->
                    val resolved = PkCompoundCatalog.findByIdOrAlias(d.compoundId)?.id
                        ?: DoseWikiCatalogParser.findByIdOrAlias(allCompounds, d.compoundId)?.id
                        ?: d.compoundId
                    resolved.equals(spec.id, ignoreCase = true)
                }
                val isTissueStore = spec.model is KineticModel.TissueStore
                val marker = linkedBiomarkersByCompoundId[spec.id]
                val todaySum = matchingToday
                    .filter { !it.doseUnknown && it.doseUnit.family == spec.unitFamily }
                    .sumOf { it.toPkDoseInput().quantity.toCanonical() }
                val todayLabel = if (todaySum > 0.0) {
                    val qty = DoseQuantity(todaySum / spec.defaultDose.unit.toCanonicalFactor, spec.defaultDose.unit)
                    "Logged today: ${qty.formatCompact()}"
                } else {
                    "Tracked by daily intake cadence"
                }

                if (isTissueStore) {
                    val biomarkerLine = if (marker != null) {
                        "Latest ${marker.displayName}: ${String.format(Locale.US, "%.0f", marker.value)} ${marker.unit} (${marker.date})"
                    } else {
                        "Linked to BiomarkerVault (${result.linkedBiomarkerKey ?: spec.name})"
                    }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.TISSUE_STORE,
                            headline = "Tissue-stored · $biomarkerLine",
                            detail = result.reason,
                            footer = "$todayLabel · No acute plasma half-life",
                        ),
                    )
                } else {
                    val windowNote = result.absorptionWindowHours?.let {
                        "${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)} GI absorption window"
                    } ?: "Renally clamped intake"
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.HOMEOSTATIC_INTAKE,
                            headline = "$todayLabel · $windowNote",
                            detail = result.reason,
                            footer = "Homeostatic balance · No acute plasma half-life",
                        ),
                    )
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                if (result.peakBacGdL > 0.0 || result.hasUnknownDose) {
                    val clearText = result.clearedByEpochSec?.let {
                        "Cleared by ${formatEpochHm(it, zone)}"
                    } ?: "Below 0.01 g/dL"
                    val disclaimer = result.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = formatConsumerCompoundName(spec.id, spec.name),
                            kind = PkHonestyCardKind.ETHANOL_SATURABLE,
                            headline = "$clearText · Clearance estimate",
                            detail = disclaimer,
                            footer = "Population clearance model · No half-life",
                        ),
                    )
                }
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                if (result.peakIntensity > 0.0 || result.hasUnknownDose) {
                    val rangeLabel = if (result.offsetEndFastEpochSec != null && result.offsetEndSlowEpochSec != null) {
                        ("Window ends " + (formatEpochHm(result.offsetEndFastEpochSec!!, zone)) + "–" + (formatEpochHm(result.offsetEndSlowEpochSec!!, zone)))
                    } else {
                        "Duration phase window"
                    }
                    cards.add(
                        PkHonestyCardModel(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            kind = PkHonestyCardKind.PHASE_ENVELOPE,
                            headline = rangeLabel,
                            detail = result.disclaimer.ifBlank { PkCurveResult.PHASE_ENVELOPE_DISCLAIMER },
                            footer = "Subjective phase envelope (CC0) · No plasma half-life",
                        ),
                    )
                }
            }
            is PkCurveResult.SystemicMassCurve -> Unit
        }
    }

    return cards
}
