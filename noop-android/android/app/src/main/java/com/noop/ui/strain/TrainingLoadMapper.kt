package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingLoad
import com.noop.core.CoreTrainingReports
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

internal object GooseDualLaneLoadMapper {

    private const val RATIO_SCALE_MAX = 2.0
    private const val DEFAULT_BELOW_RATIO = 0.75
    private const val DEFAULT_ABOVE_RATIO = 1.15
    private const val DEFAULT_WELL_ABOVE_RATIO = 1.44

    private fun bandTone(band: String?): CorridorBandTone = when (band) {
        "below" -> CorridorBandTone.BELOW
        "usual" -> CorridorBandTone.USUAL
        "higher" -> CorridorBandTone.HIGHER
        "muchHigher" -> CorridorBandTone.MUCH_HIGHER
        else -> CorridorBandTone.CALIBRATING
    }

    private fun bandBadge(lane: CoreTrainingLoad.Lane, verdict: CoreTrainingLoad.Verdict?): String {
        if (verdict?.value == "recovering") return "DELOAD"
        return when (lane.band) {
            "below" -> "BELOW"
            "usual" -> "USUAL"
            "higher" -> "ABOVE"
            "muchHigher" -> "WELL ABOVE"
            else -> "CALIBRATING"
        }
    }

    private fun buildTrack(lane: CoreTrainingLoad.Lane): CorridorPosition {
        val tone = bandTone(lane.band)
        val usualStart = (DEFAULT_BELOW_RATIO / RATIO_SCALE_MAX).toFloat()
        val usualEnd = (DEFAULT_ABOVE_RATIO / RATIO_SCALE_MAX).toFloat()
        val wellAbove = (DEFAULT_WELL_ABOVE_RATIO / RATIO_SCALE_MAX).toFloat()
        val marker = lane.percent?.takeIf { it.isFinite() }?.let { pct ->
            val ratio = (1.0 + pct / 100.0).coerceIn(0.08, 1.92)
            (ratio / RATIO_SCALE_MAX).toFloat()
        }
        return CorridorPosition(
            usualStartFrac = usualStart,
            usualEndFrac = usualEnd,
            wellAboveFrac = wellAbove,
            markerFrac = if (lane.band == null && lane.guardState == "tooFewSessions") null else marker,
            tone = tone,
        )
    }

    private fun resolveOverallVerdict(load: CoreTrainingLoad.Output): Pair<String, CorridorBandTone> {
        val sVal = load.strengthVerdict?.value
        val cVal = load.cardioVerdict?.value
        if (sVal == "overreaching" || cVal == "overreaching" ||
            load.statement.kind == "excessive" || load.statement.kind == "bothExcessive"
        ) {
            return "OVERREACHING" to CorridorBandTone.MUCH_HIGHER
        }
        if (load.statement.kind == "strainedRecovery") {
            return "STRAINED RECOVERY" to CorridorBandTone.HIGHER
        }
        if (load.statement.kind == "split") {
            return "SPLIT LOAD" to CorridorBandTone.HIGHER
        }
        if (sVal == "productive" || cVal == "productive") {
            return "PRODUCTIVE" to CorridorBandTone.USUAL
        }
        if (sVal == "recovering" || cVal == "recovering") {
            return "RECOVERING" to CorridorBandTone.BELOW
        }
        if (sVal == "unproductive" || cVal == "unproductive" ||
            load.statement.kind == "spinning" || load.statement.kind == "bothSpinning"
        ) {
            return "UNPRODUCTIVE" to CorridorBandTone.HIGHER
        }
        if (sVal == "maintaining" || cVal == "maintaining" ||
            load.cardio.band == "usual" || load.strength.band == "usual"
        ) {
            return "MAINTAINING" to CorridorBandTone.USUAL
        }
        if (sVal == "detraining" || cVal == "detraining") {
            return "DETRAINING" to CorridorBandTone.BELOW
        }
        return "CALIBRATING" to CorridorBandTone.CALIBRATING
    }

    private fun buildCardioGuidance(
        cardio: CoreTrainingLoad.Lane,
        room: CoreTrainingLoad.Room?,
        settles: String?,
        referenceDate: LocalDate?,
    ): String {
        val settleDay = GooseTrainingPrescriptionEngine.formatShortSettleDay(settles, referenceDate)
        return when (cardio.band) {
            "below", "usual" -> {
                val headroom = room?.beforeAbove?.takeIf { it.isFinite() && it > 0.5 }?.roundToInt()
                if (headroom != null) {
                    "Room for +$headroom load before Above"
                } else {
                    "Within personal 8-week aerobic corridor"
                }
            }
            "higher" -> {
                val beforeOver = room?.beforeWellAbove?.takeIf { it.isFinite() && it > 0.5 }?.roundToInt()
                when {
                    beforeOver != null && settleDay != null ->
                        "Room for +$beforeOver load before Overreaching · Settles $settleDay"
                    beforeOver != null ->
                        "Room for +$beforeOver load before Overreaching"
                    settleDay != null ->
                        "Settles to usual $settleDay with rest"
                    else -> "Above 8-week aerobic corridor"
                }
            }
            "muchHigher" -> {
                if (settleDay != null) {
                    "Settles to usual $settleDay with rest"
                } else {
                    "Well above 8-week corridor — favor easy recovery"
                }
            }
            else -> {
                if (cardio.measuredCount > 0) {
                    "Building 8-week aerobic baseline (${cardio.measuredCount} sessions)"
                } else {
                    "Wear the strap during cardio to measure its load"
                }
            }
        }
    }

    private fun buildStrengthGuidance(
        strength: CoreTrainingLoad.Lane,
        room: CoreTrainingLoad.Room?,
        settles: String?,
        referenceDate: LocalDate?,
    ): String {
        val settleDay = GooseTrainingPrescriptionEngine.formatShortSettleDay(settles, referenceDate)
        val avgStimulusPerSet = if (strength.sevenDayWorkingSets > 0 && strength.sevenDayTotal > 0.05) {
            (strength.sevenDayTotal / strength.sevenDayWorkingSets).coerceIn(0.35, 1.5)
        } else {
            0.75
        }
        return when (strength.band) {
            "below", "usual" -> {
                val roomStim = room?.beforeAbove?.takeIf { it.isFinite() && it > 0.2 }
                if (roomStim != null) {
                    val setsRoom = (roomStim / avgStimulusPerSet).roundToInt().coerceAtLeast(1)
                    "Room for ~$setsRoom hard sets today"
                } else {
                    "Within personal 8-week muscular corridor"
                }
            }
            "higher" -> {
                val roomOver = room?.beforeWellAbove?.takeIf { it.isFinite() && it > 0.2 }
                when {
                    roomOver != null -> {
                        val setsRoom = (roomOver / avgStimulusPerSet).roundToInt().coerceAtLeast(1)
                        "Room for ~$setsRoom hard sets before Overreaching"
                    }
                    settleDay != null -> "Settles to usual $settleDay with rest"
                    else -> "Above 8-week muscular corridor"
                }
            }
            "muchHigher" -> {
                if (settleDay != null) {
                    "Settles to usual $settleDay with rest"
                } else {
                    "Well above 8-week set corridor — allow muscle recovery"
                }
            }
            else -> "Building 8-week strength corridor (${strength.sevenDayWorkingSets} sets this week)"
        }
    }

    private fun formatAdaptationLabel(raw: String): Pair<String, CorridorBandTone> = when (raw) {
        "improving", "rising" -> "Improving" to CorridorBandTone.USUAL
        "stable", "maintaining" -> "Stable" to CorridorBandTone.USUAL
        "declining", "falling" -> "Declining" to CorridorBandTone.HIGHER
        else -> "Calibrating" to CorridorBandTone.CALIBRATING
    }

    fun map(
        load: CoreTrainingLoad.Output?,
        strengthReport: CoreTrainingReports.Strength? = null,
        snapshot: CoreTraining.Snapshot? = null,
        referenceDate: LocalDate? = null,
    ): DualLaneLoadUiModel {
        if (load == null) {
            val emptyTrack = CorridorPosition(0.375f, 0.575f, 0.72f, null, CorridorBandTone.CALIBRATING)
            return DualLaneLoadUiModel(
                trailingVerdict = "CALIBRATING",
                trailingTone = CorridorBandTone.CALIBRATING,
                cardioLane = LaneCorridorUiModel(
                    title = "Cardio",
                    primaryMetric = "0 load",
                    percentDeltaText = null,
                    statusBadge = "CALIBRATING",
                    guidanceLine = "Building 8-week aerobic corridor",
                    track = emptyTrack,
                    weekBands = emptyList(),
                ),
                muscularLane = null,
                sessionRpeFallback = null,
                unloggedStrengthHint = "No strength sets logged · Import Hevy/Liftosaur CSV in Data Sources or rate Strength RPE",
                adaptationCells = listOf(
                    AdaptationFigure("CARDIO ADAPTATION", "Calibrating", "8w aerobic trend", CorridorBandTone.CALIBRATING),
                    AdaptationFigure("LIFT RESPONSE", "—", "Need ≥3 sessions/lift", CorridorBandTone.CALIBRATING),
                    AdaptationFigure("RECOVERY HOLD", "—", "Awaiting nights", CorridorBandTone.CALIBRATING),
                ),
                ambiguousPair = null,
            )
        }

        val (verdictText, verdictTone) = resolveOverallVerdict(load)
        val weekSlice = load.history.takeLast(8)

        val cardioLane = LaneCorridorUiModel(
            title = "Cardio",
            primaryMetric = "${load.cardio.sevenDayTotal.roundToInt()} load",
            percentDeltaText = GooseTrainingPrescriptionEngine.formatSignedPct(load.cardio.percent),
            statusBadge = bandBadge(load.cardio, load.cardioVerdict),
            guidanceLine = buildCardioGuidance(load.cardio, load.cardioRoom, load.cardioSettles, referenceDate),
            track = buildTrack(load.cardio),
            weekBands = weekSlice.map { bandTone(it.cardio) },
            isRisingAdaptation = load.cardioAdaptation == "improving",
        )

        val hasAnyStrengthHistory = load.strength.sevenDayWorkingSets > 0 ||
            load.strength.band != null ||
            (strengthReport?.overview?.sessions ?: 0) > 0 ||
            (snapshot?.sessions?.isNotEmpty() == true)

        val muscularLane: LaneCorridorUiModel?
        val rpeFallback: SessionRpeFallbackUiModel?
        val unloggedHint: String?

        if (hasAnyStrengthHistory) {
            val latestTonnes = snapshot?.weeklyTonnes?.lastOrNull()?.takeIf { it.isFinite() && it > 0.05 }
                ?: strengthReport?.volumeKg?.takeIf { it.isFinite() && it >= 100.0 }?.div(1000.0)
            val setsMetric = if (latestTonnes != null) {
                "${load.strength.sevenDayWorkingSets} SETS · ${String.format(Locale.US, "%.1f", latestTonnes)}t"
            } else {
                "${load.strength.sevenDayWorkingSets} SETS"
            }
            muscularLane = LaneCorridorUiModel(
                title = "MUSCULAR · STRENGTH",
                primaryMetric = setsMetric,
                percentDeltaText = GooseTrainingPrescriptionEngine.formatSignedPct(load.strength.percent),
                statusBadge = bandBadge(load.strength, load.strengthVerdict),
                guidanceLine = buildStrengthGuidance(load.strength, load.strengthRoom, load.strengthSettles, referenceDate),
                track = buildTrack(load.strength),
                weekBands = weekSlice.map { bandTone(it.strength) },
                isRisingAdaptation = load.rising > 0,
            )
            rpeFallback = null
            unloggedHint = null
        } else if (load.session.sevenDayTotal > 0.5) {
            muscularLane = null
            rpeFallback = SessionRpeFallbackUiModel(
                title = "SESSION RPE LOAD · ${load.session.sevenDayTotal.roundToInt()} AU",
                subtitle = "Rated via post-workout RPE",
            )
            unloggedHint = null
        } else {
            muscularLane = null
            rpeFallback = null
            unloggedHint = "No strength sets logged · Import Hevy/Liftosaur CSV in Data Sources or rate Strength RPE"
        }

        val (cardioAdaptVal, cardioAdaptTone) = formatAdaptationLabel(load.cardioAdaptation)
        val cardioAdaptSub = when {
            load.vo2Primary != null -> "VO₂max ${String.format(Locale.US, "%.1f", load.vo2Primary.value)}"
            !load.evidenceSport.isNullOrBlank() -> "${load.evidenceSport} HR eff."
            else -> "8w aerobic trend"
        }

        val totalEvaluatedLifts = load.rising + load.unclear + load.falling
        val liftCell = if (totalEvaluatedLifts > 0) {
            val tone = when {
                load.rising > load.falling -> CorridorBandTone.USUAL
                load.falling > load.rising -> CorridorBandTone.HIGHER
                else -> CorridorBandTone.CALIBRATING
            }
            AdaptationFigure(
                label = "LIFT RESPONSE",
                value = "${load.rising} ↑ · ${load.unclear} → · ${load.falling} ↓",
                subtitle = "6w e1RM slopes",
                tone = tone,
            )
        } else {
            AdaptationFigure(
                label = "LIFT RESPONSE",
                value = "—",
                subtitle = "Need ≥3 sessions/lift",
                tone = CorridorBandTone.CALIBRATING,
            )
        }

        val recoveryCell = if (load.nightsRead > 0) {
            val holding = (load.nightsRead - load.strainedNights).coerceAtLeast(0)
            val flaggedSub = if (load.flaggingOnLatestNight.isNotEmpty()) {
                "Flagged: " + load.flaggingOnLatestNight.joinToString("/") {
                    when (it) {
                        "hrv" -> "HRV"
                        "rhr", "restingHr" -> "RHR"
                        "respRate" -> "Resp"
                        else -> it.uppercase(Locale.US)
                    }
                }
            } else {
                "Overnight vitals steady"
            }
            val recTone = if (load.recoveryState == "strained") CorridorBandTone.MUCH_HIGHER else CorridorBandTone.USUAL
            AdaptationFigure(
                label = "RECOVERY HOLD",
                value = "$holding/${load.nightsRead} holding",
                subtitle = flaggedSub,
                tone = recTone,
            )
        } else {
            AdaptationFigure(
                label = "RECOVERY HOLD",
                value = "—",
                subtitle = "Awaiting nights",
                tone = CorridorBandTone.CALIBRATING,
            )
        }

        val ambiguous = if (load.ambiguous.size >= 2) {
            val sportLabel = load.ambiguous.first().sport
            val sources = load.ambiguous.joinToString(" + ") { it.source }
            AmbiguousPairUiModel(
                ids = load.ambiguous.map { it.id },
                summary = "$sportLabel · $sources",
            )
        } else {
            null
        }

        return DualLaneLoadUiModel(
            trailingVerdict = verdictText,
            trailingTone = verdictTone,
            cardioLane = cardioLane,
            muscularLane = muscularLane,
            sessionRpeFallback = rpeFallback,
            unloggedStrengthHint = unloggedHint,
            adaptationCells = listOf(
                AdaptationFigure("CARDIO ADAPTATION", cardioAdaptVal, cardioAdaptSub, cardioAdaptTone),
                liftCell,
                recoveryCell,
            ),
            ambiguousPair = ambiguous,
        )
    }
}
