package com.noop.ui.goose

import com.noop.analytics.ActivityCostEngine
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ui.WorkoutEditing
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Per-Sport Recovery Cost & Personal Bounce-Back Profile (`GooseSportBounceBack`).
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

internal object GooseSportBounceBackCalculator {

    const val MIN_ESTIMATE_SESSIONS = 3
    private const val MIN_UNTOUCHED_REST_DAYS = 3
    private const val TRAJECTORY_DAYS_DISPLAYED = 5
    private const val SESSION_DIFF_SIGNIFICANT_PTS = 4.0

    private fun mean(values: List<Double>): Double =
        if (values.isEmpty()) 0.0 else values.sum() / values.size

    private fun tierForCount(n: Int): BounceBackTier = when {
        n < MIN_ESTIMATE_SESSIONS -> BounceBackTier.INSUFFICIENT
        n == 3 -> BounceBackTier.EARLY
        n < ActivityCostEngine.solidSessions -> BounceBackTier.BUILDING
        else -> BounceBackTier.SOLID
    }

    private fun tierBadgeFor(tier: BounceBackTier, n: Int): String = when (tier) {
        BounceBackTier.INSUFFICIENT -> "Need ${maxOf(1, MIN_ESTIMATE_SESSIONS - n)} more"
        BounceBackTier.EARLY -> "Early · n=$n"
        BounceBackTier.BUILDING -> "Building · n=$n"
        BounceBackTier.SOLID -> "Solid · n=$n"
    }

    private fun formatCostBadge(chargeCostPts: Double?): String {
        if (chargeCostPts == null || !chargeCostPts.isFinite()) return "—"
        val pts = chargeCostPts.roundToInt()
        return when {
            pts > 0 -> "−$pts pts Charge"
            pts < 0 -> "+${abs(pts)} pts Charge"
            else -> "±0 pts Charge"
        }
    }

    private fun buildAutonomicSummaryLine(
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
                    String.format(Locale.US, "%.1f", mag)
                }
                val str = when {
                    rhrDeltaBpm > 0.15 -> "+$formatted bpm RHR"
                    rhrDeltaBpm < -0.15 -> "−$formatted bpm RHR"
                    else -> "±0 bpm RHR"
                }
                add(str)
            }
        }
        val magPts = abs(chargeCostPts).roundToInt()
        val head = when {
            abs(chargeCostPts) < ActivityCostEngine.barelyMovesPoints ->
                "Barely moves next-morning Charge"
            chargeCostPts > 0 ->
                "Costs −$magPts Charge pts next morning"
            else ->
                "Lifts +$magPts Charge pts next morning"
        }
        val vitalsPart = if (vitals.isNotEmpty()) " (${vitals.joinToString(" · ")})" else ""
        val bouncePart = daysToBaseline?.let { d ->
            " · ${d}d bounce-back"
        }.orEmpty()
        return "$head$vitalsPart$bouncePart"
    }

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

        val baselineChargeMean = baselineSamples
            .mapNotNull { it.charge }
            .takeIf { it.isNotEmpty() }
            ?.let(::mean)
        val baselineHrvValues = baselineSamples.mapNotNull { it.hrvMs?.takeIf(Double::isFinite) }
        val baselineHrvMean = if (baselineHrvValues.size >= MIN_ESTIMATE_SESSIONS) mean(baselineHrvValues) else null
        val baselineRhrValues = baselineSamples.mapNotNull { it.rhrBpm?.takeIf(Double::isFinite) }
        val baselineRhrMean = if (baselineRhrValues.size >= MIN_ESTIMATE_SESSIONS) mean(baselineRhrValues) else null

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
                        tierBadge = tierBadgeFor(BounceBackTier.INSUFFICIENT, n),
                        baselineKind = baselineKind,
                        baselineChargeMean = null,
                        nextMorningChargeMean = null,
                        chargeCostPts = null,
                        hrvDeltaMs = null,
                        rhrDeltaBpm = null,
                        daysToBaseline = null,
                        trajectory = emptyList(),
                        chargeCostBadge = "n=$n / $MIN_ESTIMATE_SESSIONS",
                        autonomicSummaryLine = buildAutonomicSummaryLine(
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
            if (baselineChargeMean == null || baselineKind == null) {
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

            val tier = tierForCount(n)
            val nextMorningMean = mean(d1Charges)
            val chargeCostPts = baselineChargeMean - nextMorningMean
            val hrvDeltaMs = if (baselineHrvMean != null && d1Hrvs.size >= MIN_ESTIMATE_SESSIONS) {
                mean(d1Hrvs) - baselineHrvMean
            } else null
            val rhrDeltaBpm = if (baselineRhrMean != null && d1Rhrs.size >= MIN_ESTIMATE_SESSIONS) {
                mean(d1Rhrs) - baselineRhrMean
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
                val kMean = mean(chosen)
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
                    tierBadge = tierBadgeFor(tier, n),
                    baselineKind = baselineKind,
                    baselineChargeMean = baselineChargeMean,
                    nextMorningChargeMean = nextMorningMean,
                    chargeCostPts = chargeCostPts,
                    hrvDeltaMs = hrvDeltaMs,
                    rhrDeltaBpm = rhrDeltaBpm,
                    daysToBaseline = resolvedDaysToBaseline,
                    trajectory = displayTrajectory,
                    chargeCostBadge = formatCostBadge(chargeCostPts),
                    autonomicSummaryLine = buildAutonomicSummaryLine(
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
        zone: ZoneId = ZoneId.systemDefault(),
        extraCoreDays: List<CoreRead.Day> = emptyList(),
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
            val dayKey = Instant.ofEpochSecond(row.startTs).atZone(zone).toLocalDate().toString()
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
                "Next morning $actualPct% Charge — right in line with your usual ${profile.sport} ($typicalPct%)"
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
