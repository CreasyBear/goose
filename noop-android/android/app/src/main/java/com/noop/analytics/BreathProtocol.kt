package com.noop.analytics

/*
 * BreathProtocol.kt — content-driven breath sessions (stages + catalog + player).
 * Created: 2026-08-16
 * Last updated: 2026-08-16
 *
 * Faithful Kotlin mirror of StrandAnalytics BreathProtocol*.swift — keep schedules
 * byte-identical (golden-vector tests).
 */

enum class BreathProtocolMode {
    PLAYABLE,
    GUIDED,
}

enum class BreathProtocolCategory {
    ANS,
    PRESENCE,
    BIOFEEDBACK,
}

data class BreathStage private constructor(
    val type: BreathPhase,
    val durationMs: Int,
    val label: String? = null,
) {
    init {
        require(durationMs >= 0)
    }

    companion object {
        operator fun invoke(
            type: BreathPhase,
            durationMs: Int,
            label: String? = null,
        ): BreathStage = BreathStage(type, durationMs.coerceAtLeast(0), label)
    }
}

data class BreathProtocol(
    val id: String,
    val title: String,
    val subtitle: String,
    val edu: String,
    val caution: String? = null,
    val sessionHint: String? = null,
    val mode: BreathProtocolMode,
    val category: BreathProtocolCategory,
    val recommendedDurationMs: Int,
    val stages: List<BreathStage> = emptyList(),
) {
    val cycleDurationMs: Int get() = stages.sumOf { it.durationMs }
}
