package com.noop.ui.trends

import com.noop.analytics.VitalBands
import com.noop.data.DailyMetric
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.TestVitalBandsOracle
import com.noop.ui.recovery.VitalBandsBridge
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate

/**
 * Pure JVM test shim preserving synchronous `buildHealthMonitorBulletMap(...)` for Robolectric /
 * unit tests that run without native `CoreRuntime`. Production code uses `loadHealthMonitorBulletMapFromCore`.
 */
internal fun buildHealthMonitorBulletMap(
    days: List<DailyMetric>,
    selectedDate: LocalDate,
    vitals: List<Vital>,
    spo2State: Spo2HonestyGuard.Spo2NightState,
    hcSpo2ByDay: Map<String, Double> = emptyMap(),
): Map<String, VitalBandsBridge.VitalBulletBounds?> {
    val parsedDays = days.mapNotNull { dm -> runCatching { LocalDate.parse(dm.day) }.getOrNull()?.let { it to dm } }.sortedBy { it.first }
    val out = LinkedHashMap<String, VitalBandsBridge.VitalBulletBounds?>(vitals.size)
    for (v in vitals) {
        val metric = GooseMetricKey.fromVitalKey(v.key)
        val targetDay = v.readingDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: selectedDate
        val allowPlot = when (v.key) {
            "spo2" -> VitalBandsBridge.allowSpo2Plot(v.isEstimate, v.direction == VitalDirection.NO_DATA, spo2State)
            else -> !v.isEstimate && v.direction != VitalDirection.NO_DATA
        }
        val history: List<Pair<LocalDate, Double>> = when (v.key) {
            "hrv" -> parsedDays.mapNotNull { (d, dm) -> dm.avgHrv?.let { d to it } }
            "rhr" -> parsedDays.mapNotNull { (d, dm) -> dm.restingHr?.toDouble()?.let { d to it } }
            "resp" -> parsedDays.mapNotNull { (d, dm) -> dm.respRateBpm?.let { d to it } }
            "spo2" -> {
                val merged = LinkedHashMap<LocalDate, Double>()
                for ((d, dm) in parsedDays) {
                    val vPct = GooseSpo2Data.resolveDaySpo2(dm.day, dm, hcSpo2ByDay).spo2Pct
                    if (vPct != null && vPct.isFinite()) merged[d] = vPct
                }
                for ((dayIso, hcVal) in hcSpo2ByDay) {
                    val d = runCatching { LocalDate.parse(dayIso) }.getOrNull() ?: continue
                    if (hcVal.isFinite() && hcVal in 50.0..100.0 && d !in merged) merged[d] = hcVal
                }
                merged.entries.sortedBy { it.key }.map { it.key to it.value }
            }
            "skin" -> {
                val leadsAbsolute = v.value?.let { VitalBands.isAbsoluteSkinTemp(it) } == true
                parsedDays.mapNotNull { (d, dm) ->
                    val raw = if (leadsAbsolute) dm.skinTempC ?: dm.skinTempDevC?.takeIf { VitalBands.isAbsoluteSkinTemp(it) } else dm.skinTempDevC
                    raw?.let { d to it }
                }
            }
            else -> emptyList()
        }
        out[v.key] = TestVitalBandsOracle.evaluateBulletForDay(metric, history, targetDay, v.value, allowPlot)
    }
    return out
}
