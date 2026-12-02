package com.noop.ui.goose

import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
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

internal data class UpgradedStrengthExerciseRow(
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
    val rows: List<UpgradedStrengthExerciseRow>,
    val sessionMuscles: List<SessionMuscleStimulusItem>,
)

internal object StrengthSessionHighlightResolver {

    private const val PR_EPSILON_KG = 0.05
    private const val MAX_EPLEY_REPS = 12
    private val FMT_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    internal fun formatKgValue(kg: Double): String {
        if (!kg.isFinite() || kg <= 0.0) return "—"
        val roundedInt = kg.roundToInt()
        return if (abs(kg - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", kg)
        }
    }

    private fun formatSignedKgDelta(deltaKg: Double): String {
        val sign = if (deltaKg >= 0.0) "+" else "−"
        val mag = abs(deltaKg)
        val roundedInt = mag.roundToInt()
        val body = if (abs(mag - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", mag)
        }
        return "$sign$body kg"
    }

    private fun formatRpe(rpe: Double): String {
        val roundedInt = rpe.roundToInt()
        return if (abs(rpe - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", rpe)
        }
    }

    /** Exact mirror of SwiftCore `OneRepMax.forSet` (`1..12` effective reps with optional RPE 6..10 RIR). */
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
        val rpeSuffix = set.rpe?.takeIf { it.isFinite() && it > 0.0 }?.let { " @${formatRpe(it)}" }.orEmpty()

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

    private fun normalizeTitle(title: String): String =
        title.trim().lowercase(Locale.ROOT)

    private fun sessionSparkValue(sets: List<CoreTrainingReports.LoggedSet>): Double? {
        val working = sets.filter { it.countsAsWork }
        if (working.isEmpty()) return null
        val bestE1rm = working.mapNotNull { epleyOneRepMaxKg(it.weightKg, it.reps, it.rpe) }.maxOrNull()
        if (bestE1rm != null) return bestE1rm
        val vol = working.sumOf { (it.weightKg ?: 0.0).coerceAtLeast(0.0) * (it.reps ?: 0).coerceAtLeast(0) }
        if (vol > 0.0) return vol
        val totalReps = working.sumOf { (it.reps ?: 0).coerceAtLeast(0) }
        if (totalReps > 0) return totalReps.toDouble()
        val totalDur = working.sumOf { (it.durationS ?: 0.0).coerceAtLeast(0.0) }
        return totalDur.takeIf { it > 0.0 }
    }

    private fun currentSparkValue(workingSets: List<CoreTrainingSession.Set>): Double? {
        if (workingSets.isEmpty()) return null
        val bestE1rm = workingSets.mapNotNull {
            it.e1rmKg?.takeIf { v -> v.isFinite() && v > 0.0 } ?: epleyOneRepMaxKg(it.weightKg, it.reps, it.rpe)
        }.maxOrNull()
        if (bestE1rm != null) return bestE1rm
        val vol = workingSets.sumOf {
            val load = (it.weightKg ?: it.bodyweightLoadKg ?: 0.0).coerceAtLeast(0.0)
            load * (it.reps ?: 0).coerceAtLeast(0)
        }
        if (vol > 0.0) return vol
        val totalReps = workingSets.sumOf { (it.reps ?: 0).coerceAtLeast(0) }
        if (totalReps > 0) return totalReps.toDouble()
        return workingSets.sumOf { (it.durationS ?: 0.0).coerceAtLeast(0.0) }.takeIf { it > 0.0 }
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
            choiceIdByTitle[normalizeTitle(choice.title)] = choice.id
        }
        snapshot?.exercises?.forEach { ex ->
            choiceIdByTitle.putIfAbsent(normalizeTitle(ex.title), ex.id)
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
                val normTitle = normalizeTitle(ex.title)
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
                        val matchEx = sess.exercises.firstOrNull { normalizeTitle(it.title) == normTitle }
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
                            formatSignedKgDelta(workingTopKg - prevTopKg)
                        curMaxReps != null && prevMaxReps != null && curMaxReps != prevMaxReps -> {
                            val diffR = curMaxReps - prevMaxReps
                            "${if (diffR > 0) "+" else "−"}${abs(diffR)} reps"
                        }
                        else -> null
                    }
                    vsPrevDate = "vs " + Instant.ofEpochSecond(prevSess.startTs).atZone(zone).toLocalDate().format(FMT_MMM_D)
                }

                // Inline up-to-8-session sparkline (chronological oldest -> this session)
                val sparkHistory = ArrayList<Double>(8)
                for ((_, prevEx) in earlierMatching) {
                    sessionSparkValue(prevEx.sets)?.let { sparkHistory.add(it) }
                }
                currentSparkValue(workingSetsList)?.let { sparkHistory.add(it) }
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

                UpgradedStrengthExerciseRow(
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
                "${pr.exerciseTitle} ${formatKgValue(pr.valueKg)} kg $kindSuffix (${formatSignedKgDelta(pr.deltaKg)})"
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
            val normTitle = normalizeTitle(rec.exerciseTitle)
            strengthReport.recentSessions.any { prev ->
                prev.startTs < workout.startTs &&
                    prev.exercises.any { normalizeTitle(it.title) == normTitle && it.sets.any { s -> s.countsAsWork } }
            }
        }
    }
}

internal object MuscleFreshnessResolver {

    const val RECOVERING_FATIGUE_THRESHOLD = 0.55
    const val SETTLING_FATIGUE_THRESHOLD = 0.25

    private data class FoldedSnapshotFatigue(
        val relative: Double,
        val personal: Boolean,
        val evidence: List<CoreTraining.Evidence>,
    )

    /**
     * Exact Kotlin mirror of SwiftCore `HevyMuscleGroup.forTrainingMuscle(_:)` (`HevyModels.swift#L92-L117`).
     * Folds fine-grained `TrainingMuscleCatalog` sub-muscle IDs onto coarse `HevyMuscleGroup` IDs so
     * weekly set counts, relative fatigue, and `CoreTrainingReports.recordFeedback` soreness writes share
     * one canonical vocabulary.
     */
    fun canonicalHevyMuscleGroup(rawMuscleId: String?): String? {
        val clean = rawMuscleId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return when (clean) {
            "chest", "upper_chest", "lower_chest" -> "chest"
            "shoulders", "front_delts", "side_delts", "rear_delts", "rotator_cuff" -> "shoulders"
            "serratus" -> "serratus"
            "triceps" -> "triceps"
            "biceps" -> "biceps"
            "forearms" -> "forearms"
            "lats" -> "lats"
            "upper_back", "rhomboids" -> "upper_back"
            "traps", "upper_traps", "lower_traps" -> "traps"
            "neck" -> "neck"
            "lower_back" -> "lower_back"
            "abdominals", "upper_abs", "lower_abs", "core", "abs" -> "abdominals"
            "obliques" -> "obliques"
            "quadriceps", "inner_quadriceps", "outer_quadriceps", "quads" -> "quadriceps"
            "hamstrings" -> "hamstrings"
            "glutes" -> "glutes"
            "abductors" -> "abductors"
            "adductors" -> "adductors"
            "hip_flexors" -> "hip_flexors"
            "calves" -> "calves"
            "shins", "tibialis" -> "shins"
            "full_body" -> "full_body"
            else -> null
        }
    }

    fun displayMuscleName(muscleId: String): String = when (muscleId.lowercase(Locale.ROOT)) {
        "quadriceps", "quads" -> "Quads"
        "hamstrings" -> "Hamstrings"
        "glutes" -> "Glutes"
        "chest" -> "Chest"
        "lats" -> "Lats"
        "upper_back" -> "Upper Back"
        "lower_back" -> "Lower Back"
        "shoulders" -> "Shoulders"
        "biceps" -> "Biceps"
        "triceps" -> "Triceps"
        "forearms" -> "Forearms"
        "abdominals", "abs" -> "Core"
        "obliques" -> "Obliques"
        "calves" -> "Calves"
        "traps" -> "Traps"
        "adductors" -> "Adductors"
        "abductors" -> "Abductors"
        "hip_flexors" -> "Hip Flexors"
        "serratus" -> "Serratus"
        "shins" -> "Shins"
        "neck" -> "Neck"
        "full_body" -> "Full Body"
        else -> muscleId.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.US) }
    }

    fun classifyFatigue(fatigue: Double?): MuscleFreshnessState {
        val f = fatigue?.takeIf { it.isFinite() } ?: 0.0
        return when {
            f >= RECOVERING_FATIGUE_THRESHOLD -> MuscleFreshnessState.RECOVERING
            f >= SETTLING_FATIGUE_THRESHOLD -> MuscleFreshnessState.SETTLING
            else -> MuscleFreshnessState.FRESH
        }
    }

    private fun formatRecency(
        lastStartTs: Long?,
        nowEpochSec: Long,
        zone: ZoneId,
        state: MuscleFreshnessState,
    ): String {
        if (lastStartTs == null || lastStartTs <= 0L) {
            return if (state == MuscleFreshnessState.FRESH) "Fresh" else "Recent"
        }
        val trainedDate = Instant.ofEpochSecond(lastStartTs).atZone(zone).toLocalDate()
        val nowDate = Instant.ofEpochSecond(nowEpochSec).atZone(zone).toLocalDate()
        val days = ChronoUnit.DAYS.between(trainedDate, nowDate).coerceAtLeast(0L)
        return when (days) {
            0L -> "Today"
            1L -> "1d ago"
            else -> "${days}d ago"
        }
    }

    private fun normalizeReportResidualFatigue(
        repM: CoreTrainingReports.Muscle?,
        strengthReport: CoreTrainingReports.Strength?,
    ): Double? {
        val raw = repM?.fatigue?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        if (raw <= 0.0) return 0.0
        val freq = strengthReport?.overview?.sessionsPerWeek
            ?.takeIf { it.isFinite() && it >= 1.0 }
            ?.coerceAtMost(2.0)
            ?: minOf((strengthReport?.sessions ?: 1).coerceAtLeast(1).toDouble(), 2.0)
        val weeklyBase = repM.usualStimulus?.takeIf { it.isFinite() && it > 0.05 }
            ?: repM.stimulus.takeIf { it.isFinite() && it > 0.05 }
        val typicalSessionStimulus = if (weeklyBase != null) {
            (weeklyBase / freq).coerceAtLeast(0.25)
        } else {
            2.0
        }
        return (raw / typicalSessionStimulus).coerceIn(0.0, 1.0)
    }

    fun resolve(
        strengthReport: CoreTrainingReports.Strength?,
        snapshot: CoreTraining.Snapshot?,
        nowEpochSec: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): MuscleFreshnessSummary {
        val sessionStartById = HashMap<String, Long>()
        val sessionStartByTitle = HashMap<String, Long>()
        val sessionStartByTitleAndExercise = HashMap<Pair<String, String>, Long>()
        val latestSessionByExerciseTitle = HashMap<String, Long>()
        val exercisePrimaryGroupByTitle = HashMap<String, String>()

        snapshot?.sessions?.forEach { sess ->
            if (sess.startTs <= nowEpochSec) {
                sessionStartById[sess.id] = maxOf(sessionStartById[sess.id] ?: 0L, sess.startTs)
                val normTitle = sess.title.trim().lowercase(Locale.ROOT)
                if (normTitle.isNotEmpty()) {
                    sessionStartByTitle[normTitle] = maxOf(sessionStartByTitle[normTitle] ?: 0L, sess.startTs)
                }
            }
        }
        strengthReport?.recentSessions?.forEach { sess ->
            if (sess.startTs <= nowEpochSec) {
                sessionStartById[sess.id] = maxOf(sessionStartById[sess.id] ?: 0L, sess.startTs)
                sessionStartById["detail|${sess.id}"] = maxOf(sessionStartById["detail|${sess.id}"] ?: 0L, sess.startTs)
                val normSessTitle = sess.title.trim().lowercase(Locale.ROOT)
                if (normSessTitle.isNotEmpty()) {
                    sessionStartByTitle[normSessTitle] = maxOf(sessionStartByTitle[normSessTitle] ?: 0L, sess.startTs)
                }
                for (ex in sess.exercises) {
                    if (ex.sets.none { it.countsAsWork }) continue
                    val normExTitle = ex.title.trim().lowercase(Locale.ROOT)
                    if (normExTitle.isNotEmpty()) {
                        latestSessionByExerciseTitle[normExTitle] = maxOf(
                            latestSessionByExerciseTitle[normExTitle] ?: 0L,
                            sess.startTs,
                        )
                        if (normSessTitle.isNotEmpty()) {
                            val pairKey = normSessTitle to normExTitle
                            sessionStartByTitleAndExercise[pairKey] = maxOf(
                                sessionStartByTitleAndExercise[pairKey] ?: 0L,
                                sess.startTs,
                            )
                        }
                    }
                }
            }
        }
        snapshot?.exercises?.forEach { ex ->
            canonicalHevyMuscleGroup(ex.primaryMuscle)?.let { grp ->
                exercisePrimaryGroupByTitle[ex.title.trim().lowercase(Locale.ROOT)] = grp
            }
        }

        val snapFatigueByGroup = LinkedHashMap<String, FoldedSnapshotFatigue>()
        snapshot?.muscles?.fatigue?.forEach { fat ->
            val group = canonicalHevyMuscleGroup(fat.muscleId) ?: return@forEach
            val rel = fat.relative.takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 0.0
            val existing = snapFatigueByGroup[group]
            snapFatigueByGroup[group] = if (existing == null) {
                FoldedSnapshotFatigue(
                    relative = rel,
                    personal = fat.personal,
                    evidence = fat.evidence,
                )
            } else {
                FoldedSnapshotFatigue(
                    relative = maxOf(existing.relative, rel),
                    personal = existing.personal || fat.personal,
                    evidence = existing.evidence + fat.evidence,
                )
            }
        }

        val lastTrainedByGroup = HashMap<String, Long>()
        for ((group, folded) in snapFatigueByGroup) {
            val latestTs = folded.evidence.mapNotNull { ev ->
                val normSess = ev.session.trim().lowercase(Locale.ROOT)
                val normEx = ev.exercise.trim().lowercase(Locale.ROOT)
                sessionStartById[ev.session]
                    ?: sessionStartByTitleAndExercise[normSess to normEx]
                    ?: latestSessionByExerciseTitle[normEx]
                    ?: sessionStartByTitle[normSess]
            }.maxOrNull()
            if (latestTs != null && latestTs > 0L) {
                lastTrainedByGroup[group] = maxOf(lastTrainedByGroup[group] ?: 0L, latestTs)
            }
        }
        strengthReport?.recentSessions?.forEach { sess ->
            if (sess.startTs <= nowEpochSec) {
                for (ex in sess.exercises) {
                    if (ex.sets.none { it.countsAsWork }) continue
                    val grp = exercisePrimaryGroupByTitle[ex.title.trim().lowercase(Locale.ROOT)] ?: continue
                    lastTrainedByGroup[grp] = maxOf(lastTrainedByGroup[grp] ?: 0L, sess.startTs)
                }
            }
        }

        val reportMuscleByGroup = LinkedHashMap<String, CoreTrainingReports.Muscle>()
        strengthReport?.muscles?.forEach { m ->
            val grp = canonicalHevyMuscleGroup(m.id) ?: return@forEach
            reportMuscleByGroup.putIfAbsent(grp, m)
        }
        val candidateGroups = (reportMuscleByGroup.keys + snapFatigueByGroup.keys).distinct()

        val items = ArrayList<MuscleFreshnessItem>()
        for (mId in candidateGroups) {
            val repM = reportMuscleByGroup[mId]
            val snapF = snapFatigueByGroup[mId]
            val primarySets = repM?.primarySets ?: 0
            val secondarySets = repM?.secondarySets ?: 0
            val weeklySets = primarySets + secondarySets
            val stimulus = repM?.stimulus ?: 0.0
            val normalizedRepFatigue = normalizeReportResidualFatigue(repM, strengthReport)
            val fatigueVal = snapF?.relative ?: normalizedRepFatigue
            val rawRepFatigue = repM?.fatigue?.takeIf(Double::isFinite) ?: 0.0
            val wasTrained = weeklySets > 0 || stimulus > 0.01 || rawRepFatigue > 0.01 || snapF != null
            if (!wasTrained) continue

            val safeFatigue = (fatigueVal ?: 0.0).coerceIn(0.0, 1.0)
            val state = classifyFatigue(safeFatigue)
            val usualRange = repM?.usualSets?.let { r ->
                val lo = r.lower.roundToInt()
                val hi = r.upper.roundToInt()
                if (lo == hi) "usual $lo" else "usual $lo–$hi"
            }
            val recency = formatRecency(lastTrainedByGroup[mId], nowEpochSec, zone, state)

            items.add(
                MuscleFreshnessItem(
                    muscleId = mId,
                    displayName = displayMuscleName(mId),
                    state = state,
                    fatigue = safeFatigue,
                    recencyLabel = recency,
                    weeklySets = weeklySets,
                    primarySets = primarySets,
                    secondarySets = secondarySets,
                    usualSetsLabel = usualRange,
                    personalTau = snapF?.personal == true,
                ),
            )
        }

        // Order: Recovering first (highest fatigue), then Settling, then Fresh (most weekly sets first)
        val sorted = items.sortedWith(
            compareBy<MuscleFreshnessItem> { it.state.ordinal }
                .thenByDescending { it.fatigue }
                .thenByDescending { it.weeklySets }
                .thenBy { it.displayName },
        )

        val freshNames = sorted.filter { it.state == MuscleFreshnessState.FRESH }.map { it.displayName }.distinct()
        val recoveringNames = sorted.filter { it.state == MuscleFreshnessState.RECOVERING }.map { it.displayName }.distinct()

        return MuscleFreshnessSummary(
            items = sorted,
            unattributedSets = strengthReport?.unattributedSets ?: 0,
            prCount = strengthReport?.overview?.records?.size ?: 0,
            trackedExerciseCount = strengthReport?.exercise?.choices?.size ?: 0,
            freshDisplayNames = freshNames,
            recoveringDisplayNames = recoveringNames,
        )
    }
}

internal data class ExerciseProgressionChartModel(
    val selectedExerciseId: String?,
    val selectedTitle: String,
    val isVolume: Boolean,
    val metricHeading: String,
    val unitSuffix: String,
    val points: List<ProgressionPoint>,
    val minValue: Double,
    val maxValue: Double,
    val trendFirstValue: Double?,
    val trendLastValue: Double?,
    val trendUnclear: Boolean,
    val trendSlopeHeader: String,
    val recordsVault: List<RecordVaultCell>,
    val balanceItems: List<StructuralBalanceItem>,
) {
    internal data class ProgressionPoint(
        val xFraction: Float,
        val value: Double,
        val day: String,
        val startTs: Long,
    )

    internal data class RecordVaultCell(
        val label: String,
        val valueText: String,
        val subText: String,
    )

    internal data class StructuralBalanceItem(
        val label: String,
        val ratioText: String,
        val setsSummary: String,
        val usualRangeText: String?,
    )

    companion object {
        fun resolveNearestPointIndex(
            points: List<ProgressionPoint>,
            touchXPx: Float,
            widthPx: Float,
            rightGutterPx: Float,
        ): Int? {
            if (points.isEmpty()) return null
            val plotW = (widthPx - rightGutterPx.coerceAtLeast(0f)).coerceAtLeast(24f)
            val frac = (touchXPx / plotW).coerceIn(0f, 1f)
            return points.indices.minByOrNull { idx -> abs(points[idx].xFraction - frac) }
        }

        private fun formatBalanceAxis(axis: String): String = when (axis) {
            "pushPull" -> "Push : Pull"
            "quadsPosterior" -> "Quads : Hamstrings"
            "upperLower" -> "Upper : Lower"
            else -> axis
        }

        private fun formatShortDayIso(dayIso: String): String = runCatching {
            LocalDate.parse(dayIso).format(DateTimeFormatter.ofPattern("MMM d", Locale.US))
        }.getOrDefault(dayIso)

        fun fromReport(strength: CoreTrainingReports.Strength): ExerciseProgressionChartModel {
            val ex = strength.exercise
            val selectedChoice = ex.choices.firstOrNull { it.id == ex.selectedId } ?: ex.choices.firstOrNull()
            val selectedTitle = selectedChoice?.title ?: "Strength Progression"
            val heading = if (ex.isVolume) "SESSION VOLUME · KG" else "ESTIMATED 1RM · KG"

            val validPoints = ex.points.mapNotNull { pt ->
                val v = pt.value?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                Triple(pt.day, pt.startTs, v)
            }.sortedBy { it.second }

            val mappedPoints = if (validPoints.isEmpty()) {
                emptyList()
            } else if (validPoints.size == 1) {
                val single = validPoints.single()
                listOf(ProgressionPoint(0.5f, single.third, single.first, single.second))
            } else {
                val firstTs = validPoints.first().second
                val spanTs = (validPoints.last().second - firstTs).coerceAtLeast(1L).toDouble()
                validPoints.mapIndexed { idx, (day, ts, v) ->
                    val frac = if (validPoints.last().second > firstTs) {
                        ((ts - firstTs).toDouble() / spanTs).toFloat().coerceIn(0f, 1f)
                    } else {
                        idx.toFloat() / validPoints.lastIndex.toFloat()
                    }
                    ProgressionPoint(frac, v, day, ts)
                }
            }

            val allVals = buildList {
                addAll(mappedPoints.map { it.value })
                ex.trend?.firstValue?.takeIf(Double::isFinite)?.let { add(it) }
                ex.trend?.lastValue?.takeIf(Double::isFinite)?.let { add(it) }
            }
            val rawMin = allVals.minOrNull() ?: 0.0
            val rawMax = allVals.maxOrNull() ?: 100.0
            val pad = ((rawMax - rawMin) * 0.12).coerceAtLeast(2.0)
            val minVal = (rawMin - pad).coerceAtLeast(0.0)
            val maxVal = (rawMax + pad).coerceAtLeast(minVal + 4.0)

            val trend = ex.trend
            val slopeHeader = when {
                trend == null || mappedPoints.size < 2 -> "Need ≥ 2 sessions for trend"
                trend.unclear -> "No clear slope yet (IQR spans 0)"
                else -> {
                    val sign = if (trend.slopePerWeek >= 0.0) "+" else "−"
                    val slopeStr = String.format(Locale.US, "%.1f", abs(trend.slopePerWeek))
                    "$sign$slopeStr kg/wk (${trend.pointCount} sessions)"
                }
            }

            val e1rmCell = ex.bestEstimatedOneRepMax?.let { rec ->
                RecordVaultCell(
                    label = "BEST EST. 1RM",
                    valueText = "${StrengthSessionHighlightResolver.formatKgValue(rec.value)} kg",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordVaultCell("BEST EST. 1RM", "—", "Weight × reps ≤ 12")

            val heavyCell = ex.heaviestSet?.let { rec ->
                val repsPart = rec.reps?.let { " × $it" }.orEmpty()
                RecordVaultCell(
                    label = "HEAVIEST SET",
                    valueText = "${StrengthSessionHighlightResolver.formatKgValue(rec.value)} kg$repsPart",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordVaultCell("HEAVIEST SET", "—", "Measured working load")

            val volCell = ex.bestSessionVolume?.let { rec ->
                RecordVaultCell(
                    label = "BEST SESSION VOL",
                    valueText = "${rec.value.roundToInt()} kg",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordVaultCell("BEST SESSION VOL", "—", "Single-session tonnage")

            val bandOrder = listOf(
                "oneToThree" to "1–3",
                "fourToSix" to "4–6",
                "sevenToTwelve" to "7–12",
                "thirteenPlus" to "13+",
            )
            val repBandParts = bandOrder.mapNotNull { (key, shortLbl) ->
                val rec = ex.repRecords[key] ?: return@mapNotNull null
                "$shortLbl: ${StrengthSessionHighlightResolver.formatKgValue(rec.value)}kg"
            }
            val repBandCell = if (repBandParts.isNotEmpty()) {
                RecordVaultCell(
                    label = "REP-BAND BESTS",
                    valueText = repBandParts.take(2).joinToString(" · "),
                    subText = if (repBandParts.size > 2) repBandParts.drop(2).joinToString(" · ") else "Measured rep bands",
                )
            } else {
                RecordVaultCell("REP-BAND BESTS", "—", "1–3 · 4–6 · 7–12 · 13+")
            }

            val balanceItems = strength.balance
                .filter { it.axis == "pushPull" || it.axis == "quadsPosterior" || (it.setsA + it.setsB) > 0 }
                .map { b ->
                    val ratioStr = when {
                        b.ratio != null && b.ratio.isFinite() -> String.format(Locale.US, "%.2f : 1", b.ratio)
                        b.setsA > 0 && b.setsB == 0 -> "${b.setsA} : 0"
                        b.setsA == 0 && b.setsB > 0 -> "0 : ${b.setsB}"
                        else -> "0 : 0"
                    }
                    val usualText = b.usualRatio?.let { r ->
                        "usual ${String.format(Locale.US, "%.1f", r.lower)}–${String.format(Locale.US, "%.1f", r.upper)}"
                    }
                    StructuralBalanceItem(
                        label = formatBalanceAxis(b.axis),
                        ratioText = ratioStr,
                        setsSummary = "${b.setsA} vs ${b.setsB} sets",
                        usualRangeText = usualText,
                    )
                }

            return ExerciseProgressionChartModel(
                selectedExerciseId = ex.selectedId ?: selectedChoice?.id,
                selectedTitle = selectedTitle,
                isVolume = ex.isVolume,
                metricHeading = heading,
                unitSuffix = "kg",
                points = mappedPoints,
                minValue = minVal,
                maxValue = maxVal,
                trendFirstValue = trend?.firstValue?.takeIf { !trend.unclear && it.isFinite() },
                trendLastValue = trend?.lastValue?.takeIf { !trend.unclear && it.isFinite() },
                trendUnclear = trend?.unclear ?: true,
                trendSlopeHeader = slopeHeader,
                recordsVault = listOf(e1rmCell, heavyCell, volCell, repBandCell),
                balanceItems = balanceItems,
            )
        }
    }
}
