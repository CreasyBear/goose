package com.noop.analytics

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * Frozen versioned Recovery/Charge model contract (W5.4, #68).
 * Pure, database-free Kotlin twin of `StrandAnalytics/ChargeModel.swift`.
 */
enum class BaselineDomain(val wire: String, val storageCode: Int) {
    LINEAR("linear", 0),
    LN_MS("ln", 1);

    companion object {
        fun fromStorageCode(code: Int): BaselineDomain = if (code == 1) LN_MS else LINEAR
        fun fromWire(wire: String): BaselineDomain = if (wire == "ln") LN_MS else LINEAR
    }
}

enum class BaselineStatusCode(val storageCode: Int, val wire: String) {
    CALIBRATING(0, "calibrating"),
    PROVISIONAL(1, "provisional"),
    TRUSTED(2, "trusted"),
    STALE(3, "stale");

    val usable: Boolean
        get() = this == PROVISIONAL || this == TRUSTED

    companion object {
        fun fromStorageCode(code: Int): BaselineStatusCode =
            entries.firstOrNull { it.storageCode == code } ?: CALIBRATING

        fun fromWire(wire: String): BaselineStatusCode =
            entries.firstOrNull { it.wire == wire } ?: CALIBRATING
    }
}

enum class TermQuality(val storageCode: Int, val wire: String) {
    ABSENT(0, "absent"),
    MEASURED(1, "measured"),
    ESTIMATED_RR(2, "estimated_rr"),
    ESTIMATED_STAGES(3, "estimated_stages"),
    NO_BASELINE(4, "no_baseline"),
    REFUSED(5, "refused");

    companion object {
        fun fromStorageCode(code: Int): TermQuality =
            entries.firstOrNull { it.storageCode == code } ?: ABSENT

        fun fromWire(wire: String): TermQuality =
            entries.firstOrNull { it.wire == wire } ?: ABSENT
    }
}

enum class ChargeModelVersion(val versionId: String, val ordinalCode: Int) {
    RECOVERY_V1("recovery-v1", 1),
    RECOVERY_V2_SHADOW("recovery-v2-shadow", 2);

    val constants: ChargeModelConstants
        get() = when (this) {
            RECOVERY_V1 -> ChargeModelConstants.V1
            RECOVERY_V2_SHADOW -> ChargeModelConstants.V2_SHADOW
        }

    companion object {
        val SHIPPED_DEFAULT: ChargeModelVersion = RECOVERY_V1

        fun fromOrdinal(ordinalCode: Int): ChargeModelVersion? =
            entries.firstOrNull { it.ordinalCode == ordinalCode }

        fun fromId(versionId: String): ChargeModelVersion? =
            entries.firstOrNull { it.versionId == versionId }
    }
}

data class ChargeModelConstants(
    val versionId: String,
    val ordinal: Int,
    val wHrv: Double,
    val wRhr: Double,
    val wRest: Double,
    val wResp: Double,
    val wSkin: Double,
    val logisticK: Double,
    val logisticZ0: Double,
    val tanhCap: Double,
    val discordanceRhrZ: Double,
    val discordanceHrvZ: Double,
    val discordanceCap: Double,
    val redUpper: Double,
    val greenLower: Double,
    val restCenter: Double,
    val restScale: Double,
    val skinScaleC: Double,
    val spreadToSigma: Double,
    val minNightsSeed: Int,
    val minNightsTrust: Int,
    val windowDays: Int,
    val hrvMinMs: Double,
    val hrvMaxMs: Double,
    val rhrMinBpm: Double,
    val rhrMaxBpm: Double,
    val respMinBpm: Double,
    val respMaxBpm: Double,
    val restMin: Double,
    val restMax: Double,
    val skinDevMinC: Double,
    val skinDevMaxC: Double,
    val minHrvWindows: Int,
    val minStagingCoverage: Double,
    val maxCorrectedBeatFrac: Double,
) {
    val fingerprint: String = sha256Hex(canonicalString())

    private fun f6(v: Double): String = String.format(Locale.US, "%.6f", v)

    private fun canonicalString(): String = listOf(
        "discordanceCap=${f6(discordanceCap)}",
        "discordanceHrvZ=${f6(discordanceHrvZ)}",
        "discordanceRhrZ=${f6(discordanceRhrZ)}",
        "greenLower=${f6(greenLower)}",
        "hrvMaxMs=${f6(hrvMaxMs)}",
        "hrvMinMs=${f6(hrvMinMs)}",
        "logisticK=${f6(logisticK)}",
        "logisticZ0=${f6(logisticZ0)}",
        "maxCorrectedBeatFrac=${f6(maxCorrectedBeatFrac)}",
        "minHrvWindows=$minHrvWindows",
        "minNightsSeed=$minNightsSeed",
        "minNightsTrust=$minNightsTrust",
        "minStagingCoverage=${f6(minStagingCoverage)}",
        "ordinal=$ordinal",
        "redUpper=${f6(redUpper)}",
        "respMaxBpm=${f6(respMaxBpm)}",
        "respMinBpm=${f6(respMinBpm)}",
        "restCenter=${f6(restCenter)}",
        "restMax=${f6(restMax)}",
        "restMin=${f6(restMin)}",
        "restScale=${f6(restScale)}",
        "rhrMaxBpm=${f6(rhrMaxBpm)}",
        "rhrMinBpm=${f6(rhrMinBpm)}",
        "skinDevMaxC=${f6(skinDevMaxC)}",
        "skinDevMinC=${f6(skinDevMinC)}",
        "skinScaleC=${f6(skinScaleC)}",
        "spreadToSigma=${f6(spreadToSigma)}",
        "tanhCap=${f6(tanhCap)}",
        "versionId=$versionId",
        "wHrv=${f6(wHrv)}",
        "wResp=${f6(wResp)}",
        "wRest=${f6(wRest)}",
        "wRhr=${f6(wRhr)}",
        "wSkin=${f6(wSkin)}",
        "windowDays=$windowDays",
    ).joinToString(separator = "\n", postfix = "\n")

    companion object {
        val V1 = ChargeModelConstants(
            versionId = ChargeModelVersion.RECOVERY_V1.versionId,
            ordinal = ChargeModelVersion.RECOVERY_V1.ordinalCode,
            wHrv = 0.50,
            wRhr = 0.20,
            wRest = 0.20,
            wResp = 0.05,
            wSkin = 0.05,
            logisticK = 1.60,
            logisticZ0 = -0.20,
            tanhCap = 2.5,
            discordanceRhrZ = -2.0,
            discordanceHrvZ = 0.0,
            discordanceCap = 66.0,
            redUpper = 34.0,
            greenLower = 67.0,
            restCenter = 0.85,
            restScale = 0.12,
            skinScaleC = 1.0,
            spreadToSigma = 1.253,
            minNightsSeed = 4,
            minNightsTrust = 14,
            windowDays = 90,
            hrvMinMs = 8.0,
            hrvMaxMs = 250.0,
            rhrMinBpm = 30.0,
            rhrMaxBpm = 120.0,
            respMinBpm = 8.0,
            respMaxBpm = 25.0,
            restMin = 0.0,
            restMax = 1.0,
            skinDevMinC = -5.0,
            skinDevMaxC = 5.0,
            minHrvWindows = 5,
            minStagingCoverage = 0.80,
            maxCorrectedBeatFrac = 0.15,
        )

        val V2_SHADOW = V1.copy(
            versionId = ChargeModelVersion.RECOVERY_V2_SHADOW.versionId,
            ordinal = ChargeModelVersion.RECOVERY_V2_SHADOW.ordinalCode,
            logisticK = 1.45,
            logisticZ0 = -0.60,
        )

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            val chars = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val b = digest[i].toInt() and 0xff
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0f]
            }
            return String(chars)
        }
    }
}

data class TermBaseline(
    val mean: Double,
    val spread: Double,
    val nValid: Int,
    val nightsSinceUpdate: Int = 0,
    val status: BaselineStatusCode,
    val domain: BaselineDomain,
) {
    val usable: Boolean get() = status.usable

    val isValidContract: Boolean
        get() = mean.isFinite() && spread.isFinite() && spread > 0.0 && nValid >= 0 && nightsSinceUpdate >= 0

    fun sigma(constants: ChargeModelConstants = ChargeModelConstants.V1): Double =
        max(constants.spreadToSigma * spread, 1e-9)

    val displayMean: Double
        get() = if (domain == BaselineDomain.LN_MS) exp(mean) else mean

    fun displayPlus1Sigma(constants: ChargeModelConstants = ChargeModelConstants.V1): Double {
        val s = sigma(constants)
        return if (domain == BaselineDomain.LN_MS) exp(mean) * (exp(s) - 1.0) else s
    }
}

data class ChargeInputs(
    val hrvMs: Double?,
    val rhrBpm: Double?,
    val respBpm: Double? = null,
    val restQuality: Double? = null,
    val skinTempDevC: Double? = null,
    val hrvBaseline: TermBaseline?,
    val rhrBaseline: TermBaseline? = null,
    val respBaseline: TermBaseline? = null,
    val skinTempBaseline: TermBaseline? = null,
    val respEstimated: Boolean = false,
    val respRrCoverageFailed: Boolean = false,
    val restUsedEfficiencyFallback: Boolean = false,
)

data class ChargeTermSensitivity(
    val plus1Sigma: Double?,
    val minus1Sigma: Double?,
    val plusReason: String? = null,
    val minusReason: String? = null,
)

data class ChargeScoreResult(
    val status: Status,
    val scoreRaw: Double?,
    val preCapRaw: Double?,
    val displayInt: Int?,
    val band: String?,
    val compositeZ: Double?,
    val totalWeight: Double?,
    val discordancePredicate: Boolean,
    val discordanceCapApplied: Boolean,
    val saturationDetected: Boolean,
    val terms: List<TermResult>,
) {
    enum class Status(val wire: String) {
        SCORED("scored"),
        INVALID_INPUT("invalid_input"),
        MISSING_HRV("hrv_missing"),
        MISSING_RHR("rhr_missing"),
        HRV_BASELINE_UNUSABLE("hrv_baseline_unusable"),
    }

    data class TermResult(
        val id: String,
        val input: Double?,
        val quality: TermQuality,
        val rawZ: Double?,
        val saturatedZ: Double?,
        val nominalWeight: Double,
        val effectiveWeight: Double?,
        val included: Boolean,
        val refusalSubreason: String? = null,
    )
}

object ChargeModel {
    val TERM_ORDER: List<String> = listOf("hrv", "rhr", "rest", "resp", "skin")

    private const val SAT_ENTER_Z = 0.5
    private const val SAT_FULL_Z = 1.5
    private const val SAT_MAX_DAMP = 0.5

    fun saturateZ(z: Double, cap: Double): Double =
        if (cap > 0.0) cap * tanh(z / cap) else z

    fun logisticScore(compositeZ: Double, k: Double, z0: Double): Double {
        val raw = 100.0 / (1.0 + exp(-k * (compositeZ - z0)))
        return max(0.0, min(100.0, raw))
    }

    fun band(rawScore: Double, constants: ChargeModelConstants = ChargeModelConstants.V1): String = when {
        rawScore < constants.redUpper -> "red"
        rawScore < constants.greenLower -> "yellow"
        else -> "green"
    }

    fun roundHalfAway(x: Double): Int {
        val a = abs(x)
        val fl = floor(a)
        val rounded = if (a - fl >= 0.5) fl + 1.0 else fl
        return if (x < 0.0) -rounded.toInt() else rounded.toInt()
    }

    fun isParasympatheticSaturationActive(hrvZ: Double, rhrZ: Double?): Boolean {
        if (rhrZ == null) return false
        val hrvLow = -hrvZ
        val rhrLow = rhrZ
        if (hrvLow < SAT_ENTER_Z || rhrLow < SAT_ENTER_Z) return false
        val coupling = min(hrvLow, rhrLow)
        val s = max(0.0, min(1.0, (coupling - SAT_ENTER_Z) / (SAT_FULL_Z - SAT_ENTER_Z)))
        return SAT_MAX_DAMP * s > 0.0
    }

    fun score(
        inputs: ChargeInputs,
        constants: ChargeModelConstants = ChargeModelConstants.V1,
    ): ChargeScoreResult = scoreInternal(inputs, constants, fixedMask = null)

    fun sensitivity(
        inputs: ChargeInputs,
        constants: ChargeModelConstants = ChargeModelConstants.V1,
    ): Map<String, ChargeTermSensitivity> {
        val base = score(inputs, constants)
        if (base.status != ChargeScoreResult.Status.SCORED || base.scoreRaw == null) {
            return TERM_ORDER.associateWith {
                ChargeTermSensitivity(null, null, "unscored", "unscored")
            }
        }
        return sensitivity(inputs, constants, base.scoreRaw, base.terms.filter { it.included }.map { it.id }.toSet())
    }

    internal fun sensitivity(
        inputs: ChargeInputs,
        constants: ChargeModelConstants,
        baseRaw: Double,
        activeMask: Set<String>,
    ): Map<String, ChargeTermSensitivity> {
        val out = LinkedHashMap<String, ChargeTermSensitivity>(5)

        fun evalDelta(perturbed: ChargeInputs?, inDomain: Boolean): Pair<Double?, String?> {
            if (!inDomain || perturbed == null) return null to "outside_domain"
            val r = scoreInternal(perturbed, constants, fixedMask = activeMask)
            val raw = r.scoreRaw
            if (r.status != ChargeScoreResult.Status.SCORED || raw == null || !raw.isFinite()) {
                return null to "outside_domain"
            }
            return (raw - baseRaw) to null
        }

        for (id in TERM_ORDER) {
            if (id !in activeMask) {
                out[id] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                continue
            }
            when (id) {
                "hrv" -> {
                    val hrv = inputs.hrvMs
                    val hb = inputs.hrvBaseline
                    if (hrv == null || hb == null) {
                        out["hrv"] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                    } else {
                        val sigma = hb.sigma(constants)
                        val plusVal = if (hb.domain == BaselineDomain.LN_MS) hrv * exp(sigma) else hrv + sigma
                        val minusVal = if (hb.domain == BaselineDomain.LN_MS) hrv * exp(-sigma) else hrv - sigma
                        val (pD, pR) = evalDelta(
                            inputs.copy(hrvMs = plusVal),
                            plusVal.isFinite() && plusVal in constants.hrvMinMs..constants.hrvMaxMs,
                        )
                        val (mD, mR) = evalDelta(
                            inputs.copy(hrvMs = minusVal),
                            minusVal.isFinite() && minusVal in constants.hrvMinMs..constants.hrvMaxMs,
                        )
                        out["hrv"] = ChargeTermSensitivity(pD, mD, pR, mR)
                    }
                }
                "rhr" -> {
                    val rhr = inputs.rhrBpm
                    val rb = inputs.rhrBaseline
                    if (rhr == null || rb == null) {
                        out["rhr"] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                    } else {
                        val sigma = rb.sigma(constants)
                        val plusVal = rhr + sigma
                        val minusVal = rhr - sigma
                        val (pD, pR) = evalDelta(
                            inputs.copy(rhrBpm = plusVal),
                            plusVal.isFinite() && plusVal in constants.rhrMinBpm..constants.rhrMaxBpm,
                        )
                        val (mD, mR) = evalDelta(
                            inputs.copy(rhrBpm = minusVal),
                            minusVal.isFinite() && minusVal in constants.rhrMinBpm..constants.rhrMaxBpm,
                        )
                        out["rhr"] = ChargeTermSensitivity(pD, mD, pR, mR)
                    }
                }
                "rest" -> {
                    val rest = inputs.restQuality
                    if (rest == null) {
                        out["rest"] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                    } else {
                        val plusVal = rest + constants.restScale
                        val minusVal = rest - constants.restScale
                        val (pD, pR) = evalDelta(
                            inputs.copy(restQuality = plusVal),
                            plusVal.isFinite() && plusVal in constants.restMin..constants.restMax,
                        )
                        val (mD, mR) = evalDelta(
                            inputs.copy(restQuality = minusVal),
                            minusVal.isFinite() && minusVal in constants.restMin..constants.restMax,
                        )
                        out["rest"] = ChargeTermSensitivity(pD, mD, pR, mR)
                    }
                }
                "resp" -> {
                    val resp = inputs.respBpm
                    val rb = inputs.respBaseline
                    if (resp == null || rb == null) {
                        out["resp"] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                    } else {
                        val sigma = rb.sigma(constants)
                        val plusVal = resp + sigma
                        val minusVal = resp - sigma
                        val (pD, pR) = evalDelta(
                            inputs.copy(respBpm = plusVal),
                            plusVal.isFinite() && plusVal in constants.respMinBpm..constants.respMaxBpm,
                        )
                        val (mD, mR) = evalDelta(
                            inputs.copy(respBpm = minusVal),
                            minusVal.isFinite() && minusVal in constants.respMinBpm..constants.respMaxBpm,
                        )
                        out["resp"] = ChargeTermSensitivity(pD, mD, pR, mR)
                    }
                }
                "skin" -> {
                    val dev = inputs.skinTempDevC
                    if (dev == null) {
                        out["skin"] = ChargeTermSensitivity(null, null, "term_omitted", "term_omitted")
                    } else {
                        val plusVal = dev + constants.skinScaleC
                        val minusVal = dev - constants.skinScaleC
                        val (pD, pR) = evalDelta(
                            inputs.copy(skinTempDevC = plusVal),
                            plusVal.isFinite() && plusVal in constants.skinDevMinC..constants.skinDevMaxC,
                        )
                        val (mD, mR) = evalDelta(
                            inputs.copy(skinTempDevC = minusVal),
                            minusVal.isFinite() && minusVal in constants.skinDevMinC..constants.skinDevMaxC,
                        )
                        out["skin"] = ChargeTermSensitivity(pD, mD, pR, mR)
                    }
                }
            }
        }
        return out
    }

    private fun scoreInternal(
        inputs: ChargeInputs,
        constants: ChargeModelConstants,
        fixedMask: Set<String>?,
    ): ChargeScoreResult {
        inputs.hrvMs?.let { h ->
            if (!h.isFinite() || h < constants.hrvMinMs || h > constants.hrvMaxMs) {
                return unscored(ChargeScoreResult.Status.INVALID_INPUT, inputs, constants)
            }
        }
        inputs.rhrBpm?.let { r ->
            if (!r.isFinite() || r < constants.rhrMinBpm || r > constants.rhrMaxBpm) {
                return unscored(ChargeScoreResult.Status.INVALID_INPUT, inputs, constants)
            }
        }
        inputs.hrvBaseline?.let { hb ->
            if (!hb.isValidContract) {
                return unscored(ChargeScoreResult.Status.INVALID_INPUT, inputs, constants)
            }
        }

        val hrvMs = inputs.hrvMs ?: return unscored(ChargeScoreResult.Status.MISSING_HRV, inputs, constants)
        val rhrBpm = inputs.rhrBpm ?: return unscored(ChargeScoreResult.Status.MISSING_RHR, inputs, constants)
        val hrvBase = inputs.hrvBaseline
        if (hrvBase == null || !hrvBase.usable) {
            return unscored(ChargeScoreResult.Status.HRV_BASELINE_UNUSABLE, inputs, constants)
        }

        val hrvObs = if (hrvBase.domain == BaselineDomain.LN_MS) ln(hrvMs) else hrvMs
        val rawHrvZ = (hrvObs - hrvBase.mean) / hrvBase.sigma(constants)
        if (!rawHrvZ.isFinite()) return unscored(ChargeScoreResult.Status.INVALID_INPUT, inputs, constants)
        val satHrvZ = saturateZ(rawHrvZ, constants.tanhCap)

        var rawRhrZ: Double? = null
        var satRhrZ: Double? = null
        var rhrSubreason: String? = null
        val rhrQuality: TermQuality
        val allowRhr = fixedMask == null || "rhr" in fixedMask
        if (allowRhr && inputs.rhrBaseline != null) {
            val rb = inputs.rhrBaseline
            if (!rb.isValidContract || rb.domain != BaselineDomain.LINEAR) {
                rhrQuality = TermQuality.REFUSED
                rhrSubreason = "invalid_baseline"
            } else if (!rb.usable) {
                rhrQuality = TermQuality.NO_BASELINE
            } else {
                val z = (rb.mean - rhrBpm) / rb.sigma(constants)
                rawRhrZ = z.takeIf { it.isFinite() }
                satRhrZ = rawRhrZ?.let { saturateZ(it, constants.tanhCap) }
                rhrQuality = if (z.isFinite()) TermQuality.MEASURED else TermQuality.REFUSED
                if (!z.isFinite()) rhrSubreason = "invalid_baseline"
            }
        } else {
            rhrQuality = TermQuality.NO_BASELINE
        }

        var rawRestZ: Double? = null
        var satRestZ: Double? = null
        var restSubreason: String? = null
        val restQualityCode: TermQuality
        val allowRest = fixedMask == null || "rest" in fixedMask
        if (!allowRest || inputs.restQuality == null) {
            restQualityCode = TermQuality.ABSENT
        } else {
            val sp = inputs.restQuality
            if (!sp.isFinite() || sp < constants.restMin || sp > constants.restMax) {
                restQualityCode = TermQuality.REFUSED
                restSubreason = "out_of_bounds"
            } else {
                val z = (sp - constants.restCenter) / constants.restScale
                rawRestZ = z
                satRestZ = saturateZ(z, constants.tanhCap)
                restQualityCode = TermQuality.ESTIMATED_STAGES
            }
        }

        var rawRespZ: Double? = null
        var satRespZ: Double? = null
        var respSubreason: String? = null
        val respQualityCode: TermQuality
        val allowResp = fixedMask == null || "resp" in fixedMask
        if (!allowResp || inputs.respBpm == null) {
            respQualityCode = TermQuality.ABSENT
        } else {
            val r = inputs.respBpm
            if (!r.isFinite() || r < constants.respMinBpm || r > constants.respMaxBpm) {
                respQualityCode = TermQuality.REFUSED
                respSubreason = "out_of_bounds"
            } else if (inputs.respRrCoverageFailed) {
                respQualityCode = TermQuality.REFUSED
                respSubreason = "rr_coverage_failed"
            } else if (inputs.respBaseline != null) {
                val rb = inputs.respBaseline
                if (!rb.isValidContract || rb.domain != BaselineDomain.LINEAR) {
                    respQualityCode = TermQuality.REFUSED
                    respSubreason = "invalid_baseline"
                } else if (!rb.usable) {
                    respQualityCode = TermQuality.NO_BASELINE
                } else {
                    val z = (rb.mean - r) / rb.sigma(constants)
                    rawRespZ = z.takeIf { it.isFinite() }
                    satRespZ = rawRespZ?.let { saturateZ(it, constants.tanhCap) }
                    respQualityCode = when {
                        !z.isFinite() -> TermQuality.REFUSED
                        inputs.respEstimated -> TermQuality.ESTIMATED_RR
                        else -> TermQuality.MEASURED
                    }
                    if (!z.isFinite()) respSubreason = "invalid_baseline"
                }
            } else {
                respQualityCode = TermQuality.NO_BASELINE
            }
        }

        var rawSkinZ: Double? = null
        var satSkinZ: Double? = null
        var skinSubreason: String? = null
        val skinQualityCode: TermQuality
        val allowSkin = fixedMask == null || "skin" in fixedMask
        if (!allowSkin || inputs.skinTempDevC == null) {
            skinQualityCode = TermQuality.ABSENT
        } else {
            val dev = inputs.skinTempDevC
            if (!dev.isFinite() || dev < constants.skinDevMinC || dev > constants.skinDevMaxC) {
                skinQualityCode = TermQuality.REFUSED
                skinSubreason = "out_of_bounds"
            } else {
                val z = -abs(dev) / constants.skinScaleC
                rawSkinZ = z
                satSkinZ = saturateZ(z, constants.tanhCap)
                skinQualityCode = TermQuality.MEASURED
            }
        }

        var weightedSum = satHrvZ * constants.wHrv
        var totalWeight = constants.wHrv
        if (satRhrZ != null) {
            weightedSum += satRhrZ * constants.wRhr
            totalWeight += constants.wRhr
        }
        if (satRespZ != null) {
            weightedSum += satRespZ * constants.wResp
            totalWeight += constants.wResp
        }
        if (satRestZ != null) {
            weightedSum += satRestZ * constants.wRest
            totalWeight += constants.wRest
        }
        if (satSkinZ != null) {
            weightedSum += satSkinZ * constants.wSkin
            totalWeight += constants.wSkin
        }

        val compositeZ = weightedSum / totalWeight
        val preCapRaw = logisticScore(compositeZ, constants.logisticK, constants.logisticZ0)
        val discordancePred = rawRhrZ != null && rawRhrZ <= constants.discordanceRhrZ && rawHrvZ > constants.discordanceHrvZ
        val scoreRaw = if (discordancePred) min(preCapRaw, constants.discordanceCap) else preCapRaw
        val discordanceApplied = discordancePred && preCapRaw > constants.discordanceCap
        val satDetected = isParasympatheticSaturationActive(rawHrvZ, rawRhrZ)

        val terms = listOf(
            ChargeScoreResult.TermResult(
                id = "hrv", input = hrvMs, quality = TermQuality.MEASURED,
                rawZ = rawHrvZ, saturatedZ = satHrvZ,
                nominalWeight = constants.wHrv, effectiveWeight = constants.wHrv / totalWeight,
                included = true, refusalSubreason = null,
            ),
            ChargeScoreResult.TermResult(
                id = "rhr", input = rhrBpm, quality = rhrQuality,
                rawZ = rawRhrZ, saturatedZ = satRhrZ,
                nominalWeight = constants.wRhr,
                effectiveWeight = if (satRhrZ != null) constants.wRhr / totalWeight else null,
                included = satRhrZ != null, refusalSubreason = rhrSubreason,
            ),
            ChargeScoreResult.TermResult(
                id = "rest", input = inputs.restQuality?.takeIf { it.isFinite() }, quality = restQualityCode,
                rawZ = rawRestZ, saturatedZ = satRestZ,
                nominalWeight = constants.wRest,
                effectiveWeight = if (satRestZ != null) constants.wRest / totalWeight else null,
                included = satRestZ != null, refusalSubreason = restSubreason,
            ),
            ChargeScoreResult.TermResult(
                id = "resp", input = inputs.respBpm?.takeIf { it.isFinite() }, quality = respQualityCode,
                rawZ = rawRespZ, saturatedZ = satRespZ,
                nominalWeight = constants.wResp,
                effectiveWeight = if (satRespZ != null) constants.wResp / totalWeight else null,
                included = satRespZ != null, refusalSubreason = respSubreason,
            ),
            ChargeScoreResult.TermResult(
                id = "skin", input = inputs.skinTempDevC?.takeIf { it.isFinite() }, quality = skinQualityCode,
                rawZ = rawSkinZ, saturatedZ = satSkinZ,
                nominalWeight = constants.wSkin,
                effectiveWeight = if (satSkinZ != null) constants.wSkin / totalWeight else null,
                included = satSkinZ != null, refusalSubreason = skinSubreason,
            ),
        )

        return ChargeScoreResult(
            status = ChargeScoreResult.Status.SCORED,
            scoreRaw = scoreRaw,
            preCapRaw = preCapRaw,
            displayInt = roundHalfAway(scoreRaw),
            band = band(scoreRaw, constants),
            compositeZ = compositeZ,
            totalWeight = totalWeight,
            discordancePredicate = discordancePred,
            discordanceCapApplied = discordanceApplied,
            saturationDetected = satDetected,
            terms = terms,
        )
    }

    private fun unscored(
        status: ChargeScoreResult.Status,
        inputs: ChargeInputs,
        constants: ChargeModelConstants,
    ): ChargeScoreResult {
        fun finiteOrNull(x: Double?): Double? = if (x != null && x.isFinite()) x else null

        val hrvQ = when {
            inputs.hrvMs == null -> TermQuality.ABSENT
            !inputs.hrvMs.isFinite() || inputs.hrvMs < constants.hrvMinMs || inputs.hrvMs > constants.hrvMaxMs -> TermQuality.REFUSED
            inputs.hrvBaseline != null && !inputs.hrvBaseline.isValidContract -> TermQuality.REFUSED
            inputs.hrvBaseline != null && inputs.hrvBaseline.usable -> TermQuality.MEASURED
            else -> TermQuality.NO_BASELINE
        }
        val rhrQ = when {
            inputs.rhrBpm == null -> TermQuality.ABSENT
            !inputs.rhrBpm.isFinite() || inputs.rhrBpm < constants.rhrMinBpm || inputs.rhrBpm > constants.rhrMaxBpm -> TermQuality.REFUSED
            inputs.rhrBaseline != null && inputs.rhrBaseline.isValidContract && inputs.rhrBaseline.usable -> TermQuality.MEASURED
            else -> TermQuality.NO_BASELINE
        }
        val restQ = when {
            inputs.restQuality == null -> TermQuality.ABSENT
            !inputs.restQuality.isFinite() || inputs.restQuality < constants.restMin || inputs.restQuality > constants.restMax -> TermQuality.REFUSED
            else -> TermQuality.ESTIMATED_STAGES
        }
        val respQ = when {
            inputs.respBpm == null -> TermQuality.ABSENT
            !inputs.respBpm.isFinite() || inputs.respBpm < constants.respMinBpm || inputs.respBpm > constants.respMaxBpm || inputs.respRrCoverageFailed -> TermQuality.REFUSED
            inputs.respBaseline != null && inputs.respBaseline.isValidContract && inputs.respBaseline.usable ->
                if (inputs.respEstimated) TermQuality.ESTIMATED_RR else TermQuality.MEASURED
            else -> TermQuality.NO_BASELINE
        }
        val skinQ = when {
            inputs.skinTempDevC == null -> TermQuality.ABSENT
            !inputs.skinTempDevC.isFinite() || inputs.skinTempDevC < constants.skinDevMinC || inputs.skinTempDevC > constants.skinDevMaxC -> TermQuality.REFUSED
            else -> TermQuality.MEASURED
        }
        val terms = listOf(
            ChargeScoreResult.TermResult("hrv", finiteOrNull(inputs.hrvMs), hrvQ, null, null, constants.wHrv, null, false),
            ChargeScoreResult.TermResult("rhr", finiteOrNull(inputs.rhrBpm), rhrQ, null, null, constants.wRhr, null, false),
            ChargeScoreResult.TermResult("rest", finiteOrNull(inputs.restQuality), restQ, null, null, constants.wRest, null, false),
            ChargeScoreResult.TermResult("resp", finiteOrNull(inputs.respBpm), respQ, null, null, constants.wResp, null, false),
            ChargeScoreResult.TermResult("skin", finiteOrNull(inputs.skinTempDevC), skinQ, null, null, constants.wSkin, null, false),
        )
        return ChargeScoreResult(
            status = status,
            scoreRaw = null,
            preCapRaw = null,
            displayInt = null,
            band = null,
            compositeZ = null,
            totalWeight = null,
            discordancePredicate = false,
            discordanceCapApplied = false,
            saturationDetected = false,
            terms = terms,
        )
    }
}
