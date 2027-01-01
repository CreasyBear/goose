package com.noop.analytics

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.data.CoreReadDay
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.domain.WorkoutEditing
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Per-Sport Recovery Cost & Personal Bounce-Back Profile (`GooseSportBounceBack`).
 *
 * This is a baseline engine — rest-day means, next-morning deltas against them and days back to baseline — so it lives
 * in `analytics`, not in `ui/strain` where it sat until Gate 1 R3 P0-1. Every mean is [GooseSeriesStats.mean], which
 * answers `null` for an empty series: the private copy it replaced answered `0.0`, a fabricated baseline.
 *
 * Pure-JVM calculator delegating calendar day arithmetic to [ActivityCostEngine.shiftDay] while
 * keeping `ActivityCostEngine.kt` untouched for cross-platform Swift parity:
 * 1. Tier 1 (`UNTOUCHED_REST`): exact `ActivityCostEngine` rest baseline (`untouched >= 3` days).
 * 2. Tier 2 (`REST_MORNING`): post-rest-day mornings (`D-1` untrained) so consistent athletes
 *    training 3–6x/week without an 8-day vacation still receive honest personal sport costs.
 * 3. Strict epistemic sample gate (`n < 3` -> [BounceBackTier.INSUFFICIENT] with zero fake deltas).
 * 4. Next-morning autonomic deltas (`Charge`, `HRV`, `RHR`), unconfounded `D+1..D+5` forward
 *    bounce-back curve, and single-workout actual-vs-typical morning comparison.
 */

internal object GooseSportBounceBackCalculator {

    const val MIN_ESTIMATE_SESSIONS = 3
    private const val MIN_UNTOUCHED_REST_DAYS = 3
    private const val TRAJECTORY_DAYS_DISPLAYED = 5
    private const val SESSION_DIFF_SIGNIFICANT_PTS = 4.0

    fun evaluate(
        activityDaysBySport: Map<String, Set<String>>,
        dailyByDay: Map<String, DailyRecoverySample>,
    ): SportBounceBackSummary {
        if (activityDaysBySport.isEmpty() || dailyByDay.isEmpty()) {
            return SportBounceBackSummary(null, 0, null, emptyList())
        }

        val activeUnion = HashSet<String>()
        val sportsByDayBuilder = LinkedHashMap<String, MutableSet<String>>()
        for ((sport, days) in activityDaysBySport) {
            activeUnion.addAll(days)
            for (d in days) {
                sportsByDayBuilder.getOrPut(d) { LinkedHashSet() }.add(sport)
            }
        }
        val activeSportsByDay = sportsByDayBuilder.mapValues { (_, s) -> s.sorted() }

        val affectedLookahead = HashSet(activeUnion)
        val dPlusOneUnion = HashSet<String>()
        for (day in activeUnion) {
            ActivityCostEngine.shiftDay(day, 1)?.let { dPlusOneUnion.add(it) }
            for (k in 1..ActivityCostEngine.maxLookahead) {
                ActivityCostEngine.shiftDay(day, k)?.let { affectedLookahead.add(it) }
            }
        }

        val validChargeSamples = dailyByDay.values
            .filter { it.charge != null && it.charge.isFinite() }
            .sortedBy { it.day }

        val untouchedSamples = validChargeSamples.filter { it.day !in affectedLookahead }
        val restMorningSamples = validChargeSamples.filter { sample ->
            val prevDay = ActivityCostEngine.shiftDay(sample.day, -1)
            val prevObserved = prevDay?.let { dailyByDay[it] }
            val hasPrevWear = prevObserved != null && (
                prevObserved.charge?.isFinite() == true ||
                    prevObserved.hrvMs?.isFinite() == true ||
                    prevObserved.rhrBpm?.isFinite() == true
                )
            prevDay != null && hasPrevWear && prevDay !in activeUnion && sample.day !in dPlusOneUnion
        }

        val (baselineKind, baselineSamples) = when {
            untouchedSamples.size >= MIN_UNTOUCHED_REST_DAYS ->
                BaselineKind.UNTOUCHED_REST to untouchedSamples
            restMorningSamples.isNotEmpty() ->
                BaselineKind.REST_MORNING to restMorningSamples
            untouchedSamples.isNotEmpty() ->
                BaselineKind.UNTOUCHED_REST to untouchedSamples
            else -> null to emptyList()
        }

        val baselineChargeMean = GooseSeriesStats.mean(baselineSamples.mapNotNull { it.charge })
        val baselineHrvValues = baselineSamples.mapNotNull { it.hrvMs?.takeIf(Double::isFinite) }
        val baselineHrvMean = if (baselineHrvValues.size >= MIN_ESTIMATE_SESSIONS) GooseSeriesStats.mean(baselineHrvValues) else null
        val baselineRhrValues = baselineSamples.mapNotNull { it.rhrBpm?.takeIf(Double::isFinite) }
        val baselineRhrMean = if (baselineRhrValues.size >= MIN_ESTIMATE_SESSIONS) GooseSeriesStats.mean(baselineRhrValues) else null

        val estimatedProfiles = ArrayList<SportBounceBackProfile>()
        val insufficientProfiles = ArrayList<SportBounceBackProfile>()

        for (sport in activityDaysBySport.keys.sorted()) {
            val taggedDays = activityDaysBySport.getValue(sport).sorted()
            val d1Charges = ArrayList<Double>()
            val d1Hrvs = ArrayList<Double>()
            val d1Rhrs = ArrayList<Double>()

            for (day in taggedDays) {
                val d1Key = ActivityCostEngine.shiftDay(day, 1) ?: continue
                val sample = dailyByDay[d1Key] ?: continue
                val c = sample.charge
                if (c != null && c.isFinite()) {
                    d1Charges.add(c)
                    sample.hrvMs?.takeIf(Double::isFinite)?.let { d1Hrvs.add(it) }
                    sample.rhrBpm?.takeIf(Double::isFinite)?.let { d1Rhrs.add(it) }
                }
            }

            val n = d1Charges.size
            val needed = maxOf(0, MIN_ESTIMATE_SESSIONS - n)
            if (n < MIN_ESTIMATE_SESSIONS) {
                val req = maxOf(1, needed)
                insufficientProfiles.add(
                    SportBounceBackProfile(
                        sport = sport,
                        n = n,
                        neededForEstimate = req,
                        tier = BounceBackTier.INSUFFICIENT,
                        tierBadge = SportBounceBackText.tierBadgeFor(BounceBackTier.INSUFFICIENT, n),
                        baselineKind = baselineKind,
                        baselineChargeMean = null,
                        nextMorningChargeMean = null,
                        chargeCostPts = null,
                        hrvDeltaMs = null,
                        rhrDeltaBpm = null,
                        daysToBaseline = null,
                        trajectory = emptyList(),
                        chargeCostBadge = "n=$n / $MIN_ESTIMATE_SESSIONS",
                        autonomicSummaryLine = SportBounceBackText.buildAutonomicSummaryLine(
                            sport = sport,
                            n = n,
                            needed = req,
                            chargeCostPts = null,
                            hrvDeltaMs = null,
                            rhrDeltaBpm = null,
                            daysToBaseline = null,
                        ),
                    ),
                )
                continue
            }
            val nextMorningMean = GooseSeriesStats.mean(d1Charges)
            if (baselineChargeMean == null || baselineKind == null || nextMorningMean == null) {
                insufficientProfiles.add(
                    SportBounceBackProfile(
                        sport = sport,
                        n = n,
                        neededForEstimate = 0,
                        tier = BounceBackTier.INSUFFICIENT,
                        tierBadge = "Need rest day",
                        baselineKind = null,
                        baselineChargeMean = null,
                        nextMorningChargeMean = null,
                        chargeCostPts = null,
                        hrvDeltaMs = null,
                        rhrDeltaBpm = null,
                        daysToBaseline = null,
                        trajectory = emptyList(),
                        chargeCostBadge = "Awaiting rest",
                        autonomicSummaryLine = "Need 1 rest day with overnight sleep to anchor your baseline",
                    ),
                )
                continue
            }

            val tier = SportBounceBackText.tierForCount(n)
            val chargeCostPts = baselineChargeMean - nextMorningMean
            val hrvDeltaMs = if (baselineHrvMean != null && d1Hrvs.size >= MIN_ESTIMATE_SESSIONS) {
                GooseSeriesStats.mean(d1Hrvs)?.let { it - baselineHrvMean }
            } else null
            val rhrDeltaBpm = if (baselineRhrMean != null && d1Rhrs.size >= MIN_ESTIMATE_SESSIONS) {
                GooseSeriesStats.mean(d1Rhrs)?.let { it - baselineRhrMean }
            } else null

            val recoveryTarget = baselineChargeMean - ActivityCostEngine.tolerance
            var resolvedDaysToBaseline: Int? = null
            val displayTrajectory = ArrayList<BounceBackPoint>(TRAJECTORY_DAYS_DISPLAYED)

            for (k in 1..ActivityCostEngine.maxLookahead) {
                val unconfoundedVals = ArrayList<Double>()
                val allVals = ArrayList<Double>()
                for (day in taggedDays) {
                    val dkKey = ActivityCostEngine.shiftDay(day, k) ?: continue
                    val v = dailyByDay[dkKey]?.charge?.takeIf(Double::isFinite) ?: continue
                    allVals.add(v)
                    var intervened = false
                    for (step in 1 until k) {
                        val between = ActivityCostEngine.shiftDay(day, step)
                        if (between != null && between in activeUnion) {
                            intervened = true
                            break
                        }
                    }
                    if (!intervened) {
                        unconfoundedVals.add(v)
                    }
                }
                if (allVals.isEmpty()) continue
                val useUnconfounded = k == 1 || unconfoundedVals.size >= 2 || unconfoundedVals.size == allVals.size
                val chosen = if (useUnconfounded && unconfoundedVals.isNotEmpty()) unconfoundedVals else allVals
                val kMean = GooseSeriesStats.mean(chosen) ?: continue
                if (resolvedDaysToBaseline == null && kMean >= recoveryTarget) {
                    resolvedDaysToBaseline = k
                }
                if (k <= TRAJECTORY_DAYS_DISPLAYED) {
                    displayTrajectory.add(
                        BounceBackPoint(
                            dayOffset = k,
                            meanCharge = kMean,
                            sampleCount = chosen.size,
                            unconfounded = useUnconfounded && unconfoundedVals.isNotEmpty(),
                        ),
                    )
                }
            }

            estimatedProfiles.add(
                SportBounceBackProfile(
                    sport = sport,
                    n = n,
                    neededForEstimate = 0,
                    tier = tier,
                    tierBadge = SportBounceBackText.tierBadgeFor(tier, n),
                    baselineKind = baselineKind,
                    baselineChargeMean = baselineChargeMean,
                    nextMorningChargeMean = nextMorningMean,
                    chargeCostPts = chargeCostPts,
                    hrvDeltaMs = hrvDeltaMs,
                    rhrDeltaBpm = rhrDeltaBpm,
                    daysToBaseline = resolvedDaysToBaseline,
                    trajectory = displayTrajectory,
                    chargeCostBadge = SportBounceBackText.formatCostBadge(chargeCostPts),
                    autonomicSummaryLine = SportBounceBackText.buildAutonomicSummaryLine(
                        sport = sport,
                        n = n,
                        needed = 0,
                        chargeCostPts = chargeCostPts,
                        hrvDeltaMs = hrvDeltaMs,
                        rhrDeltaBpm = rhrDeltaBpm,
                        daysToBaseline = resolvedDaysToBaseline,
                    ),
                ),
            )
        }

        val sortedEstimated = estimatedProfiles.sortedWith(
            compareByDescending<SportBounceBackProfile> { abs(it.chargeCostPts ?: 0.0) }
                .thenByDescending { it.tier.ordinal }
                .thenBy { it.sport },
        )
        val sortedInsufficient = insufficientProfiles.sortedWith(
            compareByDescending<SportBounceBackProfile> { it.n }
                .thenBy { it.sport },
        )

        return SportBounceBackSummary(
            baselineKind = baselineKind,
            baselineDayCount = baselineSamples.size,
            baselineChargeMean = baselineChargeMean,
            profiles = sortedEstimated + sortedInsufficient,
            activeSportsByDay = activeSportsByDay,
        )
    }

    fun fromWorkoutsAndMetrics(
        workouts: List<WorkoutRow>,
        dailyMetrics: List<DailyMetric>,
        zone: ZoneId = com.noop.domain.GooseSessionClocks.current().zone,
        extraCoreDays: List<CoreReadDay> = emptyList(),
    ): Pair<SportBounceBackSummary, Map<String, DailyRecoverySample>> {
        val dailyMap = LinkedHashMap<String, DailyRecoverySample>()
        for (m in dailyMetrics) {
            dailyMap[m.day] = DailyRecoverySample(
                day = m.day,
                charge = m.recovery?.takeIf(Double::isFinite),
                hrvMs = m.avgHrv?.takeIf(Double::isFinite),
                rhrBpm = m.restingHr?.takeIf { it in 25..140 }?.toDouble(),
            )
        }
        for (d in extraCoreDays) {
            val prev = dailyMap[d.day]
            dailyMap[d.day] = DailyRecoverySample(
                day = d.day,
                charge = d.charge?.takeIf(Double::isFinite) ?: prev?.charge,
                hrvMs = d.hrv?.takeIf(Double::isFinite) ?: prev?.hrvMs,
                rhrBpm = d.restingHr?.takeIf { it in 25..140 }?.toDouble() ?: prev?.rhrBpm,
            )
        }

        val deduped = WorkoutEditing.dedupCrossSource(workouts)
        val bySport = LinkedHashMap<String, MutableSet<String>>()
        for (row in deduped) {
            val sportName = WorkoutEditing.displaySport(row.sport).trim()
            if (sportName.isEmpty()) continue
            val dayKey = com.noop.domain.logicalDay(Instant.ofEpochSecond(row.startTs), zone).toString()
            bySport.getOrPut(sportName) { LinkedHashSet() }.add(dayKey)
        }

        return evaluate(bySport, dailyMap) to dailyMap
    }

    fun evaluateSessionComparison(
        workoutDay: String,
        rawSport: String,
        summary: SportBounceBackSummary,
        dailyByDay: Map<String, DailyRecoverySample>,
    ): SessionBounceBackComparison? {
        val displaySport = WorkoutEditing.displaySport(rawSport).trim()
        val profile = summary.profiles.firstOrNull { it.sport.equals(displaySport, ignoreCase = true) }
            ?: return null
        if (profile.tier == BounceBackTier.INSUFFICIENT) return null
        val typical = profile.nextMorningChargeMean?.takeIf(Double::isFinite) ?: return null
        val d1Key = ActivityCostEngine.shiftDay(workoutDay, 1) ?: return null
        val actual = dailyByDay[d1Key]?.charge?.takeIf(Double::isFinite) ?: return null

        val coSports = summary.activeSportsByDay[workoutDay].orEmpty()
            .filter { !it.equals(profile.sport, ignoreCase = true) }
        val sharedClause = if (coSports.isNotEmpty()) {
            " · shared day with ${coSports.joinToString(" & ")}"
        } else {
            ""
        }

        val diff = actual - typical
        val actualPct = actual.roundToInt()
        val typicalPct = typical.roundToInt()
        val (verdict, baseHeadline) = when {
            diff >= SESSION_DIFF_SIGNIFICANT_PTS -> SessionBounceBackVerdict.FASTER_THAN_USUAL to
                "Bounced back +${diff.roundToInt()} pts stronger than your usual ${profile.sport} morning ($actualPct% vs $typicalPct%)"
            diff <= -SESSION_DIFF_SIGNIFICANT_PTS -> SessionBounceBackVerdict.HEAVIER_THAN_USUAL to
                "Cost ${abs(diff).roundToInt()} pts more than your usual ${profile.sport} morning ($actualPct% vs $typicalPct%)"
            else -> SessionBounceBackVerdict.TYPICAL to
                "Next morning $actualPct% Recovery — right in line with your usual ${profile.sport} ($typicalPct%)"
        }
        return SessionBounceBackComparison(
            workoutDay = workoutDay,
            sport = profile.sport,
            actualNextMorningCharge = actual,
            typicalNextMorningCharge = typical,
            diffPts = diff,
            verdict = verdict,
            headline = "$baseHeadline$sharedClause",
        )
    }
}
