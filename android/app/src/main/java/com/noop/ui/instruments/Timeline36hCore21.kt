package com.noop.ui.instruments

import androidx.compose.ui.unit.dp
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RulerScale
import com.noop.ui.designsystem.Signal
import com.noop.core.CoreGooseV4
import com.noop.core.runCatchingCancellable
import com.noop.data.GoldenSnapshotContract
import com.noop.data.Spacetime36hSnapshotDto
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.instruments.PhosphorCurveSpec
import com.noop.ui.designsystem.instruments.PhosphorRiverMode
import com.noop.ui.designsystem.instruments.PhosphorRiverSpec
import com.noop.ui.today.TodayDialLogic
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure Core-21 bridge for `Timeline36hScreen`:
 * - Lazy off-main call to `CoreGooseV4.spacetime36h` (`goose.spacetime36h`, 60s binned HR `<= 2,160` pts, zero raw R-R beats).
 * - Maps `Spacetime36hSnapshotDto` + `SpacetimeSeamModel` into `PhosphorRiverSpec` (`GoosePhosphorRiver`).
 * - Preserves honest missing bedtime caffeine (`bed · — mg` whenever caffeine at bedtime is absent/null).
 */
internal object Timeline36hCore21 {
    const val MAX_HR_BINS = 2_160
    const val STEP_SEC = 60L

    /** Builds `goose.spacetime36h` JSON args strictly matching Swift `CoreGooseV3Ops.Spacetime36hArgs`. */
    fun buildArgs(seam: SpacetimeSeamModel): JSONObject {
        val startSec = seam.windowStartEpochSec
        val spanSec = seam.windowDurationSec.coerceAtLeast(1L)
        val endSec = startSec + spanSec
        val rawHr = JSONArray().apply {
            seam.hrSamples.forEach { (frac, bpm) ->
                if (bpm.isFinite() && bpm > 0f) {
                    val epoch = startSec + (frac.coerceIn(0f, 1f) * spanSec).roundToLong()
                    put(JSONObject().put("epochSec", epoch).put("bpm", bpm.toDouble()))
                }
            }
        }
        val stages = JSONArray().apply {
            seam.sleepSegments.forEach { seg ->
                val s = startSec + (seg.startFraction.coerceIn(0f, 1f) * spanSec).roundToLong()
                val e = startSec + (seg.endFraction.coerceIn(0f, 1f) * spanSec).roundToLong()
                if (e > s) {
                    put(
                        JSONObject()
                            .put("startEpochSec", s)
                            .put("endEpochSec", e)
                            .put("stage", seg.stage.name.uppercase()),
                    )
                }
            }
        }
        val pkIds = JSONArray().apply {
            seam.pkTrajectories.forEach { put(it.id) }
        }
        val events = JSONArray().apply {
            seam.events.forEach { ev ->
                val epoch = startSec + (ev.xFraction.coerceIn(0f, 1f) * spanSec).roundToLong()
                put(
                    JSONObject()
                        .put("epochSec", epoch)
                        .put("kind", ev.kind.name.uppercase())
                        .put("label", ev.title),
                )
            }
        }
        val tailMin = ((1f - seam.nowFraction).coerceIn(0f, 1f) * spanSec / 60f).roundToInt()
        return JSONObject()
            .put("windowStartEpochSec", startSec)
            .put("windowEndEpochSec", endSec)
            .put("rawHr", rawHr)
            .put("sleepStages30s", stages)
            .put("pkTrackIds", pkIds)
            .put("events", events)
            .put("unmeasuredTailMinutes", tailMin)
    }

    /** Lazy off-main fetch via `CoreGooseV4.spacetime36h`; returns null cleanly when native Core is unavailable. */
    suspend fun fetchLazy(seam: SpacetimeSeamModel): Spacetime36hSnapshotDto? =
        runCatchingCancellable { CoreGooseV4.spacetime36h(buildArgs(seam)) }.getOrNull()

    /**
     * Converts a 36h seam + optional lazy `Spacetime36hSnapshotDto` into a `PhosphorRiverSpec`
     * with dual-pass luminous curves, DST-safe `bed` shaft (`bed · — mg` when missing), and hatched gaps.
     */
    fun phosphorSpec(
        seam: SpacetimeSeamModel,
        snapshot: Spacetime36hSnapshotDto?,
        cutoffEpochSec: Long?,
        bedtimeCaffeineMg: Double?,
        tokens: GooseTokens,
        mode: PhosphorRiverMode = PhosphorRiverMode.StackedLanes,
        isNightOpen: Boolean = false,
    ): PhosphorRiverSpec {
        val domainHours = (seam.windowDurationSec.coerceAtLeast(3_600L) / 3_600f)
        val nowHour = (seam.nowFraction.coerceIn(0f, 1f)) * domainHours
        val bedHour = cutoffEpochSec?.let { cut ->
            val frac = ((cut - seam.windowStartEpochSec).toDouble() / seam.windowDurationSec.coerceAtLeast(1L)).toFloat()
            if (frac in 0f..1f) frac * domainHours else null
        } ?: (seam.defaultBedtimeFraction.coerceIn(0f, 1f) * domainHours)
        val bedEpoch = seam.windowStartEpochSec + ((bedHour / domainHours) * seam.windowDurationSec).roundToLong()

        val hasCaffeineAtBed = !isNightOpen && bedtimeCaffeineMg != null && bedtimeCaffeineMg.isFinite() && bedtimeCaffeineMg > 0.0
        val bedLabel = if (hasCaffeineAtBed) {
            "Bed \u00B7 ${TodayDialLogic.atBedMilligrams(bedtimeCaffeineMg!!)} mg"
        } else {
            "Bed \u00B7 \u2014 mg"
        }

        val curves = mutableListOf<PhosphorCurveSpec>()
        seam.pkTrajectories.take(3).forEachIndexed { idx, traj ->
            val n = traj.normalizedSamples.size
            if (n < 2) return@forEachIndexed
            val samples = traj.normalizedSamples.mapIndexed { i, v ->
                val hr = (i.toFloat() / (n - 1).toFloat()) * domainHours
                hr to v.takeIf { it.isFinite() }
            }
            val nowVal = traj.sampleRaw(seam.nowFraction.coerceIn(0f, 1f))
            val color = com.noop.ui.designsystem.GooseCompoundColors.forCompound(traj.id, tokens)
            curves += PhosphorCurveSpec(
                id = traj.id,
                label = traj.shortName,
                readout = if (nowVal.isFinite()) "${TodayDialLogic.number(nowVal, 1)} ${traj.unit}" else "—",
                color = color,
                samples = samples,
                peakCeilingFraction = if (idx == 0) 0.90f else 0.72f,
            )
        }

        // Binned 60s HR trace from lazy CoreGooseV4.spacetime36h (capped at <= 2,160 bins, NaN holes break curve).
        val hrSamples: List<Pair<Float, Float?>> = if (snapshot != null && snapshot.hrBinned60s.isNotEmpty()) {
            val binned = GoldenSnapshotContract.samples(snapshot.hrBinned60s)
            val count = minOf(binned.size, MAX_HR_BINS)
            val stepHr = snapshot.hrStepSec.coerceAtLeast(1) / 3_600f
            (0 until count).map { i ->
                (i * stepHr).coerceAtMost(domainHours) to binned[i].takeIf { it.isFinite() && it > 0f }
            }
        } else {
            seam.hrSamples.map { (frac, bpm) ->
                (frac.coerceIn(0f, 1f) * domainHours) to bpm.takeIf { it.isFinite() && it > 0f }
            }
        }
        if (hrSamples.isNotEmpty()) {
            val latestBpm = hrSamples.lastOrNull { it.second != null }?.second
            curves += PhosphorCurveSpec(
                id = "hr_60s",
                label = "Heart rate",
                readout = latestBpm?.let { "${it.roundToInt()} bpm" } ?: "—",
                color = tokens.sigMint,
                samples = hrSamples,
                peakCeilingFraction = 0.84f,
            )
        }

        val primaryGap = snapshot?.gaps?.maxByOrNull { it.durationSec }
        val gapStartHour: Float?
        val gapEndHour: Float?
        val gapTag: String
        if (primaryGap != null && primaryGap.durationSec >= 120.0) {
            gapStartHour = (((primaryGap.startEpochSec - seam.windowStartEpochSec).toDouble() / 3_600.0).toFloat()).coerceIn(0f, domainHours)
            gapEndHour = (((primaryGap.endEpochSec - seam.windowStartEpochSec).toDouble() / 3_600.0).toFloat()).coerceIn(gapStartHour, domainHours)
            gapTag = "${(primaryGap.durationSec / 60.0).roundToInt()}m"
        } else {
            val tailMin = ((domainHours - nowHour) * 60f).roundToInt()
            gapStartHour = if (tailMin >= 10) nowHour else null
            gapEndHour = if (tailMin >= 10) domainHours else null
            gapTag = if (tailMin >= 10) "${tailMin}m" else ""
        }

        val axisTicks = seam.axisTicks
            .filter { abs(it.first * domainHours - bedHour) >= 2f && abs(it.first * domainHours - nowHour) >= 2f }
            .map { (frac, lbl) -> (frac * domainHours) to lbl }

        return PhosphorRiverSpec(
            id = "timeline.36h.phosphor",
            spoken = "36-hour phosphor timeline, ${curves.size} tracks, $bedLabel",
            mode = mode,
            curves = curves,
            domainEndHour = domainHours,
            nowHour = nowHour,
            nowLabel = "NOW",
            nowAxisLabel = seam.nowClockLabel,
            bedHour = bedHour,
            bedLabel = bedLabel,
            bedAxisLabel = formatSpacetimeClockHm(bedEpoch, seam.zone),
            gapStartHour = gapStartHour,
            gapEndHour = gapEndHour,
            gapTag = gapTag,
            showLegend = true,
            axisTicks = axisTicks,
        )
    }

    const val ID = "timeline.36h"
    const val MAX_EXPOSURE_SERIES = 3

    fun domainMs(seam: SpacetimeSeamModel): LongRange {
        val start = seam.windowStartEpochSec * 1_000L
        return start..(start + seam.windowDurationSec.coerceAtLeast(1L) * 1_000L)
    }

    private fun epochAt(domain: LongRange, fraction: Float): Long =
        domain.first + ((domain.last - domain.first) * fraction.coerceIn(0f, 1f).toDouble()).roundToLong()

    /** Awake 0, REM 1, Light 2, Deep 3 (the stage ink order); unstaged time is not a stage. */
    fun stageLevel(stage: MicroSleepStage): Int? = when (stage) {
        MicroSleepStage.Awake -> 0
        MicroSleepStage.Rem -> 1
        MicroSleepStage.Light -> 2
        MicroSleepStage.Deep -> 3
        MicroSleepStage.Unknown -> null
    }

    fun compositeSpec(seam: SpacetimeSeamModel, cutoffEpochSec: Long?): CompositePlotSpec {
        val domain = domainMs(seam)
        val exposure = seam.pkTrajectories.sortedByDescending { it.isPrimary }.take(MAX_EXPOSURE_SERIES).map { traj ->
            val n = traj.normalizedSamples.size
            CompositeLaneSpec.Series(
                id = traj.id,
                signal = Signal.Neutral,
                samples = traj.normalizedSamples.mapIndexed { i, v ->
                    PlotSpec.Sample(epochAt(domain, if (n < 2) 0f else i / (n - 1).toFloat()), v.toDouble().takeIf { it.isFinite() }, unit = traj.unit)
                },
                colorOverride = traj.color,
            )
        }
        val hr = seam.hrSamples.filter { it.second.isFinite() && it.second > 0f }.sortedBy { it.first }
        val hrValues = if (hr.isEmpty()) 40.0..120.0 else (hr.minOf { it.second } - 5.0)..(hr.maxOf { it.second } + 5.0)
        val stageSamples = ArrayList<PlotSpec.Sample>()
        // Unstaged time is not a stage: it is dropped before the blocks are laid, so a staged block next to it closes.
        val segments = seam.sleepSegments.filter { stageLevel(it.stage) != null }.sortedBy { it.startFraction }
        segments.forEachIndexed { i, seg ->
            val level = stageLevel(seg.stage) ?: return@forEachIndexed
            val start = epochAt(domain, seg.startFraction)
            val end = epochAt(domain, seg.endFraction)
            if (end <= start) return@forEachIndexed
            stageSamples += PlotSpec.Sample(start, level.toDouble())
            val next = segments.getOrNull(i + 1)?.let { epochAt(domain, it.startFraction) }
            if (next != end) stageSamples += PlotSpec.Sample(end, null)
        }
        val lanes = listOf(
            CompositeLaneSpec("exposure", CompositeLaneSpec.Kind.Line, "On board", exposure, values = 0.0..1.1, height = 72.dp),
            CompositeLaneSpec(
                "hr", CompositeLaneSpec.Kind.Line, "Heart rate",
                listOf(CompositeLaneSpec.Series("hr", Signal.Recovery, hr.map { PlotSpec.Sample(epochAt(domain, it.first), it.second.toDouble(), unit = "bpm") })),
                unit = "bpm", values = hrValues, height = 64.dp,
            ),
            CompositeLaneSpec("sleep", CompositeLaneSpec.Kind.StageBlocks, "Sleep", listOf(CompositeLaneSpec.Series("stages", Signal.Sleep, stageSamples)), height = 24.dp),
        )
        val nowMs = epochAt(domain, seam.nowFraction)
        val markers = buildList {
            add(PlotSpec.VerticalMarker(nowMs, "Now", Signal.Danger, dashed = false, pillAtTop = true))
            cutoffEpochSec?.times(1_000L)?.takeIf { it in domain }?.let { add(PlotSpec.VerticalMarker(it, "Cutoff", Signal.Sleep, dashed = true, pillAtTop = true)) }
        }
        return CompositePlotSpec(
            id = ID,
            domain = domain,
            lanes = lanes,
            spoken = "36-hour timeline: on board, heart rate and sleep stages",
            scale = RulerScale.Hours36,
            markers = markers,
            zone = seam.zone,
        )
    }
}
