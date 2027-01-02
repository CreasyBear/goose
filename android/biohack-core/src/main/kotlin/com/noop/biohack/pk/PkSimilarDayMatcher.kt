package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

/**
 * Deterministic zero-statistics side-by-side historical day matcher ("Other times like this").
 *
 * Surfaces up to [DEFAULT_MAX_MATCHES] past days with comparable dose and timing so the wearer
 * can inspect wearable outcomes (sleep, RHR, HRV, recovery, confounders) purely by eye.
 * Contains zero statistical machinery (no p-values, CIs, regression slopes, or verdicts).
 */
object PkSimilarDayMatcher {

    const val DEFAULT_LOOKBACK_DAYS: Int = 180
    const val DEFAULT_MAX_MATCHES: Int = 4
    const val ACUTE_PRIMARY_MIN_MATCHES: Int = 3
    const val ACUTE_PRIMARY_TIME_TOLERANCE_MIN: Int = 90
    const val STANDARD_DOSE_TOLERANCE_FRACTION: Double = 0.35
    const val WEEKLY_DOSE_TOLERANCE_FRACTION: Double = 0.10
    const val ETHANOL_DOSE_TOLERANCE_GRAMS: Double = 14.0
    const val WEEKLY_LONG_ACTING_HALF_LIFE_HOURS: Double = 24.0

    private const val MINUTES_PER_DAY: Int = 1_440
    private const val TIME_SCORE_DIVISOR_MIN: Double = 180.0
    private const val TOLERANCE_EPSILON: Double = 1e-9

    enum class DiurnalBucket(val label: String) {
        MORNING("morning"),
        AFTERNOON("afternoon"),
        EVENING("evening"),
    }

    fun diurnalBucketForMinuteOfDay(minuteOfDay: Int): DiurnalBucket = when {
        minuteOfDay < 12 * 60 -> DiurnalBucket.MORNING
        minuteOfDay < 16 * 60 -> DiurnalBucket.AFTERNOON
        else -> DiurnalBucket.EVENING
    }

    private data class ScoredCandidate(
        val match: PkSimilarDayMatch,
        val candidateDay: LocalDate,
        val isPrimaryTier: Boolean,
        val score: Double,
    )

    private fun canonicalCompoundId(rawId: String): String =
        ClinicalCatalog.findByIdOrAlias(rawId)?.id ?: rawId.trim().lowercase(Locale.ROOT)

    private fun circularTimeDiffMinutes(minuteA: Int, minuteB: Int): Int {
        val raw = abs(minuteA - minuteB)
        return minOf(raw, MINUTES_PER_DAY - raw)
    }

    private fun formatStepDoseLabel(amount: Double, unit: DoseUnit): String {
        val rounded = when {
            amount >= 100.0 -> String.format(Locale.US, "%.0f", amount)
            amount >= 10.0 -> String.format(Locale.US, "%.1f", amount)
            else -> String.format(Locale.US, "%.2f", amount)
        }
        val clean = if (rounded.contains('.')) rounded.trimEnd('0').trimEnd('.') else rounded
        return "$clean ${unit.symbol}"
    }

    /**
     * Finds up to [maxMatches] historical days with similar dose & timing within [maxLookbackDays]
     * prior to [targetDose]'s day. A dose's day is the 04:00 one on its own clock ([DoseDay]), also in [outcomesByDayIso].
     */
    fun findSimilarDays(
        targetDose: DoseEvent,
        candidateDoses: List<DoseEvent>,
        outcomesByDayIso: Map<String, PkDayBodyOutcome>,
        compoundSpec: PkCompoundSpec? = ClinicalCatalog.findByIdOrAlias(targetDose.compoundId),
        zoneId: ZoneId = ZoneOffset.UTC,
        maxLookbackDays: Int = DEFAULT_LOOKBACK_DAYS,
        maxMatches: Int = DEFAULT_MAX_MATCHES,
    ): List<PkSimilarDayMatch> {
        require(maxLookbackDays > 0) { "maxLookbackDays must be > 0" }
        require(maxMatches > 0) { "maxMatches must be > 0" }

        if (targetDose.doseUnknown) return emptyList()
        val targetCanonical = DoseQuantity(targetDose.doseAmount, targetDose.doseUnit).toCanonical()
        if (!targetCanonical.isFinite() || targetCanonical <= 0.0) return emptyList()

        val targetCanonicalId = canonicalCompoundId(targetDose.compoundId)
        val targetFamily = targetDose.doseUnit.family
        val targetZdt = Instant.ofEpochSecond(targetDose.takenAtEpochSec).atZone(targetDose.captureZoneOr(zoneId))
        val targetDay = DoseDay.of(targetDose.takenAtEpochSec, targetZdt.zone)
        val targetMinuteOfDay = targetZdt.hour * 60 + targetZdt.minute
        val targetBucket = diurnalBucketForMinuteOfDay(targetMinuteOfDay)

        val resolvedSpec = compoundSpec ?: ClinicalCatalog.findByIdOrAlias(targetCanonicalId)
        val isEthanol = targetCanonicalId == ClinicalCatalog.ETHANOL.id ||
            resolvedSpec?.model is KineticModel.SaturableEthanol
        val effectiveHalfLife = targetDose.overrideHalfLifeHours
            ?: resolvedSpec?.halfLifeHours
            ?: targetDose.halfLifeHours.takeIf { it > 0.0 }
        val isWeeklyLongActing = !isEthanol &&
            effectiveHalfLife != null &&
            effectiveHalfLife > WEEKLY_LONG_ACTING_HALF_LIFE_HOURS

        val ethanolToleranceCanonical = ETHANOL_DOSE_TOLERANCE_GRAMS * DoseUnit.G.toCanonicalFactor
        val weeklyTierLabel = "Other ${formatStepDoseLabel(targetDose.doseAmount, targetDose.doseUnit)} weeks"

        val bestPrimaryByDay = mutableMapOf<LocalDate, ScoredCandidate>()
        val bestFallbackByDay = mutableMapOf<LocalDate, ScoredCandidate>()

        val candidateComparator = Comparator<ScoredCandidate> { a, b ->
            val tierCmp = b.isPrimaryTier.compareTo(a.isPrimaryTier)
            if (tierCmp != 0) return@Comparator tierCmp
            val scoreCmp = a.score.compareTo(b.score)
            if (scoreCmp != 0) return@Comparator scoreCmp
            val dayCmp = b.candidateDay.compareTo(a.candidateDay)
            if (dayCmp != 0) return@Comparator dayCmp
            val epochCmp = b.match.referenceDose.takenAtEpochSec.compareTo(a.match.referenceDose.takenAtEpochSec)
            if (epochCmp != 0) return@Comparator epochCmp
            a.match.referenceDose.id.compareTo(b.match.referenceDose.id)
        }

        for (candidate in candidateDoses) {
            if (candidate.id == targetDose.id || candidate.doseUnknown) continue
            if (canonicalCompoundId(candidate.compoundId) != targetCanonicalId) continue
            if (candidate.doseUnit.family != targetFamily) continue

            val candCanonical = DoseQuantity(candidate.doseAmount, candidate.doseUnit).toCanonical()
            if (!candCanonical.isFinite() || candCanonical <= 0.0) continue

            val candZdt = Instant.ofEpochSecond(candidate.takenAtEpochSec).atZone(candidate.captureZoneOr(zoneId))
            val candDay = DoseDay.of(candidate.takenAtEpochSec, candZdt.zone)
            if (candDay == targetDay) continue

            val daysBack = ChronoUnit.DAYS.between(candDay, targetDay)
            if (daysBack < 1L || daysBack > maxLookbackDays.toLong()) continue

            val outcome = outcomesByDayIso[candDay.toString()] ?: continue

            val doseDiffPct = (candCanonical - targetCanonical) / targetCanonical
            val doseMatches = when {
                isEthanol -> abs(candCanonical - targetCanonical) <= ethanolToleranceCanonical + 1e-6
                isWeeklyLongActing -> abs(doseDiffPct) <= WEEKLY_DOSE_TOLERANCE_FRACTION + TOLERANCE_EPSILON
                else -> abs(doseDiffPct) <= STANDARD_DOSE_TOLERANCE_FRACTION + TOLERANCE_EPSILON
            }
            if (!doseMatches) continue

            val candMinuteOfDay = candZdt.hour * 60 + candZdt.minute
            val timeDiffMin = circularTimeDiffMinutes(candMinuteOfDay, targetMinuteOfDay)
            val score = abs(doseDiffPct) + (timeDiffMin / TIME_SCORE_DIVISOR_MIN)

            if (isWeeklyLongActing) {
                val entry = ScoredCandidate(
                    match = PkSimilarDayMatch(
                        referenceDose = candidate,
                        matchTierLabel = weeklyTierLabel,
                        timeDiffMinutes = timeDiffMin,
                        doseDiffPct = doseDiffPct,
                        outcome = outcome,
                    ),
                    candidateDay = candDay,
                    isPrimaryTier = true,
                    score = score,
                )
                val existing = bestPrimaryByDay[candDay]
                if (existing == null || candidateComparator.compare(entry, existing) < 0) {
                    bestPrimaryByDay[candDay] = entry
                }
            } else if (timeDiffMin <= ACUTE_PRIMARY_TIME_TOLERANCE_MIN) {
                val entry = ScoredCandidate(
                    match = PkSimilarDayMatch(
                        referenceDose = candidate,
                        matchTierLabel = "Similar dose & time",
                        timeDiffMinutes = timeDiffMin,
                        doseDiffPct = doseDiffPct,
                        outcome = outcome,
                    ),
                    candidateDay = candDay,
                    isPrimaryTier = true,
                    score = score,
                )
                val existing = bestPrimaryByDay[candDay]
                if (existing == null || candidateComparator.compare(entry, existing) < 0) {
                    bestPrimaryByDay[candDay] = entry
                }
            } else if (diurnalBucketForMinuteOfDay(candMinuteOfDay) == targetBucket) {
                val entry = ScoredCandidate(
                    match = PkSimilarDayMatch(
                        referenceDose = candidate,
                        matchTierLabel = "Same ${targetBucket.label} window",
                        timeDiffMinutes = timeDiffMin,
                        doseDiffPct = doseDiffPct,
                        outcome = outcome,
                    ),
                    candidateDay = candDay,
                    isPrimaryTier = false,
                    score = score,
                )
                val existing = bestFallbackByDay[candDay]
                if (existing == null || candidateComparator.compare(entry, existing) < 0) {
                    bestFallbackByDay[candDay] = entry
                }
            }
        }

        val pool = if (isWeeklyLongActing || bestPrimaryByDay.size >= ACUTE_PRIMARY_MIN_MATCHES) {
            bestPrimaryByDay.values.toList()
        } else {
            val combined = mutableListOf<ScoredCandidate>()
            combined.addAll(bestPrimaryByDay.values)
            for ((day, fallback) in bestFallbackByDay) {
                if (day !in bestPrimaryByDay) {
                    combined.add(fallback)
                }
            }
            combined
        }

        return pool
            .sortedWith(candidateComparator)
            .take(maxMatches)
            .map { it.match }
    }
}
