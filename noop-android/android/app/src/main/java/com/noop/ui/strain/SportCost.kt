package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSparkline
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal suspend fun loadSportBounceBackSnapshotOffMain(
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
    anchorDate: LocalDate,
    zone: ZoneId,
): Pair<SportBounceBackSummary, Map<String, DailyRecoverySample>> = withContext(Dispatchers.IO) {
    val extraDays = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            val fromIso = anchorDate.minusDays(180).toString()
            val toIso = anchorDate.plusDays(1).toString()
            val charges = CoreRead.series(CoreRead.Metric.Charge, fromIso, toIso).associate { it.day to it.value }
            val hrvs = CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso).associate { it.day to it.value }
            val rhrs = CoreRead.series(CoreRead.Metric.RestingHr, fromIso, toIso).associate { it.day to it.value }
            val keys = (charges.keys + hrvs.keys + rhrs.keys).sorted()
            keys.map { dayKey ->
                CoreRead.Day(
                    day = dayKey,
                    charge = charges[dayKey],
                    effort = null,
                    rest = null,
                    sleepMinutes = null,
                    deepMinutes = null,
                    remMinutes = null,
                    lightMinutes = null,
                    efficiency = null,
                    restingHr = rhrs[dayKey]?.roundToInt(),
                    hrv = hrvs[dayKey],
                    respRate = null,
                    spo2 = null,
                    skinTempDev = null,
                    steps = null,
                )
            }
        }.getOrNull().orEmpty()
    } else {
        emptyList()
    }
    GooseSportBounceBackCalculator.fromWorkoutsAndMetrics(
        workouts = workouts,
        dailyMetrics = recentDays,
        zone = zone,
        extraCoreDays = extraDays,
    )
}

private fun costColor(profile: SportBounceBackProfile, tokens: GooseTokens): Color = when {
    profile.tier == BounceBackTier.INSUFFICIENT -> tokens.contentTertiary
    (profile.chargeCostPts ?: 0.0) >= 6.0 -> tokens.signalWarning
    (profile.chargeCostPts ?: 0.0) <= -1.0 -> tokens.signalRecoveryHigh
    else -> tokens.contentPrimary
}

/**
 * What one sport usually costs: next-morning Recovery, HRV and resting HR against rest days, how long it takes to
 * come back, and the five mornings after as a trend. [sessionComparison] says how this session compared.
 */
@Composable
internal fun SportCost(profile: SportBounceBackProfile, sessionComparison: SessionBounceBackComparison? = null) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "${profile.sport} · next-morning cost", trailingDoor = profile.tierBadge) {
        if (profile.tier == BounceBackTier.INSUFFICIENT) {
            GooseStatusStrip(
                title = if (profile.neededForEstimate == 0) "Rest-day baseline needed (${profile.n} sessions logged)"
                else "Learning what ${profile.sport} costs (${profile.n}/${GooseSportBounceBackCalculator.MIN_ESTIMATE_SESSIONS})",
                detail = profile.autonomicSummaryLine, dotColor = tokens.contentTertiary, detailMaxLines = 2,
            )
            return@GooseSection
        }
        if (sessionComparison != null) {
            GooseStatusStrip(
                title = sessionComparison.headline, detailMaxLines = 2,
                dotColor = when (sessionComparison.verdict) {
                    SessionBounceBackVerdict.FASTER_THAN_USUAL -> tokens.signalRecoveryHigh
                    SessionBounceBackVerdict.TYPICAL -> tokens.contentSecondary
                    SessionBounceBackVerdict.HEAVIER_THAN_USUAL -> tokens.signalWarning
                },
            )
        }
        // Units go in the sub line so the pair fits one cell without wrapping.
        val vitals = listOfNotNull(
            profile.hrvDeltaMs?.roundToInt()?.let { if (it >= 0) "+$it" else "−${abs(it)}" },
            profile.rhrDeltaBpm?.let { "${if (it >= 0.0) "+" else "−"}${String.format(Locale.US, "%.1f", abs(it))}" },
        ).joinToString(" / ").ifEmpty { "—" }
        val units = listOfNotNull("ms".takeIf { profile.hrvDeltaMs != null }, "bpm".takeIf { profile.rhrDeltaBpm != null }).joinToString(" · ").ifEmpty { null }
        GooseStatStrip(
            listOf(
                GooseStatCell("Next-day ${GooseGlossary.RECOVERY}", profile.chargeCostBadge.removeSuffix(" ${GooseGlossary.RECOVERY}"),
                    profile.nextMorningChargeMean?.let { "${it.roundToInt()}% avg" }, costColor(profile, tokens)),
                GooseStatCell("HRV · RHR", vitals, units),
                GooseStatCell("Back to usual", profile.daysToBaseline?.let { if (it == 1) "1 day" else "$it days" } ?: "Over 5 days", "Within 3 pts of rest"),
            ),
        )
        if (profile.baselineChargeMean != null && profile.trajectory.size >= 2) {
            GooseRecordRow(
                title = "Mornings after",
                subtitle = profile.trajectory.joinToString(" · ") { "+${it.dayOffset}d ${it.meanCharge.roundToInt()}%" },
                subtitleMaxLines = 2, showChevron = false,
                trailingText = "Rest ${profile.baselineChargeMean.roundToInt()}%",
                trailingContent = { GooseSparkline(values = profile.trajectory.map { it.meanCharge }, accent = tokens.signalStrain) },
            )
        }
        Text(
            "${profile.baselineKind?.provenanceLabel ?: "vs rest baseline"} · ${profile.autonomicSummaryLine}",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    }
}

/** The person's sports ranked by what each usually costs the next morning. */
@Composable
internal fun SportCostSummary(summary: SportBounceBackSummary) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "What each sport costs you", trailingDoor = summary.baselineKind?.provenanceLabel ?: "Calibrating") {
        if (summary.profiles.isEmpty()) {
            GooseStatusStrip(title = "No sport has enough sessions yet", dotColor = tokens.contentTertiary)
            return@GooseSection
        }
        val top = summary.profiles.take(5)
        top.forEachIndexed { i, profile ->
            GooseRecordRow(
                title = profile.sport,
                subtitle = "${profile.n} ${if (profile.n == 1) "session" else "sessions"} · ${profile.autonomicSummaryLine}",
                subtitleMaxLines = 2,
                trailingText = profile.chargeCostBadge, trailingColor = costColor(profile, tokens), showChevron = false,
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = "${profile.sport}, ${profile.autonomicSummaryLine}" },
            )
            if (i < top.lastIndex) GooseHairlineDivider()
        }
    }
}
