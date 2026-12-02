package com.noop.analytics

import java.util.Locale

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
    REFUSED_OTHER(11, "refused_other");

    companion object {
        fun fromStorageCode(code: Int): ChargeReason =
            entries.firstOrNull { it.storageCode == code } ?: REFUSED_OTHER

        fun fromWire(wire: String): ChargeReason =
            entries.firstOrNull { it.wire == wire } ?: REFUSED_OTHER
    }
}

enum class ChargeConfidence(val storageCode: Int, val wire: String) {
    NONE(0, "none"),
    CALIBRATING(1, "calibrating"),
    BUILDING(2, "building"),
    SOLID(3, "solid"),
    LOW(4, "low");

    companion object {
        fun fromStorageCode(code: Int): ChargeConfidence =
            entries.firstOrNull { it.storageCode == code } ?: NONE

        fun fromWire(wire: String): ChargeConfidence =
            entries.firstOrNull { it.wire == wire } ?: NONE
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

data class ChargeMetricPoint(
    val day: String,
    val key: String,
    val value: Double,
)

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
    )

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
    )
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

object ChargeProvenanceBuilder {
    data class Context(
        val day: String,
        val anchorDay: String? = null,
        val inputs: ChargeInputs,
        val model: ChargeModelVersion = ChargeModelVersion.SHIPPED_DEFAULT,
        val hasSleepSession: Boolean = true,
        val sleepSettled: Boolean = true,
        val offWristVeto: Boolean = false,
        val hrvRefusedOvercount: Boolean = false,
        val hrvRefusedLowConfidence: Boolean = false,
        val hrvOvercountDiagnostic: Boolean = false,
        val seededByImport: Boolean = false,
        val feverDetected: Boolean = false,
        val feverUserLogged: Boolean = false,
        val feverExcludedFromBaseline: Boolean = false,
        val sleepHrOnly: Boolean = false,
        val hrvEpochDay: String? = null,
        val recoveryEpochDay: String? = null,
        val evidence: ChargeEvidence = ChargeEvidence.EMPTY,
        val challengers: ChargeChallengerSummary? = null,
    )

    data class BuildResult(
        val provenance: ChargeProvenance,
        val points: List<ChargeMetricPoint>,
    )

    fun build(ctx: Context): BuildResult {
        val constants = ctx.model.constants
        val eval = ChargeModel.score(ctx.inputs, constants)

        var reasonDetail: ChargeReasonDetail? = null
        var scored = false
        val reason: ChargeReason = when {
            eval.status == ChargeScoreResult.Status.INVALID_INPUT -> ChargeReason.INVALID_INPUT
            ctx.offWristVeto -> ChargeReason.OFF_WRIST
            !ctx.hasSleepSession && ctx.sleepSettled -> ChargeReason.NO_SLEEP
            !ctx.sleepSettled -> ChargeReason.SLEEP_UNSETTLED
            ctx.hrvRefusedOvercount && ctx.inputs.hrvMs == null -> ChargeReason.HRV_REFUSED_OVERCOUNT
            ctx.hrvRefusedLowConfidence -> ChargeReason.LOW_CONFIDENCE
            ctx.inputs.hrvMs == null -> ChargeReason.HRV_MISSING
            ctx.inputs.rhrBpm == null -> ChargeReason.RHR_MISSING
            ctx.inputs.hrvBaseline == null || !ctx.inputs.hrvBaseline.usable -> {
                if (ctx.inputs.hrvBaseline?.status == BaselineStatusCode.STALE) {
                    ChargeReason.LOW_CONFIDENCE
                } else {
                    val have = ctx.inputs.hrvBaseline?.nValid ?: 0
                    val need = constants.minNightsSeed
                    if (!ctx.hrvEpochDay.isNullOrEmpty()) {
                        reasonDetail = ChargeReasonDetail(have, need, ctx.hrvEpochDay)
                        ChargeReason.HRV_BASELINE_RECALIBRATING
                    } else {
                        reasonDetail = ChargeReasonDetail(have, need, null)
                        ChargeReason.HRV_BASELINE_CALIBRATING
                    }
                }
            }
            eval.status == ChargeScoreResult.Status.SCORED -> {
                scored = true
                ChargeReason.SCORED
            }
            else -> ChargeReason.REFUSED_OTHER
        }

        var lowMask = 0
        if (ctx.evidence.hrvWindowsValid != null && ctx.evidence.hrvWindowsValid < constants.minHrvWindows) {
            lowMask = lowMask or LowConfidenceCauses.HRV_WINDOWS_BELOW_FLOOR
        }
        if (ctx.evidence.stagingCoverage != null && ctx.evidence.stagingCoverage.isFinite() &&
            ctx.evidence.stagingCoverage < constants.minStagingCoverage
        ) {
            lowMask = lowMask or LowConfidenceCauses.STAGING_COVERAGE_BELOW_FLOOR
        }
        if (ctx.evidence.correctedBeatFrac != null && ctx.evidence.correctedBeatFrac.isFinite() &&
            ctx.evidence.correctedBeatFrac > constants.maxCorrectedBeatFrac
        ) {
            lowMask = lowMask or LowConfidenceCauses.CORRECTED_BEATS_ABOVE_CAP
        }
        if (ctx.hrvOvercountDiagnostic) {
            lowMask = lowMask or LowConfidenceCauses.HRV_OVERCOUNT_DIAGNOSTIC
        }
        if (ctx.inputs.respEstimated && ctx.inputs.respBpm != null) {
            lowMask = lowMask or LowConfidenceCauses.RESP_ESTIMATED
        }
        if (ctx.inputs.hrvBaseline?.status == BaselineStatusCode.STALE) {
            lowMask = lowMask or LowConfidenceCauses.BASELINE_STALE
        }
        if (ctx.seededByImport) {
            lowMask = lowMask or LowConfidenceCauses.IMPORT_SEEDED
        }

        val confidence: ChargeConfidence = if (scored) {
            when {
                lowMask != 0 -> ChargeConfidence.LOW
                ctx.inputs.hrvBaseline?.status == BaselineStatusCode.PROVISIONAL -> ChargeConfidence.BUILDING
                else -> ChargeConfidence.SOLID
            }
        } else {
            if (reason == ChargeReason.HRV_BASELINE_CALIBRATING || reason == ChargeReason.HRV_BASELINE_RECALIBRATING) {
                ChargeConfidence.CALIBRATING
            } else {
                ChargeConfidence.NONE
            }
        }

        var flagsMask = 0
        if (scored && eval.discordancePredicate) flagsMask = flagsMask or ChargeFlags.DISCORDANCE_PREDICATE_TRUE
        if (scored && eval.discordanceCapApplied) flagsMask = flagsMask or ChargeFlags.DISCORDANCE_CAP_APPLIED
        if (ctx.feverDetected) flagsMask = flagsMask or ChargeFlags.FEVER_DETECTED
        if (ctx.feverUserLogged) flagsMask = flagsMask or ChargeFlags.FEVER_USER_LOGGED
        if (ctx.feverExcludedFromBaseline) flagsMask = flagsMask or ChargeFlags.FEVER_EXCLUDED_FROM_BASELINE
        if (ctx.inputs.restUsedEfficiencyFallback && ctx.inputs.restQuality != null) {
            flagsMask = flagsMask or ChargeFlags.REST_USED_EFFICIENCY_FALLBACK
        }
        if (ctx.sleepHrOnly) flagsMask = flagsMask or ChargeFlags.SLEEP_HR_ONLY

        val sensByTerm = if (scored && eval.scoreRaw != null) {
            ChargeModel.sensitivity(ctx.inputs, constants, eval.scoreRaw, eval.terms.filter { it.included }.map { it.id }.toSet())
        } else emptyMap()
        val baselinesById = mapOf(
            "hrv" to ctx.inputs.hrvBaseline,
            "rhr" to ctx.inputs.rhrBaseline,
            "rest" to null,
            "resp" to ctx.inputs.respBaseline,
            "skin" to ctx.inputs.skinTempBaseline,
        )
        val unitsById = mapOf(
            "hrv" to "ms",
            "rhr" to "bpm",
            "rest" to "ratio",
            "resp" to "br/min",
            "skin" to "degC",
        )

        val terms = eval.terms.map { t ->
            val rawBase = baselinesById[t.id]
            val bProv = rawBase
                ?.takeIf { it.isValidContract && (t.id == "hrv" || it.domain == BaselineDomain.LINEAR) }
                ?.let { ChargeTermBaselineProvenance.of(it, constants) }
                ?.takeIf { it.meanDisplay.isFinite() && it.sigmaDisplayPlus.isFinite() }
            ChargeTermProvenance(
                id = t.id,
                unit = unitsById[t.id] ?: "",
                quality = t.quality.wire,
                qualityCode = t.quality.storageCode,
                value = t.input,
                baseline = bProv,
                rawZ = if (scored) t.rawZ else null,
                saturatedZ = if (scored) t.saturatedZ else null,
                nominalWeight = t.nominalWeight,
                effectiveWeight = if (scored) t.effectiveWeight else null,
                sensitivity = if (scored && t.included) sensByTerm[t.id] else null,
                refusalSubreason = t.refusalSubreason,
            )
        }

        val provenance = ChargeProvenance(
            day = ctx.day,
            state = ChargeProvenanceState.STORED.wire,
            modelVersion = ctx.model.versionId,
            modelOrdinal = ctx.model.ordinalCode,
            constantsFingerprint = constants.fingerprint,
            scoreRaw = if (scored) eval.scoreRaw else null,
            preCapRaw = if (scored) eval.preCapRaw else null,
            displayInt = if (scored) eval.displayInt else null,
            band = if (scored) eval.band else null,
            reason = reason.wire,
            reasonCode = reason.storageCode,
            reasonDetail = reasonDetail,
            confidence = confidence.wire,
            confidenceCode = confidence.storageCode,
            lowCausesMask = lowMask,
            lowCauses = LowConfidenceCauses.names(lowMask),
            flagsMask = flagsMask,
            flags = ChargeFlags.names(flagsMask),
            compositeZ = if (scored) eval.compositeZ else null,
            anchorDay = ctx.anchorDay,
            hrvEpochDay = ctx.hrvEpochDay,
            recoveryEpochDay = ctx.recoveryEpochDay,
            evidence = ctx.evidence,
            terms = terms,
            challengers = ctx.challengers,
        )
        return BuildResult(provenance, ChargeProvenanceKeys.encode(provenance))
    }
}

object ChargeProvenanceKeys {
    val TERM_IDS = listOf("hrv", "rhr", "rest", "resp", "skin")
    val BASELINE_TERM_IDS = listOf("hrv", "rhr", "resp", "skin")

    val NIGHT_KEYS = listOf(
        "charge_model",
        "charge_reason",
        "charge_reason_have",
        "charge_reason_need",
        "charge_conf",
        "charge_low_causes",
        "charge_flags",
        "charge_score_raw",
        "charge_pre_cap_raw",
        "charge_composite_z",
        "charge_anchor_day_num",
        "charge_hrv_epoch_day",
        "charge_rec_epoch_day",
        "charge_ev_hrv_windows",
        "charge_ev_staging_cov",
        "charge_ev_corr_frac",
    )

    val TERM_KEYS: List<String> = buildList {
        for (t in TERM_IDS) {
            add("charge_${t}_x")
            add("charge_${t}_q")
            add("charge_${t}_z")
            add("charge_${t}_w")
        }
        for (t in BASELINE_TERM_IDS) {
            add("charge_${t}_mu")
            add("charge_${t}_sd")
            add("charge_${t}_n")
            add("charge_${t}_st")
            add("charge_${t}_age")
            add("charge_${t}_dom")
        }
    }

    val CHALLENGER_KEYS = listOf(
        "challenger_lnrmssd_7v60_z",
        "challenger_lnrmssd_7v60_band",
        "challenger_lnrmssd_7v60_n7",
        "challenger_lnrmssd_7v60_n60",
        "challenger_lnrmssd_7v60_m7",
        "challenger_lnrmssd_7v60_m60",
        "challenger_lnrmssd_7v60_sd60",
        "challenger_mad_dz_z",
        "challenger_mad_dz_score",
        "challenger_mad_dz_n_hrv",
        "challenger_mad_dz_n_rhr",
        "challenger_mad_dz_n_resp",
    )

    val ALL: List<String> = NIGHT_KEYS + TERM_KEYS + CHALLENGER_KEYS

    fun isoEpochDay(iso: String): Int? {
        val parts = iso.split("-")
        if (parts.size != 3 || parts[0].length != 4 || parts[1].length != 2 || parts[2].length != 2 ||
            parts.any { part -> part.any { it !in '0'..'9' } }
        ) return null
        val y = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        val d = parts[2].toIntOrNull() ?: return null
        if (y < 1 || m !in 1..12 || d < 1) return null
        val maxDay = when (m) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if ((y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)) 29 else 28
            else -> return null
        }
        if (d > maxDay) return null
        val yy = if (m <= 2) y - 1 else y
        val era = (if (yy >= 0) yy else yy - 399) / 400
        val yoe = yy - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    fun isoDay(fromEpochDay: Int): String {
        val z2 = fromEpochDay + 719_468
        val era = (if (z2 >= 0) z2 else z2 - 146_096) / 146_097
        val doe = z2 - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val year = if (m <= 2) y + 1 else y
        return String.format(Locale.US, "%04d-%02d-%02d", year, m, d)
    }

    fun encode(p: ChargeProvenance): List<ChargeMetricPoint> {
        val pts = mutableListOf<ChargeMetricPoint>()
        fun emit(key: String, value: Double?) {
            if (value != null && value.isFinite()) {
                pts += ChargeMetricPoint(p.day, key, value)
            }
        }
        p.modelOrdinal?.let { emit("charge_model", it.toDouble()) }
        emit("charge_reason", p.reasonCode.toDouble())
        p.reasonDetail?.let { det ->
            emit("charge_reason_have", det.have.toDouble())
            emit("charge_reason_need", det.need.toDouble())
        }
        emit("charge_conf", p.confidenceCode.toDouble())
        emit("charge_low_causes", p.lowCausesMask.toDouble())
        emit("charge_flags", p.flagsMask.toDouble())
        emit("charge_score_raw", p.scoreRaw)
        emit("charge_pre_cap_raw", p.preCapRaw)
        emit("charge_composite_z", p.compositeZ)
        p.anchorDay?.let { isoEpochDay(it)?.let { d -> emit("charge_anchor_day_num", d.toDouble()) } }
        p.hrvEpochDay?.let { isoEpochDay(it)?.let { d -> emit("charge_hrv_epoch_day", d.toDouble()) } }
        p.recoveryEpochDay?.let { isoEpochDay(it)?.let { d -> emit("charge_rec_epoch_day", d.toDouble()) } }
        p.evidence.hrvWindowsValid?.let { emit("charge_ev_hrv_windows", it.toDouble()) }
        emit("charge_ev_staging_cov", p.evidence.stagingCoverage)
        emit("charge_ev_corr_frac", p.evidence.correctedBeatFrac)

        for (t in p.terms) {
            emit("charge_${t.id}_x", t.value)
            emit("charge_${t.id}_q", t.qualityCode.toDouble())
            emit("charge_${t.id}_z", t.rawZ)
            emit("charge_${t.id}_w", t.effectiveWeight)
            val b = t.baseline
            if (b != null && t.id in BASELINE_TERM_IDS) {
                emit("charge_${t.id}_mu", b.meanFold)
                emit("charge_${t.id}_sd", b.spread)
                emit("charge_${t.id}_n", b.nightsUsed.toDouble())
                emit("charge_${t.id}_st", BaselineStatusCode.fromWire(b.status).storageCode.toDouble())
                emit("charge_${t.id}_age", b.ageDays.toDouble())
                emit("charge_${t.id}_dom", BaselineDomain.fromWire(b.domain).storageCode.toDouble())
            }
        }

        p.challengers?.lnRmssd7v60?.let { a ->
            emit("challenger_lnrmssd_7v60_z", a.z)
            emit("challenger_lnrmssd_7v60_band", a.bandCode.toDouble())
            emit("challenger_lnrmssd_7v60_n7", a.n7.toDouble())
            emit("challenger_lnrmssd_7v60_n60", a.n60.toDouble())
            emit("challenger_lnrmssd_7v60_m7", a.m7)
            emit("challenger_lnrmssd_7v60_m60", a.m60)
            emit("challenger_lnrmssd_7v60_sd60", a.sd60)
        }
        p.challengers?.madDeadzone?.let { b ->
            emit("challenger_mad_dz_z", b.z)
            emit("challenger_mad_dz_score", b.shadowScore)
            emit("challenger_mad_dz_n_hrv", b.nHrv.toDouble())
            emit("challenger_mad_dz_n_rhr", b.nRhr.toDouble())
            emit("challenger_mad_dz_n_resp", b.nResp.toDouble())
        }
        return pts
    }

    fun decode(day: String, points: List<ChargeMetricPoint>): ChargeProvenance? {
        val map = LinkedHashMap<String, Double>()
        for (pt in points) {
            if (pt.day == day && pt.value.isFinite()) map[pt.key] = pt.value
        }
        return decode(day, map)
    }

    fun decode(day: String, map: Map<String, Double>): ChargeProvenance? {
        if ("charge_model" !in map && "charge_reason" !in map) return null

        fun optInt(key: String): Int? = map[key]
            ?.takeIf { it in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() && it == it.toInt().toDouble() }
            ?.toInt()
        fun optDouble(key: String): Double? = map[key]?.takeIf { it.isFinite() }

        val rawOrd = optInt("charge_model")
        val model = rawOrd?.let { ChargeModelVersion.fromOrdinal(it) }
        val state = if (model != null) ChargeProvenanceState.STORED else ChargeProvenanceState.LEGACY
        val constants = model?.constants ?: ChargeModelConstants.V1

        val reason = ChargeReason.fromStorageCode(optInt("charge_reason") ?: ChargeReason.REFUSED_OTHER.storageCode)
        val confidence = ChargeConfidence.fromStorageCode(optInt("charge_conf") ?: ChargeConfidence.NONE.storageCode)
        val lowMask = optInt("charge_low_causes") ?: 0
        val flagsMask = optInt("charge_flags") ?: 0

        fun optDay(key: String): String? = optInt(key)?.takeIf { it in -719_162..2_932_896 }?.let(::isoDay)
        val anchorDay = optDay("charge_anchor_day_num")
        val hrvEpochDay = optDay("charge_hrv_epoch_day")
        val recEpochDay = optDay("charge_rec_epoch_day")

        val reasonDetail = run {
            val have = optInt("charge_reason_have")
            val need = optInt("charge_reason_need")
            if (have != null && need != null) {
                ChargeReasonDetail(have, need, if (reason == ChargeReason.HRV_BASELINE_RECALIBRATING) hrvEpochDay else null)
            } else null
        }

        val evidence = ChargeEvidence(
            hrvWindowsValid = optInt("charge_ev_hrv_windows"),
            stagingCoverage = optDouble("charge_ev_staging_cov"),
            correctedBeatFrac = optDouble("charge_ev_corr_frac"),
        )

        fun decodeBaseline(id: String): TermBaseline? {
            if (id !in BASELINE_TERM_IDS) return null
            val mu = optDouble("charge_${id}_mu") ?: return null
            val sd = optDouble("charge_${id}_sd") ?: return null
            if (sd <= 0.0) return null
            val code = optInt("charge_${id}_dom") ?: return null
            if (code != 0 && (id != "hrv" || code != 1)) return null
            return TermBaseline(
                mean = mu,
                spread = sd,
                nValid = optInt("charge_${id}_n") ?: 0,
                nightsSinceUpdate = optInt("charge_${id}_age") ?: 0,
                status = BaselineStatusCode.fromStorageCode(optInt("charge_${id}_st") ?: 0),
                domain = BaselineDomain.fromStorageCode(code),
            ).takeIf { b ->
                b.isValidContract && b.displayMean.isFinite() && b.displayPlus1Sigma(constants).isFinite()
            }
        }

        val hrvBase = decodeBaseline("hrv")
        val rhrBase = decodeBaseline("rhr")
        val respBase = decodeBaseline("resp")
        val skinBase = decodeBaseline("skin")

        val scoreRaw = optDouble("charge_score_raw")?.takeIf { reason == ChargeReason.SCORED && it in 0.0..100.0 }
        val preCapRaw = if (scoreRaw != null) optDouble("charge_pre_cap_raw") else null
        val compositeZ = if (scoreRaw != null) optDouble("charge_composite_z") else null

        val respQuality = TermQuality.fromStorageCode(optInt("charge_resp_q") ?: TermQuality.ABSENT.storageCode)
        val activeMask = TERM_IDS.filter { optDouble("charge_${it}_w") != null }.toSet()
        val sensByTerm = if (state == ChargeProvenanceState.STORED && scoreRaw != null && "hrv" in activeMask) {
            ChargeModel.sensitivity(
                ChargeInputs(
                    hrvMs = optDouble("charge_hrv_x"),
                    rhrBpm = optDouble("charge_rhr_x"),
                    respBpm = if (respQuality == TermQuality.REFUSED) null else optDouble("charge_resp_x"),
                    restQuality = optDouble("charge_rest_x"),
                    skinTempDevC = optDouble("charge_skin_x"),
                    hrvBaseline = hrvBase,
                    rhrBaseline = rhrBase,
                    respBaseline = respBase,
                    skinTempBaseline = skinBase,
                    respEstimated = respQuality == TermQuality.ESTIMATED_RR,
                    respRrCoverageFailed = false,
                    restUsedEfficiencyFallback = (flagsMask and ChargeFlags.REST_USED_EFFICIENCY_FALLBACK) != 0,
                ),
                constants,
                scoreRaw,
                activeMask,
            )
        } else emptyMap()

        val nominalById = mapOf(
            "hrv" to constants.wHrv,
            "rhr" to constants.wRhr,
            "rest" to constants.wRest,
            "resp" to constants.wResp,
            "skin" to constants.wSkin,
        )
        val unitsById = mapOf(
            "hrv" to "ms",
            "rhr" to "bpm",
            "rest" to "ratio",
            "resp" to "br/min",
            "skin" to "degC",
        )
        val baselinesById = mapOf(
            "hrv" to hrvBase,
            "rhr" to rhrBase,
            "rest" to null,
            "resp" to respBase,
            "skin" to skinBase,
        )

        val terms = TERM_IDS.map { id ->
            val q = TermQuality.fromStorageCode(optInt("charge_${id}_q") ?: TermQuality.ABSENT.storageCode)
            val x = optDouble("charge_${id}_x")
            val z = if (scoreRaw != null) optDouble("charge_${id}_z") else null
            val w = if (scoreRaw != null) optDouble("charge_${id}_w") else null
            val satZ = z?.let { ChargeModel.saturateZ(it, constants.tanhCap) }
            val bProv = baselinesById[id]?.let { ChargeTermBaselineProvenance.of(it, constants) }
            ChargeTermProvenance(
                id = id,
                unit = unitsById[id] ?: "",
                quality = q.wire,
                qualityCode = q.storageCode,
                value = x,
                baseline = bProv,
                rawZ = z,
                saturatedZ = satZ,
                nominalWeight = nominalById[id] ?: 0.0,
                effectiveWeight = w,
                sensitivity = if (w != null) sensByTerm[id] else null,
                refusalSubreason = null,
            )
        }

        val chA = run {
            val z = optDouble("challenger_lnrmssd_7v60_z")
            val bandCode = optInt("challenger_lnrmssd_7v60_band")
            val n7 = optInt("challenger_lnrmssd_7v60_n7")
            val n60 = optInt("challenger_lnrmssd_7v60_n60")
            val m7 = optDouble("challenger_lnrmssd_7v60_m7")
            val m60 = optDouble("challenger_lnrmssd_7v60_m60")
            val sd60 = optDouble("challenger_lnrmssd_7v60_sd60")
            if (z != null && bandCode != null && bandCode in -1..1 &&
                n7 != null && n60 != null && m7 != null && m60 != null && sd60 != null
            ) {
                val bandWire = when (bandCode) {
                    -1 -> "below"
                    1 -> "above"
                    else -> "within"
                }
                ChargeChallengerSummary.LnRmssd7v60(z, bandWire, bandCode, n7, n60, m7, m60, sd60)
            } else null
        }

        val chB = run {
            val z = optDouble("challenger_mad_dz_z")
            val score = optDouble("challenger_mad_dz_score")
            val nHrv = optInt("challenger_mad_dz_n_hrv")
            if (z != null && score != null && nHrv != null) {
                ChargeChallengerSummary.MadDeadzone(
                    z = z,
                    shadowScore = score,
                    nHrv = nHrv,
                    nRhr = optInt("challenger_mad_dz_n_rhr") ?: 0,
                    nResp = optInt("challenger_mad_dz_n_resp") ?: 0,
                )
            } else null
        }

        val challengers = if (chA != null || chB != null) ChargeChallengerSummary(chA, chB) else null

        return ChargeProvenance(
            day = day,
            state = state.wire,
            modelVersion = model?.versionId,
            modelOrdinal = model?.ordinalCode,
            constantsFingerprint = model?.constants?.fingerprint,
            scoreRaw = scoreRaw,
            preCapRaw = preCapRaw,
            displayInt = scoreRaw?.let { ChargeModel.roundHalfAway(it) },
            band = scoreRaw?.let { ChargeModel.band(it, constants) },
            reason = reason.wire,
            reasonCode = reason.storageCode,
            reasonDetail = reasonDetail,
            confidence = confidence.wire,
            confidenceCode = confidence.storageCode,
            lowCausesMask = lowMask,
            lowCauses = LowConfidenceCauses.names(lowMask),
            flagsMask = flagsMask,
            flags = ChargeFlags.names(flagsMask),
            compositeZ = compositeZ,
            anchorDay = anchorDay,
            hrvEpochDay = hrvEpochDay,
            recoveryEpochDay = recEpochDay,
            evidence = evidence,
            terms = terms,
            challengers = challengers,
        )
    }
}
