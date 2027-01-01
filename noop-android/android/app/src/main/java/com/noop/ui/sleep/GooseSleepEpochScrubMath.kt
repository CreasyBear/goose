package com.noop.ui.sleep

import com.noop.domain.ChartHit
import com.noop.domain.EpochWindow
import com.noop.domain.ExclusionReason
import com.noop.domain.IntervalRect
import com.noop.domain.PlotX
import com.noop.domain.PreparedInterval
import com.noop.domain.PreparedIntervalSeries
import com.noop.domain.ValueState

import com.noop.analytics.SleepEpochKind
import com.noop.data.CoreReadHeartPoint
import com.noop.data.CoreReadNight
import com.noop.data.CoreReadNightStage
import com.noop.data.CoreSleepEpochsNight
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.GooseMetricKey
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * Pure, Compose-free sleep hypnogram & 5-track synchronized scrubber math (`C05`, `C06`).
 *
 * Guarantees:
 * - Half-open `[startS, endS)` stage/epoch lookup with holes kept as `Missing`, distinct from explicit `UNSCORED`.
 * - Authoritative epoch origin (`epochs.startTs`, `epochs.epochS`) positioned inside outer viewport `[night.startTs, night.endTs)`.
 * - Distinct exclusion tags: `EXCLUDED_ON_WRIST` -> `WEAR FLAG`, `EXCLUDED_OFF_WRIST` -> `OFF WRIST`.
 * - `confQ / 1000.0` posterior confidence display, honest `RSA` labelling (never HRV).
 */
object GooseSleepEpochScrubMath {

    data class EpochTrackReadout(
        val epochIndex: Int?,
        val totalEpochs: Int,
        val timestampS: Long,
        val stage: HypnogramStage?,
        val kind: SleepEpochKind?,
        val state: ValueState,
        val posterior: Double?,
        val hrState: ValueState,
        val motionState: ValueState,
        val rsaState: ValueState,
        val skinCState: ValueState,
        val bandState: ValueState,
        val hudLine1: String,
        val hudLine2: String,
        val exclusionTag: String?,
    )

    data class PreparedSleepNight(
        val window: EpochWindow,
        val stageSeries: PreparedIntervalSeries,
        val epochSeries: PreparedIntervalSeries?,
        val epochs: CoreSleepEpochsNight?,
        val stages: List<CoreReadNightStage>,
        val fallbackHrPoints: List<CoreReadHeartPoint>,
    ) {
        val canonicalCount: Int
            get() = epochSeries?.canonicalCount ?: stageSeries.canonicalCount

        fun hitAtX(plot: PlotX, x: Double): ChartHit =
            epochSeries?.hitAtX(plot, x) ?: stageSeries.hitAtX(plot, x)

        fun hitAtCanonicalIndex(index: Int): ChartHit? =
            epochSeries?.hitAtCanonicalIndex(index) ?: stageSeries.hitAtCanonicalIndex(index)
    }

    fun stageFromCode(code: Int): HypnogramStage = when (code) {
        0 -> HypnogramStage.WAKE
        1 -> HypnogramStage.LIGHT
        2 -> HypnogramStage.DEEP
        3 -> HypnogramStage.REM
        else -> HypnogramStage.UNKNOWN
    }

    fun exclusionReasonFor(kind: SleepEpochKind): ExclusionReason? = when (kind) {
        SleepEpochKind.EXCLUDED_OFF_WRIST -> ExclusionReason.OFF_WRIST
        SleepEpochKind.EXCLUDED_ON_WRIST -> ExclusionReason.ON_WRIST_FLAG
        SleepEpochKind.EXCLUDED_HR_FLAG -> ExclusionReason.HR_FLAG
        SleepEpochKind.EXCLUDED_RR_OVERCOUNT -> ExclusionReason.RR_OVERCOUNT
        SleepEpochKind.SCORED, SleepEpochKind.UNSURE, SleepEpochKind.UNSCORED -> null
    }

    fun valueStateForEpoch(stage: HypnogramStage, kind: SleepEpochKind): ValueState = when (kind) {
        SleepEpochKind.SCORED -> if (stage == HypnogramStage.UNKNOWN) {
            ValueState.Unscored
        } else {
            ValueState.Measured(stage.lane.toDouble(), "scored")
        }
        SleepEpochKind.UNSURE -> ValueState.Unsure(
            value = if (stage == HypnogramStage.UNKNOWN) null else stage.lane.toDouble(),
            reason = "Low confidence",
        )
        SleepEpochKind.UNSCORED -> ValueState.Unscored
        SleepEpochKind.EXCLUDED_OFF_WRIST -> ValueState.Excluded(ExclusionReason.OFF_WRIST)
        SleepEpochKind.EXCLUDED_ON_WRIST -> ValueState.Excluded(ExclusionReason.ON_WRIST_FLAG)
        SleepEpochKind.EXCLUDED_HR_FLAG -> ValueState.Excluded(ExclusionReason.HR_FLAG)
        SleepEpochKind.EXCLUDED_RR_OVERCOUNT -> ValueState.Excluded(ExclusionReason.RR_OVERCOUNT)
    }

    fun prepare(
        night: CoreReadNight,
        epochs: CoreSleepEpochsNight?,
        hrPoints: List<CoreReadHeartPoint>,
    ): PreparedSleepNight {
        val window = EpochWindow(night.startTs, maxOf(night.startTs + 1L, night.endTs))
        val stageIntervals = night.stages
            .filter { it.end > it.start }
            .sortedBy { it.start }
            .mapIndexed { idx, st ->
                val resolved = resolveHypnogramStage(st.stage)
                val state = if (resolved == HypnogramStage.UNKNOWN) {
                    ValueState.Unscored
                } else {
                    ValueState.Measured(resolved.lane.toDouble(), resolved.scrubLabel)
                }
                PreparedInterval(idx, st.start, st.end, state, resolved.scrubLabel)
            }
        val stageSeries = PreparedIntervalSeries(window, stageIntervals)

        val epochSeries = if (epochs != null && epochs.n > 0 && epochs.epochS > 0) {
            val list = ArrayList<PreparedInterval>(epochs.n)
            for (i in 0 until epochs.n) {
                val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
                val t1 = min(t0 + epochs.epochS.toLong(), epochs.endTs)
                if (t1 <= t0) continue
                val st = stageFromCode(epochs.stage[i])
                val k = SleepEpochKind.fromCode(epochs.kind[i])
                list.add(PreparedInterval(i, t0, t1, valueStateForEpoch(st, k), st.scrubLabel))
            }
            PreparedIntervalSeries(window, list)
        } else {
            null
        }

        return PreparedSleepNight(
            window = window,
            stageSeries = stageSeries,
            epochSeries = epochSeries,
            epochs = epochs,
            stages = night.stages.filter { it.end > it.start }.sortedBy { it.start },
            fallbackHrPoints = hrPoints.sortedBy { it.ts },
        )
    }

    /** Exact pixel rectangles for epochs positioned by authoritative `epochs.startTs / epochS` (`C06`). */
    fun epochPixelRects(
        outerWindow: EpochWindow,
        epochs: CoreSleepEpochsNight,
        plot: PlotX,
    ): List<IntervalRect> {
        if (!outerWindow.isValid || !plot.isValid || epochs.n <= 0 || epochs.epochS <= 0) return emptyList()
        val dur = outerWindow.durationS.toDouble()
        val out = ArrayList<IntervalRect>(epochs.n)
        for (i in 0 until epochs.n) {
            val t0 = epochs.startTs + i.toLong() * epochs.epochS.toLong()
            val t1 = min(t0 + epochs.epochS.toLong(), epochs.endTs)
            if (t1 <= t0) continue
            val u1 = (t0 - outerWindow.startS).toDouble() / dur
            val u2 = (t1 - outerWindow.startS).toDouble() / dur
            val st = stageFromCode(epochs.stage[i])
            val k = SleepEpochKind.fromCode(epochs.kind[i])
            out.add(
                IntervalRect(
                    canonicalIndex = i,
                    leftPx = plot.xForU(u1),
                    rightPx = plot.xForU(u2),
                    state = valueStateForEpoch(st, k),
                    tag = st.scrubLabel,
                ),
            )
        }
        return out
    }

    /**
     * Resolves synchronized stage + 5-track readout at exact epoch second [targetTs] in explicit [zone] (`C06`).
     * - Outside `[epochs.startTs, epochs.endTs)` returns Missing across all tracks.
     * - On `EXCLUDED_*` or `UNSCORED`, leaks ZERO raw numeric feature values and reports exact reason (`WEAR FLAG` vs `OFF WRIST`).
     * - On `UNSURE`, tags both stage and feature values with `UNSURE`.
     */
    fun readoutAtTimestamp(
        prepared: PreparedSleepNight,
        targetTs: Long,
        zone: ZoneId,
        temp: TemperatureUnit,
        dates: GooseDateFormats = GooseDateFormats(),
    ): EpochTrackReadout {
        val timeText = dates.time(targetTs, zone)
        val epochs = prepared.epochs
        if (epochs != null && epochs.n > 0 && epochs.epochS > 0) {
            if (targetTs < epochs.startTs || targetTs >= epochs.endTs) {
                return EpochTrackReadout(
                    epochIndex = null,
                    totalEpochs = epochs.n,
                    timestampS = targetTs,
                    stage = null,
                    kind = null,
                    state = ValueState.Missing,
                    posterior = null,
                    hrState = ValueState.Missing,
                    motionState = ValueState.Missing,
                    rsaState = ValueState.Missing,
                    skinCState = ValueState.Missing,
                    bandState = ValueState.Missing,
                    hudLine1 = "$timeText · No data",
                    hudLine2 = "No data",
                    exclusionTag = null,
                )
            }
            val idx = floor((targetTs - epochs.startTs).toDouble() / epochs.epochS.toDouble())
                .toInt()
                .coerceIn(0, epochs.n - 1)
            val stage = stageFromCode(epochs.stage[idx])
            val kind = SleepEpochKind.fromCode(epochs.kind[idx])
            val state = valueStateForEpoch(stage, kind)
            val confRaw = epochs.confQ[idx]
            val posterior = if (confRaw in 0..1000 && (kind == SleepEpochKind.SCORED || kind == SleepEpochKind.UNSURE)) {
                confRaw / 1000.0
            } else {
                null
            }

            // Excluded / Unscored epochs NEVER leak raw numeric feature values (`C06`).
            if (kind == SleepEpochKind.UNSCORED || kind.isExcluded) {
                val reason = exclusionReasonFor(kind)
                val featureState = if (reason != null) ValueState.Excluded(reason) else ValueState.Unscored
                val tag = if (reason != null) "Not scored · ${GooseSleepProvenanceText.exclusionWords(kind)}" else "Unscored"
                return EpochTrackReadout(
                    epochIndex = idx,
                    totalEpochs = epochs.n,
                    timestampS = targetTs,
                    stage = stage,
                    kind = kind,
                    state = state,
                    posterior = null,
                    hrState = featureState,
                    motionState = featureState,
                    rsaState = featureState,
                    skinCState = featureState,
                    bandState = featureState,
                    hudLine1 = "$timeText · $tag",
                    hudLine2 = tag,
                    exclusionTag = if (reason != null) GooseSleepProvenanceText.exclusionWords(kind) else "Unscored",
                )
            }

            fun wrapFeature(v: Double?): ValueState = when {
                v == null -> ValueState.Missing
                !v.isFinite() -> ValueState.Invalid
                kind == SleepEpochKind.UNSURE -> ValueState.Unsure(v, "Low confidence")
                else -> ValueState.Measured(v, "epoch")
            }

            val hrVal = epochs.hr?.get(idx) ?: nearestFallbackHr(prepared.fallbackHrPoints, targetTs)
            val hrState = wrapFeature(hrVal)
            val motionState = wrapFeature(epochs.motion?.get(idx))
            val rsaState = wrapFeature(epochs.rsa?.get(idx))
            val skinState = wrapFeature(epochs.skinC?.get(idx))
            val bandState = wrapFeature(epochs.band?.get(idx)?.toDouble())

            val hrPart = hrState.numericValue?.let { "HR ${it.roundToInt()} bpm" } ?: "HR —"
            val rsaPart = rsaState.numericValue?.let { String.format(Locale.US, "RSA %.2f", it) } ?: "RSA —"
            val motPart = motionState.numericValue?.let { String.format(Locale.US, "Movement %.2f g", it) } ?: "Movement —"
            val skin = GooseMetricKey.SkinTemp
            val skinPart = skinState.numericValue?.let { "${GooseGlossary.SKIN_TEMP_SHORT} ${skin.formatValue(it, system = UnitSystem.METRIC, temp = temp)}" }
                ?: "${GooseGlossary.SKIN_TEMP_SHORT} —"

            val line2 = if (kind == SleepEpochKind.UNSURE) "Low confidence · $hrPart · $rsaPart"
                else listOf(hrPart, rsaPart, motPart, skinPart).joinToString(" · ")

            return EpochTrackReadout(
                epochIndex = idx,
                totalEpochs = epochs.n,
                timestampS = targetTs,
                stage = stage,
                kind = kind,
                state = state,
                posterior = posterior,
                hrState = hrState,
                motionState = motionState,
                rsaState = rsaState,
                skinCState = skinState,
                bandState = bandState,
                hudLine1 = "$timeText · ${stage.scrubLabel}",
                hudLine2 = line2,
                exclusionTag = if (kind == SleepEpochKind.UNSURE) "Low confidence" else null,
            )
        }

        // Stage-only fallback when 30s epochs are absent
        val hit = prepared.stageSeries.hitAtOffset((targetTs - prepared.window.startS).toDouble())
        return when (hit) {
            is ChartHit.IntervalCell -> {
                val st = resolveHypnogramStage(prepared.stages[hit.canonicalIndex].stage)
                val hr = nearestFallbackHr(prepared.fallbackHrPoints, targetTs)
                val hrState = if (hit.state.isScorable && hr != null) ValueState.Measured(hr) else ValueState.Missing
                val hrText = hrState.numericValue?.let { "HR ${it.roundToInt()} bpm" } ?: "HR —"
                EpochTrackReadout(
                    epochIndex = hit.canonicalIndex,
                    totalEpochs = prepared.stages.size,
                    timestampS = targetTs,
                    stage = st,
                    kind = if (st == HypnogramStage.UNKNOWN) SleepEpochKind.UNSCORED else SleepEpochKind.SCORED,
                    state = hit.state,
                    posterior = null,
                    hrState = hrState,
                    motionState = ValueState.Missing,
                    rsaState = ValueState.Missing,
                    skinCState = ValueState.Missing,
                    bandState = ValueState.Missing,
                    hudLine1 = "$timeText · ${st.scrubLabel}",
                    hudLine2 = if (st == HypnogramStage.UNKNOWN) "Unscored" else hrText,
                    exclusionTag = if (st == HypnogramStage.UNKNOWN) "Unscored" else null,
                )
            }
            else -> EpochTrackReadout(
                epochIndex = null,
                totalEpochs = prepared.stages.size,
                timestampS = targetTs,
                stage = null,
                kind = null,
                state = ValueState.Missing,
                posterior = null,
                hrState = ValueState.Missing,
                motionState = ValueState.Missing,
                rsaState = ValueState.Missing,
                skinCState = ValueState.Missing,
                bandState = ValueState.Missing,
                hudLine1 = "$timeText · No data",
                hudLine2 = "No data",
                exclusionTag = null,
            )
        }
    }

    /** Returns true when stepping between two epochs crosses a stage or kind boundary (for haptics). */
    fun isMeaningfulEpochTransition(epochs: CoreSleepEpochsNight?, prevIdx: Int?, nextIdx: Int?): Boolean {
        if (epochs == null || prevIdx == null || nextIdx == null) return true
        if (prevIdx !in 0 until epochs.n || nextIdx !in 0 until epochs.n) return true
        return epochs.stage[prevIdx] != epochs.stage[nextIdx] || epochs.kind[prevIdx] != epochs.kind[nextIdx]
    }

    /** Nudges timestamp by one epoch step (`±epochS`, default 30s) clamped inside `[startTs, endTs - 1]`. */
    fun nudgeTimestamp(prepared: PreparedSleepNight, currentTs: Long, deltaSteps: Int): Long {
        val step = (prepared.epochs?.epochS ?: 30).toLong()
        val minTs = prepared.epochs?.startTs ?: prepared.window.startS
        val maxTs = (prepared.epochs?.endTs ?: prepared.window.endS) - 1L
        if (maxTs <= minTs) return minTs
        return (currentTs + deltaSteps.toLong() * step).coerceIn(minTs, maxTs)
    }

    private fun nearestFallbackHr(sorted: List<CoreReadHeartPoint>, targetTs: Long): Double? {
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
        }
        return best?.takeIf { abs(it.ts - targetTs) <= 300L && it.bpm.isFinite() }?.bpm
    }
}
