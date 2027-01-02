package com.noop.readmodel

data class SleepStretch(val start: Long, val end: Long, val stage: String)

sealed interface SleepEditIntent {
    data object None : SleepEditIntent
    data class Times(val start: Long, val end: Long) : SleepEditIntent
    data class Stages(val proposed: List<SleepStretch>) : SleepEditIntent
    data object Undo : SleepEditIntent
    data object Delete : SleepEditIntent
}

/** The host holds the scoped NightRef. The page can only propose a change to this projection. */
data class SleepEditorRead(
    val generation: Long,
    val originalStart: Long,
    val originalEnd: Long,
    val original: List<SleepStretch>,
    val gaps: Set<Int>,
    val zoneIdentifier: String,
    val start: Long,
    val end: Long,
    val stages: List<SleepStretch>,
    val conflict: String?,
    val canUndo: Boolean,
    val canDelete: Boolean,
    val changedStretches: Int,
) {
    val hasNewTimes get() = originalStart != start || originalEnd != end
    val dirty get() = hasNewTimes || changedStretches != 0

    fun changeStage(index: Int, stage: String): SleepEditIntent? {
        if (hasNewTimes || index !in stages.indices || index in gaps) return null
        val next = stages.mapIndexed { i, span -> if (i == index) span.copy(stage = stage) else span }
        return if (next == original) SleepEditIntent.None else SleepEditIntent.Stages(next)
    }

    fun changeTime(bedtime: Boolean, moment: Long): SleepEditIntent? {
        if (changedStretches != 0) return null
        val lo = if (bedtime) moment else start
        val hi = if (bedtime) end else moment
        if (lo == originalStart && hi == originalEnd) return SleepEditIntent.None
        return SleepEditIntent.Times(lo, hi)
    }
}
