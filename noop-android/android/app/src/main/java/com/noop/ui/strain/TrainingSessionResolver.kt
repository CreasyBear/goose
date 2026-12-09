package com.noop.ui.strain

import androidx.compose.runtime.key
import com.noop.core.CoreTrainingReports
import com.noop.data.WorkoutRow
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Pure-JVM Training Load, Session-ID Resolution & Prescription models (`com.noop.ui.goose`).
 * Zero Android or Compose imports so every boundary is verified in pure JVM unit tests.
 */
internal object GooseTrainingSessionResolver {

    private const val MIN_STRENGTH_OVERLAP = 0.80

    /** Exact Kotlin mirror of StrandCore `WorkoutSource.splitCamelCase(_:)`. */
    fun splitCamelCase(sport: String): String {
        if (sport.isEmpty() || sport.contains(' ')) return sport
        val out = StringBuilder(sport.length + 4)
        var prev: Char? = null
        for (ch in sport) {
            if (prev != null && ch.isUpperCase() && !prev.isUpperCase()) {
                out.append(' ')
            }
            out.append(ch)
            prev = ch
        }
        return out.toString()
    }

    /** Exact Kotlin mirror of StrandCore `WorkoutSource.sportKey(_:)`. */
    fun sportKey(rawSport: String): String {
        val display = if (rawSport == "detected") "Activity" else splitCamelCase(rawSport)
        return display.lowercase(Locale.ROOT).filter { !it.isWhitespace() }
    }

    /** Canonical fusion envelope ID for newly saved manual workouts (`GooseManualWorkoutSheet`). */
    fun manualEnvelopeId(startTs: Long, rawSport: String, source: String = "manual"): String =
        "session|$source|$startTs|${sportKey(rawSport)}"

    /** Shorter-span overlap fraction matching SwiftCore `StrengthHistoryReader.overlaps`. */
    fun overlapShare(startA: Long, endA: Long, startB: Long, endB: Long): Double {
        val overlap = maxOf(0L, minOf(endA, endB) - maxOf(startA, startB))
        if (overlap <= 0L) return 0.0
        val shorter = maxOf(1L, minOf(endA - startA, endB - startB))
        return overlap.toDouble() / shorter.toDouble()
    }

    /**
     * Ordered candidate IDs for `CoreTrainingSession.read` and `CoreTrainingSession.rate`:
     * 1. Exact fusion envelope ID: `"session|${workout.source}|${workout.startTs}|${sportKey(workout.sport)}"`
     * 2. Overlapping (`>= 80%` shorter-span overlap) `LoggedSession.id` and `"detail|${id}"`
     * 3. Active-strap / deviceId fallback `"session|${workout.deviceId}|${workout.startTs}|${sportKey(workout.sport)}"`
     */
    fun candidateSessionIds(
        workout: WorkoutRow,
        recentStrengthSessions: List<CoreTrainingReports.LoggedSession> = emptyList(),
    ): List<String> {
        val key = sportKey(workout.sport)
        val ordered = LinkedHashSet<String>()
        val sourceClean = workout.source.trim()
        if (sourceClean.isNotEmpty()) {
            ordered.add("session|$sourceClean|${workout.startTs}|$key")
        }

        val workoutEnd = maxOf(workout.startTs + 60L, workout.endTs)
        if (recentStrengthSessions.isNotEmpty()) {
            val matches = recentStrengthSessions.mapNotNull { logged ->
                val durSec = logged.durationS?.takeIf { it.isFinite() && it > 0.0 }?.roundToLong()
                    ?: (workoutEnd - workout.startTs)
                val loggedEnd = logged.startTs + maxOf(60L, durSec)
                val share = overlapShare(workout.startTs, workoutEnd, logged.startTs, loggedEnd)
                if (share >= MIN_STRENGTH_OVERLAP) {
                    val workSets = logged.exercises.sumOf { ex -> ex.sets.count { it.countsAsWork } }
                    Triple(logged.id, share, workSets)
                } else {
                    null
                }
            }.sortedWith(
                compareByDescending<Triple<String, Double, Int>> { it.second }
                    .thenByDescending { it.third },
            )
            for ((id, _, _) in matches) {
                ordered.add(id)
                ordered.add("detail|$id")
            }
        }

        val devClean = workout.deviceId.trim()
        if (devClean.isNotEmpty() && devClean != sourceClean) {
            ordered.add("session|$devClean|${workout.startTs}|$key")
        }
        return ordered.toList()
    }

    /**
     * Deterministically sequences manual workout persistence before Session RPE rating so
     * `CoreTrainingSession.rate` never races ahead of `noop-core.sqlite` workout mirroring
     * or gets cancelled by premature sheet disposal.
     */
    suspend fun sequenceManualSaveAndRate(
        workout: WorkoutRow,
        selectedRpe: Int?,
        coreAvailable: Boolean,
        persistWorkout: suspend () -> Unit,
        readDismissedSpans: suspend () -> List<String> = { emptyList() },
        rateSession: suspend (sessionId: String, rpe: Double, dismissed: List<String>) -> Unit,
    ) {
        persistWorkout()
        if (selectedRpe != null && coreAvailable) {
            val sessionId = manualEnvelopeId(
                startTs = workout.startTs,
                rawSport = workout.sport,
                source = workout.source,
            )
            val dismissed = readDismissedSpans()
            rateSession(sessionId, selectedRpe.toDouble(), dismissed)
        }
    }
}
