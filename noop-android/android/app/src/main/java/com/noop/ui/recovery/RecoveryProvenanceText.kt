package com.noop.ui.recovery

import com.noop.ui.trends.GooseMetricKey
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.domain.logicalDayNow
import com.noop.ui.glossary.GooseGlossary

import com.noop.analytics.ChargeFlags
import com.noop.analytics.ChargeModelConstants
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.LowConfidenceCauses
import com.noop.analytics.TermQuality
import com.noop.data.CoreReadDay
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, Compose-free text and telemetry formatter for Charge provenance UI surfaces (W5.4, #68).
 * Pinned by `GooseUiLogicTest`.
 */
object GooseChargeProvenanceText {

    data class TelemetryDrawerLines(
        val baselineLine: String?,
        val zWeightLine: String?,
        val sensitivityLine: String?,
        val inputLine: String,
    )

    data class UnscoredSignal(
        val label: String,
        val status: String,
        val sigmaText: String,
    )

    data class BaselineEntry(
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
        "stored" -> provenance.modelVersion?.replaceFirstChar { it.titlecase(Locale.US) }
        "legacy" -> "Legacy"
        "imported" -> "Imported"
        else -> null
    }

    /** Provenance of a different score or a local refusal cannot explain the displayed headline. */
    fun forHeadline(provenance: ChargeProvenance?, day: CoreReadDay?): ChargeProvenance? =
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
            all += if (w != null) "HRV windows $w / ${constants.minHrvWindows}" else "HRV windows"
        }
        if ((mask and LowConfidenceCauses.STAGING_COVERAGE_BELOW_FLOOR) != 0) {
            val cov = provenance.evidence.stagingCoverage
            val floorPct = (constants.minStagingCoverage * 100.0).roundToInt()
            all += if (cov != null) "Staging ${(cov * 100.0).roundToInt()}% / $floorPct%" else "Staging"
        }
        if ((mask and LowConfidenceCauses.CORRECTED_BEATS_ABOVE_CAP) != 0) {
            val frac = provenance.evidence.correctedBeatFrac
            val capPct = (constants.maxCorrectedBeatFrac * 100.0).roundToInt()
            all += if (frac != null) "Corrected beats ${(frac * 100.0).roundToInt()}% / $capPct%" else "Corrected beats"
        }
        if ((mask and LowConfidenceCauses.HRV_OVERCOUNT_DIAGNOSTIC) != 0) {
            all += "HRV over-count"
        }
        if ((mask and LowConfidenceCauses.RESP_ESTIMATED) != 0) {
            all += "Resp estimated"
        }
        if ((mask and LowConfidenceCauses.BASELINE_STALE) != 0) {
            all += "Baseline stale"
        }
        if ((mask and LowConfidenceCauses.IMPORT_SEEDED) != 0) {
            all += "Import-seeded"
        }

        if (all.size <= 3) return all
        val overflow = all.size - 3
        return listOf(all[0], all[1], "${all[2]} +$overflow")
    }

    /** Single typed key/value row for the unscored block on unscored nights. */
    fun missingChargeRow(provenance: ChargeProvenance): Pair<String, String>? {
        if (provenance.scoreRaw != null && provenance.reason == ChargeReason.SCORED.wire) return null
        return when (ChargeReason.fromStorageCode(provenance.reasonCode)) {
            ChargeReason.NO_SLEEP -> "Sleep" to "Not detected"
            ChargeReason.OFF_WRIST -> "Strap" to "Off wrist"
            ChargeReason.SLEEP_UNSETTLED -> "Sleep" to "Syncing"
            ChargeReason.HRV_MISSING -> "HRV" to "No value"
            ChargeReason.HRV_TOO_FEW_BEATS -> "HRV" to "Too few clean beats"
            ChargeReason.WATCH_ONLY -> "HRV" to GooseMissing.WatchOnly.text
            ChargeReason.HRV_REFUSED_OVERCOUNT -> "HRV" to "Refused · over-count"
            ChargeReason.LOW_CONFIDENCE -> {
                if ((provenance.lowCausesMask and LowConfidenceCauses.BASELINE_STALE) != 0) {
                    "HRV baseline" to "Stale"
                } else {
                    "Coverage" to "Low confidence"
                }
            }
            ChargeReason.RHR_MISSING -> "Resting HR" to "No value"
            ChargeReason.RHR_TOO_FEW_READINGS -> "Resting HR" to "Not enough heart rate"
            ChargeReason.HRV_BASELINE_CALIBRATING -> {
                val have = provenance.reasonDetail?.have ?: 0
                val need = provenance.reasonDetail?.need ?: 4
                "HRV baseline" to "$have / $need nights"
            }
            ChargeReason.HRV_BASELINE_RECALIBRATING -> {
                val have = provenance.reasonDetail?.have ?: 0
                val need = provenance.reasonDetail?.need ?: 4
                val reset = provenance.reasonDetail?.epochDay?.let(::formatShortDate)
                val suffix = if (reset != null) " · reset $reset" else ""
                "HRV baseline" to "$have / $need nights$suffix"
            }
            ChargeReason.INVALID_INPUT -> {
                val hrvBad = provenance.terms.firstOrNull { it.id == "hrv" }?.quality == TermQuality.REFUSED.wire
                val rhrBad = provenance.terms.firstOrNull { it.id == "rhr" }?.quality == TermQuality.REFUSED.wire
                val key = when {
                    hrvBad -> "HRV"
                    rhrBad -> "Resting HR"
                    else -> "Input"
                }
                key to "Out of range"
            }
            ChargeReason.REFUSED_OTHER, ChargeReason.SCORED -> "Score" to "Not computed"
        }
    }

    /** "mean ± sigma unit" for skin temperature, both numbers through the one catalog conversion. */
    private fun skinMeanSigma(mean: Double, sigma: Double, temp: TemperatureUnit): String {
        val skin = GooseMetricKey.SkinTemp
        return String.format(
            Locale.US, "%.1f ± %.1f %s",
            skin.displayMagnitude(mean, UnitSystem.METRIC, temp),
            skin.displayMagnitude(sigma, UnitSystem.METRIC, temp),
            skin.displayUnit(UnitSystem.METRIC, temp),
        )
    }

    /** Four-line telemetry drawer for one term inside the breakdown accordion. */
    fun driverTelemetryLines(term: ChargeTermProvenance, temp: TemperatureUnit): TelemetryDrawerLines {
        val inputLine = "Input  ${inputQualityLabel(term.quality)}"
        if (term.effectiveWeight == null) {
            return TelemetryDrawerLines(
                baselineLine = null,
                zWeightLine = null,
                sensitivityLine = null,
                inputLine = inputLine,
            )
        }

        val baselineLine: String? = when (term.id) {
            "rest" -> "Centre  85%   Scale  12%"
            "hrv" -> term.baseline?.let { b ->
                val mean = b.meanDisplay.roundToInt()
                val sig = b.sigmaDisplayPlus.roundToInt()
                "Baseline  $mean ± $sig ms   ${b.nightsUsed} nights · ${b.status.lowercase(Locale.US)}"
            }
            "rhr" -> term.baseline?.let { b ->
                val mean = b.meanDisplay.roundToInt()
                val sig = b.sigmaDisplayPlus.roundToInt()
                "Baseline  $mean ± $sig bpm   ${b.nightsUsed} nights · ${b.status.lowercase(Locale.US)}"
            }
            "resp" -> term.baseline?.let { b ->
                val mean = String.format(Locale.US, "%.1f", b.meanDisplay)
                val sig = String.format(Locale.US, "%.1f", b.sigmaDisplayPlus)
                "Baseline  $mean ± $sig br/min   ${b.nightsUsed} nights · ${b.status.lowercase(Locale.US)}"
            }
            "skin" -> term.baseline?.let { b ->
                "Baseline  ${skinMeanSigma(b.meanDisplay, b.sigmaDisplayPlus, temp)}   ${b.nightsUsed} nights · ${b.status.lowercase(Locale.US)}"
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
            "$zPart   Weight  $wStr"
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

    /** The glossary's name for a scoring term. */
    fun termLabel(termId: String): String = when (termId) {
        "hrv" -> GooseGlossary.HRV
        "rhr" -> GooseGlossary.RESTING_HR
        "rest" -> GooseGlossary.SLEEP
        "resp" -> GooseGlossary.RESPIRATORY_RATE
        "skin" -> GooseGlossary.SKIN_TEMP
        else -> termId.replaceFirstChar { it.titlecase(Locale.US) }
    }

    /** Human label for an omitted term row rendered under scored drivers. */
    fun omittedTermRow(term: ChargeTermProvenance): Pair<String, String> {
        return termLabel(term.id) to if (term.quality == "absent") "—" else inputQualityLabel(term.quality)
    }

    /** Quiet shadow strip rows displayed in σ units only (never a competing 0–100 score). */
    fun shadowStripRows(provenance: ChargeProvenance): List<UnscoredSignal> {
        val ch = provenance.challengers ?: return emptyList()
        val out = mutableListOf<UnscoredSignal>()
        ch.lnRmssd7v60?.let { a ->
            val status = when (a.band) {
                "above" -> "Above usual"
                "below" -> "Below usual"
                else -> "Within usual"
            }
            out += UnscoredSignal("HRV, 7 vs 60 nights", status, "${signedDecimal(a.z, 2)} SD")
        }
        ch.madDeadzone?.let { b ->
            val status = when {
                b.z > 0.25 -> "Above usual"
                b.z < -0.25 -> "Below usual"
                else -> "Within usual"
            }
            out += UnscoredSignal("HRV, robust check", status, "${signedDecimal(b.z, 2)} SD")
        }
        return out
    }

    /** Trailing header label for the baselines panel on Recovery deep dive. */
    fun baselinesPanelTrailing(provenance: ChargeProvenance): String {
        val snap = provenance.recalSnapshot?.takeIf { it.epochDay <= provenance.day }
        if (snap != null && snap.epochDay.isNotEmpty()) {
            val formatted = formatShortDate(snap.epochDay) ?: snap.epochDay
            return "Since reset $formatted"
        }
        val anchor = provenance.anchorDay?.let(::formatShortDate)
        return if (anchor != null) "Anchor $anchor" else "Personal baselines"
    }

    /** Compact baseline rows (HRV, Resting HR, Respiration, Skin temp) with optional recalibration `Δ`. */
    fun baselinesPanelRows(provenance: ChargeProvenance, temp: TemperatureUnit): List<BaselineEntry> {
        val snap = provenance.recalSnapshot?.takeIf { it.epochDay <= provenance.day }
        val byId = provenance.terms.associateBy { it.id }
        val order = listOf("hrv" to "HRV", "rhr" to "Resting HR", "resp" to "Respiration", "skin" to "Skin temp")
        return order.mapNotNull { (id, label) ->
            val b = byId[id]?.baseline?.takeIf { it.nightsUsed > 0 } ?: return@mapNotNull null
            val valueText = when (id) {
                "hrv" -> "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} ms"
                "rhr" -> "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} bpm"
                "resp" -> String.format(Locale.US, "%.1f ± %.1f", b.meanDisplay, b.sigmaDisplayPlus)
                "skin" -> skinMeanSigma(b.meanDisplay, b.sigmaDisplayPlus, temp)
                else -> String.format(Locale.US, "%.1f", b.meanDisplay)
            }
            val statusText = "${b.nightsUsed} · ${b.status.lowercase(Locale.US)}"
            val deltaText: String? = when (id) {
                "hrv" -> snap?.hrv?.let { s ->
                    val prevMs = s.meanDisplay(b.domain)
                    val d = b.meanDisplay - prevMs
                    "Δ ${signedDecimal(d, 0)}"
                }
                "rhr" -> snap?.rhr?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                "resp" -> snap?.resp?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                "skin" -> snap?.skin?.let { s -> "Δ ${signedDecimal(b.meanDisplay - s.mu, 1)}" }
                else -> null
            }
            BaselineEntry(id, label, valueText, statusText, deltaText)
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
        TermQuality.MEASURED.wire -> "Measured"
        TermQuality.ESTIMATED_RR.wire -> "Estimated · R-R"
        TermQuality.ESTIMATED_STAGES.wire -> "Estimated · stages"
        TermQuality.NO_BASELINE.wire -> "No baseline"
        TermQuality.REFUSED.wire -> "Refused"
        else -> "Absent"
    }

    fun signedDecimal(value: Double, digits: Int): String {
        val cleaned = if (abs(value) < 0.000001) 0.0 else value
        val fmt = String.format(Locale.US, "%+.${digits}f", cleaned)
        return fmt.replace('-', '−')
    }

    /** `Thu 3 Dec`, or null when [iso] is not a date. */
    fun formatShortDate(iso: String): String? =
        runCatching { LocalDate.parse(iso) }.getOrNull()?.let { GooseFormatter.shortDate(it, today = logicalDayNow()) }
}
