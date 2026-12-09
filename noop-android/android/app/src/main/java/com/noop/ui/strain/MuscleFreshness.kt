package com.noop.ui.strain

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.size
import com.noop.ui.designsystem.*
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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
