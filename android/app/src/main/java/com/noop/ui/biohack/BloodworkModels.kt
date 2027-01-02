package com.noop.ui.biohack

import com.noop.analytics.LabBookProjection
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerLongitudinalDelta
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerSpec
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.ReferenceRange
import com.noop.corebridge.MarkersAndECGAdapter
import com.noop.corebridge.MarkersAndECGAdapter.Observation
import com.noop.data.BiomarkerDrawPointV4Dto
import com.noop.ui.MarkerRead

/**
 * Pure JVM models and math for the marker library (`MarkerLibraryRoute`).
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
    val rawStdLo = standardBand.min ?: optimalBand.min ?: minOf(0.0, value)
    val rawStdHi = standardBand.max ?: optimalBand.max ?: maxOf(rawStdLo + 1.0, value)
    // A reversed or one-sided band (a standard minimum above the optimal maximum) must not form an empty range.
    val stdLo = minOf(rawStdLo, rawStdHi)
    val stdHi = maxOf(rawStdLo, rawStdHi)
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

/** The legacy CSV summary has a required numeric bound. Never expose it as a measured endpoint. */
internal class MarkerComparison(raw: BiomarkerLongitudinalDelta, val latestValue: Double?, comparable: Boolean) {
    val markerKey = raw.markerKey
    val displayName = raw.displayName
    val spec = raw.spec
    val unit = raw.unit
    val latestDate = raw.latestDate
    val latestBand = raw.latestBand.takeIf { latestValue != null }
    val previousDate = raw.previousDate.takeIf { comparable }
    val previousValue = raw.previousValue.takeIf { comparable }
    val absoluteDelta = raw.absoluteDelta.takeIf { comparable }
    val percentDelta = raw.percentDelta.takeIf { comparable }
}

internal data class UnitSafeBiomarkerDisplay(
    val delta: MarkerComparison,
    val displayUnit: String,
    val specUnitCompatible: Boolean,
    val unitSafe: Boolean,
    val verifiedBand: BiomarkerBand?,
    val deltaLine: String,
    val priorUnitMismatch: Boolean,
    val latestResult: String,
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
    val limit = latestReading?.reportedLimit()
    val priorLimit = priorReading?.reportedLimit()
    val measured = delta.latestValue.takeIf { it.isFinite() && limit == null }
    val comparable = measured != null && priorLimit == null
    val verifiedBand = if (unitSafe && measured != null) delta.latestBand else null
    val safePrevValue = if (comparable && unitSafe && priorUnitCompatible) priorReading?.value?.takeIf { it.isFinite() } else null

    val deltaLine = when {
        priorUnitMismatch && (rawPriorUnit.isBlank() || rawLatestUnit.isBlank()) ->
            "Unit unverified (${rawPriorUnit.ifBlank { "?" }} → ${rawLatestUnit.ifBlank { "?" }})"
        priorUnitMismatch ->
            "Unit changed ($rawPriorUnit → $rawLatestUnit)"
        rawLatestUnit.isBlank() ->
            if (delta.spec != null) "Unit missing (spec ${delta.spec!!.unit})" else "Unit missing"
        delta.spec != null && !specUnitCompatible ->
            "Unit differs ($rawLatestUnit vs ${delta.spec!!.unit})"
        limit != null -> "No exact measurement"
        priorLimit != null -> "Prior ${markerResult(priorLimit, rawPriorUnit)}"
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
        delta = MarkerComparison(delta, measured, comparable),
        latestResult = markerResult(limit ?: formatBloodworkMarkerValue(delta.latestValue), rawLatestUnit),
        displayUnit = rawLatestUnit,
        specUnitCompatible = specUnitCompatible,
        unitSafe = unitSafe,
        verifiedBand = verifiedBand,
        deltaLine = deltaLine,
        priorUnitMismatch = priorUnitMismatch,
        safePreviousValue = safePrevValue,
    )
}

private fun BiomarkerReading.reportedLimit(): String? =
    qualifier.trim().takeIf { it.isNotEmpty() }?.let { it + formatBloodworkMarkerValue(value) }

private fun markerResult(value: String, unit: String): String =
    if (unit.isEmpty()) value else "$value $unit"

internal fun formatBloodworkMarkerValue(v: Double): String =
    if (v.isFinite()) java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString() else "—"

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

/** Category filter chips for the Bloodwork Vault header. */
internal enum class BloodworkPanelCategory(val label: String) {
    ALL("All"),
    LIPIDS("Lipids"),
    INFLAMMATION("Inflam."),
    METABOLIC("Metab."),
    HORMONES("Hormones");

    fun matches(c: String?): Boolean = when (this) {
        ALL -> true
        LIPIDS -> c.equals("Lipids", ignoreCase = true)
        INFLAMMATION -> c.equals("Inflammation", ignoreCase = true)
        METABOLIC -> c.equals("Metabolic", ignoreCase = true) || c.equals("Glycemic", ignoreCase = true) ||
            c.equals("Iron", ignoreCase = true) || c.equals("Micronutrients", ignoreCase = true)
        HORMONES -> c.equals("Hormones", ignoreCase = true)
    }
}

internal fun markerHistory(
    rows: List<UnitSafeBiomarkerDisplay>,
    panels: List<BiomarkerPanel>,
    frozen: List<BiomarkerDrawPointV4Dto>,
    selected: String?,
): MarkerRead {
    val byKey = rows.associateBy { it.delta.markerKey }
    // Panel IDs distinguish real draws even when the reported values agree. A repeated
    // copy of the same panel does not supply evidence of a second draw.
    val all = panels.distinctBy { it.panelId }.flatMap { it.readings.distinct() }
    val values = all.mapNotNull { reading ->
        val row = byKey[reading.markerKey] ?: return@mapNotNull null
        val limit = reading.reportedLimit()
        val delta = row.delta.takeIf {
            limit == null && it.latestDate == reading.date && it.latestValue == reading.value &&
                row.displayUnit == reading.unit.trim() && !row.priorUnitMismatch
        }
        // Drop floating-point subtraction noise only beyond both input precisions.
        val change = delta?.absoluteDelta?.takeIf { it.isFinite() }?.let { raw ->
            val prior = delta.previousValue?.takeIf { it.isFinite() } ?: return@let null
            val scale = maxOf(java.math.BigDecimal.valueOf(prior).scale(), java.math.BigDecimal.valueOf(reading.value).scale())
            java.math.BigDecimal.valueOf(raw).setScale(scale, java.math.RoundingMode.HALF_UP).toDouble()
        }
        Observation(reading.markerKey, row.delta.displayName, reading.date, reading.unit,
            reading.value.takeIf { limit == null }, limit, delta?.previousDate, change)
    }
    fun cell(row: Observation) = Triple(row.key, row.day, BiomarkerVault.canonicalUnitToken(row.unit))
    fun result(row: Observation): String {
        val text = row.text.orEmpty().trim().replace("≤", "<=").replace("≥", ">=")
        val operator = text.takeWhile { it in "<>=" }
        val number = text.drop(operator.length).trim().toDoubleOrNull() ?: row.value
        return when {
            number == null || !number.isFinite() -> text
            operator.isNotEmpty() -> operator + formatBloodworkMarkerValue(number)
            else -> formatBloodworkMarkerValue(number)
        }
    }
    val primary = values.groupBy(::cell)
    val snapshots = frozen.map {
        Observation(it.markerKey, it.displayName, it.date, it.unit, it.value, it.valueText, it.previousDate, it.absoluteDelta)
    }.filter { snapshot ->
        val existing = primary[cell(snapshot)].orEmpty()
        val text = snapshot.text?.trim().orEmpty()
        // Frozen reports have no panel ID. Do not infer another draw from a stale numeric
        // value (or from a bare numeric copy of a reported limit).
        existing.isEmpty() || (text.isNotEmpty() && existing.none { result(it) == result(snapshot) } &&
            (snapshot.value == null || text.first() in "<>≤≥"))
    }.distinctBy { cell(it) to result(it) }
    val merged = values + snapshots
    val byCell = merged.groupBy(::cell)
    val histories = MarkersAndECGAdapter.history(merged, BiomarkerVault::areUnitsCompatible)
        .mapValues { (_, observations) ->
            observations.map { reading ->
                val prior = reading.previousDay?.let { byCell[cell(reading).copy(second = it)] }.orEmpty()
                val delta = reading.delta?.takeIf { prior.size == 1 }?.let {
                    val sign = if (it > 0) "+" else ""
                    "$sign${formatBloodworkMarkerValue(it)} ${reading.unit} vs ${reading.previousDay}"
                }
                MarkerRead.Draw(reading.name, reading.day,
                    reading.value?.let(::formatBloodworkMarkerValue) ?: reading.text.orEmpty(), reading.unit, delta)
            }
        }
    return MarkerRead(histories, selected?.takeIf { it in histories } ?: histories.keys.firstOrNull(), byKey.keys)
}
