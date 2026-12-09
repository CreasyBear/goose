package com.noop.ui.strain


internal enum class CorridorBandTone {
    BELOW,
    USUAL,
    HIGHER,
    MUCH_HIGHER,
    CALIBRATING,
}

internal data class CorridorPosition(
    val usualStartFrac: Float,
    val usualEndFrac: Float,
    val wellAboveFrac: Float,
    val markerFrac: Float?,
    val tone: CorridorBandTone,
)

internal data class LaneCorridorUiModel(
    val title: String,
    val primaryMetric: String,
    val percentDeltaText: String?,
    val statusBadge: String,
    val guidanceLine: String,
    val track: CorridorPosition,
    val weekBands: List<CorridorBandTone>,
    val isRisingAdaptation: Boolean = false,
)

internal data class SessionRpeFallbackUiModel(
    val title: String,
    val subtitle: String,
)

internal data class AdaptationFigure(
    val label: String,
    val value: String,
    val subtitle: String,
    val tone: CorridorBandTone,
)

internal data class AmbiguousPairUiModel(
    val ids: List<String>,
    val summary: String,
)

internal data class DualLaneLoadUiModel(
    val trailingVerdict: String,
    val trailingTone: CorridorBandTone,
    val cardioLane: LaneCorridorUiModel,
    val muscularLane: LaneCorridorUiModel?,
    val sessionRpeFallback: SessionRpeFallbackUiModel?,
    val unloggedStrengthHint: String?,
    val adaptationCells: List<AdaptationFigure>,
    val ambiguousPair: AmbiguousPairUiModel?,
)
