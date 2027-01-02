package com.noop.ui.trends

import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerVault
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.ProgramRollupDto
import com.noop.ui.biohack.buildUnitSafeBloodworkSummary

/**
 * Live Bloodwork × Exposure intervals from the wearer's own lab panels (the Vault's merged biohack and Core lab
 * readings), through `BiomarkerVault.computeLongitudinalDeltas`, the Kotlin twin of Swift `BiomarkerBridge`. A marker
 * needs two draws to have an interval; the exposure between draws is the programs whose window overlaps it. No dose
 * mean, AUC or adherence is invented here: those stay `null` unless a Core rollup carried them for the interval.
 */
internal object TrendsBloodwork {
    fun band(band: BiomarkerBand): String = when (band) {
        BiomarkerBand.OPTIMAL -> "optimal"
        BiomarkerBand.STANDARD -> "standard"
        BiomarkerBand.OUT_OF_RANGE -> "out_of_range"
    }

    fun intervals(panels: List<BiomarkerPanel>, rollups: List<ProgramRollupDto> = emptyList()): List<BiomarkerIntervalDto> =
        buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(panels), panels).rows.mapNotNull { row ->
            // The interval contract requires an exact endpoint. Limits remain in the marker library.
            val d = row.delta
            val measured = d.latestValue ?: return@mapNotNull null
            val measuredBand = d.latestBand ?: return@mapNotNull null
            val from = d.previousDate
            val programs = rollups.filter { r -> r.startDayIso <= d.latestDate && (from == null || (r.endDayIso ?: d.latestDate) >= from) }
            BiomarkerIntervalDto(
                markerKey = d.markerKey,
                displayName = d.displayName,
                unit = d.unit,
                latestDate = d.latestDate,
                latestValue = measured,
                latestBand = band(measuredBand),
                previousDate = d.previousDate,
                previousValue = d.previousValue,
                absoluteDelta = d.absoluteDelta,
                percentDelta = d.percentDelta,
                linkedCompoundId = null,
                meanDailyDoseCanonical = null,
                cumulativeExposureAuc = null,
                intervalAdherencePct = null,
                activeProgramIds = programs.map { it.programId },
                provenanceNote = "Lab panels on this device",
            )
        }
}
