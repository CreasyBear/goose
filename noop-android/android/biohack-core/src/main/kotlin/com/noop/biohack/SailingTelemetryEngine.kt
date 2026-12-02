package com.noop.biohack

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Single 1 Hz (or high-frequency) heart-rate & optional R-R interval sample from strap telemetry.
 */
data class HrRrSample(
    val timestampSec: Long,
    val bpm: Double,
    val rrMs: Double? = null,
)

/**
 * Optional GPX track point synced alongside on-water HR telemetry.
 */
data class GpxTrackPoint(
    val timestampSec: Long,
    val lat: Double,
    val lon: Double,
    val speedKnots: Double? = null,
)

/**
 * Discrete anaerobic Z4–Z5 sailing maneuver burst (tack, gybe, mark rounding, winch grind).
 */
data class TackBurstEvent(
    val startSec: Long,
    val endSec: Long,
    val durationSec: Long,
    val peakHr: Double,
    val avgHr: Double,
)

enum class CardiacDriftSeverity(val label: String) {
    LOW("STABLE"),
    MODERATE("DRIFTING"),
    HIGH("HIGH DRIFT"),
}

enum class AcwrBand(val label: String) {
    CALIBRATING("CALIBRATING"),
    UNDERLOAD("FRESH"),
    SWEET_SPOT("OPTIMAL"),
    CAUTION("HIGH LOAD"),
    OVERREACH("OVERREACH"),
}

data class SailingSessionReport(
    val sessionId: String,
    val title: String,
    val startedAtSec: Long,
    val durationSec: Long,
    val avgHr: Double,
    val peakHr: Double,
    val zoneMinutes: Map<Int, Double>,
    val isometricZ1Z2BasePct: Double,
    val anaerobicZ4Z5Pct: Double,
    val tackBursts: List<TackBurstEvent>,
    val peakBurstHr: Double?,
    val firstWindowBaselineHr: Double,
    val finalWindowBaselineHr: Double,
    val cardiacDriftPct: Double,
    val driftSeverity: CardiacDriftSeverity,
    val estimatedFluidLossLiters: Double,
    val estimatedSodiumLossMg: Double,
    val sessionLoadScore: Double,
    val acuteLoad7d: Double?,
    val chronicLoad28d: Double?,
    val acwr: Double?,
    val acwrBand: AcwrBand,
    val distanceNm: Double?,
    val avgSpeedKnots: Double?,
    val maxSpeedKnots: Double?,
) {
    val durationMinutes: Double get() = durationSec / 60.0
    val tackBurstCount: Int get() = tackBursts.size
}

/**
 * Purpose-built on-water sailing physiology analyzer.
 *
 * Unlike generic running/cycling models, sailing combines multi-hour sub-maximal isometric
 * hiking/helm stabilization (Z1–Z2 base) punctuated by intense anaerobic Z4–Z5 tack/gybe/grind
 * bursts, thermal/wind-dehydration cardiac drift across multi-hour legs, and cumulative regatta
 * load (ACWR).
 */
object SailingTelemetryEngine {

    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val METERS_PER_NAUTICAL_MILE = 1852.0
    private const val MPS_TO_KNOTS = 1.9438444924406

    /**
     * Analyzes 1 Hz HR/R-R telemetry + optional GPX track for a sailing session.
     *
     * @param hrSamples Chronological (or unsorted) HR samples.
     * @param gpxPoints Optional GPX track points for distance/speed context.
     * @param maxHr Athlete max HR (bpm) for Karvonen/WHOOP zone boundaries.
     * @param ambientTempC On-water air temperature (°C) scaling sweat & sodium debt.
     * @param sodiumMgPerLiter Personal sweat sodium concentration (mg/L, typical 800–1100 mg/L).
     * @param priorDailyLoads Chronological daily load scores for prior days (up to 27 days);
     *   today's computed [SailingSessionReport.sessionLoadScore] is appended to evaluate 7d/28d ACWR.
     */
    fun analyze(
        sessionId: String,
        title: String,
        hrSamples: List<HrRrSample>,
        gpxPoints: List<GpxTrackPoint> = emptyList(),
        maxHr: Int = 190,
        ambientTempC: Double = 24.0,
        sodiumMgPerLiter: Double = 900.0,
        priorDailyLoads: List<Double> = emptyList(),
        minBurstDurationSec: Long = 5L,
        burstMergeGapSec: Long = 10L,
    ): SailingSessionReport {
        require(hrSamples.size >= 2) { "At least 2 HR samples are required to analyze a sailing session" }
        val safeMaxHr = maxHr.coerceIn(130, 220).toDouble()
        val sorted = hrSamples.sortedBy { it.timestampSec }
        val startedAt = sorted.first().timestampSec
        val endedAt = sorted.last().timestampSec
        val durationSec = (endedAt - startedAt).coerceAtLeast(1L)

        val avgHr = sorted.map { it.bpm }.average()
        val peakHr = sorted.maxOf { it.bpm }

        // 1. Zone time accounting (Z1: 50-60%, Z2: 60-70%, Z3: 70-80%, Z4: 80-90%, Z5: >=90%)
        val zoneSec = DoubleArray(6) // index 0 = below Z1, 1..5 = Z1..Z5
        var totalSampledSec = 0.0
        for (i in sorted.indices) {
            val stepSec = if (i + 1 < sorted.size) {
                (sorted[i + 1].timestampSec - sorted[i].timestampSec).toDouble().coerceIn(0.5, 10.0)
            } else {
                1.0
            }
            val z = zoneForBpm(sorted[i].bpm, safeMaxHr)
            zoneSec[z] += stepSec
            totalSampledSec += stepSec
        }
        val zoneMinutes = (1..5).associateWith { z -> zoneSec[z] / 60.0 }
        val safeTotal = totalSampledSec.coerceAtLeast(1.0)
        val isometricBasePct = ((zoneSec[1] + zoneSec[2]) / safeTotal) * 100.0
        val anaerobicPct = ((zoneSec[4] + zoneSec[5]) / safeTotal) * 100.0

        // 2. Anaerobic Z4–Z5 tack/gybe/grind burst detector
        val bursts = detectTackBursts(
            sorted = sorted,
            burstThresholdBpm = safeMaxHr * 0.80,
            minBurstDurationSec = minBurstDurationSec,
            mergeGapSec = burstMergeGapSec,
        )
        val peakBurstHr = bursts.maxOfOrNull { it.peakHr }

        // 3. Multi-hour Cardiac Drift % (final hour vs first hour at comparable sub-burst effort)
        val windowSec = if (durationSec >= 7200L) 3600L else (durationSec / 3L).coerceAtLeast(60L)
        val burstThreshold = safeMaxHr * 0.80
        val firstWindow = sorted.filter { it.timestampSec <= startedAt + windowSec }
        val finalWindow = sorted.filter { it.timestampSec >= endedAt - windowSec }

        val firstSteady = firstWindow.filter { it.bpm < burstThreshold }.ifEmpty { firstWindow }
        val finalSteady = finalWindow.filter { it.bpm < burstThreshold }.ifEmpty { finalWindow }

        val firstHr = firstSteady.map { it.bpm }.average()
        val finalHr = finalSteady.map { it.bpm }.average()
        val cardiacDriftPct = if (firstHr > 0.0) ((finalHr - firstHr) / firstHr) * 100.0 else 0.0
        val driftSeverity = when {
            cardiacDriftPct >= 10.0 -> CardiacDriftSeverity.HIGH
            cardiacDriftPct >= 5.0 -> CardiacDriftSeverity.MODERATE
            else -> CardiacDriftSeverity.LOW
        }

        // 4. Electrolyte & Hydration Debt estimation
        val durationHours = durationSec / 3600.0
        val intensityRatio = (avgHr / safeMaxHr).coerceIn(0.45, 0.95)
        val tempBonusLPerHr = ((ambientTempC - 18.0).coerceAtLeast(0.0)) * 0.03
        val sweatRateLPerHr = (0.55 + (intensityRatio - 0.50).coerceAtLeast(0.0) * 1.1 + tempBonusLPerHr)
            .coerceIn(0.4, 2.2)
        val fluidLossLiters = sweatRateLPerHr * durationHours
        val sodiumLossMg = fluidLossLiters * sodiumMgPerLiter.coerceIn(400.0, 2000.0)

        // 5. Session sailing load + ACWR (7-day acute vs 28-day chronic)
        val zoneLoad =
            zoneMinutes.getValue(1) * 0.5 +
                zoneMinutes.getValue(2) * 1.0 +
                zoneMinutes.getValue(3) * 1.8 +
                zoneMinutes.getValue(4) * 3.0 +
                zoneMinutes.getValue(5) * 4.5
        val burstImpulse = bursts.size * 2.5
        val sessionLoad = zoneLoad + burstImpulse

        val allLoads = priorDailyLoads + sessionLoad
        val acute7d = if (allLoads.size >= 3) allLoads.takeLast(7).average() else null
        val chronic28d = if (allLoads.size >= 7) allLoads.takeLast(28).average() else null
        val acwr = if (acute7d != null && chronic28d != null && chronic28d > 0.0) {
            acute7d / chronic28d
        } else null
        val acwrBand = when {
            acwr == null -> AcwrBand.CALIBRATING
            acwr < 0.8 -> AcwrBand.UNDERLOAD
            acwr <= 1.3 -> AcwrBand.SWEET_SPOT
            acwr <= 1.5 -> AcwrBand.CAUTION
            else -> AcwrBand.OVERREACH
        }

        // 6. Optional GPX distance & speed analytics
        val (distNm, avgKnots, maxKnots) = analyzeGpx(gpxPoints)

        return SailingSessionReport(
            sessionId = sessionId,
            title = title,
            startedAtSec = startedAt,
            durationSec = durationSec,
            avgHr = avgHr,
            peakHr = peakHr,
            zoneMinutes = zoneMinutes,
            isometricZ1Z2BasePct = isometricBasePct,
            anaerobicZ4Z5Pct = anaerobicPct,
            tackBursts = bursts,
            peakBurstHr = peakBurstHr,
            firstWindowBaselineHr = firstHr,
            finalWindowBaselineHr = finalHr,
            cardiacDriftPct = cardiacDriftPct,
            driftSeverity = driftSeverity,
            estimatedFluidLossLiters = fluidLossLiters,
            estimatedSodiumLossMg = sodiumLossMg,
            sessionLoadScore = sessionLoad,
            acuteLoad7d = acute7d,
            chronicLoad28d = chronic28d,
            acwr = acwr,
            acwrBand = acwrBand,
            distanceNm = distNm,
            avgSpeedKnots = avgKnots,
            maxSpeedKnots = maxKnots,
        )
    }

    /**
     * Parses minimal GPX `<trkpt lat="..." lon="...">` XML locally (zero network).
     */
    internal fun parseGpxTrack(gpxXml: String): List<GpxTrackPoint> {
        val trkptRegex = Regex(
            """<trkpt\s+[^>]*lat=["']([^"']+)["'][^>]*lon=["']([^"']+)["'][^>]*>(.*?)</trkpt>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val timeRegex = Regex("""<time>([^<]+)</time>""", RegexOption.IGNORE_CASE)
        val speedRegex = Regex("""<speed>([^<]+)</speed>""", RegexOption.IGNORE_CASE)

        val out = mutableListOf<GpxTrackPoint>()
        var syntheticSec = 0L
        for (match in trkptRegex.findAll(gpxXml)) {
            val lat = match.groupValues[1].toDoubleOrNull() ?: continue
            val lon = match.groupValues[2].toDoubleOrNull() ?: continue
            val inner = match.groupValues[3]
            val ts = timeRegex.find(inner)?.groupValues?.get(1)?.trim()?.let { raw ->
                runCatching { java.time.Instant.parse(raw).epochSecond }.getOrNull()
            } ?: syntheticSec.also { syntheticSec += 1L }
            val speedKnots = speedRegex.find(inner)?.groupValues?.get(1)?.toDoubleOrNull()?.let { mps ->
                mps * MPS_TO_KNOTS
            }
            out.add(GpxTrackPoint(ts, lat, lon, speedKnots))
        }
        return out.sortedBy { it.timestampSec }
    }

    internal fun zoneForBpm(bpm: Double, maxHr: Double): Int {
        val pct = (bpm / maxHr) * 100.0
        return when {
            pct >= 90.0 -> 5
            pct >= 80.0 -> 4
            pct >= 70.0 -> 3
            pct >= 60.0 -> 2
            pct >= 50.0 -> 1
            else -> 0
        }
    }

    private fun detectTackBursts(
        sorted: List<HrRrSample>,
        burstThresholdBpm: Double,
        minBurstDurationSec: Long,
        mergeGapSec: Long,
    ): List<TackBurstEvent> {
        val rawSegments = mutableListOf<MutableList<HrRrSample>>()
        var current: MutableList<HrRrSample>? = null

        for (sample in sorted) {
            if (sample.bpm >= burstThresholdBpm) {
                if (current == null) {
                    current = mutableListOf(sample)
                } else {
                    current.add(sample)
                }
            } else if (current != null) {
                val gap = sample.timestampSec - current.last().timestampSec
                if (gap > mergeGapSec) {
                    rawSegments.add(current)
                    current = null
                }
            }
        }
        if (current != null) rawSegments.add(current)

        return rawSegments.mapNotNull { seg ->
            val start = seg.first().timestampSec
            val end = seg.last().timestampSec
            val dur = (end - start).coerceAtLeast(1L)
            if (dur < minBurstDurationSec) null
            else TackBurstEvent(
                startSec = start,
                endSec = end,
                durationSec = dur,
                peakHr = seg.maxOf { it.bpm },
                avgHr = seg.map { it.bpm }.average(),
            )
        }
    }

    private fun analyzeGpx(points: List<GpxTrackPoint>): Triple<Double?, Double?, Double?> {
        if (points.size < 2) return Triple(null, null, null)
        val sorted = points.sortedBy { it.timestampSec }
        var totalMeters = 0.0
        val speeds = mutableListOf<Double>()

        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val curr = sorted[i]
            val distM = haversineMeters(prev.lat, prev.lon, curr.lat, curr.lon)
            totalMeters += distM
            val explicitKnots = curr.speedKnots
            if (explicitKnots != null) {
                speeds.add(explicitKnots)
            } else {
                val dt = (curr.timestampSec - prev.timestampSec).toDouble()
                if (dt > 0.0) {
                    speeds.add((distM / dt) * MPS_TO_KNOTS)
                }
            }
        }
        val distNm = totalMeters / METERS_PER_NAUTICAL_MILE
        val avgKnots = speeds.takeIf { it.isNotEmpty() }?.average()
        val maxKnots = speeds.maxOrNull()
        return Triple(distNm, avgKnots, maxKnots)
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    fun formatDurationHm(durationSec: Long): String {
        val mins = (durationSec / 60.0).roundToInt()
        val h = mins / 60
        val m = mins % 60
        return if (h > 0) "${h}h ${m.toString().padStart(2, '0')}m" else "${m}m"
    }
}
