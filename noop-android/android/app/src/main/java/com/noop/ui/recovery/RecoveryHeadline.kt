package com.noop.ui.recovery

import com.noop.ui.trends.GooseBaselines
import com.noop.ui.GooseLogic
import com.noop.ui.RecoveryTier
import com.noop.ui.RecoveryUiState
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.designsystem.*

import com.noop.analytics.ChargeProvenance
import com.noop.core.CoreRead
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import java.util.Locale
import kotlin.math.roundToInt

// Recovery under the page grammar: the major is Recovery over the chosen window (14D · 30D · 90D) with today's
// number as the headline. The syncing banner and the old hero sentence become the context line; the radar, drivers,
// contributors and provenance are minors below. Facts only: no training advice in the headline.

internal enum class RecoveryHeadlineTone { HIGH, MEDIUM, LOW, QUIET }

internal data class RecoveryHeadlineModel(
    val number: String,
    val unit: String,
    /** Kicker right: measured, settling, warming up, unscored, reading. */
    val state: String,
    val comparison: String?,
    val tone: RecoveryHeadlineTone,
    val context: String?,
)

internal fun recoveryHeadlineModel(
    state: RecoveryUiState,
    day: CoreRead.Day?,
    baselines: Map<CoreRead.Metric, Double>,
): RecoveryHeadlineModel = when (state) {
    RecoveryUiState.Loading -> RecoveryHeadlineModel("—", "%", "reading", null, RecoveryHeadlineTone.QUIET, null)
    is RecoveryUiState.Settling -> RecoveryHeadlineModel(
        "—", "%", "settling", null, RecoveryHeadlineTone.QUIET,
        state.message,
    )
    is RecoveryUiState.WarmingUp -> RecoveryHeadlineModel(
        "—", "%", "warming up", "${state.validNights} of ${state.target} nights", RecoveryHeadlineTone.QUIET,
        null,
    )
    is RecoveryUiState.Unscored -> RecoveryHeadlineModel(
        "—", "%", "unscored", null, RecoveryHeadlineTone.QUIET, unscoredRecoveryLine(state.reason),
    )
    is RecoveryUiState.Scored -> {
        val tier = if (state.tier == RecoveryTier.Calibrating) "Calibrating" else GooseGlossary.recoveryTierWord(state.score.roundToInt())
        val suffix = state.confidenceSuffix?.removePrefix("·")?.trim()?.lowercase(Locale.US)
        RecoveryHeadlineModel(
            number = GooseLogic.formatPercent(state.score).removeSuffix("%"),
            unit = "%",
            state = "scored",
            comparison = listOfNotNull(tier, suffix).joinToString(" · "),
            tone = when (state.tier) {
                RecoveryTier.High -> RecoveryHeadlineTone.HIGH
                RecoveryTier.Medium -> RecoveryHeadlineTone.MEDIUM
                RecoveryTier.Low -> RecoveryHeadlineTone.LOW
                RecoveryTier.Calibrating -> RecoveryHeadlineTone.QUIET
            },
            context = listOfNotNull(state.feverBannerTitle, recoveryVitalsContext(day, baselines)).joinToString(" · ").takeIf { it.isNotBlank() },
        )
    }
}

/** HRV and RHR against their 7-day means, the measured part of the old hero sentence. */
internal fun recoveryVitalsContext(day: CoreRead.Day?, baselines: Map<CoreRead.Metric, Double>): String? {
    if (day == null) return null
    val parts = buildList {
        GooseLogic.formatSignedDelta(day.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms")?.let { add("HRV $it ${GooseBaselines.SEVEN_DAY_LABEL}") }
        GooseLogic.formatSignedDelta(day.restingHr?.toDouble(), baselines[CoreRead.Metric.RestingHr], 0, "bpm")?.let { add("RHR $it ${GooseBaselines.SEVEN_DAY_LABEL}") }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

internal fun unscoredRecoveryLine(reason: UnscoredRecoveryReason): String = when (reason) {
    UnscoredRecoveryReason.MISSING_SLEEP -> "No overnight sleep recorded"
    UnscoredRecoveryReason.LOW_COVERAGE -> "Insufficient overnight HR/HRV coverage"
    UnscoredRecoveryReason.OFF_WRIST -> "Strap off wrist overnight"
    UnscoredRecoveryReason.HRV_MISSING -> "Overnight HRV unavailable"
    UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT -> "Overnight HRV refused · over-count"
    UnscoredRecoveryReason.RHR_MISSING -> "Resting HR unavailable"
    UnscoredRecoveryReason.INVALID_INPUT -> "Overnight input out of range"
    UnscoredRecoveryReason.REFUSED_OTHER -> "${GooseGlossary.RECOVERY} not computed"
}

/**
 * How Recovery was scored: which version and how confident, never a disclaimer stack. The data source
 * itself is the provenance caption's job, so it is not repeated here.
 */
internal fun recoveryScoreSourceLine(provenance: ChargeProvenance?): String =
    listOfNotNull(
        provenance?.takeUnless { it.state == "imported" }?.let(GooseChargeProvenanceText::versionTag),
        provenance?.confidence
            ?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) && !it.equals("unknown", ignoreCase = true) }
            ?.let { "${it.lowercase(Locale.US)} confidence" },
    ).joinToString(" · ")

/**
 * The one Recovery source footer ("Imported", "Imported · solid confidence"), like Sleep and Strain carry. The score's
 * own provenance names its source; without one (or when it names the strap) the day's hero source does, so an
 * imported day never loses its footer.
 */
internal fun recoverySourceFooter(provenance: ChargeProvenance?, day: CoreRead.Day?): String? {
    val sourceLabel = GooseSourceLabel.footerLabel(GooseSourceLabel.fromChargeProvenance(provenance))
        ?: day?.heroSource.orEmpty().firstNotNullOfOrNull { GooseSourceLabel.footerLabel(GooseSourceLabel.fromDaySource(it)) }
    return listOfNotNull(sourceLabel, recoveryScoreSourceLine(provenance).takeIf { it.isNotBlank() })
        .joinToString(" · ")
        .takeIf { it.isNotBlank() }
}
