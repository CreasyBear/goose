package com.noop.ui.biohack

import com.noop.analytics.LabBookProjection
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerLongitudinalDelta
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerSpec
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.ReferenceRange
import java.util.Locale

/**
 * Pure JVM models and math for the Bloodwork page (`BloodworkScreen`):
 * - standard and optimal band fractions for the range track
 * - Unit-safe longitudinal display resolution
 * - 14-day trailing wearable strap pairing via [LabBookProjection.pairMarkerToWearable]
 * Zero Android or Compose imports.
 */

internal data class BiomarkerRangeFractions(
    val stdStart: Float,
    val stdEnd: Float,
    val optStart: Float,
    val optEnd: Float,
    val markerFrac: Float,
    val previousFrac: Float? = null,
) {
    /**
     * The optimal range as a track band, or null when it has no width: an optimal range that lies wholly outside the
     * standard one is clamped to its edge, and a zero-width band would draw as a pace tick that is not there (D18).
     */
    val optimalBand: ClosedFloatingPointRange<Float>? get() = (optStart..optEnd).takeIf { optEnd > optStart }
}

/**
 * Normalizes standard (`STD`), optimal (`OPT`), latest value, and optional [previousValue]
 * onto `[0f, 1f]` for the range track.
 */
internal fun computeBiomarkerRangeFractions(
    value: Double,
    standardBand: ReferenceRange,
    optimalBand: ReferenceRange,
    previousValue: Double? = null,
): BiomarkerRangeFractions {
    val safePrev = previousValue?.takeIf { it.isFinite() }
    val stdLo = standardBand.min ?: optimalBand.min ?: minOf(0.0, value)
    val stdHi = standardBand.max ?: optimalBand.max ?: maxOf(stdLo + 1.0, value)
    val optLo = (optimalBand.min ?: stdLo).coerceIn(stdLo, stdHi)
    val optHi = (optimalBand.max ?: stdHi).coerceIn(optLo, stdHi)

    val rawLo = listOfNotNull(stdLo, optLo, value, safePrev).min()
    val rawHi = listOfNotNull(stdHi, optHi, value, safePrev).max()
    val baseSpan = (stdHi - stdLo).coerceAtLeast(rawHi - rawLo).coerceAtLeast(1e-6)
    val pad = baseSpan * 0.12
    val domainMin = if (rawLo < stdLo) {
        rawLo - pad
    } else {
        (stdLo - baseSpan * 0.08).coerceAtLeast(
            if (stdLo >= 0.0 && rawLo >= 0.0) 0.0 else Double.NEGATIVE_INFINITY,
        )
    }
    val domainMax = maxOf(rawHi + pad, domainMin + 1e-6)
    val span = (domainMax - domainMin).coerceAtLeast(1e-6)

    fun norm(v: Double): Float = ((v - domainMin) / span).toFloat().coerceIn(0f, 1f)
    return BiomarkerRangeFractions(
        stdStart = norm(stdLo),
        stdEnd = norm(stdHi),
        optStart = norm(optLo),
        optEnd = norm(optHi),
        markerFrac = norm(value),
        previousFrac = safePrev?.let(::norm),
    )
}

internal fun areBiomarkerUnitsCompatible(measuredUnit: String, specUnit: String): Boolean =
    BiomarkerVault.areUnitsCompatible(measuredUnit, specUnit)

internal data class UnitSafeBiomarkerDisplay(
    val delta: BiomarkerLongitudinalDelta,
    val displayUnit: String,
    val specUnitCompatible: Boolean,
    val unitSafe: Boolean,
    val verifiedBand: BiomarkerBand?,
    val deltaLine: String,
    val priorUnitMismatch: Boolean,
    val safePreviousValue: Double? = null,
)

internal data class BloodworkUnitSafeSummary(
    val rows: List<UnitSafeBiomarkerDisplay>,
    val optimalCount: Int,
    val outCount: Int,
)

internal fun buildUnitSafeBloodworkSummary(
    deltas: List<BiomarkerLongitudinalDelta>,
    panels: List<BiomarkerPanel>,
): BloodworkUnitSafeSummary {
    val rows = deltas.map { resolveUnitSafeBiomarkerDisplay(it, panels) }
    return BloodworkUnitSafeSummary(
        rows = rows,
        optimalCount = rows.count { it.verifiedBand == BiomarkerBand.OPTIMAL },
        outCount = rows.count { it.verifiedBand == BiomarkerBand.OUT_OF_RANGE },
    )
}

internal fun extractCanonicalMarkerReadings(
    markerKey: String,
    spec: BiomarkerSpec?,
    panels: List<BiomarkerPanel>,
): List<BiomarkerReading> {
    val byDate = LinkedHashMap<String, MutableList<BiomarkerReading>>()
    for (panel in panels.sortedBy { it.date }) {
        for (reading in panel.readings) {
            if (reading.markerKey == markerKey) {
                byDate.getOrPut(reading.date) { mutableListOf() }.add(reading)
            }
        }
    }
    return byDate.entries
        .sortedBy { it.key }
        .map { (_, dayReadings) -> BiomarkerVault.selectCanonicalReadingForDate(dayReadings, spec) }
}

internal fun resolveUnitSafeBiomarkerDisplay(
    delta: BiomarkerLongitudinalDelta,
    panels: List<BiomarkerPanel>,
): UnitSafeBiomarkerDisplay {
    val perDateReadings = extractCanonicalMarkerReadings(delta.markerKey, delta.spec, panels)
    val latestReading = perDateReadings.lastOrNull { it.date == delta.latestDate }
        ?: perDateReadings.lastOrNull()
    val priorReading = when {
        delta.previousDate != null -> perDateReadings
            .dropLast(1)
            .lastOrNull { it.date == delta.previousDate }
            ?: perDateReadings.dropLast(1).lastOrNull()
        perDateReadings.size >= 2 -> perDateReadings[perDateReadings.size - 2]
        else -> null
    }

    val rawLatestUnit = if (latestReading != null) latestReading.unit.trim() else delta.unit.trim()
    val rawPriorUnit = priorReading?.unit?.trim().orEmpty()
    val specUnitCompatible = delta.spec?.let { areBiomarkerUnitsCompatible(rawLatestUnit, it.unit) } == true
    val priorUnitCompatible = priorReading != null && areBiomarkerUnitsCompatible(rawPriorUnit, rawLatestUnit)
    val priorUnitMismatch = priorReading != null && !priorUnitCompatible
    val unitSafe = specUnitCompatible && !priorUnitMismatch
    val verifiedBand = if (unitSafe) delta.latestBand else null
    val safePrevValue = if (unitSafe && priorUnitCompatible) priorReading?.value?.takeIf { it.isFinite() } else null

    val deltaLine = when {
        priorUnitMismatch && (rawPriorUnit.isBlank() || rawLatestUnit.isBlank()) ->
            "Unit unverified (${rawPriorUnit.ifBlank { "?" }} → ${rawLatestUnit.ifBlank { "?" }})"
        priorUnitMismatch ->
            "Unit changed ($rawPriorUnit → $rawLatestUnit)"
        rawLatestUnit.isBlank() ->
            if (delta.spec != null) "Unit missing (spec ${delta.spec!!.unit})" else "Unit missing"
        delta.spec != null && !specUnitCompatible ->
            "Unit differs ($rawLatestUnit vs ${delta.spec!!.unit})"
        unitSafe && delta.absoluteDelta != null && priorUnitCompatible -> {
            val d = delta.absoluteDelta!!
            val sign = if (d >= 0.0) "+" else ""
            "$sign${formatBloodworkMarkerValue(d)} $rawLatestUnit vs ${delta.previousDate?.takeLast(5) ?: "prior"}"
        }
        delta.spec == null && priorReading != null ->
            "No ref unit (${delta.latestDate})"
        else ->
            "Baseline (${delta.latestDate})"
    }

    return UnitSafeBiomarkerDisplay(
        delta = delta,
        displayUnit = rawLatestUnit,
        specUnitCompatible = specUnitCompatible,
        unitSafe = unitSafe,
        verifiedBand = verifiedBand,
        deltaLine = deltaLine,
        priorUnitMismatch = priorUnitMismatch,
        safePreviousValue = safePrevValue,
    )
}

internal fun formatBloodworkMarkerValue(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString()
    else String.format(Locale.US, "%.1f", v)

/** One blood draw date paired with its 14-day trailing strap averages (`RHR`, `HRV`, `Sleep`). */
internal data class BiomarkerWearableDrawPairing(
    val drawDay: String,
    val markerValue: Double,
    val rhr14dMeanBpm: Double?,
    val hrv14dMeanMs: Double?,
    val sleep14dMeanHours: Double?,
    val maxCoverageDays: Int,
)

/**
 * Pairs every blood draw date `D` with the 14-day trailing strap mean (`D-13..D`) for
 * `RHR`, `HRV`, and `Sleep` by delegating directly to [LabBookProjection.pairMarkerToWearable].
 */
internal fun pairMarkerDrawsToWearableTrails(
    markerSeries: List<Pair<String, Double>>,
    rhrSeries: List<Pair<String, Double>>,
    hrvSeries: List<Pair<String, Double>>,
    sleepMinutesSeries: List<Pair<String, Double>>,
    windowDays: Int = LabBookProjection.DEFAULT_WINDOW_DAYS,
): List<BiomarkerWearableDrawPairing> {
    if (markerSeries.isEmpty()) return emptyList()
    val rhrByDay = LabBookProjection.pairMarkerToWearable(markerSeries, rhrSeries, windowDays)
        .associateBy { it.day }
    val hrvByDay = LabBookProjection.pairMarkerToWearable(markerSeries, hrvSeries, windowDays)
        .associateBy { it.day }
    val sleepByDay = LabBookProjection.pairMarkerToWearable(markerSeries, sleepMinutesSeries, windowDays)
        .associateBy { it.day }

    val uniqueDraws = LinkedHashMap<String, Double>()
    for ((day, value) in markerSeries) {
        if (value.isFinite()) uniqueDraws[day] = value
    }

    return uniqueDraws.entries
        .sortedByDescending { it.key }
        .map { (day, mv) ->
            val r = rhrByDay[day]
            val h = hrvByDay[day]
            val s = sleepByDay[day]
            val coverage = maxOf(r?.wearableN ?: 0, h?.wearableN ?: 0, s?.wearableN ?: 0)
            BiomarkerWearableDrawPairing(
                drawDay = day,
                markerValue = mv,
                rhr14dMeanBpm = r?.wearableMean,
                hrv14dMeanMs = h?.wearableMean,
                sleep14dMeanHours = s?.wearableMean?.let { it / 60.0 },
                maxCoverageDays = coverage,
            )
        }
}
