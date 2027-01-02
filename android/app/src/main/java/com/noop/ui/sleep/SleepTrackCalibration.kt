package com.noop.ui.sleep

import com.noop.domain.ValueState
import com.noop.domain.YAxisDomain

import com.noop.analytics.SleepEpochKind
import com.noop.data.CoreReadHeartPoint
import com.noop.data.CoreSleepEpochsNight
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.GooseTelemetryMath
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure overnight heart-rate domain calibration, masked fallback segment splitting, and multi-track
 * scrub value formatting for Sleep (`Workstream S2`).
 */
internal object SleepTrackCalibration {

    fun isInsideMaskedOverlaySpan(
        ts: Long,
        spans: List<GooseSleepProvenanceText.OverlaySpan>,
    ): Boolean = spans.any { span ->
        (span.kind == SleepEpochKind.UNSCORED || span.kind.isExcluded) &&
            ts >= span.startTs && ts < span.endTs
    }

    fun maskedFallbackHrSegments(
        fallbackHrPoints: List<CoreReadHeartPoint>,
        overlaySpans: List<GooseSleepProvenanceText.OverlaySpan>,
        maxGapSec: Long = GooseTelemetryMath.OFF_WRIST_GAP_SEC,
    ): List<List<CoreReadHeartPoint>> {
        val maskedSpans = overlaySpans.filter { it.kind == SleepEpochKind.UNSCORED || it.kind.isExcluded }
        val filtered = fallbackHrPoints
            .filter { pt -> pt.bpm.isFinite() && !isInsideMaskedOverlaySpan(pt.ts, maskedSpans) }
            .sortedBy { it.ts }
        if (filtered.isEmpty()) return emptyList()
        if (maskedSpans.isEmpty()) return GooseTelemetryMath.splitHeartRateByGaps(filtered, maxGapSec)

        val segments = ArrayList<MutableList<CoreReadHeartPoint>>()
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
        overlaySpans: List<GooseSleepProvenanceText.OverlaySpan>,
    ): GooseSleepProvenanceText.OvernightHrCalibration? {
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
        val pad = maxOf(5.0, (values.max() - values.min()) * 0.08)
        val dom = YAxisDomain(values.min() - pad, values.max() + pad)
        return GooseSleepProvenanceText.OvernightHrCalibration(
            minBpm = values.min(),
            maxBpm = values.max(),
            domain = dom,
        )
    }

    fun activeHrCurveAnchor(
        prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
        activeReadout: GooseSleepEpochScrubMath.EpochTrackReadout?,
        overlaySpans: List<GooseSleepProvenanceText.OverlaySpan>,
    ): GooseSleepProvenanceText.HrScrubAnchor? {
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
            return GooseSleepProvenanceText.HrScrubAnchor(timestampS = tCenter, bpm = bpm)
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
        return GooseSleepProvenanceText.HrScrubAnchor(timestampS = best.ts, bpm = best.bpm)
    }

    fun trackLaneReadout(
        kind: GooseSleepProvenanceText.SleepTrackLaneKind,
        activeState: ValueState?,
        epochs: CoreSleepEpochsNight?,
        values: List<Double?>?,
        temp: TemperatureUnit,
    ): String {
        if (activeState != null) {
            return when (activeState) {
                is ValueState.Excluded -> "Not scored"
                ValueState.Unscored -> "Unscored"
                ValueState.Missing, ValueState.Invalid -> "—"
                is ValueState.Measured, is ValueState.Unsure -> {
                    val v = activeState.numericValue ?: return "—"
                    formatSingleTrackValue(kind, v, temp)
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
        return formatRangeTrackValue(kind, lo, hi, temp)
    }

    fun bandLaneReadout(activeState: ValueState?): String? {
        if (activeState == null) return null
        return when (activeState) {
            is ValueState.Excluded -> "Not scored"
            ValueState.Unscored -> "Unscored"
            ValueState.Missing, ValueState.Invalid -> "—"
            is ValueState.Measured, is ValueState.Unsure -> {
                val code = activeState.numericValue?.roundToInt() ?: return "—"
                when (code) {
                    0 -> "Awake"
                    1 -> "Still"
                    2 -> "Asleep"
                    3 -> "Up"
                    else -> "—"
                }
            }
        }
    }

    private fun formatSingleTrackValue(
        kind: GooseSleepProvenanceText.SleepTrackLaneKind,
        value: Double,
        temp: TemperatureUnit,
    ): String = when (kind) {
        GooseSleepProvenanceText.SleepTrackLaneKind.HR -> "${value.roundToInt()} bpm"
        GooseSleepProvenanceText.SleepTrackLaneKind.MOTION -> String.format(Locale.US, "%.2f g", value)
        GooseSleepProvenanceText.SleepTrackLaneKind.RSA -> String.format(Locale.US, "%.2f", value)
        GooseSleepProvenanceText.SleepTrackLaneKind.SKIN_TEMP -> GooseMetricKey.SkinTemp.formatValue(value, system = UnitSystem.METRIC, temp = temp)
    }

    private fun formatRangeTrackValue(
        kind: GooseSleepProvenanceText.SleepTrackLaneKind,
        lo: Double,
        hi: Double,
        temp: TemperatureUnit,
    ): String = when (kind) {
        GooseSleepProvenanceText.SleepTrackLaneKind.HR -> {
            val l = lo.roundToInt()
            val h = hi.roundToInt()
            if (l == h) "$l bpm" else "$l–$h bpm"
        }
        GooseSleepProvenanceText.SleepTrackLaneKind.MOTION -> {
            val l = String.format(Locale.US, "%.2f", lo)
            val h = String.format(Locale.US, "%.2f", hi)
            if (l == h) "$l g" else "$l–$h g"
        }
        GooseSleepProvenanceText.SleepTrackLaneKind.RSA -> {
            val l = String.format(Locale.US, "%.2f", lo)
            val h = String.format(Locale.US, "%.2f", hi)
            if (l == h) l else "$l–$h"
        }
        GooseSleepProvenanceText.SleepTrackLaneKind.SKIN_TEMP -> {
            val skin = GooseMetricKey.SkinTemp
            val u = skin.displayUnit(UnitSystem.METRIC, temp)
            val l = String.format(Locale.US, "%.1f", skin.displayMagnitude(lo, UnitSystem.METRIC, temp))
            val h = String.format(Locale.US, "%.1f", skin.displayMagnitude(hi, UnitSystem.METRIC, temp))
            if (l == h) "$l $u" else "$l–$h $u"
        }
    }
}
