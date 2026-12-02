package com.noop.ui.goose

import com.noop.analytics.ChargeFlags
import com.noop.analytics.ChargeModelConstants
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.LowConfidenceCauses
import com.noop.analytics.TermQuality
import com.noop.core.CoreRead
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Pure, Compose-free text and telemetry formatter for Charge provenance UI surfaces (W5.4, #68).
 * Pinned by `GooseUiLogicTest`.
 */
object GooseChargeProvenanceText {

    private val shortDateFmt = DateTimeFormatter.ofPattern("d MMM", Locale.US)

    data class TelemetryDrawerLines(
        val baselineLine: String?,
        val zWeightLine: String?,
        val sensitivityLine: String?,
        val inputLine: String,
    )

    data class ShadowStripRow(
        val label: String,
        val status: String,
        val sigmaText: String,
    )

    data class BaselinePanelRow(
        val id: String,
        val label: String,
        val valueText: String,
        val statusText: String,
        val deltaText: String?,
    )

    // The frozen charge.drivers wire carries labels, not IDs. Translate exactly at that boundary.
    fun termIdForDriverLabel(label: String): String = when (label.trim().lowercase(Locale.US)) {
        "heart rate variability" -> "hrv"
        "resting heart rate" -> "rhr"
        "respiratory rate" -> "resp"
        "sleep quality" -> "rest"
        "skin temperature" -> "skin"
        else -> ""
    }

    /** Maps a term ID to the `usualRanges` map key (`"sleep"` is the key used for Rest). */
    fun usualRangeKeyForTermId(termId: String): String = when (termId) {
        "rest" -> "sleep"
        else -> termId
    }

    /** Version / state tag rendered under the baseline count in the breakdown sheet header. */
    fun versionTag(provenance: ChargeProvenance): String? = when (provenance.state) {
        "stored" -> provenance.modelVersion?.uppercase(Locale.US)
        "legacy" -> "LEGACY"
        "imported" -> "IMPORTED"
        else -> null
    }

    /** Provenance of a different score or a local refusal cannot explain the displayed headline. */
    fun forHeadline(provenance: ChargeProvenance?, day: CoreRead.Day?): ChargeProvenance? =
        provenance?.takeIf {
            day == null || (it.day == day.day && it.scoreRaw == day.charge)
        }

    /**
     * Up to 3 cause lines for the `LOW CONFIDENCE` strip (ordered by bit index).
     * When more than 3 causes fire, appends ` +n` to the third line.
     */
    fun lowConfidenceCauseLines(
        provenance: ChargeProvenance,
        constants: ChargeModelConstants = ChargeModelConstants.V1,
    ): List<String> {
        if (provenance.confidence != "low") return emptyList()
        val mask = provenance.lowCausesMask
        if (mask == 0) return emptyList()

        val all = mutableListOf<String>()
        if ((mask and LowConfidenceCauses.HRV_WINDOWS_BELOW_FLOOR) != 0) {
            val w = provenance.evidence.hrvWindowsValid
            all += if (w != null) "HRV WINDOWS $w / ${constants.minHrvWindows}" else "HRV WINDOWS"
        }
        if ((mask and LowConfidenceCauses.STAGING_COVERAGE_BELOW_FLOOR) != 0) {
            val cov = provenance.evidence.stagingCoverage
            val floorPct = (constants.minStagingCoverage * 100.0).roundToInt()
            all += if (cov != null) "STAGING ${(cov * 100.0).roundToInt()}% / $floorPct%" else "STAGING"
        }
        if ((mask and LowConfidenceCauses.CORRECTED_BEATS_ABOVE_CAP) != 0) {
            val frac = provenance.evidence.correctedBeatFrac
            val capPct = (constants.maxCorrectedBeatFrac * 100.0).roundToInt()
            all += if (frac != null) "CORRECTED BEATS ${(frac * 100.0).roundToInt()}% / $capPct%" else "CORRECTED BEATS"
        }
        if ((mask and LowConfidenceCauses.HRV_OVERCOUNT_DIAGNOSTIC) != 0) {
            all += "HRV OVER-COUNT"
        }
        if ((mask and LowConfidenceCauses.RESP_ESTIMATED) != 0) {
            all += "RESP ESTIMATED"
        }
        if ((mask and LowConfidenceCauses.BASELINE_STALE) != 0) {
            all += "BASELINE STALE"
        }
        if ((mask and LowConfidenceCauses.IMPORT_SEEDED) != 0) {
            all += "IMPORT-SEEDED"
        }

        if (all.size <= 3) return all
        val overflow = all.size - 3
        return listOf(all[0], all[1], "${all[2]} +$overflow")
    }

    /** Single typed key/value row for the `NO CHARGE` block on unscored nights. */
    fun missingChargeRow(provenance: ChargeProvenance): Pair<String, String>? {
        if (provenance.scoreRaw != null && provenance.reason == ChargeReason.SCORED.wire) return null
        return when (ChargeReason.fromStorageCode(provenance.reasonCode)) {
            ChargeReason.NO_SLEEP -> "SLEEP" to "NOT DETECTED"
            ChargeReason.OFF_WRIST -> "STRAP" to "OFF WRIST"
            ChargeReason.SLEEP_UNSETTLED -> "SLEEP" to "SYNCING"
            ChargeReason.HRV_MISSING -> "HRV" to "NO VALUE"
            ChargeReason.HRV_REFUSED_OVERCOUNT -> "HRV" to "REFUSED · OVER-COUNT"
            ChargeReason.LOW_CONFIDENCE -> {
                if ((provenance.lowCausesMask and LowConfidenceCauses.BASELINE_STALE) != 0) {
                    "HRV BASELINE" to "STALE"
                } else {
                    "COVERAGE" to "LOW CONFIDENCE"
                }
            }
            ChargeReason.RHR_MISSING -> "RESTING HR" to "NO VALUE"
            ChargeReason.HRV_BASELINE_CALIBRATING -> {
                val have = provenance.reasonDetail?.have ?: 0
                val need = provenance.reasonDetail?.need ?: 4
                "HRV BASELINE" to "$have / $need NIGHTS"
            }
            ChargeReason.HRV_BASELINE_RECALIBRATING -> {
                val have = provenance.reasonDetail?.have ?: 0
                val need = provenance.reasonDetail?.need ?: 4
                val reset = provenance.reasonDetail?.epochDay?.let(::formatShortDate)
                val suffix = if (reset != null) " · RESET $reset" else ""
                "HRV BASELINE" to "$have / $need NIGHTS$suffix"
            }
            ChargeReason.INVALID_INPUT -> {
                val hrvBad = provenance.terms.firstOrNull { it.id == "hrv" }?.quality == TermQuality.REFUSED.wire
                val rhrBad = provenance.terms.firstOrNull { it.id == "rhr" }?.quality == TermQuality.REFUSED.wire
                val key = when {
                    hrvBad -> "HRV"
                    rhrBad -> "RESTING HR"
                    else -> "INPUT"
                }
                key to "OUT OF RANGE"
            }
            ChargeReason.REFUSED_OTHER, ChargeReason.SCORED -> "SCORE" to "NOT COMPUTED"
        }
    }

    /** Four-line mono telemetry drawer for one term inside the breakdown accordion. */
    fun driverTelemetryLines(term: ChargeTermProvenance): TelemetryDrawerLines {
        val inputLine = "INPUT  ${inputQualityLabel(term.quality)}"
        if (term.effectiveWeight == null) {
            return TelemetryDrawerLines(
                baselineLine = null,
                zWeightLine = null,
                sensitivityLine = null,
                inputLine = inputLine,
            )
        }

        val baselineLine: String? = when (term.id) {
            "rest" -> "CENTRE  85%   SCALE  12%"
            "hrv" -> term.baseline?.let { b ->
                val mean = b.meanDisplay.roundToInt()
                val sig = b.sigmaDisplayPlus.roundToInt()
                "BASELINE  $mean ± $sig ms   ${b.nightsUsed} NIGHTS · ${b.status.uppercase(Locale.US)}"
            }
            "rhr" -> term.baseline?.let { b ->
                val mean = b.meanDisplay.roundToInt()
                val sig = b.sigmaDisplayPlus.roundToInt()
                "BASELINE  $mean ± $sig bpm   ${b.nightsUsed} NIGHTS · ${b.status.uppercase(Locale.US)}"
            }
            "resp" -> term.baseline?.let { b ->
                val mean = String.format(Locale.US, "%.1f", b.meanDisplay)
                val sig = String.format(Locale.US, "%.1f", b.sigmaDisplayPlus)
                "BASELINE  $mean ± $sig br/min   ${b.nightsUsed} NIGHTS · ${b.status.uppercase(Locale.US)}"
            }
            "skin" -> term.baseline?.let { b ->
                val mean = String.format(Locale.US, "%.1f", b.meanDisplay)
                val sig = String.format(Locale.US, "%.1f", b.sigmaDisplayPlus)
                "BASELINE  $mean ± $sig °C   ${b.nightsUsed} NIGHTS · ${b.status.uppercase(Locale.US)}"
            }
            else -> null
        }

        val zWeightLine: String? = if (term.rawZ != null) {
            val rawStr = signedDecimal(term.rawZ, 2)
            val zPart = if (term.saturatedZ != null && abs(term.rawZ - term.saturatedZ) > 0.05) {
                "Z  $rawStr → ${signedDecimal(term.saturatedZ, 2)}"
            } else {
                "Z  $rawStr"
            }
            val wStr = String.format(Locale.US, "%.2f", term.effectiveWeight)
            "$zPart   WEIGHT  $wStr"
        } else null

        val sensitivityLine: String? = term.sensitivity?.let { s ->
            if (s.plus1Sigma == null && s.minus1Sigma == null) {
                null
            } else {
                val pStr = s.plus1Sigma?.let { signedDecimal(it, 1) } ?: "—"
                val mStr = s.minus1Sigma?.let { signedDecimal(it, 1) } ?: "—"
                "±1σ  $pStr / $mStr pts"
            }
        }

        return TelemetryDrawerLines(
            baselineLine = baselineLine,
            zWeightLine = zWeightLine,
            sensitivityLine = sensitivityLine,
            inputLine = inputLine,
        )
    }

    /** Human label for an omitted term row rendered under scored drivers. */
    fun omittedTermRow(term: ChargeTermProvenance): Pair<String, String> {
        val label = when (term.id) {
            "hrv" -> "HEART RATE VARIABILITY"
            "rhr" -> "RESTING HEART RATE"
            "rest" -> "SLEEP QUALITY"
            "resp" -> "RESPIRATORY RATE"
            "skin" -> "SKIN TEMPERATURE"
            else -> term.id.uppercase(Locale.US)
        }
        return label to inputQualityLabel(term.quality)
    }

    /** Quiet shadow strip rows displayed in σ units only (never a competing 0–100 score). */
    fun shadowStripRows(provenance: ChargeProvenance): List<ShadowStripRow> {
        val ch = provenance.challengers ?: return emptyList()
        val out = mutableListOf<ShadowStripRow>()
        ch.lnRmssd7v60?.let { a ->
            val status = when (a.band) {
                "above" -> "ABOVE BAND"
                "below" -> "BELOW BAND"
                else -> "WITHIN BAND"
            }
            out += ShadowStripRow("LN RMSSD 7/60", status, "${signedDecimal(a.z, 2)}σ")
        }
        ch.madDeadzone?.let { b ->
            val status = when {
                b.z > 0.25 -> "ABOVE"
                b.z < -0.25 -> "BELOW"
                else -> "WITHIN"
            }
            out += ShadowStripRow("MAD DEAD-ZONE", status, "${signedDecimal(b.z, 2)}σ")
        }
        return out
    }

    /** Trailing header label for the `BASELINES` panel on Recovery deep dive. */
    fun baselinesPanelTrailing(provenance: ChargeProvenance): String {
        val snap = provenance.recalSnapshot?.takeIf { it.epochDay <= provenance.day }
        if (snap != null && snap.epochDay.isNotEmpty()) {
            val formatted = formatShortDate(snap.epochDay) ?: snap.epochDay
            return "SINCE RESET $formatted"
        }
        val anchor = provenance.anchorDay?.let(::formatShortDate)
        return if (anchor != null) "ANCHOR $anchor" else "PERSONAL BASELINES"
    }

    /** Compact baseline rows (HRV, RHR, RESP, SKIN) with optional recalibration `Δ`. */
    fun baselinesPanelRows(provenance: ChargeProvenance): List<BaselinePanelRow> {
        val snap = provenance.recalSnapshot?.takeIf { it.epochDay <= provenance.day }
        val byId = provenance.terms.associateBy { it.id }
        val order = listOf("hrv" to "HRV", "rhr" to "RESTING HR", "resp" to "RESPIRATION", "skin" to "SKIN TEMP")
        return order.mapNotNull { (id, label) ->
            val b = byId[id]?.baseline?.takeIf { it.nightsUsed > 0 } ?: return@mapNotNull null
            val valueText = when (id) {
                "hrv" -> "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} ms"
                "rhr" -> "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} bpm"
                "resp" -> String.format(Locale.US, "%.1f ± %.1f", b.meanDisplay, b.sigmaDisplayPlus)
                "skin" -> String.format(Locale.US, "%.1f ± %.1f °C", b.meanDisplay, b.sigmaDisplayPlus)
                else -> String.format(Locale.US, "%.1f", b.meanDisplay)
            }
            val statusText = "${b.nightsUsed} · ${b.status.uppercase(Locale.US)}"
            val deltaText: String? = when (id) {
                "hrv" -> snap?.hrv?.let { s ->
                    val prevMs = if (b.domain == "ln") exp(s.mu) else s.mu
                    val d = b.meanDisplay - prevMs
                    "Δ ${signedDecimal(d, 0)}"
                }
                "rhr" -> snap?.rhr?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                "resp" -> snap?.resp?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                "skin" -> snap?.skin?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                else -> null
            }
            BaselinePanelRow(id, label, valueText, statusText, deltaText)
        }
    }

    /** Canonical fever check for Journal Impact exclusion (provenance flag first, fallback >= 1.0 °C). */
    fun isFeverConfoundedDay(
        provenance: ChargeProvenance?,
        skinTempDevC: Double?,
        userLoggedFever: Boolean = false,
    ): Boolean {
        if (userLoggedFever) return true
        if (provenance != null && provenance.state == "stored") {
            val feverBits = ChargeFlags.FEVER_DETECTED or
                ChargeFlags.FEVER_USER_LOGGED or
                ChargeFlags.FEVER_EXCLUDED_FROM_BASELINE
            return (provenance.flagsMask and feverBits) != 0
        }
        return skinTempDevC != null && skinTempDevC.isFinite() && skinTempDevC >= 1.0
    }

    fun inputQualityLabel(quality: String): String = when (quality) {
        TermQuality.MEASURED.wire -> "MEASURED"
        TermQuality.ESTIMATED_RR.wire -> "ESTIMATED · R-R"
        TermQuality.ESTIMATED_STAGES.wire -> "ESTIMATED · STAGES"
        TermQuality.NO_BASELINE.wire -> "NO BASELINE"
        TermQuality.REFUSED.wire -> "REFUSED"
        else -> "ABSENT"
    }

    fun signedDecimal(value: Double, digits: Int): String {
        val cleaned = if (abs(value) < 0.000001) 0.0 else value
        val fmt = String.format(Locale.US, "%+.${digits}f", cleaned)
        return fmt.replace('-', '−')
    }

    fun formatShortDate(iso: String): String? = runCatching {
        LocalDate.parse(iso).format(shortDateFmt).uppercase(Locale.US)
    }.getOrNull()
}
