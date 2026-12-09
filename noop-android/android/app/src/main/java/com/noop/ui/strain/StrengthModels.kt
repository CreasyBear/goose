package com.noop.ui.strain

import androidx.compose.foundation.lazy.items
import com.noop.ui.designsystem.*

internal enum class PrKind(val badgeLabel: String) {
    NEW_E1RM("NEW e1RM"),
    HEAVIEST_SET("HEAVIEST"),
    REP_BAND_BEST("REP PR"),
}

internal data class EarnedStrengthPr(
    val exerciseTitle: String,
    val kind: PrKind,
    val valueKg: Double,
    val previousKg: Double,
    val deltaKg: Double,
    val repBandLabel: String? = null,
)

internal data class SetTranscriptSegment(
    val text: String,
    val isWarmup: Boolean,
)

internal data class UpgradedStrengthExercise(
    val exerciseId: String?,
    val title: String,
    val isSuperset: Boolean,
    val muscleSubtitle: String?,
    val workingSets: Int,
    val topSetKg: Double?,
    val bestE1rmKg: Double?,
    val headlineValueText: String,
    val earnedPrs: List<EarnedStrengthPr>,
    val primaryPrBadge: String?,
    val transcriptSegments: List<SetTranscriptSegment>,
    val sparklineValues: List<Double>,
    val vsPreviousText: String?,
    val vsPreviousDateLabel: String?,
)

internal enum class MuscleFreshnessState(val label: String) {
    RECOVERING("Recovering"),
    SETTLING("Settling"),
    FRESH("Fresh"),
}

internal data class MuscleFreshnessItem(
    val muscleId: String,
    val displayName: String,
    val state: MuscleFreshnessState,
    val fatigue: Double,
    val recencyLabel: String,
    val weeklySets: Int,
    val primarySets: Int,
    val secondarySets: Int,
    val usualSetsLabel: String?,
    val personalTau: Boolean = false,
)

internal data class MuscleFreshnessSummary(
    val items: List<MuscleFreshnessItem>,
    val unattributedSets: Int,
    val prCount: Int,
    val trackedExerciseCount: Int,
    val freshDisplayNames: List<String>,
    val recoveringDisplayNames: List<String>,
)

internal data class SessionMuscleStimulusItem(
    val muscleId: String,
    val displayName: String,
    val directSets: Int,
    val indirectSets: Int,
    val state: MuscleFreshnessState,
)

internal data class UpgradedStrengthLedgerModel(
    val workingSets: Int,
    val tonnageKg: Double,
    val unpricedBodyweightSets: Int,
    val densityKgPerMin: Double?,
    val loadAu: Double?,
    val earnedPrs: List<EarnedStrengthPr>,
    val prBannerHeadline: String?,
    val rows: List<UpgradedStrengthExercise>,
    val sessionMuscles: List<SessionMuscleStimulusItem>,
)
