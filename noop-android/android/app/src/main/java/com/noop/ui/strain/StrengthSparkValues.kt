package com.noop.ui.strain

import com.noop.ui.strain.StrengthSessionHighlightResolver.epleyOneRepMaxKg
import com.noop.ui.designsystem.*
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import java.util.Locale

internal object StrengthSparkValues {
    fun normalizeTitle(title: String): String =
        title.trim().lowercase(Locale.ROOT)

    fun sessionSparkValue(sets: List<CoreTrainingReports.LoggedSet>): Double? {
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

    fun currentSparkValue(workingSets: List<CoreTrainingSession.Set>): Double? {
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
}
