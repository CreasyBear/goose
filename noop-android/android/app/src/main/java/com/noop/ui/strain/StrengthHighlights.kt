package com.noop.ui.strain

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.size
import com.noop.ui.designsystem.*

import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-JVM Strength & Lift Progression resolvers (`GooseStrengthProgressionModels`).
 *
 * Enforces SwiftCore's epistemic strength contracts:
 * - Zero fake first-session PRs (`earlierSessions.isNotEmpty()` required).
 * - Warm-up sets (`isWorking == false` / `countsAsWork == false`) never contribute to PRs or tonnage.
 * - Epley 1RM domain strictly `1..12` effective reps (`OneRepMax.forSet` parity).
 * - Theil–Sen `trend.unclear == true` withholds slope numbers (`"No clear slope yet (IQR spans 0)"`).
 * - Muscle freshness derives strictly from mapped stimulus/fatigue (`0` invented anatomy).
 */

internal object StrengthSessionHighlightResolver {

    private const val PR_EPSILON_KG = 0.05
    private const val MAX_EPLEY_REPS = 12
    private val dates = com.noop.ui.designsystem.GooseDateFormats(is24Hour = false, locale = Locale.US)

    internal fun formatKgValue(kg: Double): String {
        if (!kg.isFinite() || kg <= 0.0) return "—"
        val roundedInt = kg.roundToInt()
        return if (abs(kg - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", kg)
        }
    }

    fun epleyOneRepMaxKg(weightKg: Double?, reps: Int?, rpe: Double? = null): Double? {
        val w = weightKg?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val r = reps?.takeIf { it >= 1 } ?: return null
        if (rpe != null && rpe.isFinite() && rpe in 6.0..10.0) {
            val rir = 10.0 - rpe
            if (rir !in 0.0..4.0) return null
            val effectiveReps = r.toDouble() + rir
            if (effectiveReps > MAX_EPLEY_REPS.toDouble()) return null
            return if (effectiveReps == 1.0) w else w * (1.0 + effectiveReps / 30.0)
        }
        if (r > MAX_EPLEY_REPS) return null
        return if (r == 1) w else w * (1.0 + r.toDouble() / 30.0)
    }

    private fun repBandKeyAndLabel(reps: Int?): Pair<String, String>? {
        val r = reps ?: return null
        return when {
            r < 1 -> null
            r <= 3 -> "oneToThree" to "1–3RM"
            r <= 6 -> "fourToSix" to "4–6RM"
            r <= 12 -> "sevenToTwelve" to "7–12RM"
            else -> "thirteenPlus" to "13+RM"
        }
    }

    fun formatSetSegment(set: CoreTrainingSession.Set): SetTranscriptSegment {
        val isWarmup = !set.isWorking || set.type.equals("warmup", ignoreCase = true)
        val prefix = if (isWarmup) "W " else ""
        val kg = set.weightKg?.takeIf { it.isFinite() && it > 0.0 }
        val rpeSuffix = set.rpe?.takeIf { it.isFinite() && it > 0.0 }?.let { " @${StrengthSetText.formatRpe(it)}" }.orEmpty()

        val core = when {
            set.leftReps != null && set.rightReps != null -> {
                val loadPrefix = kg?.let { "${formatKgValue(it)}×" }.orEmpty()
                "$loadPrefix${set.leftReps}/${set.rightReps} L/R"
            }
            kg != null && set.reps != null -> "${formatKgValue(kg)}×${set.reps}"
            kg != null && set.durationS != null -> "${formatKgValue(kg)}×${set.durationS.roundToInt()}s"
            set.reps != null -> "BW×${set.reps}"
            set.durationS != null && set.distanceM != null && set.distanceM > 0.0 ->
                "${set.distanceM.roundToInt()}m/${set.durationS.roundToInt()}s"
            set.durationS != null -> "${set.durationS.roundToInt()}s"
            set.distanceM != null -> "${set.distanceM.roundToInt()}m"
            else -> "1 set"
        }
        return SetTranscriptSegment(text = "$prefix$core$rpeSuffix", isWarmup = isWarmup)
    }

    fun compute(
        detail: CoreTrainingSession.Output,
        strengthReport: CoreTrainingReports.Strength? = null,
        snapshot: CoreTraining.Snapshot? = null,
        nowEpochSec: Long = detail.endTs,
        zone: ZoneId = ZoneId.systemDefault(),
    ): UpgradedStrengthLedgerModel {
        val s = detail.summary
        val tonnage = ((s?.volumeKg ?: 0.0) + (s?.bodyweightVolumeKg ?: 0.0)).coerceAtLeast(0.0)
        val choiceIdByTitle = HashMap<String, String>()
        strengthReport?.exercise?.choices?.forEach { choice ->
            choiceIdByTitle[StrengthSparkValues.normalizeTitle(choice.title)] = choice.id
        }
        snapshot?.exercises?.forEach { ex ->
            choiceIdByTitle.putIfAbsent(StrengthSparkValues.normalizeTitle(ex.title), ex.id)
        }

        val freshnessByMuscle = MuscleFreshnessResolver.resolve(
            strengthReport = strengthReport,
            snapshot = snapshot,
            nowEpochSec = nowEpochSec,
            zone = zone,
        ).items.associateBy { it.muscleId }

        val allEarnedPrs = ArrayList<EarnedStrengthPr>()
        val directByMuscle = LinkedHashMap<String, Int>()
        val indirectByMuscle = LinkedHashMap<String, Int>()

        val rows = detail.groups.flatMap { group ->
            val isSuperset = group.size > 1
            group.map { ex ->
                val normTitle = StrengthSparkValues.normalizeTitle(ex.title)
                val workingSetsList = ex.sets.filter { it.isWorking && !it.type.equals("warmup", ignoreCase = true) }
                val workSetCount = if (workingSetsList.isNotEmpty()) workingSetsList.size else ex.workingSets

                val primaryGroup = MuscleFreshnessResolver.canonicalHevyMuscleGroup(ex.primary)
                if (primaryGroup != null) {
                    directByMuscle[primaryGroup] = (directByMuscle[primaryGroup] ?: 0) + workSetCount
                }
                ex.secondary.mapNotNull { MuscleFreshnessResolver.canonicalHevyMuscleGroup(it) }
                    .distinct()
                    .forEach { m ->
                        if (m != primaryGroup) {
                            indirectByMuscle[m] = (indirectByMuscle[m] ?: 0) + workSetCount
                        }
                    }

                val workingTopKg = workingSetsList
                    .mapNotNull { it.weightKg?.takeIf { w -> w.isFinite() && w > 0.0 } }
                    .maxOrNull()
                    ?: ex.topSetKg?.takeIf { ex.sets.isEmpty() && it.isFinite() && it > 0.0 }

                val workingBestE1rm = workingSetsList
                    .mapNotNull { set ->
                        set.e1rmKg?.takeIf { v -> v.isFinite() && v > 0.0 }
                            ?: if (ex.kind == "weightAndReps" || ex.kind.isBlank()) {
                                epleyOneRepMaxKg(set.weightKg, set.reps, set.rpe)
                            } else null
                    }
                    .maxOrNull()

                val earlierMatching = strengthReport?.recentSessions.orEmpty()
                    .filter { it.startTs < detail.startTs }
                    .mapNotNull { sess ->
                        val matchEx = sess.exercises.firstOrNull { StrengthSparkValues.normalizeTitle(it.title) == normTitle }
                        if (matchEx != null) sess to matchEx else null
                    }
                    .sortedBy { it.first.startTs }

                val rowPrs = ArrayList<EarnedStrengthPr>()
                val isAssisted = ex.kind.contains("assisted", ignoreCase = true)

                if (earlierMatching.isNotEmpty() && !isAssisted && workingSetsList.isNotEmpty()) {
                    val earlierWorkingSets = earlierMatching.flatMap { (_, loggedEx) ->
                        loggedEx.sets.filter { it.countsAsWork && !it.type.equals("warmup", ignoreCase = true) }
                    }
                    val priorBestE1rm = earlierWorkingSets
                        .mapNotNull { epleyOneRepMaxKg(it.weightKg, it.reps, it.rpe) }
                        .maxOrNull()
                    if (workingBestE1rm != null && priorBestE1rm != null && workingBestE1rm > priorBestE1rm + PR_EPSILON_KG) {
                        rowPrs.add(
                            EarnedStrengthPr(
                                exerciseTitle = ex.title,
                                kind = PrKind.NEW_E1RM,
                                valueKg = workingBestE1rm,
                                previousKg = priorBestE1rm,
                                deltaKg = workingBestE1rm - priorBestE1rm,
                            ),
                        )
                    }

                    val priorTopKg = earlierWorkingSets
                        .mapNotNull { it.weightKg?.takeIf { w -> w.isFinite() && w > 0.0 } }
                        .maxOrNull()
                    if (workingTopKg != null && priorTopKg != null && workingTopKg > priorTopKg + PR_EPSILON_KG) {
                        rowPrs.add(
                            EarnedStrengthPr(
                                exerciseTitle = ex.title,
                                kind = PrKind.HEAVIEST_SET,
                                valueKg = workingTopKg,
                                previousKg = priorTopKg,
                                deltaKg = workingTopKg - priorTopKg,
                            ),
                        )
                    }

                    // Rep-band bests (1-3, 4-6, 7-12, 13+)
                    val currentByBand = LinkedHashMap<String, Pair<String, Double>>()
                    for (ws in workingSetsList) {
                        val w = ws.weightKg?.takeIf { it.isFinite() && it > 0.0 } ?: continue
                        val (bandKey, bandLbl) = repBandKeyAndLabel(ws.reps) ?: continue
                        val cur = currentByBand[bandKey]
                        if (cur == null || w > cur.second) {
                            currentByBand[bandKey] = bandLbl to w
                        }
                    }
                    for ((bandKey, pair) in currentByBand) {
                        val (bandLbl, curBest) = pair
                        val priorBandBest = earlierWorkingSets.mapNotNull { ps ->
                            val pw = ps.weightKg?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                            val (pk, _) = repBandKeyAndLabel(ps.reps) ?: return@mapNotNull null
                            if (pk == bandKey) pw else null
                        }.maxOrNull()
                        if (priorBandBest != null && curBest > priorBandBest + PR_EPSILON_KG) {
                            rowPrs.add(
                                EarnedStrengthPr(
                                    exerciseTitle = ex.title,
                                    kind = PrKind.REP_BAND_BEST,
                                    valueKg = curBest,
                                    previousKg = priorBandBest,
                                    deltaKg = curBest - priorBandBest,
                                    repBandLabel = bandLbl,
                                ),
                            )
                        }
                    }
                }
                allEarnedPrs.addAll(rowPrs)

                // Vs-previous delta
                val prevPair = earlierMatching.lastOrNull()
                var vsPrevText: String? = null
                var vsPrevDate: String? = null
                if (prevPair != null) {
                    val (prevSess, prevEx) = prevPair
                    val prevWork = prevEx.sets.filter { it.countsAsWork && !it.type.equals("warmup", ignoreCase = true) }
                    val prevTopKg = prevWork.mapNotNull { it.weightKg?.takeIf { w -> w.isFinite() && w > 0.0 } }.maxOrNull()
                    val prevMaxReps = prevWork.mapNotNull { it.reps }.maxOrNull()
                    val curMaxReps = workingSetsList.mapNotNull { it.reps }.maxOrNull()
                    vsPrevText = when {
                        workingTopKg != null && prevTopKg != null && abs(workingTopKg - prevTopKg) >= 0.1 ->
                            StrengthSetText.formatSignedKgDelta(workingTopKg - prevTopKg)
                        curMaxReps != null && prevMaxReps != null && curMaxReps != prevMaxReps -> {
                            val diffR = curMaxReps - prevMaxReps
                            "${if (diffR > 0) "+" else "−"}${abs(diffR)} reps"
                        }
                        else -> null
                    }
                    vsPrevDate = "vs " + dates.dayMonth(Instant.ofEpochSecond(prevSess.startTs).atZone(zone).toLocalDate())
                }

                // Inline up-to-8-session sparkline (chronological oldest -> this session)
                val sparkHistory = ArrayList<Double>(8)
                for ((_, prevEx) in earlierMatching) {
                    StrengthSparkValues.sessionSparkValue(prevEx.sets)?.let { sparkHistory.add(it) }
                }
                StrengthSparkValues.currentSparkValue(workingSetsList)?.let { sparkHistory.add(it) }
                val sparkline = if (sparkHistory.size > 8) sparkHistory.takeLast(8) else sparkHistory

                val muscleParts = buildList {
                    val primLbl = MuscleFreshnessResolver.canonicalHevyMuscleGroup(ex.primary)
                        ?.let { MuscleFreshnessResolver.displayMuscleName(it).uppercase(Locale.US) }
                        ?: ex.primary?.takeIf { it.isNotBlank() && it != "other" && it != "cardio" }
                            ?.let { MuscleFreshnessResolver.displayMuscleName(it).uppercase(Locale.US) }
                    if (primLbl != null) add(primLbl)
                    val secLbl = ex.secondary.asSequence()
                        .filter { it.isNotBlank() && it != "other" && it != "cardio" }
                        .map { raw ->
                            val grp = MuscleFreshnessResolver.canonicalHevyMuscleGroup(raw) ?: raw
                            MuscleFreshnessResolver.displayMuscleName(grp).uppercase(Locale.US)
                        }
                        .firstOrNull { it != primLbl }
                    if (secLbl != null) add(secLbl)
                }

                val headlineVal = when {
                    workingBestE1rm != null -> "${formatKgValue(workingBestE1rm)} kg e1RM"
                    workingTopKg != null -> "${formatKgValue(workingTopKg)} kg top"
                    else -> "$workSetCount sets"
                }

                val primaryBadge = when {
                    rowPrs.any { it.kind == PrKind.NEW_E1RM } -> PrKind.NEW_E1RM.badgeLabel
                    rowPrs.any { it.kind == PrKind.HEAVIEST_SET } -> PrKind.HEAVIEST_SET.badgeLabel
                    rowPrs.any { it.kind == PrKind.REP_BAND_BEST } ->
                        rowPrs.first { it.kind == PrKind.REP_BAND_BEST }.repBandLabel ?: PrKind.REP_BAND_BEST.badgeLabel
                    else -> null
                }

                UpgradedStrengthExercise(
                    exerciseId = choiceIdByTitle[normTitle],
                    title = ex.title,
                    isSuperset = isSuperset,
                    muscleSubtitle = muscleParts.takeIf { it.isNotEmpty() }?.joinToString(" · "),
                    workingSets = workSetCount,
                    topSetKg = workingTopKg,
                    bestE1rmKg = workingBestE1rm,
                    headlineValueText = headlineVal,
                    earnedPrs = rowPrs,
                    primaryPrBadge = primaryBadge,
                    transcriptSegments = ex.sets.map(::formatSetSegment),
                    sparklineValues = sparkline,
                    vsPreviousText = vsPrevText,
                    vsPreviousDateLabel = vsPrevDate,
                )
            }
        }

        // Deduplicate PR banner summary to at most 1 headline callout per exercise so banner stays crisp
        val distinctExercisePrs = allEarnedPrs
            .groupBy { it.exerciseTitle }
            .map { (_, prs) ->
                prs.firstOrNull { it.kind == PrKind.NEW_E1RM }
                    ?: prs.firstOrNull { it.kind == PrKind.HEAVIEST_SET }
                    ?: prs.first()
            }

        val prBannerHeadline = if (distinctExercisePrs.isNotEmpty()) {
            val countLabel = if (distinctExercisePrs.size == 1) "1 NEW BEST" else "${distinctExercisePrs.size} NEW BESTS"
            val details = distinctExercisePrs.take(2).joinToString(" · ") { pr ->
                val kindSuffix = if (pr.kind == PrKind.NEW_E1RM) "e1RM" else (pr.repBandLabel ?: "top")
                "${pr.exerciseTitle} ${formatKgValue(pr.valueKg)} kg $kindSuffix (${StrengthSetText.formatSignedKgDelta(pr.deltaKg)})"
            }
            "$countLabel · $details"
        } else null

        val allSessionMuscleIds = (directByMuscle.keys + indirectByMuscle.keys).distinct()
        val sessionMuscles = allSessionMuscleIds.map { mId ->
            SessionMuscleStimulusItem(
                muscleId = mId,
                displayName = MuscleFreshnessResolver.displayMuscleName(mId),
                directSets = directByMuscle[mId] ?: 0,
                indirectSets = indirectByMuscle[mId] ?: 0,
                state = freshnessByMuscle[mId]?.state ?: MuscleFreshnessState.RECOVERING,
            )
        }

        val resolvedWorkingSets = s?.workingSets ?: rows.sumOf { it.workingSets }
        return UpgradedStrengthLedgerModel(
            workingSets = resolvedWorkingSets,
            tonnageKg = tonnage,
            unpricedBodyweightSets = s?.unpricedBodyweightSets ?: 0,
            densityKgPerMin = s?.densityKgPerMinute?.takeIf { it.isFinite() && it > 0.0 },
            loadAu = detail.rating?.loadAU?.takeIf { it.isFinite() && it > 0.0 },
            earnedPrs = allEarnedPrs,
            prBannerHeadline = prBannerHeadline,
            rows = rows,
            sessionMuscles = sessionMuscles,
        )
    }

    /**
     * Counts earned PR records belonging to [workout] from [strengthReport], enforcing `>= 1` earlier
     * session for that exercise so first-session logs never show a false PR subtitle.
     */
    fun countEarnedRecordsForWorkout(
        workout: WorkoutRow,
        strengthReport: CoreTrainingReports.Strength?,
    ): Int {
        if (strengthReport == null || strengthReport.overview.records.isEmpty()) return 0
        val candidates = GooseTrainingSessionResolver.candidateSessionIds(
            workout = workout,
            recentStrengthSessions = strengthReport.recentSessions,
        ).toSet()
        val windowLo = workout.startTs - 300L
        val windowHi = maxOf(workout.startTs + 60L, workout.endTs) + 300L
        return strengthReport.overview.records.count { rec ->
            val matchesSession = rec.workoutId in candidates || rec.timestamp in windowLo..windowHi
            if (!matchesSession) return@count false
            val normTitle = StrengthSparkValues.normalizeTitle(rec.exerciseTitle)
            strengthReport.recentSessions.any { prev ->
                prev.startTs < workout.startTs &&
                    prev.exercises.any { StrengthSparkValues.normalizeTitle(it.title) == normTitle && it.sets.any { s -> s.countsAsWork } }
            }
        }
    }
}


