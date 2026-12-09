package com.noop.ui.sleep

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
import com.noop.prefs.TemperatureUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.ValueState
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.GooseLogic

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
            SleepEpochKind.UNSURE -> "$timeText · ${stage.scrubLabel} · low confidence"
            SleepEpochKind.UNSCORED -> "$timeText · Unscored"
            else -> "$timeText · Not scored · ${exclusionWords(kind)}"
        }
    }

    /** Why an interval of the night carries no stage, in plain words. */
    fun exclusionWords(kind: SleepEpochKind): String = when (kind) {
        SleepEpochKind.EXCLUDED_OFF_WRIST -> "strap off wrist"
        SleepEpochKind.EXCLUDED_ON_WRIST -> "loose fit"
        SleepEpochKind.EXCLUDED_HR_FLAG -> "heart rate unreliable"
        SleepEpochKind.EXCLUDED_RR_OVERCOUNT -> "heartbeat timing unreliable"
        SleepEpochKind.UNSCORED -> "unscored"
        SleepEpochKind.UNSURE -> "low confidence"
        SleepEpochKind.SCORED -> ""
    }

    fun headerTag(p: SleepProvenance): String = when (p.state) {
        SleepProvenanceState.LEGACY -> "Older record"
        SleepProvenanceState.IMPORTED -> "Imported"
        SleepProvenanceState.STALE -> "Recomputing"
        SleepProvenanceState.NONE -> "—"
        else -> {
            val m = p.method?.replaceFirstChar { it.uppercase(Locale.US) } ?: if (p.state == SleepProvenanceState.EDITED) "Edited" else "—"
            val eng = p.engine?.let { " · version $it" }.orEmpty()
            "$m$eng"
        }
    }

    fun coveragePercentText(presentSeconds: Int?, expectedSeconds: Int?): String {
        if (presentSeconds == null || expectedSeconds == null || expectedSeconds <= 0) return "—"
        val tenths = ((1000.0 * presentSeconds) / expectedSeconds).roundToInt()
        return "${tenths / 10}.${tenths % 10}%"
    }

    fun clockText(source: SleepClockSource, offsetS: Int): String = when (source) {
        SleepClockSource.PHONE_RECEIPT -> "Phone"
        SleepClockSource.STRAP_CLOCK_CORRECTED -> {
            val sign = if (offsetS >= 0) "+" else "−"
            if (offsetS == 0) "Strap, corrected" else "Strap, corrected $sign${abs(offsetS)}s"
        }
        SleepClockSource.STRAP_CLOCK_RAW -> "Strap, uncorrected"
        SleepClockSource.IMPORTED -> "Imported"
        SleepClockSource.MIXED -> "Mixed"
        SleepClockSource.UNVERIFIED -> "Unverified"
        SleepClockSource.BAD_CLOCK -> "Clock unreliable"
        SleepClockSource.UNKNOWN_LEGACY -> "—"
    }

    fun bandVetoText(veto: SleepBandVeto): String = when (veto) {
        SleepBandVeto.OFF -> "Off"
        SleepBandVeto.SHADOW -> "Compared only"
        SleepBandVeto.APPLIED -> "Applied"
    }

    fun sourceLine(p: SleepProvenance): String? = when (p.originCode) {
        2 -> "Edited, stages rescored"
        3 -> "Edited, times trimmed"
        4 -> "Manual entry"
        else -> null
    }

    fun unsureRowValue(p: SleepProvenance): String {
        val pct = p.unsurePercent ?: return "—"
        val unsure = p.epochsUnsure
        val scored = p.epochsScored
        return "$pct% · $unsure of $scored intervals"
    }

    fun unscoredRowValue(count: Int): String {
        val mins = (count * 30) / 60
        return "${mins}m · $count intervals"
    }

    fun excludedBreakdown(p: SleepProvenance): String {
        val parts = ArrayList<String>()
        if (p.excludedOffWrist > 0) parts.add("off wrist ${p.excludedOffWrist}")
        if (p.excludedOnWrist > 0) parts.add("loose fit ${p.excludedOnWrist}")
        if (p.excludedHrFlag > 0) parts.add("heart rate ${p.excludedHrFlag}")
        if (p.excludedRrOvercount > 0) parts.add("heartbeat timing ${p.excludedRrOvercount}")
        p.excludedRrCount?.takeIf { it > 0 }?.let { parts.add("heartbeat count $it") }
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

    fun midsleepValue(reg: SleepRegularity?): String {
        val mins = reg?.midsleepMeanMin ?: reg?.midsleepMin ?: return "—"
        val wrapped = ((mins % 1440) + 1440) % 1440
        return String.format(Locale.US, "%02d:%02d", wrapped / 60, wrapped % 60)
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
        SleepTrackCalibration.isInsideMaskedOverlaySpan(ts, spans)

    fun maskedFallbackHrSegments(
        fallbackHrPoints: List<CoreRead.HeartPoint>,
        overlaySpans: List<OverlaySpan>,
        maxGapSec: Long = GooseTelemetryMath.OFF_WRIST_GAP_SEC,
    ): List<List<CoreRead.HeartPoint>> =
        SleepTrackCalibration.maskedFallbackHrSegments(fallbackHrPoints, overlaySpans, maxGapSec)

    fun overnightHrCalibration(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        overlaySpans: List<OverlaySpan> = overlaySpans(prepared.epochs),
    ): OvernightHrCalibration? = SleepTrackCalibration.overnightHrCalibration(prepared, overlaySpans)

    fun activeHrCurveAnchor(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        activeReadout: GooseSleepEpochScrubMath.EpochTrackReadout?,
        overlaySpans: List<OverlaySpan> = overlaySpans(prepared.epochs),
    ): HrScrubAnchor? = SleepTrackCalibration.activeHrCurveAnchor(prepared, activeReadout, overlaySpans)

    enum class SleepTrackLaneKind { HR, MOTION, RSA, SKIN_TEMP }

    fun trackLaneReadout(
        kind: SleepTrackLaneKind,
        activeState: ValueState?,
        epochs: CoreSleepEpochs.Night?,
        values: List<Double?>?,
        temp: TemperatureUnit,
    ): String = SleepTrackCalibration.trackLaneReadout(kind, activeState, epochs, values, temp)

    fun bandLaneReadout(activeState: ValueState?): String? =
        SleepTrackCalibration.bandLaneReadout(activeState)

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

    /** "3h" or "3h 30m" for [hours] after sleep onset, to the nearest five minutes. */
    private fun afterOnset(hours: Double): String {
        val minutes = ((hours * 60.0) / 5.0).roundToInt() * 5
        return when {
            minutes < 60 -> "${minutes}m"
            minutes % 60 == 0 -> "${minutes / 60}h"
            else -> "${minutes / 60}h ${minutes % 60}m"
        }
    }

    /** The night's resting line: "Lowest HR 49 bpm, 3h after falling asleep". Null when the night has no heart rate. */
    internal fun lowestHrLine(lowest: SleepNadirSummary?): String? =
        lowest?.let {
            val bpm = it.nadirBpm
            "Lowest HR $bpm bpm, ${afterOnset(it.offsetHours)} after falling asleep"
        }

    /** The scrubbed instant in words: time, stage and heart rate on Stages; time and the vitals on Vitals. */
    fun scrubLine(readout: GooseSleepEpochScrubMath.EpochTrackReadout, vitals: Boolean): String =
        if (vitals) "${readout.hudLine1.substringBefore(" · ")} · ${readout.hudLine2}"
        else listOfNotNull(readout.hudLine1, readout.hrState.numericValue?.let { "HR ${it.roundToInt()} bpm" }).joinToString(" · ")

    /** The working behind the night chart: how finely it was staged and the heart-rate figures it rests on. */
    internal fun nightWorking(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        range: OvernightHrCalibration?,
        lowest: SleepNadirSummary?,
        active: GooseSleepEpochScrubMath.EpochTrackReadout?,
    ): GooseMethodWorking = GooseMethodWorking(
        summary = "Stages are scored from heart rate, movement and breathing through the night.",
        rows = listOfNotNull(
            "Stage detail" to if (prepared.epochSeries != null) "30-second intervals" else "Stage blocks",
            "Heart rate detail" to if (prepared.epochs?.hr != null) "30-second average" else "5-minute average",
            range?.let { "Heart rate range" to "${it.minBpm.roundToInt()}–${it.maxBpm.roundToInt()} bpm" },
            lowest?.onsetBpm?.let { "Heart rate at sleep onset" to "$it bpm" },
            lowest?.nadirBpm?.let { "Lowest heart rate" to "$it bpm" },
            active?.posterior?.let { "Stage confidence at cursor" to "${(it * 100).roundToInt()}%" },
        ),
    )
}
