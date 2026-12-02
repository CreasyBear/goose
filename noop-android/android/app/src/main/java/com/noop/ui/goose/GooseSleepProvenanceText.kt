package com.noop.ui.goose

import com.noop.analytics.SleepBandVeto
import com.noop.analytics.SleepClockSource
import com.noop.analytics.SleepEpochKind
import com.noop.analytics.SleepNapCandidate
import com.noop.analytics.SleepProvenance
import com.noop.analytics.SleepProvenanceFlags
import com.noop.analytics.SleepProvenanceState
import com.noop.analytics.SleepRegularity
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure formatting helpers for W5.3 Sleep Telemetry, Hypnogram overlays, Nap candidates, and Regularity cells.
 * Zero preachy prose, zero instructional crutches; unit-tested directly in `GooseUiLogicTest`.
 */
object GooseSleepProvenanceText {
    data class OverlaySpan(val startTs: Long, val endTs: Long, val kind: SleepEpochKind)

    fun overlaySpans(epochs: CoreSleepEpochs.Night?): List<OverlaySpan> {
        if (epochs == null || epochs.n <= 0 || epochs.kind.isEmpty()) return emptyList()
        val out = ArrayList<OverlaySpan>()
        var curKind: SleepEpochKind? = null
        var runStart = epochs.startTs
        for (i in 0 until minOf(epochs.n, epochs.kind.size)) {
            val k = SleepEpochKind.fromCode(epochs.kind[i])
            val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
            if (k != curKind) {
                val prev = curKind
                if (prev != null && prev != SleepEpochKind.SCORED) {
                    out.add(OverlaySpan(runStart, t0, prev))
                }
                curKind = k
                runStart = t0
            }
        }
        val last = curKind
        if (last != null && last != SleepEpochKind.SCORED) {
            out.add(OverlaySpan(runStart, epochs.endTs, last))
        }
        return out
    }

    fun scrubLabel(timeText: String, stage: HypnogramStage, kind: SleepEpochKind, bpm: Int?): String {
        val hrText = bpm?.let { " · $it bpm" }.orEmpty()
        return when (kind) {
            SleepEpochKind.SCORED -> "$timeText · ${stage.scrubLabel}$hrText"
            SleepEpochKind.UNSURE -> "$timeText · ${stage.scrubLabel} · UNSURE"
            SleepEpochKind.UNSCORED -> "$timeText · UNSCORED"
            SleepEpochKind.EXCLUDED_OFF_WRIST -> "$timeText · EXCLUDED · OFF WRIST"
            SleepEpochKind.EXCLUDED_ON_WRIST -> "$timeText · EXCLUDED · WEAR FLAG"
            SleepEpochKind.EXCLUDED_HR_FLAG -> "$timeText · EXCLUDED · HR FLAG"
            SleepEpochKind.EXCLUDED_RR_OVERCOUNT -> "$timeText · EXCLUDED · R-R"
        }
    }

    fun headerTag(p: SleepProvenance): String = when (p.state) {
        SleepProvenanceState.LEGACY -> "LEGACY"
        SleepProvenanceState.IMPORTED -> "IMPORTED"
        SleepProvenanceState.STALE -> "RECOMPUTING"
        SleepProvenanceState.NONE -> "—"
        else -> {
            val m = p.method?.uppercase(Locale.US) ?: if (p.state == SleepProvenanceState.EDITED) "EDITED" else "—"
            val eng = p.engine?.let { " · ENGINE $it" }.orEmpty()
            "$m$eng"
        }
    }

    fun coveragePercentText(presentSeconds: Int?, expectedSeconds: Int?): String {
        if (presentSeconds == null || expectedSeconds == null || expectedSeconds <= 0) return "—"
        val tenths = ((1000.0 * presentSeconds) / expectedSeconds).roundToInt()
        return "${tenths / 10}.${tenths % 10}%"
    }

    fun clockText(source: SleepClockSource, offsetS: Int): String = when (source) {
        SleepClockSource.PHONE_RECEIPT -> "PHONE"
        SleepClockSource.STRAP_CLOCK_CORRECTED -> {
            val sign = if (offsetS >= 0) "+" else "-"
            if (offsetS == 0) "STRAP · CORRECTED" else "STRAP · CORRECTED $sign${abs(offsetS)}s"
        }
        SleepClockSource.STRAP_CLOCK_RAW -> "STRAP · RAW"
        SleepClockSource.IMPORTED -> "IMPORTED"
        SleepClockSource.MIXED -> "MIXED"
        SleepClockSource.UNVERIFIED -> "UNVERIFIED"
        SleepClockSource.BAD_CLOCK -> "BAD CLOCK"
        SleepClockSource.UNKNOWN_LEGACY -> "—"
    }

    fun bandVetoText(veto: SleepBandVeto): String = when (veto) {
        SleepBandVeto.OFF -> "OFF"
        SleepBandVeto.SHADOW -> "SHADOW"
        SleepBandVeto.APPLIED -> "APPLIED"
    }

    fun sourceLine(p: SleepProvenance): String? = when (p.originCode) {
        2 -> "HAND-EDITED · RESTAGED"
        3 -> "HAND-EDITED · RECLIPPED"
        4 -> "MANUAL"
        else -> null
    }

    fun unsureRowValue(p: SleepProvenance): String {
        val pct = p.unsurePercent ?: return "—"
        return "$pct% · ${p.epochsUnsure} OF ${p.epochsScored}"
    }

    fun unscoredRowValue(epochsUnscored: Int): String {
        val mins = (epochsUnscored * 30) / 60
        return "$epochsUnscored · ${mins}m"
    }

    fun excludedBreakdown(p: SleepProvenance): String {
        val parts = ArrayList<String>()
        if (p.excludedOffWrist > 0) parts.add("OFF WRIST ${p.excludedOffWrist}")
        if (p.excludedOnWrist > 0) parts.add("WEAR FLAG ${p.excludedOnWrist}")
        if (p.excludedHrFlag > 0) parts.add("HR FLAG ${p.excludedHrFlag}")
        if (p.excludedRrOvercount > 0) parts.add("R-R ${p.excludedRrOvercount}")
        p.excludedRrCount?.takeIf { it > 0 }?.let { parts.add("R-R COUNT $it") }
        return parts.joinToString(" · ")
    }

    fun hasClockWarning(p: SleepProvenance): Boolean =
        (p.flagsMask and SleepProvenanceFlags.CLOCK_BAD) != 0

    fun napCandidateSummary(c: SleepNapCandidate, startText: String, endText: String): String {
        val durMin = ((c.end - c.start).coerceAtLeast(0L) / 60L).toInt()
        val hrPart = c.meanHr?.let { " · $it bpm" }.orEmpty()
        return "$startText–$endText · ${durMin}m$hrPart"
    }

    fun regularityValue(reg: SleepRegularity?): String =
        reg?.sri?.let { it.roundToInt().toString() } ?: "—"

    fun regularityCaption(reg: SleepRegularity?): String {
        if (reg == null) return "SRI · —"
        return if (reg.sri != null) {
            "SRI · OBSERVED WORN EPOCHS"
        } else {
            "${reg.matchedPairs} OF 240 PAIRS"
        }
    }

    fun midsleepValue(reg: SleepRegularity?): String {
        val mins = reg?.midsleepMeanMin ?: reg?.midsleepMin ?: return "—"
        val wrapped = ((mins % 1440) + 1440) % 1440
        return String.format(Locale.US, "%02d:%02d", wrapped / 60, wrapped % 60)
    }

    fun midsleepCaption(reg: SleepRegularity?): String {
        if (reg == null) return "MIDSLEEP"
        val sd = reg.midsleepSdMin?.roundToInt()
        return if (sd != null && reg.nightsUsed >= 2) {
            "±${sd}m · ${reg.nightsUsed} NIGHTS"
        } else if (reg.midsleepMin != null) {
            "NIGHT MIDPOINT"
        } else {
            "AWAITING 2 NIGHTS"
        }
    }

    // -------------------------------------------------------------------------
    // Additive S2 Sleep Architecture, Scrubber Calibration & Sheet Helpers
    // -------------------------------------------------------------------------

    data class StageRibbonSegment(val key: String, val fraction: Float)

    data class DisplayedStageTotals(
        val awakeMin: Double,
        val unknownMin: Double,
    )

    /**
     * Computes scored awake minutes net of unscored (`unknown`) minutes.
     *
     * `GooseLogic.reconcileSleepBreakdown` derives `awakeMin` as `(inBedMin - asleepMin)`, which
     * already includes unscored (`unknown`) time inside the sleep window. Subtracting `unknownMin`
     * prevents double-counting unscored time in both the proportion ribbon and stage meter rows.
     */
    fun scoredAwakeMinutes(rawAwakeMin: Double, unknownMin: Double): Double {
        val safeAwake = if (rawAwakeMin.isFinite()) rawAwakeMin.coerceAtLeast(0.0) else 0.0
        val safeUnknown = if (unknownMin.isFinite()) unknownMin.coerceAtLeast(0.0) else 0.0
        return (safeAwake - safeUnknown).coerceAtLeast(0.0)
    }

    /**
     * Reconciles displayed `Awake` vs `Unscored` minutes across both timed `night.stages` and the
     * real `CoreRead.Night.minutes != null` DTO shape so unstaged sleep is NEVER rendered as Awake (`H1`).
     */
    fun reconcileDisplayedStageTotals(
        night: CoreRead.Night?,
        rawAwakeMin: Double,
        stageUnknownMin: Double,
        sleepProvenance: SleepProvenance? = null,
    ): DisplayedStageTotals {
        val safeRawAwake = if (rawAwakeMin.isFinite()) rawAwakeMin.coerceAtLeast(0.0) else 0.0
        val safeStageUnknown = if (stageUnknownMin.isFinite()) stageUnknownMin.coerceAtLeast(0.0) else 0.0
        val provenanceUnscoredMin = (sleepProvenance?.epochsUnscored ?: 0).coerceAtLeast(0) * 0.5
        val mins = night?.minutes
        if (mins != null) {
            val wakeKeys = setOf("awake", "wake")
            val scoredKeys = setOf("awake", "wake", "light", "deep", "sws", "rem")
            val hasExplicitWakeKey = mins.keys.any { it.trim().lowercase(Locale.US) in wakeKeys }
            val explicitWake = mins.entries
                .filter { it.key.trim().lowercase(Locale.US) in wakeKeys }
                .sumOf { it.value.takeIf(Double::isFinite)?.coerceAtLeast(0.0) ?: 0.0 }
            val explicitUnstaged = mins.entries
                .filter { it.key.trim().lowercase(Locale.US) !in scoredKeys }
                .sumOf { it.value.takeIf(Double::isFinite)?.coerceAtLeast(0.0) ?: 0.0 }
            if (night.stages.isNotEmpty()) {
                val unknownMin = maxOf(safeStageUnknown, provenanceUnscoredMin, explicitUnstaged)
                return DisplayedStageTotals(
                    awakeMin = scoredAwakeMinutes(safeRawAwake, unknownMin),
                    unknownMin = unknownMin,
                )
            }
            if (mins.isEmpty() && safeStageUnknown == 0.0 && provenanceUnscoredMin == 0.0) {
                return DisplayedStageTotals(awakeMin = 0.0, unknownMin = safeRawAwake)
            }
            val implicitUnstagedFromWake = if (hasExplicitWakeKey) {
                (safeRawAwake - explicitWake).coerceAtLeast(0.0)
            } else {
                0.0
            }
            val unknownMin = maxOf(safeStageUnknown, provenanceUnscoredMin, explicitUnstaged, implicitUnstagedFromWake)
            val netAwake = scoredAwakeMinutes(safeRawAwake, unknownMin)
            val awakeMin = if (hasExplicitWakeKey) {
                minOf(explicitWake, netAwake)
            } else {
                netAwake
            }
            return DisplayedStageTotals(awakeMin = awakeMin, unknownMin = unknownMin)
        }
        val unknownMin = maxOf(safeStageUnknown, provenanceUnscoredMin)
        return DisplayedStageTotals(
            awakeMin = scoredAwakeMinutes(safeRawAwake, unknownMin),
            unknownMin = unknownMin,
        )
    }

    fun stageRibbonSegments(
        deepMin: Double,
        remMin: Double,
        lightMin: Double,
        awakeMin: Double,
        unknownMin: Double = 0.0,
    ): List<StageRibbonSegment> {
        val raw = listOf(
            "deep" to deepMin,
            "rem" to remMin,
            "light" to lightMin,
            "awake" to awakeMin,
            "unknown" to unknownMin,
        ).mapNotNull { (k, v) ->
            if (v.isFinite() && v > 0.0) k to v else null
        }
        val total = raw.sumOf { it.second }
        if (total <= 0.0 || !total.isFinite()) return emptyList()
        return raw.map { (k, v) -> StageRibbonSegment(k, (v / total).toFloat().coerceIn(0f, 1f)) }
    }

    fun sleepHeaderStatusTag(
        isSettling: Boolean,
        isEdited: Boolean,
        isTotalsOnlyCsv: Boolean,
        dayProvenance: GooseDayProvenance? = null,
        sleepProvenanceState: SleepProvenanceState? = null,
    ): String? = when {
        isSettling -> "SETTLING"
        isEdited -> "EDITED"
        dayProvenance == GooseDayProvenance.WhoopCsvImport -> "WHOOP CSV"
        sleepProvenanceState == SleepProvenanceState.IMPORTED -> "IMPORTED"
        isTotalsOnlyCsv -> "STAGE TOTALS"
        else -> null
    }

    fun stageTotalsEyebrow(
        isTotalsOnly: Boolean,
        dayProvenance: GooseDayProvenance?,
        sleepProvenanceState: SleepProvenanceState?,
    ): String? {
        if (!isTotalsOnly) return null
        return when {
            dayProvenance == GooseDayProvenance.WhoopCsvImport -> "STAGE TOTALS · WHOOP CSV"
            sleepProvenanceState == SleepProvenanceState.IMPORTED -> "STAGE TOTALS · IMPORTED"
            else -> "STAGE TOTALS"
        }
    }

    fun coverageFraction(presentSeconds: Int?, expectedSeconds: Int?): Float? {
        if (presentSeconds == null || expectedSeconds == null || expectedSeconds <= 0) return null
        return (presentSeconds.toFloat() / expectedSeconds.toFloat()).coerceIn(0f, 1f)
    }

    fun isCoveragePartial(fraction: Float?): Boolean = fraction != null && fraction < 0.70f

    data class OvernightHrCalibration(
        val minBpm: Double,
        val maxBpm: Double,
        val domain: YAxisDomain,
    )

    data class HrScrubAnchor(
        val timestampS: Long,
        val bpm: Double,
    )

    /** Returns true when [ts] falls inside any `UNSCORED` or `EXCLUDED_*` overlay span (`M1`). */
    fun isInsideMaskedOverlaySpan(ts: Long, spans: List<OverlaySpan>): Boolean =
        spans.any { span ->
            (span.kind == SleepEpochKind.UNSCORED || span.kind.isExcluded) &&
                ts >= span.startTs && ts < span.endTs
        }

    /**
     * Splits finite fallback HR samples into gap-aware segments while excluding samples inside
     * masked (`UNSCORED`/`EXCLUDED_*`) overlay spans and breaking segments across any masked span (`H3`, `M1`).
     */
    fun maskedFallbackHrSegments(
        fallbackHrPoints: List<CoreRead.HeartPoint>,
        overlaySpans: List<OverlaySpan>,
        maxGapSec: Long = GooseTelemetryMath.OFF_WRIST_GAP_SEC,
    ): List<List<CoreRead.HeartPoint>> {
        val maskedSpans = overlaySpans.filter { it.kind == SleepEpochKind.UNSCORED || it.kind.isExcluded }
        val filtered = fallbackHrPoints
            .filter { pt -> pt.bpm.isFinite() && !isInsideMaskedOverlaySpan(pt.ts, maskedSpans) }
            .sortedBy { it.ts }
        if (filtered.isEmpty()) return emptyList()
        if (maskedSpans.isEmpty()) return GooseTelemetryMath.splitHeartRateByGaps(filtered, maxGapSec)

        val segments = ArrayList<MutableList<CoreRead.HeartPoint>>()
        var current = mutableListOf(filtered.first())
        for (i in 1 until filtered.size) {
            val prev = filtered[i - 1]
            val cur = filtered[i]
            val crossesMasked = maskedSpans.any { span -> span.startTs < cur.ts && span.endTs > prev.ts }
            if (cur.ts - prev.ts > maxGapSec || crossesMasked) {
                segments.add(current)
                current = mutableListOf(cur)
            } else {
                current.add(cur)
            }
        }
        segments.add(current)
        return segments
    }

    fun overnightHrCalibration(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        overlaySpans: List<OverlaySpan> = overlaySpans(prepared.epochs),
    ): OvernightHrCalibration? {
        val epochs = prepared.epochs
        val epochHr = epochs?.hr
        val values: List<Double> = if (epochs != null && epochHr != null && epochs.n > 0) {
            val count = minOf(epochs.n, epochHr.size, epochs.kind.size)
            val out = ArrayList<Double>(count)
            for (i in 0 until count) {
                val k = SleepEpochKind.fromCode(epochs.kind[i])
                val v = epochHr[i]
                if (k != SleepEpochKind.UNSCORED && !k.isExcluded && v != null && v.isFinite()) {
                    out.add(v)
                }
            }
            out
        } else {
            prepared.fallbackHrPoints.mapNotNull { pt ->
                pt.bpm.takeIf { it.isFinite() && !isInsideMaskedOverlaySpan(pt.ts, overlaySpans) }
            }
        }
        if (values.isEmpty()) return null
        val dom = GooseChartMath.yDomain(values, DomainPolicy(minPadding = 5.0, paddingFraction = 0.08)) ?: return null
        return OvernightHrCalibration(
            minBpm = values.min(),
            maxBpm = values.max(),
            domain = dom,
        )
    }

    /**
     * Resolves the exact `(timestampS, bpm)` anchor on the rendered HR curve for [activeReadout] (`M1`):
     * - When 30s `epochs.hr` is active, locks strictly to epoch center `tCenter` and `epochs.hr[idx]`,
     *   returning `null` on null-HR gaps or excluded/unscored epochs.
     * - When fallback `CoreRead.heartRate` is active, rejects targets and candidate samples inside
     *   `UNSCORED`/excluded overlay spans and locks strictly to the nearest valid finite sample within 300s.
     */
    fun activeHrCurveAnchor(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        activeReadout: GooseSleepEpochScrubMath.EpochTrackReadout?,
        overlaySpans: List<OverlaySpan> = overlaySpans(prepared.epochs),
    ): HrScrubAnchor? {
        if (activeReadout == null) return null
        if (!activeReadout.state.isScorable ||
            activeReadout.kind == SleepEpochKind.UNSCORED ||
            activeReadout.kind?.isExcluded == true
        ) {
            return null
        }
        val epochs = prepared.epochs
        val epochHr = epochs?.hr
        if (epochs != null && epochHr != null && epochs.n > 0) {
            val idx = activeReadout.epochIndex ?: return null
            val count = minOf(epochs.n, epochHr.size, epochs.kind.size)
            if (idx !in 0 until count) return null
            val k = SleepEpochKind.fromCode(epochs.kind[idx])
            if (k == SleepEpochKind.UNSCORED || k.isExcluded) return null
            val bpm = epochHr[idx] ?: return null
            if (!bpm.isFinite()) return null
            val tCenter = epochs.startTs + idx.toLong() * epochs.epochS.toLong() + epochs.epochS / 2L
            return HrScrubAnchor(timestampS = tCenter, bpm = bpm)
        }
        val targetTs = activeReadout.timestampS
        if (isInsideMaskedOverlaySpan(targetTs, overlaySpans)) return null
        val sorted = prepared.fallbackHrPoints.filter { pt ->
            pt.bpm.isFinite() && !isInsideMaskedOverlaySpan(pt.ts, overlaySpans)
        }
        if (sorted.isEmpty()) return null
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid].ts < targetTs) lo = mid + 1 else hi = mid
        }
        val prev = sorted.getOrNull(lo - 1)
        val next = sorted.getOrNull(lo)
        val best = when {
            prev == null -> next
            next == null -> prev
            abs(targetTs - prev.ts) <= abs(next.ts - targetTs) -> prev
            else -> next
        } ?: return null
        if (abs(best.ts - targetTs) > 300L) return null
        return HrScrubAnchor(timestampS = best.ts, bpm = best.bpm)
    }

    enum class SleepTrackLaneKind {
        HR,
        MOTION,
        RSA,
        SKIN_TEMP,
    }

    fun trackLaneReadout(
        kind: SleepTrackLaneKind,
        activeState: ValueState?,
        epochs: CoreSleepEpochs.Night?,
        values: List<Double?>?,
    ): String {
        if (activeState != null) {
            return when (activeState) {
                is ValueState.Excluded -> "EXCLUDED"
                ValueState.Unscored -> "UNSCORED"
                ValueState.Missing, ValueState.Invalid -> "—"
                is ValueState.Measured, is ValueState.Unsure -> {
                    val v = activeState.numericValue ?: return "—"
                    formatSingleTrackValue(kind, v)
                }
            }
        }
        if (epochs == null || values == null || epochs.n <= 0) return "—"
        val count = minOf(epochs.n, values.size, epochs.kind.size)
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val k = SleepEpochKind.fromCode(epochs.kind[i])
            if (k == SleepEpochKind.UNSCORED || k.isExcluded) continue
            val v = values[i] ?: continue
            if (!v.isFinite()) continue
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        if (!lo.isFinite() || !hi.isFinite()) return "—"
        return formatRangeTrackValue(kind, lo, hi)
    }

    /**
     * Maps the strap's persisted v18 BAND `sleep_state` (`(sb >> 4) & 3`) to its honest label:
     * `0` = WAKE, `1` = STILL, `2` = ASLEEP (`SleepStager.bandStateAsleep`), `3` = UP.
     */
    fun bandLaneReadout(activeState: ValueState?): String? {
        if (activeState == null) return null
        return when (activeState) {
            is ValueState.Excluded -> "EXCLUDED"
            ValueState.Unscored -> "UNSCORED"
            ValueState.Missing, ValueState.Invalid -> "—"
            is ValueState.Measured, is ValueState.Unsure -> {
                val code = activeState.numericValue?.roundToInt() ?: return "—"
                when (code) {
                    0 -> "WAKE"
                    1 -> "STILL"
                    2 -> "ASLEEP"
                    3 -> "UP"
                    else -> "—"
                }
            }
        }
    }

    private fun formatSingleTrackValue(kind: SleepTrackLaneKind, value: Double): String = when (kind) {
        SleepTrackLaneKind.HR -> "${value.roundToInt()} bpm"
        SleepTrackLaneKind.MOTION -> String.format(Locale.US, "%.2f g", value)
        SleepTrackLaneKind.RSA -> String.format(Locale.US, "%.2f", value)
        SleepTrackLaneKind.SKIN_TEMP -> String.format(Locale.US, "%.1f °C", value)
    }

    private fun formatRangeTrackValue(kind: SleepTrackLaneKind, lo: Double, hi: Double): String = when (kind) {
        SleepTrackLaneKind.HR -> {
            val l = lo.roundToInt()
            val h = hi.roundToInt()
            if (l == h) "$l bpm" else "$l–$h bpm"
        }
        SleepTrackLaneKind.MOTION -> {
            val l = String.format(Locale.US, "%.2f", lo)
            val h = String.format(Locale.US, "%.2f", hi)
            if (l == h) "$l g" else "$l–$h g"
        }
        SleepTrackLaneKind.RSA -> {
            val l = String.format(Locale.US, "%.2f", lo)
            val h = String.format(Locale.US, "%.2f", hi)
            if (l == h) l else "$l–$h"
        }
        SleepTrackLaneKind.SKIN_TEMP -> {
            val l = String.format(Locale.US, "%.1f", lo)
            val h = String.format(Locale.US, "%.1f", hi)
            if (l == h) "$l °C" else "$l–$h °C"
        }
    }

    fun formatSleepEditDurationPreview(startTs: Long, endTs: Long): String {
        val mins = (endTs - startTs).coerceAtLeast(0L) / 60.0
        return "${GooseLogic.formatDurationMinutes(mins)} in bed"
    }

    fun formatSleepEditDelta(
        originalStartTs: Long,
        originalEndTs: Long,
        startTs: Long,
        endTs: Long,
    ): String? {
        val origMin = ((originalEndTs - originalStartTs) / 60L).toInt()
        val curMin = ((endTs - startTs) / 60L).toInt()
        val diff = curMin - origMin
        if (diff == 0) return null
        return if (diff > 0) "+${diff}m" else "−${abs(diff)}m"
    }

    fun formatNapDurationPreview(startTs: Long, endTs: Long): String {
        val mins = (endTs - startTs).coerceAtLeast(0L) / 60.0
        return "${GooseLogic.formatDurationMinutes(mins)} nap duration"
    }
}
