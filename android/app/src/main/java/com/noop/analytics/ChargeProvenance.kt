package com.noop.analytics

/**
 * Typed per-night Charge provenance, missing-Charge reasons, confidence/low-cause flags,
 * and zero-migration `metricSeries` codec (W5.4, #68).
 * Pure Kotlin twin of `StrandAnalytics/ChargeProvenance.swift`.
 */
enum class ChargeProvenanceState(val wire: String) {
    STORED("stored"),
    LEGACY("legacy"),
    IMPORTED("imported"),
    EXTERNAL("external"),
    NONE("none");

    companion object {
        fun fromWire(wire: String): ChargeProvenanceState =
            entries.firstOrNull { it.wire == wire } ?: NONE
    }
}

enum class ChargeReason(val storageCode: Int, val wire: String) {
    SCORED(0, "scored"),
    INVALID_INPUT(1, "invalid_input"),
    OFF_WRIST(2, "off_wrist"),
    NO_SLEEP(3, "no_sleep"),
    SLEEP_UNSETTLED(4, "sleep_unsettled"),
    HRV_REFUSED_OVERCOUNT(5, "hrv_refused_overcount"),
    LOW_CONFIDENCE(6, "low_confidence"),
    HRV_MISSING(7, "hrv_missing"),
    RHR_MISSING(8, "rhr_missing"),
    HRV_BASELINE_CALIBRATING(9, "hrv_baseline_calibrating"),
    HRV_BASELINE_RECALIBRATING(10, "hrv_baseline_recalibrating"),
    REFUSED_OTHER(11, "refused_other"),
    HRV_TOO_FEW_BEATS(12, "hrv_too_few_beats"),
    RHR_TOO_FEW_READINGS(13, "rhr_too_few_readings"),

    /** Only a watch measured the night, and its SDNN is not the HRV that Recovery is made of. */
    WATCH_ONLY(14, "watch_only");

    companion object {
        fun fromStorageCode(code: Int): ChargeReason =
            entries.firstOrNull { it.storageCode == code } ?: REFUSED_OTHER

        fun fromWire(wire: String): ChargeReason =
            entries.firstOrNull { it.wire == wire } ?: REFUSED_OTHER
    }
}

object LowConfidenceCauses {
    const val HRV_WINDOWS_BELOW_FLOOR: Int = 1 shl 0
    const val STAGING_COVERAGE_BELOW_FLOOR: Int = 1 shl 1
    const val CORRECTED_BEATS_ABOVE_CAP: Int = 1 shl 2
    const val HRV_OVERCOUNT_DIAGNOSTIC: Int = 1 shl 3
    const val RESP_ESTIMATED: Int = 1 shl 4
    const val BASELINE_STALE: Int = 1 shl 5
    const val IMPORT_SEEDED: Int = 1 shl 6

    val ORDERED_PAIRS: List<Pair<Int, String>> = listOf(
        HRV_WINDOWS_BELOW_FLOOR to "hrv_windows_below_floor",
        STAGING_COVERAGE_BELOW_FLOOR to "staging_coverage_below_floor",
        CORRECTED_BEATS_ABOVE_CAP to "corrected_beats_above_cap",
        HRV_OVERCOUNT_DIAGNOSTIC to "hrv_overcount_diagnostic",
        RESP_ESTIMATED to "resp_estimated",
        BASELINE_STALE to "baseline_stale",
        IMPORT_SEEDED to "import_seeded",
    )

    fun names(mask: Int): List<String> =
        ORDERED_PAIRS.mapNotNull { (bit, name) -> if ((mask and bit) != 0) name else null }
}

object ChargeFlags {
    const val DISCORDANCE_PREDICATE_TRUE: Int = 1 shl 0
    const val DISCORDANCE_CAP_APPLIED: Int = 1 shl 1
    const val FEVER_DETECTED: Int = 1 shl 2
    const val FEVER_USER_LOGGED: Int = 1 shl 3
    const val FEVER_EXCLUDED_FROM_BASELINE: Int = 1 shl 4
    const val REST_USED_EFFICIENCY_FALLBACK: Int = 1 shl 5
    const val SLEEP_HR_ONLY: Int = 1 shl 6

    val ORDERED_PAIRS: List<Pair<Int, String>> = listOf(
        DISCORDANCE_PREDICATE_TRUE to "discordance_predicate_true",
        DISCORDANCE_CAP_APPLIED to "discordance_cap_applied",
        FEVER_DETECTED to "fever_detected",
        FEVER_USER_LOGGED to "fever_user_logged",
        FEVER_EXCLUDED_FROM_BASELINE to "fever_excluded_from_baseline",
        REST_USED_EFFICIENCY_FALLBACK to "rest_used_efficiency_fallback",
        SLEEP_HR_ONLY to "sleep_hr_only",
    )

    fun names(mask: Int): List<String> =
        ORDERED_PAIRS.mapNotNull { (bit, name) -> if ((mask and bit) != 0) name else null }
}

data class ChargeEvidence(
    val hrvWindowsValid: Int? = null,
    val stagingCoverage: Double? = null,
    val correctedBeatFrac: Double? = null,
) {
    companion object {
        val EMPTY = ChargeEvidence()
    }
}

data class ChargeReasonDetail(
    val have: Int,
    val need: Int,
    val epochDay: String? = null,
)

data class ChargeTermBaselineProvenance(
    val meanFold: Double,
    val meanDisplay: Double,
    val spread: Double,
    val sigmaFold: Double,
    val sigmaDisplayPlus: Double,
    val domain: String,
    val nightsUsed: Int,
    val ageDays: Int,
    val status: String,
) {
    companion object {
        fun of(baseline: TermBaseline, constants: ChargeModelConstants = ChargeModelConstants.V1) =
            ChargeTermBaselineProvenance(
                meanFold = baseline.mean,
                meanDisplay = baseline.displayMean,
                spread = baseline.spread,
                sigmaFold = baseline.sigma(constants),
                sigmaDisplayPlus = baseline.displayPlus1Sigma(constants),
                domain = baseline.domain.wire,
                nightsUsed = baseline.nValid,
                ageDays = baseline.nightsSinceUpdate,
                status = baseline.status.wire,
            )
    }
}

data class ChargeTermProvenance(
    val id: String,
    val unit: String,
    val quality: String,
    val qualityCode: Int,
    val value: Double?,
    val baseline: ChargeTermBaselineProvenance?,
    val rawZ: Double?,
    val saturatedZ: Double?,
    val nominalWeight: Double,
    val effectiveWeight: Double?,
    val sensitivity: ChargeTermSensitivity?,
    val refusalSubreason: String? = null,
)

data class ChargeChallengerSummary(
    val lnRmssd7v60: LnRmssd7v60? = null,
    val madDeadzone: MadDeadzone? = null,
) {
    data class LnRmssd7v60(
        val z: Double,
        val band: String,
        val bandCode: Int,
        val n7: Int,
        val n60: Int,
        val m7: Double,
        val m60: Double,
        val sd60: Double,
    ) {
        /** The 7-day mean back in milliseconds: the means are taken in the log domain. */
        val sevenDayMs: Double get() = kotlin.math.exp(m7)

        /** The 60-day reference band, `m60 ± 0.5·sd60` in the log domain, back in milliseconds. */
        val bandLowMs: Double get() = kotlin.math.exp(m60 - BAND_HALF_WIDTH_SD * sd60)
        val bandHighMs: Double get() = kotlin.math.exp(m60 + BAND_HALF_WIDTH_SD * sd60)

        companion object {
            /** Half the band's width, in 60-day standard deviations. */
            const val BAND_HALF_WIDTH_SD: Double = 0.5
        }
    }

    data class MadDeadzone(
        val z: Double,
        val shadowScore: Double,
        val nHrv: Int,
        val nRhr: Int,
        val nResp: Int,
    )
}

data class ChargeRecalSnapshot(
    val epochDay: String,
    val hrv: Metric?,
    val rhr: Metric?,
    val resp: Metric?,
    val skin: Metric?,
) {
    data class Metric(
        val mu: Double,
        val sd: Double,
        val n: Int,
        val st: String,
    ) {
        /** The snapshot's mean in display units: `exp(mu)` where the baseline was folded on `ln`, else `mu`. */
        fun meanDisplay(domain: String): Double = if (domain == "ln") kotlin.math.exp(mu) else mu
    }
}

data class ChargeProvenance(
    val day: String,
    val state: String,
    val modelVersion: String?,
    val modelOrdinal: Int?,
    val constantsFingerprint: String?,
    val scoreRaw: Double?,
    val preCapRaw: Double?,
    val displayInt: Int?,
    val band: String?,
    val reason: String,
    val reasonCode: Int,
    val reasonDetail: ChargeReasonDetail?,
    val confidence: String,
    val confidenceCode: Int,
    val lowCausesMask: Int,
    val lowCauses: List<String>,
    val flagsMask: Int,
    val flags: List<String>,
    val compositeZ: Double?,
    val anchorDay: String?,
    val hrvEpochDay: String?,
    val recoveryEpochDay: String?,
    val evidence: ChargeEvidence,
    val terms: List<ChargeTermProvenance>,
    val challengers: ChargeChallengerSummary?,
    val recalSnapshot: ChargeRecalSnapshot? = null,
)
