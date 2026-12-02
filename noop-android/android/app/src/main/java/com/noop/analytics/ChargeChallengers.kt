package com.noop.analytics

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Isolated shadow challengers for Charge evaluation (W5.4, #68).
 * Strictly shadow-only: never modifies headline `dailyMetric.recovery`.
 * Pure Kotlin twin of `StrandAnalytics/ChargeChallengers.swift`.
 */
data class ChallengerNightInput(
    val day: String,
    val hrvMs: Double? = null,
    val rhrBpm: Double? = null,
    val respBpm: Double? = null,
    val isFever: Boolean = false,
)

data class ChallengerTodayInput(
    val hrvMs: Double? = null,
    val rhrBpm: Double? = null,
    val respBpm: Double? = null,
    val restQuality: Double? = null,
    val skinTempDevC: Double? = null,
)

enum class ChallengerBand(val code: Int, val wire: String) {
    BELOW(-1, "below"),
    WITHIN(0, "within"),
    ABOVE(1, "above"),
}

data class LnRmssd7v60Result(
    val available: Boolean,
    val reason: String?,
    val n7: Int,
    val n60: Int,
    val m7: Double?,
    val m60: Double?,
    val sd60: Double?,
    val lowerEdge: Double?,
    val upperEdge: Double?,
    val z: Double?,
    val band: ChallengerBand?,
) {
    val displayM7Ms: Double? get() = m7?.let(::exp)
    val displayLowerMs: Double? get() = lowerEdge?.let(::exp)
    val displayUpperMs: Double? get() = upperEdge?.let(::exp)

    val summary: ChargeChallengerSummary.LnRmssd7v60?
        get() = if (available && z != null && band != null && m7 != null && m60 != null && sd60 != null) {
            ChargeChallengerSummary.LnRmssd7v60(z, band.wire, band.code, n7, n60, m7, m60, sd60)
        } else null
}

data class MadDeadzoneResult(
    val available: Boolean,
    val reason: String?,
    val nHrv: Int,
    val nRhr: Int,
    val nResp: Int,
    val hrvMedian: Double?,
    val hrvMad: Double?,
    val hrvSigma: Double?,
    val rawHrvZ: Double?,
    val dzHrvZ: Double?,
    val compositeZ: Double?,
    val shadowScore: Double?,
    val displayInt: Int?,
    val band: String?,
    val discordanceCapApplied: Boolean,
) {
    val summary: ChargeChallengerSummary.MadDeadzone?
        get() = if (available && compositeZ != null && shadowScore != null) {
            ChargeChallengerSummary.MadDeadzone(compositeZ, shadowScore, nHrv, nRhr, nResp)
        } else null
}

object ChargeChallengers {
    const val A_SHORT_WINDOW_DAYS: Int = 7
    const val A_LONG_WINDOW_DAYS: Int = 60
    const val A_MIN_N7: Int = 4
    const val A_MIN_N60: Int = 14
    const val A_SD_FLOOR_LN: Double = 0.08
    const val A_SWC_K: Double = 0.5

    const val B_WINDOW_DAYS: Int = 60
    const val B_MIN_N: Int = 14
    const val B_MAD_TO_SIGMA: Double = 1.4826
    const val B_FLOOR_HRV_LN: Double = 0.12
    const val B_FLOOR_RHR_BPM: Double = 2.0
    const val B_FLOOR_RESP_BPM: Double = 0.6
    const val B_DEAD_ZONE_WIDTH: Double = 0.25

    fun deadZone(z: Double, width: Double = B_DEAD_ZONE_WIDTH): Double {
        val mag = abs(z) - width
        if (mag <= 0.0) return 0.0
        return if (z > 0.0) mag else -mag
    }

    fun median(values: List<Double>): Double =
        requireNotNull(StatsMath.median(values)) { "values must not be empty" }

    data class RobustStats(val median: Double, val mad: Double, val sigma: Double)

    fun medianMadSigma(values: List<Double>, floor: Double): RobustStats {
        val m = median(values)
        val mad = median(values.map { abs(it - m) })
        val sigma = max(B_MAD_TO_SIGMA * mad, floor)
        return RobustStats(m, mad, sigma)
    }

    fun lnRmssd7v60(
        day: String,
        priorNights: List<ChallengerNightInput>,
        constants: ChargeModelConstants = ChargeModelConstants.V1,
    ): LnRmssd7v60Result {
        val targetDayNum = ChargeProvenanceKeys.isoEpochDay(day)
            ?: return LnRmssd7v60Result(false, "invalid_day", 0, 0, null, null, null, null, null, null, null)

        val byDayNum = HashMap<Int, ChallengerNightInput>()
        for (n in priorNights) {
            val d = ChargeProvenanceKeys.isoEpochDay(n.day) ?: continue
            if (d >= targetDayNum - A_LONG_WINDOW_DAYS && d < targetDayNum) {
                byDayNum[d] = n
            }
        }

        val w7 = mutableListOf<Double>()
        val w60 = mutableListOf<Double>()
        for (d in byDayNum.keys.sorted()) {
            val n = byDayNum[d]!!
            val hrv = n.hrvMs
            if (n.isFever || hrv == null || !hrv.isFinite() || hrv < constants.hrvMinMs || hrv > constants.hrvMaxMs) {
                continue
            }
            val lnVal = ln(hrv)
            w60 += lnVal
            if (d >= targetDayNum - A_SHORT_WINDOW_DAYS) {
                w7 += lnVal
            }
        }

        val n7 = w7.size
        val n60 = w60.size
        if (n7 < A_MIN_N7 || n60 < A_MIN_N60) {
            return LnRmssd7v60Result(false, "shadow_insufficient_history", n7, n60, null, null, null, null, null, null, null)
        }

        val m7 = w7.sum() / n7.toDouble()
        val m60 = w60.sum() / n60.toDouble()
        val sumSq = w60.fold(0.0) { acc, x -> acc + (x - m60) * (x - m60) }
        val sampleSd = sqrt(sumSq / (n60 - 1).toDouble())
        val sd60 = max(A_SD_FLOOR_LN, sampleSd)
        val lowerEdge = m60 - A_SWC_K * sd60
        val upperEdge = m60 + A_SWC_K * sd60
        val band = when {
            m7 > upperEdge -> ChallengerBand.ABOVE
            m7 < lowerEdge -> ChallengerBand.BELOW
            else -> ChallengerBand.WITHIN
        }
        val z = (m7 - m60) / sd60
        return LnRmssd7v60Result(true, null, n7, n60, m7, m60, sd60, lowerEdge, upperEdge, z, band)
    }

    fun madDeadzone(
        day: String,
        priorNights: List<ChallengerNightInput>,
        today: ChallengerTodayInput,
        constants: ChargeModelConstants = ChargeModelConstants.V1,
    ): MadDeadzoneResult {
        val targetDayNum = ChargeProvenanceKeys.isoEpochDay(day)
            ?: return unavailableB("invalid_day", 0, 0, 0)

        val byDayNum = HashMap<Int, ChallengerNightInput>()
        for (n in priorNights) {
            val d = ChargeProvenanceKeys.isoEpochDay(n.day) ?: continue
            if (d >= targetDayNum - B_WINDOW_DAYS && d < targetDayNum) {
                byDayNum[d] = n
            }
        }

        val hrvLnVals = mutableListOf<Double>()
        val rhrVals = mutableListOf<Double>()
        val respVals = mutableListOf<Double>()

        for (d in byDayNum.keys.sorted()) {
            val n = byDayNum[d]!!
            if (n.isFever) continue
            n.hrvMs?.let { h ->
                if (h.isFinite() && h in constants.hrvMinMs..constants.hrvMaxMs) hrvLnVals += ln(h)
            }
            n.rhrBpm?.let { r ->
                if (r.isFinite() && r in constants.rhrMinBpm..constants.rhrMaxBpm) rhrVals += r
            }
            n.respBpm?.let { resp ->
                if (resp.isFinite() && resp in constants.respMinBpm..constants.respMaxBpm) respVals += resp
            }
        }

        val nHrv = hrvLnVals.size
        val nRhr = rhrVals.size
        val nResp = respVals.size

        val todayHrv = today.hrvMs
        val todayRhr = today.rhrBpm
        if (todayHrv == null || !todayHrv.isFinite() || todayHrv !in constants.hrvMinMs..constants.hrvMaxMs ||
            todayRhr == null || !todayRhr.isFinite() || todayRhr !in constants.rhrMinBpm..constants.rhrMaxBpm
        ) {
            return unavailableB("invalid_or_missing_input", nHrv, nRhr, nResp)
        }
        if (nHrv < B_MIN_N) {
            return unavailableB("shadow_insufficient_history", nHrv, nRhr, nResp)
        }

        val hrvStats = medianMadSigma(hrvLnVals, B_FLOOR_HRV_LN)
        val rawHrvZ = (ln(todayHrv) - hrvStats.median) / hrvStats.sigma
        val dzHrvZ = deadZone(rawHrvZ)
        val satHrvZ = ChargeModel.saturateZ(dzHrvZ, constants.tanhCap)

        var weightedSum = satHrvZ * constants.wHrv
        var totalWeight = constants.wHrv

        var rawRhrZ: Double? = null
        if (nRhr >= B_MIN_N) {
            val rhrStats = medianMadSigma(rhrVals, B_FLOOR_RHR_BPM)
            val rz = (rhrStats.median - todayRhr) / rhrStats.sigma
            rawRhrZ = rz
            weightedSum += ChargeModel.saturateZ(deadZone(rz), constants.tanhCap) * constants.wRhr
            totalWeight += constants.wRhr
        }

        val todayResp = today.respBpm
        if (nResp >= B_MIN_N && todayResp != null && todayResp.isFinite() &&
            todayResp in constants.respMinBpm..constants.respMaxBpm
        ) {
            val respStats = medianMadSigma(respVals, B_FLOOR_RESP_BPM)
            val rz = (respStats.median - todayResp) / respStats.sigma
            weightedSum += ChargeModel.saturateZ(deadZone(rz), constants.tanhCap) * constants.wResp
            totalWeight += constants.wResp
        }

        val todayRest = today.restQuality
        if (todayRest != null && todayRest.isFinite() && todayRest in constants.restMin..constants.restMax) {
            val z = (todayRest - constants.restCenter) / constants.restScale
            weightedSum += ChargeModel.saturateZ(z, constants.tanhCap) * constants.wRest
            totalWeight += constants.wRest
        }

        val todaySkin = today.skinTempDevC
        if (todaySkin != null && todaySkin.isFinite() && todaySkin in constants.skinDevMinC..constants.skinDevMaxC) {
            val z = -abs(todaySkin) / constants.skinScaleC
            weightedSum += ChargeModel.saturateZ(z, constants.tanhCap) * constants.wSkin
            totalWeight += constants.wSkin
        }

        val compositeZ = weightedSum / totalWeight
        val preCap = ChargeModel.logisticScore(compositeZ, constants.logisticK, constants.logisticZ0)
        val discordancePred = rawRhrZ != null && rawRhrZ <= constants.discordanceRhrZ && rawHrvZ > constants.discordanceHrvZ
        val shadowScore = if (discordancePred) min(preCap, constants.discordanceCap) else preCap
        val capApplied = discordancePred && preCap > constants.discordanceCap

        return MadDeadzoneResult(
            available = true,
            reason = null,
            nHrv = nHrv,
            nRhr = nRhr,
            nResp = nResp,
            hrvMedian = hrvStats.median,
            hrvMad = hrvStats.mad,
            hrvSigma = hrvStats.sigma,
            rawHrvZ = rawHrvZ,
            dzHrvZ = dzHrvZ,
            compositeZ = compositeZ,
            shadowScore = shadowScore,
            displayInt = ChargeModel.roundHalfAway(shadowScore),
            band = ChargeModel.band(shadowScore, constants),
            discordanceCapApplied = capApplied,
        )
    }

    private fun unavailableB(reason: String, nHrv: Int, nRhr: Int, nResp: Int) = MadDeadzoneResult(
        available = false,
        reason = reason,
        nHrv = nHrv,
        nRhr = nRhr,
        nResp = nResp,
        hrvMedian = null,
        hrvMad = null,
        hrvSigma = null,
        rawHrvZ = null,
        dzHrvZ = null,
        compositeZ = null,
        shadowScore = null,
        displayInt = null,
        band = null,
        discordanceCapApplied = false,
    )
}
