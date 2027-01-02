package com.noop.readmodel

import java.util.Locale

/**
 * Stable SDK-free metric identifier (`DC-COREDB-2116`).
 *
 * Owns only the canonical wire/domain identity of each chartable Goose metric.
 * Display labels, units, semantic chart colours, and legacy `CoreReadMetric` bindings
 * stay in the `:app` presentation catalog adapter (`GooseMetricKey`).
 */
enum class MetricId(val wireKey: String) {
    Charge("charge"),
    Hrv("hrv"),
    RestingHr("rhr"),
    SleepMinutes("sleepMinutes"),
    SleepEfficiency("sleepEfficiency"),
    DeepMinutes("deepMinutes"),
    RemMinutes("remMinutes"),
    LightMinutes("lightMinutes"),
    SleepDebt("sleepDebt"),
    Sri("sri"),
    Midsleep("midsleep"),
    Strain("strain"),
    Steps("steps"),
    CaloriesBurned("caloriesBurned"),
    ActiveMinutes("activeMinutes"),
    Distance("distance"),
    WorkoutMinutes("workoutMinutes"),
    PeakStrain("peakStrain"),
    Weight("weight"),
    Stress("stress"),
    SkinTemp("skinTemp"),
    RespRate("respRate"),
    SpO2("spo2");

    companion object {
        fun fromWireOrNull(key: String): MetricId? {
            val trimmed = key.trim()
            if (trimmed.isEmpty()) return null
            entries.firstOrNull {
                it.wireKey.equals(trimmed, ignoreCase = true) ||
                    it.name.equals(trimmed, ignoreCase = true)
            }?.let { return it }
            return when (trimmed.lowercase(Locale.US)) {
                "recovery" -> Charge
                "resting_hr", "restinghr" -> RestingHr
                "sleep_total_min" -> SleepMinutes
                "sleep_efficiency" -> SleepEfficiency
                "skin_temp", "skintemp", "skin" -> SkinTemp
                "resp_rate", "resprate", "respiratory_rate", "resp" -> RespRate
                else -> null
            }
        }

        fun fromWire(key: String): MetricId = fromWireOrNull(key) ?: Charge
    }
}
