package com.noop.ui.instruments

import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.RrTrace
import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.analytics.spacetime.formatRrGapMmSs
import com.noop.ui.designsystem.RrIntervalsModel
import com.noop.core.CoreGooseV4
import com.noop.core.runCatchingCancellable
import com.noop.data.GoldenSnapshotContract
import com.noop.data.RrWindowSnapshotDto
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.instruments.BeatLoomComparisonLaneSpec
import com.noop.ui.designsystem.instruments.BeatLoomSample
import com.noop.ui.designsystem.instruments.BeatLoomSpec
import com.noop.ui.designsystem.instruments.BeatLoomStage
import com.noop.ui.designsystem.instruments.BeatLoomStageSegment
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Pure Core-21 bridge for `RrOscilloscopeScreen`:
 * - Lazy off-main fetch via `CoreGooseV4.rrWindow` (`goose.rrWindow` — loaded ONLY when the R-R screen is opened!).
 * - Maps `RrWindowSnapshotDto` + `RrIntervalsModel` into `BeatLoomSpec` (`GooseBeatLoomPlot`) with `>2.5s`
 *   diagonal hatch gaps never bridged, crimson `#FF453A` playhead, synchronized 30s sleep stage ribbon,
 *   and optional prior-night comparison lane.
 */
internal object RrOscilloscopeCore21 {
    const val GAP_THRESHOLD_SEC = GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC

    /** Builds `goose.rrWindow` JSON args strictly matching Swift `CoreGooseV3Ops.RrWindowArgs`. */
    fun buildArgs(intervals: RrIntervalsModel): JSONObject {
        val trace = intervals.trace
        val beats = JSONArray().apply {
            trace.beats.forEach { beat ->
                if (beat.rrMs.isFinite() && beat.rrMs > 0.0) {
                    put(
                        JSONObject()
                            .put("epochSec", trace.windowStartSec.toDouble() + beat.offsetSec)
                            .put("rrMs", beat.rrMs)
                            .put("source", if (trace.isDemo) "SAMPLE" else "PRIMARY_STRAP"),
                    )
                }
            }
        }
        return JSONObject()
            .put("windowStartEpochSec", trace.windowStartSec)
            .put("windowDurationSec", trace.windowDurationSec.coerceAtLeast(1.0))
            .put("beats", beats)
    }

    /** Lazy off-main fetch via `CoreGooseV4.rrWindow`; returns null cleanly when native Core is unavailable. */
    suspend fun fetchLazy(intervals: RrIntervalsModel): RrWindowSnapshotDto? =
        runCatchingCancellable { CoreGooseV4.rrWindow(buildArgs(intervals)) }.getOrNull()

    fun mapStage(stage: MicroSleepStage): BeatLoomStage = when (stage) {
        MicroSleepStage.Awake -> BeatLoomStage.Awake
        MicroSleepStage.Rem -> BeatLoomStage.Rem
        MicroSleepStage.Light -> BeatLoomStage.Light
        MicroSleepStage.Deep -> BeatLoomStage.Deep
        MicroSleepStage.Unknown -> BeatLoomStage.Unknown
    }

    /** Keep the measured low and high in each time bucket in their original order. Taking
     * just the first beat aliases alternating intervals into a flat line. Never thin across a
     * break or drop the sample the cursor is reading. */
    internal fun displaySamples(
        samples: List<BeatLoomSample>,
        columns: Int = 80,
        selected: BeatLoomSample? = null,
    ): List<BeatLoomSample> {
        if (samples.size <= columns * 2) return samples
        val span = samples.last().minute.coerceAtLeast(1f)
        fun column(i: Int) = (samples[i].minute / span * columns).toInt().coerceAtMost(columns - 1)
        val keep = BooleanArray(samples.size)
        var start = 0
        while (start < samples.size) {
            val bucket = column(start)
            var low = start
            var high = start
            var end = start
            while (end < samples.lastIndex && !samples[end].isGapAfter && samples[end].rrMs != null &&
                samples[end + 1].rrMs != null && column(end + 1) == bucket) {
                end++
                val ms = checkNotNull(samples[end].rrMs)
                if (ms < checkNotNull(samples[low].rrMs)) low = end
                if (ms > checkNotNull(samples[high].rrMs)) high = end
            }
            keep[low] = true
            keep[high] = true
            if (start == 0 || samples[start - 1].isGapAfter || samples[start - 1].rrMs == null) keep[start] = true
            if (end == samples.lastIndex || samples[end].isGapAfter || samples[end + 1].rrMs == null) keep[end] = true
            start = end + 1
        }
        return samples.filterIndexed { index, sample -> keep[index] || sample === selected }
    }

    /** Builds a `BeatLoomSpec` from lazy `RrWindowSnapshotDto` (preferred) or fallback `RrIntervalsModel`. */
    fun beatLoomSpec(
        intervals: RrIntervalsModel,
        snapshot: RrWindowSnapshotDto?,
        compareBeats: List<MicroRrBeat>?,
        compareLabel: String?,
        playheadOffsetSec: Double?,
        zone: ZoneId,
        tokens: GooseTokens,
    ): BeatLoomSpec {
        val trace = intervals.trace
        val windowMinutes = ((snapshot?.windowDurationSec ?: trace.windowDurationSec).coerceAtLeast(60.0) / 60.0).toFloat()

        val samples: List<BeatLoomSample> = if (snapshot != null && snapshot.rrIntervalsMs.isNotEmpty()) {
            val rrs = GoldenSnapshotContract.samples(snapshot.rrIntervalsMs)
            val count = minOf(rrs.size, snapshot.beatOffsetsMs.size)
            (0 until count).map { i ->
                val min = (snapshot.beatOffsetsMs[i] / 60_000f).coerceIn(0f, windowMinutes)
                val nextDtSec = if (i + 1 < count) (snapshot.beatOffsetsMs[i + 1] - snapshot.beatOffsetsMs[i]) / 1_000.0 else 0.0
                BeatLoomSample(
                    minute = min,
                    rrMs = rrs[i].takeIf { it.isFinite() && it > 0f },
                    isGapAfter = nextDtSec > GAP_THRESHOLD_SEC,
                )
            }
        } else {
            trace.beats.mapIndexed { i, b ->
                val nextDtSec = if (i + 1 < trace.beats.size) trace.beats[i + 1].offsetSec - b.offsetSec else 0.0
                BeatLoomSample(
                    minute = (b.offsetSec / 60.0).toFloat().coerceIn(0f, windowMinutes),
                    rrMs = b.rrMs.toFloat().takeIf { it.isFinite() && it > 0f },
                    isGapAfter = nextDtSec > GAP_THRESHOLD_SEC,
                )
            }
        }

        // Use the same precise ranges as the facts and cursor. Native snapshot gap bounds
        // are whole seconds and omit the unobserved edges.
        val gaps = if (samples.isEmpty()) emptyList() else RrTrace.unmeasuredRanges(trace).map { gap ->
            (gap.startOffsetSec / 60.0).toFloat()..(gap.endOffsetSec / 60.0).toFloat()
        }

        val gapLabels = gaps.mapNotNull { range ->
            val gapSec = ((range.endInclusive - range.start) * 60.0).coerceAtLeast(0.0)
            if (gapSec >= 60.0) range to formatRrGapMmSs(gapSec) else null
        }

        val stages = buildList<BeatLoomStageSegment> {
            trace.epochs.sortedBy { it.offsetSec }.forEach { ep ->
                val s = (ep.offsetSec / 60.0).toFloat().coerceIn(0f, windowMinutes)
                val e = ((ep.offsetSec + ep.durationSec) / 60.0).toFloat().coerceIn(s, windowMinutes)
                if (e <= s) return@forEach
                val st = mapStage(ep.stage)
                val prev = lastOrNull()
                if (prev != null && prev.stage == st && s <= prev.endMinute + 0.05f) {
                    set(lastIndex, prev.copy(endMinute = maxOf(prev.endMinute, e)))
                } else {
                    add(BeatLoomStageSegment(s, e, st))
                }
            }
        }

        val compLane = compareBeats?.takeIf { it.isNotEmpty() }?.let { cBeats ->
            val compSamples = cBeats.mapIndexed { i, b ->
                val nextDtSec = if (i + 1 < cBeats.size) cBeats[i + 1].offsetSec - b.offsetSec else 0.0
                BeatLoomSample(
                    minute = (b.offsetSec / 60.0).toFloat().coerceIn(0f, windowMinutes),
                    rrMs = b.rrMs.toFloat().takeIf { it.isFinite() && it > 0f },
                    isGapAfter = nextDtSec > GAP_THRESHOLD_SEC,
                )
            }
            val compReadout = if (playheadOffsetSec == null) {
                cBeats.lastOrNull()?.rrMs?.let { "%,d ms".format(it.roundToInt()) }
            } else playheadOffsetSec.let { pmSec ->
                val hit = cBeats.minByOrNull { kotlin.math.abs(it.offsetSec - pmSec) }
                hit?.takeIf { kotlin.math.abs(it.offsetSec - pmSec) <= GAP_THRESHOLD_SEC }
                    ?.rrMs?.let { "%,d ms".format(it.roundToInt()) }
            }
            BeatLoomComparisonLaneSpec(
                label = "${compareLabel ?: "Yesterday"} \u00B7 ${"%,d".format(cBeats.size)} beats",
                color = tokens.sigMint,
                samples = displaySamples(compSamples),
                readout = compReadout,
                subtitle = "Compare sync",
                showSyncGlow = true,
            )
        }

        val playheadMin = playheadOffsetSec?.let { (it / 60.0).toFloat().coerceIn(0f, windowMinutes) }
        val selected = playheadMin?.takeIf { pm -> gaps.none { pm > it.start && pm < it.endInclusive } }?.let { pm ->
            samples.minByOrNull { kotlin.math.abs(it.minute - pm) }
        }
        val playheadLabel = selected?.rrMs?.let { "${"%,d".format(it.roundToInt())} ms" }

        val validRrs = samples.mapNotNull { it.rrMs }
        val minMs = validRrs.minOrNull()?.let { ((it - 50f) / 50f).toInt() * 50f }?.coerceAtLeast(200f) ?: 850f
        val maxMs = validRrs.maxOrNull()?.let { ((it + 90f) / 50f).toInt() * 50f }?.coerceAtMost(2_600f) ?: 1_350f
        val midMs = (((minMs + maxMs) / 2f) / 50f).roundToInt() * 50

        val axisLabels = listOf(0f, windowMinutes / 3f, windowMinutes * 2f / 3f, windowMinutes).map { min ->
            val epoch = trace.windowStartSec + (min * 60f).roundToInt().toLong()
            min to formatSpacetimeClockHm(epoch, zone)
        }

        val runCount = samples.count { it.isGapAfter } + 1
        return BeatLoomSpec(
            id = "rr.beatLoom",
            spoken = if (samples.isEmpty()) "No beats in this hour" else "R-R beat loom, ${samples.size} beats in $runCount run${if (runCount == 1) "" else "s"}, ${gaps.size} gaps over 2.5 seconds",
            windowMinutes = windowMinutes,
            samples = displaySamples(samples, selected = selected),
            gapRangesMinutes = gaps,
            gapLabels = gapLabels,
            stages = stages,
            playheadMinute = playheadMin,
            playheadLabel = playheadLabel,
            comparisonLane = compLane,
            minMs = minMs,
            maxMs = maxMs,
            yTicks = listOf(minMs.roundToInt(), midMs, maxMs.roundToInt()),
            axisLabels = axisLabels,
        )
    }
}
