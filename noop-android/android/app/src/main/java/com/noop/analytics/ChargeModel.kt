package com.noop.analytics

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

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

data class ChargeTermSensitivity(
    val plus1Sigma: Double?,
    val minus1Sigma: Double?,
    val plusReason: String? = null,
    val minusReason: String? = null,
)
