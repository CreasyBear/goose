package com.noop.ui

import android.content.Context
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceStatus
import com.noop.data.ImportSummary
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.data.WhoopLiveCapabilities
import com.noop.prefs.EffortScale
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure, Android-free unit conversion and display formatting. Every site that prints a distance, mass,
 * height or temperature goes through here so the unit toggle reaches all of them at once.
 *
 * The conversion factors are pinned by `UnitFormatterTest` — a wrong factor can't ship silently.
 * Nothing here reads SharedPreferences: callers pass the resolved [UnitSystem] / [TemperatureUnit] in,
 * which keeps the formatter trivially testable and side-effect free. Mirrors Swift's `UnitFormatter`.
 */
object UnitFormatter {

    // MARK: Factors (single source of truth — tests pin these exact numbers)

    /** 1 kilometre = 0.621371 miles. */
    const val MILES_PER_KILOMETER = 0.621371
    /** 1 kilogram = 2.20462 pounds. */
    const val POUNDS_PER_KILOGRAM = 2.20462
    /** 1 inch = 2.54 cm exactly → 1 cm = 1/2.54 inches. */
    const val CENTIMETERS_PER_INCH = 2.54

    // MARK: Distance (stored km)

    /** km → miles. */
    fun kmToMiles(km: Double): Double = km * MILES_PER_KILOMETER

    /**
     * Format a distance given in METRES (the stored unit for workout distance).
     * Metric: "1.2 km" / "850 m". Imperial: "0.7 mi" / "230 yd" for sub-mile distances.
     */
    fun distanceFromMeters(meters: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> {
            val km = meters / 1000.0
            if (km >= 1) oneDecimal(km) + " km" else "${meters.roundToInt()} m"
        }
        UnitSystem.IMPERIAL -> {
            val miles = kmToMiles(meters / 1000.0)
            if (miles >= 0.1) {
                oneDecimal(miles) + " mi"
            } else {
                // Below ~160 m show yards rather than a "0.0 mi" that reads as nothing.
                "${(meters * 1.09361).roundToInt()} yd"
            }
        }
    }

    /**
     * Average pace for display: "m:ss /km" (metric) or "m:ss /mi" (imperial). "—" when pace is undefined
     * (null or ≤ 0, i.e. no distance yet). [secPerKm] is the seconds-per-kilometre the GPS session
     * publishes. Byte-identical to the Swift `UnitFormatter.paceFromSecPerKm`. (#1195)
     */
    fun paceFromSecPerKm(secPerKm: Double?, system: UnitSystem): String {
        if (secPerKm == null || secPerKm <= 0) return "—"
        val (secs, label) = when (system) {
            UnitSystem.IMPERIAL -> (secPerKm / MILES_PER_KILOMETER) to "/mi"
            UnitSystem.METRIC -> secPerKm to "/km"
        }
        val s = secs.roundToInt()
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')} $label"
    }

    /**
     * Format a distance given in KILOMETRES (e.g. the Workouts "Total Distance" sum), with one decimal
     * and a unit label. Metric: "12.4 km". Imperial: "7.7 mi".
     */
    fun distanceFromKilometers(km: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> oneDecimal(km) + " km"
        UnitSystem.IMPERIAL -> oneDecimal(kmToMiles(km)) + " mi"
    }

    /** Unit label only, for sites that format the number separately. "km" / "mi". */
    fun distanceUnit(system: UnitSystem): String = if (system == UnitSystem.IMPERIAL) "mi" else "km"

    /** Format speed stored in kilometres/hour in the exercise-distance system. */
    fun speedFromKilometersPerHour(kmh: Double?, system: UnitSystem): String? {
        if (kmh == null || !kmh.isFinite() || kmh < 0) return null
        return when (system) {
            UnitSystem.METRIC -> oneDecimal(kmh) + " km/h"
            UnitSystem.IMPERIAL -> oneDecimal(kmToMiles(kmh)) + " mph"
        }
    }

    // MARK: Mass (stored kg)

    /** kg → pounds. */
    fun kgToPounds(kg: Double): Double = kg * POUNDS_PER_KILOGRAM

    /** Format a mass given in KILOGRAMS with one decimal + unit. Metric: "74.5 kg". Imperial: "164.2 lb". */
    fun massFromKilograms(kg: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> oneDecimal(kg) + " kg"
        UnitSystem.IMPERIAL -> oneDecimal(kgToPounds(kg)) + " lb"
    }

    /** Mass unit label only. "kg" / "lb". */
    fun massUnit(system: UnitSystem): String = if (system == UnitSystem.IMPERIAL) "lb" else "kg"

    // MARK: Height (stored cm)

    /** cm → total inches. */
    fun cmToInches(cm: Double): Double = cm / CENTIMETERS_PER_INCH

    /** Decompose a height in CENTIMETRES into whole feet + inches (inches rounded, carried into feet). */
    fun cmToFeetInches(cm: Double): Pair<Int, Int> {
        val totalInches = cmToInches(cm).roundToInt()
        var feet = totalInches / 12
        var inches = totalInches % 12
        if (inches == 12) { feet += 1; inches = 0 } // rounding can push 11.5" → 12"
        return Pair(feet, inches)
    }

    /** Format a height given in CENTIMETRES. Metric: "178 cm". Imperial: "5′ 10″". */
    fun heightFromCentimeters(cm: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> "${cm.roundToInt()} cm"
        UnitSystem.IMPERIAL -> {
            val (ft, inch) = cmToFeetInches(cm)
            // Prime/double-prime are the conventional ft/in glyphs and read cleanly at small sizes.
            "$ft′ $inch″"
        }
    }

    // MARK: Temperature (stored °C — absolute)

    /** °C → °F: F = C * 9/5 + 32. */
    fun celsiusToFahrenheit(c: Double): Double = c * 9.0 / 5.0 + 32.0

    /** Format an ABSOLUTE temperature in CELSIUS. Metric: "33.4 °C". Imperial: "92.1 °F". */
    fun temperatureFromCelsius(c: Double, unit: TemperatureUnit, decimals: Int = 1): String = when (unit) {
        TemperatureUnit.CELSIUS -> decimalString(c, decimals) + " °C"
        TemperatureUnit.FAHRENHEIT -> decimalString(celsiusToFahrenheit(c), decimals) + " °F"
    }

    /**
     * Format a temperature DEVIATION (a ±Δ°C, e.g. the skin-temp deviation pipeline). A delta scales by
     * 9/5 but does NOT add the +32 offset — that would be wrong for a difference.
     */
    fun temperatureDeltaFromCelsius(dc: Double, unit: TemperatureUnit, decimals: Int = 1): String = when (unit) {
        TemperatureUnit.CELSIUS -> decimalString(dc, decimals) + " °C"
        TemperatureUnit.FAHRENHEIT -> decimalString(dc * 9.0 / 5.0, decimals) + " °F"
    }

    /** Temperature unit label only. "°C" / "°F". */
    fun temperatureUnit(unit: TemperatureUnit): String =
        if (unit == TemperatureUnit.FAHRENHEIT) "°F" else "°C"

    // MARK: Effort scale (stored 0–100 — #268)

    /**
     * NOOP stores Effort 0–100 (StrainScorer.maxStrain = 100). WHOOP's Day Strain axis is 0–21, and the
     * import boundary rescales by 100/21 (WhoopCsvImporter / WhoopExportImporter.dayStrainToEffortScale),
     * so the exact inverse for a display-only 0–100 → 0–21 conversion is ×21/100. Kept byte-identical to
     * that factor and to the macOS `UnitFormatter.effortScaleFactor`.
     */
    const val EFFORT_SCALE_FACTOR = 21.0 / 100.0

    /** The stored 0–100 Effort value mapped onto the selected display scale (the raw number, no unit). */
    fun effortValue(value: Double, scale: EffortScale): Double =
        if (scale == EffortScale.WHOOP) value * EFFORT_SCALE_FACTOR else value

    /**
     * Format a stored 0–100 Effort value for display on the selected scale, to one decimal — the single
     * helper every Effort read-out (Today tile, Intelligence, Live, Trends, Workouts) routes through so
     * the toggle reaches all of them at once. The stored value is unchanged; only the display converts.
     */
    fun effortDisplay(value: Double, scale: EffortScale): String =
        oneDecimal(effortValue(value, scale))

    /** The "out of" denominator label for the selected Effort scale — "100" or "21". */
    fun effortScaleMax(scale: EffortScale): String =
        if (scale == EffortScale.WHOOP) "21" else "100"

    // MARK: Helpers

    private fun oneDecimal(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun decimalString(v: Double, decimals: Int): String =
        if (decimals == 0) "${v.roundToInt()}" else String.format(Locale.US, "%.${decimals}f", v)
}

internal fun displayName(device: PairedDeviceRow): String {
    device.nickname?.takeIf { it.isNotBlank() }?.let { return it }
    return if (device.model.contains(device.brand, ignoreCase = true)) device.model
    else "${device.brand} ${device.model}"
}

internal fun whoopPairedRow(
    strap: WhoopBleClient.DiscoveredWhoop,
    model: WhoopModel,
    nowSeconds: Long,
): PairedDeviceRow {
    val label = if (model == WhoopModel.WHOOP4) "4.0" else "5.0 MG"
    return PairedDeviceRow(
        id = "whoop-${strap.address}",
        brand = "WHOOP",
        model = label,
        nickname = strap.name?.takeIf { it.isNotBlank() },
        peripheralId = strap.address,
        sourceKind = SourceKind.liveBLE.name,
        capabilities = WhoopLiveCapabilities.encoded(label),
        status = DeviceStatus.paired.name,
        addedAt = nowSeconds,
        lastSeenAt = nowSeconds,
    )
}

/**
 * Emits Test Centre IMPORT trace lines when the IMPORT test mode is active. Counts and wire
 * categories only — never file names, paths, or biometric values.
 */
internal fun emitImportTrace(
    context: Context,
    vm: AppViewModel,
    summary: ImportSummary,
) {
    if (!com.noop.testcentre.TestCentre.from(context).active(com.noop.testcentre.TestDomain.IMPORT)) return
    if (summary.totalRows <= 0) return
    val kind = com.noop.analytics.ImportTrace.kindWire(summary.source)
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.parserVersionLine(kind, importerVersion = 1),
        com.noop.testcentre.TestDomain.IMPORT,
    )
    val skippedSpans = summary.counts["skippedSpans"] ?: 0
    for ((rawKey, count) in summary.counts) {
        if (rawKey == "skippedSpans") continue
        val category = com.noop.analytics.ImportTrace.categoryWire(summary.source, rawKey)
        vm.ble.externalLog(
            com.noop.analytics.ImportTrace.stageLineUnverified(category, rowsIn = count),
            com.noop.testcentre.TestDomain.IMPORT,
        )
    }
    if (summary.columnCoverage.isNotEmpty()) {
        vm.ble.externalLog(
            com.noop.analytics.ImportTrace.columnCoverageLine(
                stage = "cycles",
                rows = summary.columnCoverageRows,
                counts = summary.columnCoverage,
            ),
            com.noop.testcentre.TestDomain.IMPORT,
        )
    }
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.rejectLine(droppedRows = 0, skippedSpans = skippedSpans),
        com.noop.testcentre.TestDomain.IMPORT,
    )
    val dayKey = if (summary.counts.containsKey("appleDaily")) "appleDaily" else "dailyMetric"
    val days = summary.counts[dayKey] ?: summary.counts["days"] ?: 0
    val dayCategory = com.noop.analytics.ImportTrace.categoryWire(summary.source, dayKey)
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.dayDeltaLineUnverified(dayCategory, daysMapped = days),
        com.noop.testcentre.TestDomain.IMPORT,
    )
}
