package com.noop.ui.strain

import com.noop.ui.designsystem.*

internal enum class BaselineKind(val provenanceLabel: String) {
    UNTOUCHED_REST("vs untouched rest"),
    REST_MORNING("vs rest-day mornings"),
}

internal enum class BounceBackTier {
    INSUFFICIENT,
    EARLY,
    BUILDING,
    SOLID,
}

internal data class DailyRecoverySample(
    val day: String,
    val charge: Double?,
    val hrvMs: Double? = null,
    val rhrBpm: Double? = null,
)

internal data class BounceBackPoint(
    val dayOffset: Int,
    val meanCharge: Double,
    val sampleCount: Int,
    val unconfounded: Boolean,
)

internal data class SportBounceBackProfile(
    val sport: String,
    val n: Int,
    val neededForEstimate: Int,
    val tier: BounceBackTier,
    val tierBadge: String,
    val baselineKind: BaselineKind?,
    val baselineChargeMean: Double?,
    val nextMorningChargeMean: Double?,
    val chargeCostPts: Double?,
    val hrvDeltaMs: Double?,
    val rhrDeltaBpm: Double?,
    val daysToBaseline: Int?,
    val trajectory: List<BounceBackPoint>,
    val chargeCostBadge: String,
    val autonomicSummaryLine: String,
)

internal enum class SessionBounceBackVerdict {
    FASTER_THAN_USUAL,
    TYPICAL,
    HEAVIER_THAN_USUAL,
}

internal data class SessionBounceBackComparison(
    val workoutDay: String,
    val sport: String,
    val actualNextMorningCharge: Double,
    val typicalNextMorningCharge: Double,
    val diffPts: Double,
    val verdict: SessionBounceBackVerdict,
    val headline: String,
)

internal data class SportBounceBackSummary(
    val baselineKind: BaselineKind?,
    val baselineDayCount: Int,
    val baselineChargeMean: Double?,
    val profiles: List<SportBounceBackProfile>,
    val activeSportsByDay: Map<String, List<String>> = emptyMap(),
)
