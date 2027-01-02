package com.noop.analytics

import com.noop.analytics.GooseSportBounceBackCalculator.MIN_ESTIMATE_SESSIONS
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.UnitFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

/** The words the bounce-back engine attaches to its numbers. It computes nothing: every mean is the engine's. */
internal object SportBounceBackText {
    fun tierForCount(n: Int): BounceBackTier = when {
        n < MIN_ESTIMATE_SESSIONS -> BounceBackTier.INSUFFICIENT
        n == 3 -> BounceBackTier.EARLY
        n < ActivityCostEngine.solidSessions -> BounceBackTier.BUILDING
        else -> BounceBackTier.SOLID
    }

    fun tierBadgeFor(tier: BounceBackTier, n: Int): String = when (tier) {
        BounceBackTier.INSUFFICIENT -> "Need ${maxOf(1, MIN_ESTIMATE_SESSIONS - n)} more"
        BounceBackTier.EARLY -> "Early · n=$n"
        BounceBackTier.BUILDING -> "Building · n=$n"
        BounceBackTier.SOLID -> "Solid · n=$n"
    }

    fun formatCostBadge(chargeCostPts: Double?): String {
        if (chargeCostPts == null || !chargeCostPts.isFinite()) return GooseFormatter.noValue
        val pts = chargeCostPts.roundToInt()
        return when {
            pts > 0 -> "−$pts pts Recovery"
            pts < 0 -> "+${abs(pts)} pts Recovery"
            else -> "±0 pts Recovery"
        }
    }

    fun buildAutonomicSummaryLine(
        sport: String,
        n: Int,
        needed: Int,
        chargeCostPts: Double?,
        hrvDeltaMs: Double?,
        rhrDeltaBpm: Double?,
        daysToBaseline: Int?,
    ): String {
        if (chargeCostPts == null) {
            val plural = if (needed == 1) "session" else "sessions"
            return "$n/$MIN_ESTIMATE_SESSIONS logged — need $needed more $sport $plural with overnight sleep"
        }
        val vitals = buildList {
            if (hrvDeltaMs != null && hrvDeltaMs.isFinite()) {
                val ms = hrvDeltaMs.roundToInt()
                val str = when {
                    ms > 0 -> "+$ms ms HRV"
                    ms < 0 -> "−${abs(ms)} ms HRV"
                    else -> "±0 ms HRV"
                }
                add(str)
            }
            if (rhrDeltaBpm != null && rhrDeltaBpm.isFinite()) {
                val mag = abs(rhrDeltaBpm)
                val formatted = if (mag >= 1.95) {
                    mag.roundToInt().toString()
                } else {
                    UnitFormatter.oneDecimal(mag)
                }
                val str = when {
                    rhrDeltaBpm > 0.15 -> "+$formatted bpm RHR"
                    rhrDeltaBpm < -0.15 -> "−$formatted bpm RHR"
                    else -> "±0 bpm RHR"
                }
                add(str)
            }
        }
        val head = "Next-morning Recovery: ${formatCostBadge(chargeCostPts).removeSuffix(" Recovery")} vs baseline"
        val vitalsPart = if (vitals.isNotEmpty()) " (${vitals.joinToString(" · ")})" else ""
        val bouncePart = daysToBaseline?.let { d ->
            " · ${d}d bounce-back"
        }.orEmpty()
        return "$head$vitalsPart$bouncePart"
    }
}
