package com.noop.ui.goose

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure, deterministic chart math & gesture-arbitration engine (`C01–C12`).
 * Zero Android, Compose, ViewModel, JNI, DB, or coroutine imports.
 */

// =============================================================================
// 1. Y-AXIS DOMAIN & NICE TICKS (C01, C02, C03, C04)
// =============================================================================

data class YAxisDomain(
    val low: Double,
    val high: Double,
) {
    init {
        require(low.isFinite() && high.isFinite() && high > low) {
            "YAxisDomain requires finite bounds with high > low, got [$low, $high]"
        }
    }

    val span: Double get() = high - low
}

data class DomainPolicy(
    val minPadding: Double = 2.0,
    val paddingFraction: Double = 0.10,
    val legalBounds: Pair<Double, Double>? = null,
) {
    init {
        require(minPadding.isFinite() && minPadding > 0.0) { "minPadding must be finite and > 0" }
        require(paddingFraction.isFinite() && paddingFraction >= 0.0) { "paddingFraction must be finite and >= 0" }
        if (legalBounds != null) {
            require(legalBounds.first.isFinite() && legalBounds.second.isFinite() && legalBounds.second > legalBounds.first) {
                "legalBounds must be finite with high > low"
            }
        }
    }
}

object GooseChartMath {

    /**
     * Computes finite padded [YAxisDomain], returning null for empty eligible input (`C01`),
     * finite positive span for flat/single-point input (`C02`/`C03`), and clamping cleanly within
     * optional legal bounds while preserving positive width (`[98, 100]` for flat `100` on `[0, 100]`).
     */
    fun yDomain(
        values: List<Double>,
        policy: DomainPolicy = DomainPolicy(),
    ): YAxisDomain? {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var count = 0
        for (v in values) {
            if (!v.isFinite()) continue
            if (v < lo) lo = v
            if (v > hi) hi = v
            count++
        }
        if (count == 0) return null
        val spread = hi - lo
        val pad = max(policy.minPadding, spread * policy.paddingFraction)
        var domLo = lo - pad
        var domHi = hi + pad
        if (!domLo.isFinite() || !domHi.isFinite()) return null
        val bounds = policy.legalBounds
        if (bounds != null) {
            val (legLo, legHi) = bounds
            domLo = domLo.coerceAtLeast(legLo)
            domHi = domHi.coerceAtMost(legHi)
            if (domHi <= domLo) {
                // Keep positive width strictly inside legal bounds.
                val half = min(policy.minPadding, (legHi - legLo) * 0.5)
                domLo = (lo - half).coerceIn(legLo, legHi - half)
                domHi = (domLo + half).coerceAtMost(legHi)
            }
        }
        if (domHi <= domLo || !domLo.isFinite() || !domHi.isFinite()) return null
        return YAxisDomain(domLo, domHi)
    }

    /** Linearly normalizes finite [value] into `[0, 1]` relative to [domain]. */
    fun normalizedY(domain: YAxisDomain, value: Double): Double {
        require(value.isFinite()) { "normalizedY requires finite value" }
        return (value - domain.low) / domain.span
    }

    /** Generates up to [maxTicks] clean, ascending tick values covering [domain]. */
    fun niceTicks(domain: YAxisDomain, maxTicks: Int = 5): List<Double> {
        val target = maxTicks.coerceIn(2, 5)
        val rawStep = domain.span / (target - 1).toDouble()
        val mag = 10.0.pow(floor(log10(rawStep)))
        val norm = rawStep / mag
        val niceStep = when {
            norm <= 1.0 -> 1.0 * mag
            norm <= 2.0 -> 2.0 * mag
            norm <= 2.5 -> 2.5 * mag
            norm <= 5.0 -> 5.0 * mag
            else -> 10.0 * mag
        }
        val first = ceil(domain.low / niceStep) * niceStep
        val out = ArrayList<Double>(target + 2)
        var t = first
        var guard = 0
        while (t <= domain.high + niceStep * 1e-6 && guard < 16) {
            val cleaned = if (abs(t) < 1e-9) 0.0 else t
            out.add(cleaned)
            t += niceStep
            guard++
        }
        if (out.size < 2) {
            return listOf(domain.low, (domain.low + domain.high) * 0.5, domain.high)
        }
        return if (out.size <= target) out else {
            val step = (out.size - 1).toDouble() / (target - 1).toDouble()
            (0 until target).map { idx -> out[(idx * step).toInt().coerceIn(0, out.lastIndex)] }.distinct()
        }
    }

    data class RangeStats(
        val min: Double,
        val avg: Double,
        val max: Double,
        val count: Int,
    )

    fun rangeStats(values: List<Double?>): RangeStats? {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var sum = 0.0
        var count = 0
        for (v in values) {
            if (v == null || !v.isFinite()) continue
            if (v < lo) lo = v
            if (v > hi) hi = v
            sum += v
            count++
        }
        if (count == 0) return null
        return RangeStats(min = lo, avg = sum / count.toDouble(), max = hi, count = count)
    }

    /**
     * Count-weighted window statistics preserving exact bucket extrema (`min`/`max`) and
     * observation-weighted mean rather than unweighted averages of bucket means (`C10`).
     */
    fun windowStatsFromPoints(points: List<ChartPoint>): RangeStats? {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var weightedSum = 0.0
        var totalObs = 0
        for (pt in points) {
            if (!pt.isMeasured) continue
            val v = pt.value?.takeIf { it.isFinite() } ?: continue
            val weight = pt.observedDays.coerceAtLeast(1)
            val ptMin = pt.min?.takeIf { it.isFinite() } ?: v
            val ptMax = pt.max?.takeIf { it.isFinite() } ?: v
            if (ptMin < lo) lo = ptMin
            if (ptMax > hi) hi = ptMax
            weightedSum += v * weight.toDouble()
            totalObs += weight
        }
        if (totalObs == 0) return null
        return RangeStats(min = lo, avg = weightedSum / totalObs.toDouble(), max = hi, count = totalObs)
    }

    /**
     * Splits [points] into contiguous line-path index runs, breaking across unmeasured gaps,
     * calendar gaps (> 1 day), and buckets containing internal/boundary missing runs (`C10`).
     */
    fun lineSegmentIndices(points: List<ChartPoint>): List<List<Int>> {
        val segs = ArrayList<MutableList<Int>>()
        var cur: MutableList<Int>? = null
        for (i in points.indices) {
            val pt = points[i]
            if (!pt.isMeasured || pt.value == null) {
                cur?.let { segs.add(it) }
                cur = null
                continue
            }
            val existing = cur
            if (existing == null) {
                cur = mutableListOf(i)
            } else {
                val prev = points[existing.last()]
                val calendarGap = prev.endDay != null && pt.day != null &&
                    java.time.temporal.ChronoUnit.DAYS.between(prev.endDay, pt.day) > 1L
                val gapBreak = calendarGap || prev.hasInternalGap || pt.hasInternalGap
                if (gapBreak) {
                    segs.add(existing)
                    cur = mutableListOf(i)
                } else {
                    existing.add(i)
                }
            }
        }
        cur?.let { segs.add(it) }
        return segs
    }
}

// =============================================================================
// 2. GESTURE ARBITRATION & SCRUB REDUCER (C11)
// =============================================================================

interface PreparedChart {
    val canonicalCount: Int
    fun hitAtX(plot: PlotX, x: Double): ChartHit
    fun hitAtCanonicalIndex(index: Int): ChartHit?
}

sealed interface ScrubEvent {
    val key: DatasetKey

    data class DatasetChanged(override val key: DatasetKey) : ScrubEvent
    data class Down(
        override val key: DatasetKey,
        val gestureId: Long,
        val x: Double,
        val y: Double,
        val nowMs: Long = 0L,
    ) : ScrubEvent

    data class HoldTimeout(
        override val key: DatasetKey,
        val gestureId: Long,
        val nowMs: Long,
    ) : ScrubEvent

    data class Move(
        override val key: DatasetKey,
        val gestureId: Long,
        val x: Double,
        val y: Double,
        val nowMs: Long = 0L,
    ) : ScrubEvent

    data class Up(
        override val key: DatasetKey,
        val gestureId: Long,
        val x: Double,
        val y: Double,
    ) : ScrubEvent

    data class Cancel(
        override val key: DatasetKey,
        val gestureId: Long,
    ) : ScrubEvent

    data class Dismiss(override val key: DatasetKey) : ScrubEvent
    data class SelectPrevious(override val key: DatasetKey) : ScrubEvent
    data class SelectNext(override val key: DatasetKey) : ScrubEvent
    data class PinHit(override val key: DatasetKey, val hit: ChartHit) : ScrubEvent
}

data class ScrubReduction(
    val state: ChartScrubState,
    val consumeHorizontalChange: Boolean,
)

object ScrubArbiter {
    const val HOLD_ENGAGE_MS: Long = 140L
    const val HORIZONTAL_SLOP_FACTOR: Double = 0.5
    const val HORIZONTAL_AXIS_RATIO: Double = 1.25

    fun sameCanonicalSelection(a: ChartHit, b: ChartHit): Boolean = when {
        a is ChartHit.IntervalCell && b is ChartHit.IntervalCell -> a.canonicalIndex == b.canonicalIndex
        a is ChartHit.TimeSample && b is ChartHit.TimeSample -> a.canonicalIndex == b.canonicalIndex
        a is ChartHit.DayCell && b is ChartHit.DayCell -> a.canonicalIndex == b.canonicalIndex && a.day == b.day
        a is ChartHit.BucketCell && b is ChartHit.BucketCell -> a.bucketIndex == b.bucketIndex
        a is ChartHit.Gap && b is ChartHit.Gap -> a.position == b.position && a.reason == b.reason
        else -> false
    }

    private fun canonicalIndexOf(hit: ChartHit?): Int? = when (hit) {
        is ChartHit.IntervalCell -> hit.canonicalIndex
        is ChartHit.TimeSample -> hit.canonicalIndex
        is ChartHit.DayCell -> hit.canonicalIndex
        is ChartHit.BucketCell -> hit.bucketIndex
        is ChartHit.Gap -> (hit.position as? DomainPosition.DayIndex)?.index
        else -> null
    }

    fun reduce(
        state: ChartScrubState,
        event: ScrubEvent,
        prepared: PreparedChart,
        plot: PlotX,
        slopPx: Double,
        holdMs: Long = HOLD_ENGAGE_MS,
        preservePinOnDragRelease: Boolean = false,
    ): ScrubReduction {
        if (event is ScrubEvent.DatasetChanged) {
            return if (event.key != state.key) {
                ScrubReduction(ChartScrubState(event.key, ScrubMode.Idle), consumeHorizontalChange = false)
            } else {
                ScrubReduction(state, consumeHorizontalChange = false)
            }
        }
        // Ignore stale events from an older dataset identity (`C11`).
        if (event.key != state.key) {
            return ScrubReduction(state, consumeHorizontalChange = false)
        }

        return when (event) {
            is ScrubEvent.Dismiss -> ScrubReduction(state.copy(mode = ScrubMode.Idle), false)
            is ScrubEvent.PinHit -> {
                if (event.hit is ChartHit.OutsidePlot) {
                    ScrubReduction(state, false)
                } else {
                    ScrubReduction(state.copy(mode = ScrubMode.Pinned(event.hit)), false)
                }
            }
            is ScrubEvent.SelectPrevious -> {
                if (prepared.canonicalCount <= 0) {
                    ScrubReduction(state, false)
                } else {
                    val cur = canonicalIndexOf(state.activeHit)
                    val targetIdx = if (cur == null) prepared.canonicalCount - 1 else (cur - 1).coerceIn(0, prepared.canonicalCount - 1)
                    val hit = prepared.hitAtCanonicalIndex(targetIdx)
                    if (hit != null && hit !is ChartHit.OutsidePlot) {
                        ScrubReduction(state.copy(mode = ScrubMode.Pinned(hit)), false)
                    } else {
                        ScrubReduction(state, false)
                    }
                }
            }
            is ScrubEvent.SelectNext -> {
                if (prepared.canonicalCount <= 0) {
                    ScrubReduction(state, false)
                } else {
                    val cur = canonicalIndexOf(state.activeHit)
                    val targetIdx = if (cur == null) 0 else (cur + 1).coerceIn(0, prepared.canonicalCount - 1)
                    val hit = prepared.hitAtCanonicalIndex(targetIdx)
                    if (hit != null && hit !is ChartHit.OutsidePlot) {
                        ScrubReduction(state.copy(mode = ScrubMode.Pinned(hit)), false)
                    } else {
                        ScrubReduction(state, false)
                    }
                }
            }
            is ScrubEvent.Down -> {
                val prevPin = (state.mode as? ScrubMode.Pinned)?.hit
                ScrubReduction(
                    state = state.copy(
                        mode = ScrubMode.Pending(
                            downX = event.x,
                            downY = event.y,
                            downMs = event.nowMs,
                            previousPin = prevPin,
                            gestureId = event.gestureId,
                        ),
                    ),
                    consumeHorizontalChange = false,
                )
            }
            is ScrubEvent.HoldTimeout -> {
                val m = state.mode
                if (m is ScrubMode.Pending && m.gestureId == event.gestureId && (event.nowMs - m.downMs) >= holdMs) {
                    val hit = prepared.hitAtX(plot, m.downX)
                    if (hit is ChartHit.OutsidePlot) {
                        ScrubReduction(state, false)
                    } else {
                        ScrubReduction(
                            state = state.copy(
                                mode = ScrubMode.Dragging(
                                    hit = hit,
                                    previousPin = m.previousPin,
                                    startedFromPin = m.previousPin != null,
                                    gestureId = m.gestureId,
                                ),
                            ),
                            consumeHorizontalChange = true,
                        )
                    }
                } else {
                    ScrubReduction(state, false)
                }
            }
            is ScrubEvent.Move -> {
                when (val m = state.mode) {
                    is ScrubMode.Pending -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        val dx = abs(event.x - m.downX)
                        val dy = abs(event.y - m.downY)
                        // Tie rule & vertical-first check: exact diagonal tie `dx == dy` locks Vertical (`C11`).
                        if (dy > slopPx && dy >= dx) {
                            ScrubReduction(
                                state = state.copy(mode = ScrubMode.Vertical(m.previousPin, m.gestureId)),
                                consumeHorizontalChange = false,
                            )
                        } else if (dx > slopPx * HORIZONTAL_SLOP_FACTOR && dx > HORIZONTAL_AXIS_RATIO * dy) {
                            val hit = prepared.hitAtX(plot, event.x)
                            ScrubReduction(
                                state = state.copy(
                                    mode = ScrubMode.Dragging(
                                        hit = hit,
                                        previousPin = m.previousPin,
                                        startedFromPin = m.previousPin != null,
                                        gestureId = m.gestureId,
                                    ),
                                ),
                                consumeHorizontalChange = true,
                            )
                        } else {
                            ScrubReduction(state, false)
                        }
                    }
                    is ScrubMode.Dragging -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        val hit = prepared.hitAtX(plot, event.x)
                        ScrubReduction(
                            state = state.copy(mode = m.copy(hit = hit)),
                            consumeHorizontalChange = true,
                        )
                    }
                    is ScrubMode.Vertical -> {
                        ScrubReduction(state, consumeHorizontalChange = false)
                    }
                    ScrubMode.Idle, is ScrubMode.Pinned -> {
                        // Move without matching Down cannot resurrect a selection (`C11`).
                        ScrubReduction(state, consumeHorizontalChange = false)
                    }
                }
            }
            is ScrubEvent.Up -> {
                when (val m = state.mode) {
                    is ScrubMode.Pending -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        val hit = prepared.hitAtX(plot, event.x)
                        val nextMode = when {
                            hit is ChartHit.OutsidePlot -> m.previousPin?.let { ScrubMode.Pinned(it) } ?: ScrubMode.Idle
                            m.previousPin != null && sameCanonicalSelection(m.previousPin, hit) -> ScrubMode.Idle
                            else -> ScrubMode.Pinned(hit)
                        }
                        ScrubReduction(state.copy(mode = nextMode), false)
                    }
                    is ScrubMode.Dragging -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        val nextMode = if (preservePinOnDragRelease && m.startedFromPin && m.hit !is ChartHit.OutsidePlot) {
                            ScrubMode.Pinned(m.hit)
                        } else {
                            ScrubMode.Idle
                        }
                        ScrubReduction(state.copy(mode = nextMode), false)
                    }
                    is ScrubMode.Vertical -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        val nextMode = m.previousPin?.let { ScrubMode.Pinned(it) } ?: ScrubMode.Idle
                        ScrubReduction(state.copy(mode = nextMode), false)
                    }
                    ScrubMode.Idle, is ScrubMode.Pinned -> ScrubReduction(state, false)
                }
            }
            is ScrubEvent.Cancel -> {
                when (val m = state.mode) {
                    is ScrubMode.Pending -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        ScrubReduction(state.copy(mode = m.previousPin?.let { ScrubMode.Pinned(it) } ?: ScrubMode.Idle), false)
                    }
                    is ScrubMode.Vertical -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        ScrubReduction(state.copy(mode = m.previousPin?.let { ScrubMode.Pinned(it) } ?: ScrubMode.Idle), false)
                    }
                    is ScrubMode.Dragging -> {
                        if (m.gestureId != event.gestureId) return ScrubReduction(state, false)
                        ScrubReduction(state.copy(mode = ScrubMode.Idle), false)
                    }
                    ScrubMode.Idle, is ScrubMode.Pinned -> ScrubReduction(state, false)
                }
            }
            is ScrubEvent.DatasetChanged -> ScrubReduction(state, false)
        }
    }
}

// =============================================================================
// 3. GEOMETRY A — INTERVAL / STEP TIMELINES (C05, C06, C07B)
// =============================================================================

data class PreparedInterval(
    val canonicalIndex: Int,
    val startS: Long,
    val endS: Long,
    val state: ValueState,
    val tag: String? = null,
) {
    init {
        require(endS > startS) { "Interval requires endS > startS, got [$startS, $endS)" }
    }
}

data class IntervalRect(
    val canonicalIndex: Int,
    val leftPx: Double,
    val rightPx: Double,
    val state: ValueState,
    val tag: String? = null,
)

class PreparedIntervalSeries(
    val window: EpochWindow,
    rawIntervals: List<PreparedInterval>,
) : PreparedChart {
    val intervals: List<PreparedInterval> = rawIntervals
        .filter { it.endS > it.startS }
        .sortedBy { it.startS }
        .mapIndexed { idx, it -> it.copy(canonicalIndex = idx) }

    override val canonicalCount: Int get() = intervals.size

    fun hitAtOffset(offsetS: Double): ChartHit {
        if (!window.isValid || !offsetS.isFinite()) return ChartHit.OutsidePlot
        val dur = window.durationS.toDouble()
        val targetS = window.startS.toDouble() + offsetS
        val frac = (offsetS / dur).coerceIn(0.0, 1.0)
        if (offsetS < 0.0 || offsetS >= dur) {
            return ChartHit.OutsideData(
                DomainPosition.EpochOffset(
                    instantS = if (offsetS >= dur) window.endS else window.startS,
                    offsetS = offsetS,
                    fraction = frac,
                ),
            )
        }
        // Binary search last interval with startS <= targetS
        var lo = 0
        var hi = intervals.lastIndex
        var candidate = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (intervals[mid].startS.toDouble() <= targetS) {
                candidate = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidate >= 0) {
            val cell = intervals[candidate]
            if (targetS < cell.endS.toDouble()) {
                return ChartHit.IntervalCell(
                    canonicalIndex = cell.canonicalIndex,
                    startS = cell.startS,
                    endS = cell.endS,
                    requestedOffsetS = offsetS,
                    state = cell.state,
                )
            }
        }
        return ChartHit.Gap(
            position = DomainPosition.EpochOffset(
                instantS = window.startS + floor(offsetS).toLong(),
                offsetS = offsetS,
                fraction = frac,
            ),
            reason = GapReason.MISSING,
        )
    }

    override fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        if (!window.isValid) return ChartHit.OutsidePlot
        return hitAtOffset(u * window.durationS.toDouble())
    }

    override fun hitAtCanonicalIndex(index: Int): ChartHit? {
        val cell = intervals.getOrNull(index) ?: return null
        return ChartHit.IntervalCell(
            canonicalIndex = cell.canonicalIndex,
            startS = cell.startS,
            endS = cell.endS,
            requestedOffsetS = (cell.startS - window.startS).toDouble(),
            state = cell.state,
        )
    }

    /** Exact temporal-support pixel rectangles without expanding into neighboring holes (`C05`/`C06`). */
    fun pixelRects(plot: PlotX): List<IntervalRect> {
        if (!plot.isValid || !window.isValid) return emptyList()
        val dur = window.durationS.toDouble()
        return intervals.mapNotNull { cell ->
            val clampedStart = max(cell.startS, window.startS)
            val clampedEnd = min(cell.endS, window.endS)
            if (clampedEnd <= clampedStart) return@mapNotNull null
            val u1 = (clampedStart - window.startS).toDouble() / dur
            val u2 = (clampedEnd - window.startS).toDouble() / dur
            IntervalRect(
                canonicalIndex = cell.canonicalIndex,
                leftPx = plot.xForU(u1),
                rightPx = plot.xForU(u2),
                state = cell.state,
                tag = cell.tag,
            )
        }
    }
}

// =============================================================================
// 4. GEOMETRY B — DENSE INTRADAY & WORKOUT SERIES (C01, C02, C04, C07)
// =============================================================================

data class GapPolicy(
    val maxJoinGapS: Long,
    val snapToleranceS: Long,
) {
    init {
        require(maxJoinGapS >= 0L) { "maxJoinGapS must be >= 0" }
        require(snapToleranceS >= 0L) { "snapToleranceS must be >= 0" }
    }
}

data class TimedDatum(
    val ts: Long,
    val value: Double?,
    val stateOverride: ValueState? = null,
)

data class PreparedTimedSample(
    val canonicalIndex: Int,
    val ts: Long,
    val state: ValueState,
)

data class PreparedTimedSeries(
    val window: EpochWindow,
    val gapPolicy: GapPolicy,
    val samples: List<PreparedTimedSample>,
    val components: List<List<PreparedTimedSample>>,
    val brokenGaps: List<EpochWindow>,
    val domain: YAxisDomain?,
) : PreparedChart {
    val validSamples: List<PreparedTimedSample> = components.flatten()
    val singletonNodes: List<PreparedTimedSample> = components.filter { it.size == 1 }.map { it.first() }
    val lineComponents: List<List<PreparedTimedSample>> = components.filter { it.size >= 2 }

    override val canonicalCount: Int get() = samples.size

    fun hitAtOffset(offsetS: Double): ChartHit {
        if (!window.isValid || !offsetS.isFinite()) return ChartHit.OutsidePlot
        val dur = window.durationS.toDouble()
        if (offsetS < 0.0 || offsetS > dur) {
            return ChartHit.OutsideData(
                DomainPosition.EpochOffset(
                    instantS = if (offsetS > dur) window.endS else window.startS,
                    offsetS = offsetS,
                    fraction = (offsetS / dur).coerceIn(0.0, 1.0),
                ),
            )
        }
        val targetS = window.startS.toDouble() + offsetS
        val frac = (offsetS / dur).coerceIn(0.0, 1.0)
        val pos = DomainPosition.EpochOffset(
            instantS = window.startS + kotlin.math.round(offsetS).toLong(),
            offsetS = offsetS,
            fraction = frac,
        )

        if (samples.isEmpty() || validSamples.isEmpty()) {
            // Check if an explicit invalid sample matches
            val exactBad = samples.firstOrNull { abs(it.ts.toDouble() - targetS) < 1e-6 && !it.state.isScorable }
            val reason = when (exactBad?.state) {
                ValueState.Invalid -> GapReason.INVALID
                ValueState.Unscored -> GapReason.UNSCORED
                is ValueState.Excluded -> GapReason.MASKED
                else -> GapReason.MISSING
            }
            return ChartHit.Gap(pos, reason)
        }

        // First check if target lands exactly on an explicit non-scorable canonical sample (`C04`).
        val badIdx = binarySearchExact(samples, targetS)
        if (badIdx >= 0 && !samples[badIdx].state.isScorable) {
            val reason = when (samples[badIdx].state) {
                ValueState.Invalid -> GapReason.INVALID
                ValueState.Unscored -> GapReason.UNSCORED
                is ValueState.Excluded -> GapReason.MASKED
                else -> GapReason.MISSING
            }
            return ChartHit.Gap(pos, reason)
        }

        // Next check if target falls strictly inside a broken temporal gap (`C07`).
        for (gap in brokenGaps) {
            if (targetS > gap.startS.toDouble() && targetS < gap.endS.toDouble()) {
                // Check if an explicit Invalid sample sits inside the gap at this target
                val reason = if (samples.any { it.state == ValueState.Invalid && abs(it.ts.toDouble() - targetS) <= 1e-6 }) {
                    GapReason.INVALID
                } else {
                    GapReason.MISSING
                }
                return ChartHit.Gap(pos, reason)
            }
        }

        // Binary search validSamples for bracketing timestamps; break exact tie toward earlier timestamp (`C07`).
        val insertion = binarySearchLowerBound(validSamples, targetS)
        val prev = validSamples.getOrNull(insertion - 1)
        val next = validSamples.getOrNull(insertion)
        val chosen = when {
            prev == null -> next
            next == null -> prev
            else -> {
                val dPrev = abs(targetS - prev.ts.toDouble())
                val dNext = abs(next.ts.toDouble() - targetS)
                if (dPrev <= dNext) prev else next
            }
        }
        if (chosen == null || abs(chosen.ts.toDouble() - targetS) > gapPolicy.snapToleranceS.toDouble() + 1e-9) {
            return ChartHit.Gap(pos, GapReason.NO_NEARBY_SAMPLE)
        }
        return ChartHit.TimeSample(
            canonicalIndex = chosen.canonicalIndex,
            sampleS = chosen.ts,
            requestedOffsetS = offsetS,
            state = chosen.state,
        )
    }

    override fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        if (!window.isValid) return ChartHit.OutsidePlot
        return hitAtOffset(u * window.durationS.toDouble())
    }

    override fun hitAtCanonicalIndex(index: Int): ChartHit? {
        val s = samples.getOrNull(index) ?: return null
        val offset = (s.ts - window.startS).toDouble()
        val frac = if (window.isValid) (offset / window.durationS.toDouble()).coerceIn(0.0, 1.0) else 0.0
        return if (s.state.isScorable) {
            ChartHit.TimeSample(s.canonicalIndex, s.ts, offset, s.state)
        } else {
            val reason = when (s.state) {
                ValueState.Invalid -> GapReason.INVALID
                ValueState.Unscored -> GapReason.UNSCORED
                is ValueState.Excluded -> GapReason.MASKED
                else -> GapReason.MISSING
            }
            ChartHit.Gap(DomainPosition.EpochOffset(s.ts, offset, frac), reason)
        }
    }

    fun xForSample(plot: PlotX, sample: PreparedTimedSample): Double {
        val u = (sample.ts - window.startS).toDouble() / window.durationS.toDouble()
        return plot.xForU(u)
    }

    private fun binarySearchExact(list: List<PreparedTimedSample>, targetS: Double): Int {
        var lo = 0
        var hi = list.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = list[mid].ts.toDouble()
            when {
                abs(v - targetS) <= 1e-9 -> return mid
                v < targetS -> lo = mid + 1
                else -> hi = mid - 1
            }
        }
        return -1
    }

    private fun binarySearchLowerBound(list: List<PreparedTimedSample>, targetS: Double): Int {
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].ts.toDouble() < targetS) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        fun prepare(
            window: EpochWindow,
            rawSamples: List<TimedDatum>,
            gapPolicy: GapPolicy,
            domainPolicy: DomainPolicy = DomainPolicy(),
        ): PreparedTimedSeries {
            val sorted = rawSamples.sortedBy { it.ts }
            val prepared = ArrayList<PreparedTimedSample>(sorted.size)
            val finiteValues = ArrayList<Double>(sorted.size)
            sorted.forEachIndexed { idx, d ->
                val st: ValueState = when {
                    d.stateOverride != null -> {
                        val ov = d.stateOverride
                        if (ov is ValueState.Measured && !ov.value.isFinite()) ValueState.Invalid else ov
                    }
                    d.value == null -> ValueState.Missing
                    !d.value.isFinite() -> ValueState.Invalid
                    else -> ValueState.Measured(d.value)
                }
                st.numericValue?.let { finiteValues.add(it) }
                prepared.add(PreparedTimedSample(canonicalIndex = idx, ts = d.ts, state = st))
            }

            val components = ArrayList<MutableList<PreparedTimedSample>>()
            val gaps = ArrayList<EpochWindow>()
            var current: MutableList<PreparedTimedSample>? = null
            var lastValidTs: Long? = null
            var brokenByNonScorable = false

            for (s in prepared) {
                if (!s.state.isScorable) {
                    if (current != null) {
                        components.add(current)
                        current = null
                    }
                    brokenByNonScorable = true
                    continue
                }
                val prevTs = lastValidTs
                val curList = current
                if (curList == null) {
                    if (prevTs != null && (brokenByNonScorable || s.ts - prevTs > gapPolicy.maxJoinGapS)) {
                        gaps.add(EpochWindow(prevTs, s.ts))
                    }
                    current = mutableListOf(s)
                    brokenByNonScorable = false
                } else if (s.ts - curList.last().ts > gapPolicy.maxJoinGapS) {
                    gaps.add(EpochWindow(curList.last().ts, s.ts))
                    components.add(curList)
                    current = mutableListOf(s)
                    brokenByNonScorable = false
                } else {
                    curList.add(s)
                }
                lastValidTs = s.ts
            }
            if (current != null) components.add(current)

            return PreparedTimedSeries(
                window = window,
                gapPolicy = gapPolicy,
                samples = prepared,
                components = components,
                brokenGaps = gaps,
                domain = GooseChartMath.yDomain(finiteValues, domainPolicy),
            )
        }
    }
}

// =============================================================================
// 5. GEOMETRY C — LONGITUDINAL CALENDAR SERIES & 1,000-DAY ENVELOPE (C10)
// =============================================================================

data class DailyCell(
    val day: LocalDate,
    val state: ValueState,
)

data class Extremum(
    val day: LocalDate,
    val value: Double,
)

data class DailyEnvelope(
    val start: LocalDate,
    val endExclusive: LocalDate,
    val observedDays: Int,
    val expectedDays: Int,
    val mean: Double?,
    val minimum: Extremum?,
    val maximum: Extremum?,
    val missingRuns: List<DayWindow>,
) {
    val isEmpty: Boolean get() = observedDays <= 0 || mean == null
    val hasInternalGap: Boolean get() = missingRuns.isNotEmpty()
    val hasFullCoverage: Boolean get() = observedDays == expectedDays && missingRuns.isEmpty()
}

data class PreparedDailySeries(
    val window: DayWindow,
    val cells: List<DailyCell>,
    val domain: YAxisDomain?,
) : PreparedChart {
    val observedDays: Int = cells.count { it.state.isScorable }

    override val canonicalCount: Int get() = cells.size

    override fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        val dCount = cells.size
        if (dCount <= 0) return ChartHit.OutsidePlot
        if (u >= 1.0) {
            return ChartHit.OutsideData(
                DomainPosition.DayIndex(window.endExclusive, dCount, 1.0),
            )
        }
        val idx = floor(u * dCount.toDouble()).toInt().coerceIn(0, dCount - 1)
        val cell = cells[idx]
        return ChartHit.DayCell(day = cell.day, canonicalIndex = idx, state = cell.state)
    }

    override fun hitAtCanonicalIndex(index: Int): ChartHit? {
        val cell = cells.getOrNull(index) ?: return null
        return ChartHit.DayCell(day = cell.day, canonicalIndex = index, state = cell.state)
    }

    fun xCenterForIndex(plot: PlotX, index: Int): Double {
        val dCount = cells.size.coerceAtLeast(1)
        return plot.xForU((index.toDouble() + 0.5) / dCount.toDouble())
    }

    /**
     * Deterministic fixed-domain reduction preserving extrema, original extremum dates (earliest wins ties),
     * expected/observed coverage counts, and missing runs independent of input order (`C10`).
     */
    fun reduce(maxBins: Int): List<DailyEnvelope> {
        require(maxBins > 0) { "maxBins must be positive" }
        val dCount = cells.size
        if (dCount == 0) return emptyList()
        val binCount = min(maxBins, dCount)
        val buckets = Array(binCount) { ArrayList<DailyCell>() }
        for (i in 0 until dCount) {
            val binIdx = ((i.toLong() * binCount.toLong()) / dCount.toLong()).toInt().coerceIn(0, binCount - 1)
            buckets[binIdx].add(cells[i])
        }
        return buckets.map { list ->
            val start = list.first().day
            val endExcl = list.last().day.plusDays(1)
            var sum = 0.0
            var obs = 0
            var minExt: Extremum? = null
            var maxExt: Extremum? = null
            val runs = ArrayList<DayWindow>()
            var runStart: LocalDate? = null
            for (c in list) {
                val v = c.state.numericValue
                if (v != null && c.state.isScorable) {
                    if (runStart != null) {
                        runs.add(DayWindow(runStart, c.day))
                        runStart = null
                    }
                    sum += v
                    obs++
                    if (minExt == null || v < minExt.value) {
                        minExt = Extremum(c.day, v)
                    }
                    if (maxExt == null || v > maxExt.value) {
                        maxExt = Extremum(c.day, v)
                    }
                } else {
                    if (runStart == null) runStart = c.day
                }
            }
            if (runStart != null) {
                runs.add(DayWindow(runStart, endExcl))
            }
            DailyEnvelope(
                start = start,
                endExclusive = endExcl,
                observedDays = obs,
                expectedDays = list.size,
                mean = if (obs > 0) sum / obs.toDouble() else null,
                minimum = minExt,
                maximum = maxExt,
                missingRuns = runs,
            )
        }
    }

    /**
     * Builds contiguous line-drawing segments over reduced envelopes, breaking across any empty
     * bin or missing run so lines never bridge wear gaps (`C10`).
     */
    fun reducedMeanLineSegments(envelopes: List<DailyEnvelope>): List<List<Int>> {
        val segs = ArrayList<MutableList<Int>>()
        var cur: MutableList<Int>? = null
        for (i in envelopes.indices) {
            val env = envelopes[i]
            if (env.isEmpty) {
                val existing = cur
                if (existing != null) {
                    segs.add(existing)
                    cur = null
                }
                continue
            }
            val existing = cur
            if (existing != null) {
                val prev = envelopes[i - 1]
                val prevEndedMissing = prev.missingRuns.any { it.endExclusive == prev.endExclusive }
                val curStartsMissing = env.missingRuns.any { it.start == env.start }
                if (prevEndedMissing || curStartsMissing || prev.hasInternalGap || env.hasInternalGap) {
                    segs.add(existing)
                    cur = mutableListOf(i)
                } else {
                    existing.add(i)
                }
            } else {
                cur = mutableListOf(i)
            }
        }
        val tail = cur
        if (tail != null) segs.add(tail)
        return segs
    }

    /** Domain computed from envelope extrema (guaranteed to include global min & max, `C10`). */
    fun reducedDomain(envelopes: List<DailyEnvelope>, policy: DomainPolicy = DomainPolicy()): YAxisDomain? {
        val extrema = ArrayList<Double>(envelopes.size * 2)
        for (e in envelopes) {
            e.minimum?.value?.let { extrema.add(it) }
            e.maximum?.value?.let { extrema.add(it) }
        }
        return GooseChartMath.yDomain(extrema, policy)
    }

    companion object {
        fun prepare(
            window: DayWindow,
            records: List<DailyCell>,
            domainPolicy: DomainPolicy = DomainPolicy(),
        ): PreparedDailySeries {
            if (!window.isValid) {
                return PreparedDailySeries(window, emptyList(), null)
            }
            val byDay = HashMap<LocalDate, ValueState>(records.size)
            for (r in records) {
                if (r.day.isBefore(window.start) || !r.day.isBefore(window.endExclusive)) continue
                val sanitized = when (val st = r.state) {
                    is ValueState.Measured -> if (st.value.isFinite()) st else ValueState.Invalid
                    is ValueState.Unsure -> if (st.value != null && !st.value.isFinite()) ValueState.Invalid else st
                    else -> st
                }
                byDay[r.day] = sanitized
            }
            val count = window.dayCount
            val cells = ArrayList<DailyCell>(count)
            val finiteValues = ArrayList<Double>(count)
            var d = window.start
            while (d.isBefore(window.endExclusive)) {
                val st = byDay[d] ?: ValueState.Missing
                st.numericValue?.let { finiteValues.add(it) }
                cells.add(DailyCell(d, st))
                d = d.plusDays(1)
            }
            return PreparedDailySeries(
                window = window,
                cells = cells,
                domain = GooseChartMath.yDomain(finiteValues, domainPolicy),
            )
        }
    }
}

// =============================================================================
// 6. LEAK-FREE ROLLING BASELINE & DELTA READOUT (C12)
// =============================================================================

enum class BaselineMethod(val bandLabel: String) {
    MEAN_SAMPLE_SD("±1σ"),
    QUARTILE_P25_P75("P25–P75"),
    AUTHORITATIVE_EWMA("±1σ"),
}

sealed interface BaselineResult {
    data class Available(
        val method: BaselineMethod,
        val center: Double,
        val low: Double,
        val high: Double,
        val sd: Double?,
        val eligibleN: Int,
        val priorWindowLabel: String,
    ) : BaselineResult

    data class Abstained(
        val reason: String,
        val eligibleN: Int,
    ) : BaselineResult
}

data class BaselineDeltaReadout(
    val absoluteDelta: Double?,
    val relativeDeltaPct: Double?,
    val zScore: Double?,
    val unit: String,
    val bandLabel: String?,
)

object GooseBaselineMath {

    /**
     * Leak-free prior-only baseline using arithmetic mean and sample SD (denominator `n - 1`).
     * Abstains below [minN] eligible finite prior observations (`C12`).
     */
    fun priorMeanSampleSd(
        priorValues: List<Double>,
        minN: Int = 7,
        windowLabel: String = "30D",
    ): BaselineResult {
        val finite = priorValues.filter { it.isFinite() }
        val n = finite.size
        if (n < minN || n < 2) {
            return BaselineResult.Abstained("insufficient_prior_days", n)
        }
        val mean = finite.sum() / n.toDouble()
        var sumSq = 0.0
        for (v in finite) {
            val d = v - mean
            sumSq += d * d
        }
        val sd = sqrt(sumSq / (n - 1).toDouble())
        return BaselineResult.Available(
            method = BaselineMethod.MEAN_SAMPLE_SD,
            center = mean,
            low = mean - sd,
            high = mean + sd,
            sd = sd,
            eligibleN = n,
            priorWindowLabel = windowLabel,
        )
    }

    /** Wraps an authoritative quartile band (`CoreChargeRange`) honestly labelled `P25–P75` (`C12`). */
    fun quartileBand(
        center: Double,
        p25: Double,
        p75: Double,
        eligibleN: Int,
        windowLabel: String = "30D",
    ): BaselineResult {
        if (!center.isFinite() || !p25.isFinite() || !p75.isFinite() || eligibleN < 1) {
            return BaselineResult.Abstained("invalid_quartile", eligibleN)
        }
        return BaselineResult.Available(
            method = BaselineMethod.QUARTILE_P25_P75,
            center = center,
            low = min(p25, p75),
            high = max(p25, p75),
            sd = null,
            eligibleN = eligibleN,
            priorWindowLabel = windowLabel,
        )
    }

    /**
     * Evaluates delta against a day's own prior-only baseline (`C12`).
     * - Non-scorable selected cells return null deltas.
     * - Abstained baselines return null band/delta/z while selected value remains visible.
     * - `SD == 0` yields `z = null` (never Infinity); `center == 0` yields `relativeDeltaPct = null`.
     * - Recovery deltas use percentage points (`"pp"`).
     */
    fun evaluateDelta(
        selectedState: ValueState,
        baseline: BaselineResult,
        unit: String,
        isPercentagePoints: Boolean = false,
    ): BaselineDeltaReadout {
        val effectiveUnit = if (isPercentagePoints) "pp" else unit
        val value = selectedState.numericValue
        if (!selectedState.isScorable || value == null || baseline !is BaselineResult.Available) {
            return BaselineDeltaReadout(
                absoluteDelta = null,
                relativeDeltaPct = null,
                zScore = null,
                unit = effectiveUnit,
                bandLabel = null,
            )
        }
        val absDelta = value - baseline.center
        val relDelta = if (abs(baseline.center) > 1e-12) (absDelta / baseline.center) * 100.0 else null
        val z = if (baseline.sd != null && baseline.sd > 1e-12) absDelta / baseline.sd else null
        return BaselineDeltaReadout(
            absoluteDelta = absDelta,
            relativeDeltaPct = relDelta,
            zScore = z,
            unit = effectiveUnit,
            bandLabel = baseline.method.bandLabel,
        )
    }

    /**
     * Leak-free rolling trailing-[windowDays] baseline band per day in [days] using strictly earlier
     * days (`< day`). Returns a parallel list of `(low, high)?` pairs.
     */
    fun rollingPriorBands(
        allSortedHistory: List<Pair<LocalDate, Double>>,
        displayDays: List<LocalDate>,
        windowDays: Int = 30,
        minN: Int = 7,
    ): List<BaselineResult> {
        val finiteSorted = allSortedHistory
            .filter { it.second.isFinite() }
            .sortedBy { it.first }
        return displayDays.map { day ->
            val cutoff = day.minusDays(windowDays.toLong())
            val prior = finiteSorted
                .filter { !it.first.isBefore(cutoff) && it.first.isBefore(day) }
                .map { it.second }
            priorMeanSampleSd(prior, minN = minN, windowLabel = "${windowDays}D")
        }
    }
}

// =============================================================================
// 7. DST-SAFE AXIS TICKS & SELECTION TIME FORMATTING (C08, C09)
// =============================================================================

data class TimeTick(
    val instantS: Long,
    val fraction: Double,
    val label: String,
)

object GooseChartTimeMath {

    private val isoDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun localDayWindow(date: LocalDate, zone: ZoneId): EpochWindow {
        val start = date.atStartOfDay(zone).toEpochSecond()
        val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        return EpochWindow(start, max(start + 1L, end))
    }

    /**
     * Actual instant-stepped hourly boundary ticks over `[startS, endS]` in explicit [zone].
     * - Spring-forward 23h day: 24 ticks, skips nonexistent `02:00`, `06:00` at `5/23` (`C08`).
     * - Fall-back 25h day: 26 ticks, disambiguates repeated `01:00` with UTC offset (`C09`).
     */
    fun hourlyTicks(date: LocalDate, zone: ZoneId): List<TimeTick> {
        val win = localDayWindow(date, zone)
        return hourlyTicks(win, zone)
    }

    fun hourlyTicks(window: EpochWindow, zone: ZoneId): List<TimeTick> {
        if (!window.isValid) return emptyList()
        val startS = window.startS
        val endS = window.endS
        val dur = window.durationS.toDouble()

        val instants = ArrayList<Long>(26)
        var t = startS
        while (t <= endS) {
            instants.add(t)
            t += 3_600L
        }
        if (instants.lastOrNull() != endS) {
            instants.add(endS)
        }

        val startLocalDate = Instant.ofEpochSecond(startS).atZone(zone).toLocalDate()
        // Count occurrences of each (localDate, hour) strictly before terminal endS to detect fall-back repeats.
        val hourCounts = HashMap<Pair<LocalDate, Int>, Int>()
        for (ts in instants) {
            if (ts == endS) continue
            val zdt = Instant.ofEpochSecond(ts).atZone(zone)
            val key = zdt.toLocalDate() to zdt.hour
            hourCounts[key] = (hourCounts[key] ?: 0) + 1
        }

        return instants.map { ts ->
            val frac = ((ts - startS).toDouble() / dur).coerceIn(0.0, 1.0)
            val zdt = Instant.ofEpochSecond(ts).atZone(zone)
            val label = when {
                ts == endS && zdt.toLocalDate().isAfter(startLocalDate) && zdt.hour == 0 && zdt.minute == 0 ->
                    "00:00 (+1d)"
                (hourCounts[zdt.toLocalDate() to zdt.hour] ?: 0) > 1 ->
                    String.format(Locale.US, "%02d:%02d %s", zdt.hour, zdt.minute, formatOffset(zdt.offset.totalSeconds))
                else ->
                    String.format(Locale.US, "%02d:%02d", zdt.hour, zdt.minute)
            }
            TimeTick(instantS = ts, fraction = frac, label = label)
        }
    }

    /**
     * Picks sparse clock ticks (e.g. `00:00`, `06:00`, `12:00`, `18:00`, `00:00 (+1d)`) while
     * keeping their exact elapsed-time fraction in [zone] (`06:00` at `5/23` or `7/25`).
     */
    fun sparseLocalDayTicks(date: LocalDate, zone: ZoneId): List<TimeTick> {
        val all = hourlyTicks(date, zone)
        if (all.isEmpty()) return emptyList()
        val targetHours = setOf(0, 6, 12, 18)
        val out = ArrayList<TimeTick>(5)
        val endS = all.last().instantS
        for (tick in all) {
            if (tick.instantS == endS) {
                out.add(tick.copy(label = "24:00"))
            } else {
                val zdt = Instant.ofEpochSecond(tick.instantS).atZone(zone)
                if (zdt.hour in targetHours && zdt.minute == 0) {
                    out.add(tick)
                }
            }
        }
        return out
    }

    /**
     * Formats an exact selection timestamp in explicit [zone], never consulting `ZoneId.systemDefault()`.
     * Disambiguates repeated fall-back wall times with explicit UTC offset (`2026-11-01 01:30 -04:00`, `C09`).
     */
    fun formatSelectionTime(instantS: Long, zone: ZoneId, includeSeconds: Boolean = false): String {
        val zdt = Instant.ofEpochSecond(instantS).atZone(zone)
        val isRepeatedWallTime = zone.rules.getValidOffsets(zdt.toLocalDateTime()).size > 1
        val dateStr = zdt.toLocalDate().format(isoDateFmt)
        val timeStr = if (includeSeconds) {
            String.format(Locale.US, "%02d:%02d:%02d", zdt.hour, zdt.minute, zdt.second)
        } else {
            String.format(Locale.US, "%02d:%02d", zdt.hour, zdt.minute)
        }
        return if (isRepeatedWallTime) {
            "$dateStr $timeStr ${formatOffset(zdt.offset.totalSeconds)}"
        } else {
            "$dateStr $timeStr"
        }
    }

    /** Compact HUD wall-clock time (`HH:mm` or `HH:mm:ss`), appending offset on DST overlap. */
    fun formatClockTime(instantS: Long, zone: ZoneId, includeSeconds: Boolean = false): String {
        val zdt = Instant.ofEpochSecond(instantS).atZone(zone)
        val isRepeatedWallTime = zone.rules.getValidOffsets(zdt.toLocalDateTime()).size > 1
        val timeStr = if (includeSeconds) {
            String.format(Locale.US, "%02d:%02d:%02d", zdt.hour, zdt.minute, zdt.second)
        } else {
            String.format(Locale.US, "%02d:%02d", zdt.hour, zdt.minute)
        }
        return if (isRepeatedWallTime) {
            "$timeStr ${formatOffset(zdt.offset.totalSeconds)}"
        } else {
            timeStr
        }
    }

    private fun formatOffset(totalSeconds: Int): String {
        val sign = if (totalSeconds >= 0) "+" else "-"
        val absSec = abs(totalSeconds)
        val h = absSec / 3600
        val m = (absSec % 3600) / 60
        return String.format(Locale.US, "%s%02d:%02d", sign, h, m)
    }
}

// =============================================================================
// 8. HAPTIC TICK POLICY (PURE, UNIT-TESTED)
// =============================================================================

enum class ChartHapticKind {
    NONE,
    TICK,
    FIRM,
}

object HapticTickPolicy {
    const val MIN_TICK_INTERVAL_MS: Long = 28L

    fun decide(
        prevIndex: Int?,
        nextIndex: Int?,
        totalCount: Int,
        isGap: Boolean,
        isPinEvent: Boolean,
        meaningfulTransition: Boolean,
        nowMs: Long,
        lastTickMs: Long,
        hapticsEnabled: Boolean = true,
    ): ChartHapticKind {
        if (!hapticsEnabled) return ChartHapticKind.NONE
        if (isGap || nextIndex == null) return ChartHapticKind.NONE
        if (isPinEvent) return ChartHapticKind.FIRM
        if (prevIndex == nextIndex) return ChartHapticKind.NONE
        if (totalCount > 1 && (nextIndex == 0 || nextIndex == totalCount - 1) && prevIndex != null) {
            return if (nowMs - lastTickMs >= MIN_TICK_INTERVAL_MS) ChartHapticKind.FIRM else ChartHapticKind.NONE
        }
        if (!meaningfulTransition) return ChartHapticKind.NONE
        return if (nowMs - lastTickMs >= MIN_TICK_INTERVAL_MS) ChartHapticKind.TICK else ChartHapticKind.NONE
    }
}
