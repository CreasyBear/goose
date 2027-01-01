package com.noop.domain

import com.noop.prefs.EffortScale
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure, Android-free unit conversion and display formatting. Mirrors Swift's `UnitFormatter`.
 */
object UnitFormatter {

    const val MILES_PER_KILOMETER = 0.621371
    const val POUNDS_PER_KILOGRAM = 2.20462
    const val CENTIMETERS_PER_INCH = 2.54

    fun kmToMiles(km: Double): Double = km * MILES_PER_KILOMETER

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
                "${(meters * 1.09361).roundToInt()} yd"
            }
        }
    }

    fun paceFromSecPerKm(secPerKm: Double?, system: UnitSystem): String {
        if (secPerKm == null || secPerKm <= 0) return "—"
        val (secs, label) = when (system) {
            UnitSystem.IMPERIAL -> (secPerKm / MILES_PER_KILOMETER) to "/mi"
            UnitSystem.METRIC -> secPerKm to "/km"
        }
        val s = secs.roundToInt()
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')} $label"
    }

    fun distanceFromKilometers(km: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> oneDecimal(km) + " km"
        UnitSystem.IMPERIAL -> oneDecimal(kmToMiles(km)) + " mi"
    }

    fun distanceUnit(system: UnitSystem): String = if (system == UnitSystem.IMPERIAL) "mi" else "km"

    fun speedFromKilometersPerHour(kmh: Double?, system: UnitSystem): String? {
        if (kmh == null || !kmh.isFinite() || kmh < 0) return null
        return when (system) {
            UnitSystem.METRIC -> oneDecimal(kmh) + " km/h"
            UnitSystem.IMPERIAL -> oneDecimal(kmToMiles(kmh)) + " mph"
        }
    }

    fun kgToPounds(kg: Double): Double = kg * POUNDS_PER_KILOGRAM

    fun massValue(kg: Double, system: UnitSystem): Double =
        if (system == UnitSystem.IMPERIAL) kgToPounds(kg) else kg

    fun massNumber(kg: Double, system: UnitSystem): String = oneDecimal(massValue(kg, system))

    fun massFromKilograms(kg: Double, system: UnitSystem): String =
        "${massNumber(kg, system)} ${massUnit(system)}"

    fun massChange(kg: Double, system: UnitSystem, weekly: Boolean): String {
        val number = decimalString(massValue(kg, system), if (weekly) 2 else 1)
        val signed = when {
            number.toDouble() > 0 -> "+$number"
            // Never "-0.0".
            number.toDouble() == 0.0 -> number.removePrefix("-")
            else -> number
        }
        return "$signed ${massUnit(system)}" + if (weekly) "/wk" else ""
    }

    fun parseMassKg(text: String, system: UnitSystem, originalKg: Double?): Double? {
        // Reopening a rounded measurement must not change the underlying value.
        if (originalKg != null && text == massNumber(originalKg, system)) return originalKg
        val amount = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return if (system == UnitSystem.IMPERIAL) amount / POUNDS_PER_KILOGRAM else amount
    }

    fun massUnit(system: UnitSystem): String = if (system == UnitSystem.IMPERIAL) "lb" else "kg"

    fun cmToInches(cm: Double): Double = cm / CENTIMETERS_PER_INCH

    fun cmToFeetInches(cm: Double): Pair<Int, Int> {
        val totalInches = cmToInches(cm).roundToInt()
        var feet = totalInches / 12
        var inches = totalInches % 12
        if (inches == 12) {
            feet += 1
            inches = 0
        }
        return Pair(feet, inches)
    }

    fun heightFromCentimeters(cm: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> "${cm.roundToInt()} cm"
        UnitSystem.IMPERIAL -> {
            val (ft, inch) = cmToFeetInches(cm)
            "$ft′ $inch″"
        }
    }

    fun celsiusToFahrenheit(c: Double): Double = c * 9.0 / 5.0 + 32.0

    internal fun celsiusDeltaToFahrenheit(delta: Double): Double = delta * 9.0 / 5.0

    fun temperatureFromCelsius(c: Double, unit: TemperatureUnit, decimals: Int = 1): String = when (unit) {
        TemperatureUnit.CELSIUS -> decimalString(c, decimals) + " °C"
        TemperatureUnit.FAHRENHEIT -> decimalString(celsiusToFahrenheit(c), decimals) + " °F"
    }

    fun temperatureDeltaFromCelsius(dc: Double, unit: TemperatureUnit, decimals: Int = 1): String = when (unit) {
        TemperatureUnit.CELSIUS -> decimalString(dc, decimals) + " °C"
        TemperatureUnit.FAHRENHEIT -> decimalString(celsiusDeltaToFahrenheit(dc), decimals) + " °F"
    }

    fun temperatureUnit(unit: TemperatureUnit): String =
        if (unit == TemperatureUnit.FAHRENHEIT) "°F" else "°C"

    const val EFFORT_SCALE_FACTOR = 21.0 / 100.0

    fun effortValue(value: Double, scale: EffortScale): Double =
        if (scale == EffortScale.WHOOP) value * EFFORT_SCALE_FACTOR else value

    fun effortDisplay(value: Double, scale: EffortScale): String =
        oneDecimal(effortValue(value, scale))

    fun effortScaleMax(scale: EffortScale): String =
        if (scale == EffortScale.WHOOP) "21" else "100"

    internal fun oneDecimal(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun decimalString(v: Double, decimals: Int): String =
        if (decimals == 0) "${v.roundToInt()}" else String.format(Locale.US, "%.${decimals}f", v)
}
