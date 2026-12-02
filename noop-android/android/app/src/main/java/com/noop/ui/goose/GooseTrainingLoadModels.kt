package com.noop.ui.goose

import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingLoad
import com.noop.core.CoreTrainingReports
import com.noop.data.WorkoutRow
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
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

internal enum class PrescriptionTone {
    OPTIMAL_LOCKED,
    PRIMED,
    STEADY,
    CAUTION,
    RESTORATIVE,
    CALIBRATING,
}

internal data class DailyLoadPrescription(
    val kicker: String,
    val rightBadge: String,
    val headline: String,
    val adjustment: String,
    val targetMin: Double,
    val targetMax: Double,
    val tone: PrescriptionTone,
)

internal object GooseTrainingPrescriptionEngine {

    private val FMT_EEE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE", Locale.US)
    private val FMT_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    fun formatShortSettleDay(dayIso: String?, referenceDate: LocalDate? = null): String? {
        if (dayIso.isNullOrBlank()) return null
        val date = runCatching { LocalDate.parse(dayIso) }.getOrNull() ?: return null
        if (referenceDate != null) {
            val diff = ChronoUnit.DAYS.between(referenceDate, date)
            if (diff > 7L) return date.format(FMT_MMM_D)
        }
        return date.format(FMT_EEE)
    }

    internal fun formatSignedPct(percent: Double?): String? {
        if (percent == null || !percent.isFinite()) return null
        val rounded = percent.roundToInt()
        return when {
            rounded > 0 -> "+$rounded%"
            rounded < 0 -> "−${abs(rounded)}%"
            else -> "±0%"
        }
    }

    private fun isElevated(lane: CoreTrainingLoad.Lane?): Boolean =
        lane?.band == "higher" || lane?.band == "muchHigher"

    private fun isMuchHigher(lane: CoreTrainingLoad.Lane?): Boolean =
        lane?.band == "muchHigher"

    private fun formatFlaggedVitals(flags: List<String>): String {
        if (flags.isEmpty()) return "recovery"
        return flags.map { key ->
            when (key) {
                "hrv" -> "HRV"
                "rhr", "restingHr" -> "RHR"
                "respRate" -> "respiratory rate"
                else -> key.uppercase(Locale.US)
            }
        }.distinct().joinToString(" & ")
    }

    private fun remainingOrOptimalBadge(dayStrain: Double?, min: Double, max: Double): String {
        val minText = GooseLogic.formatStrain(min)
        val maxText = GooseLogic.formatStrain(max)
        if (dayStrain == null || !dayStrain.isFinite() || dayStrain <= 0.05) {
            return "OPTIMAL $minText–$maxText"
        }
        if (dayStrain < min) {
            val rem = (min - dayStrain).coerceAtLeast(0.1)
            return "REMAINING +${GooseLogic.formatStrain(rem)}"
        }
        return "OPTIMAL $minText–$maxText"
    }

    fun compute(
        charge: Double?,
        dayStrain0To21: Double?,
        trainingLoad: CoreTrainingLoad.Output?,
        freshMuscles: List<String> = emptyList(),
        recoveringMuscles: List<String> = emptyList(),
        referenceDate: LocalDate? = null,
    ): DailyLoadPrescription {
        val tier = GooseLogic.recoveryTier(charge)
        val baseBand = GooseLogic.strainTargetBand(charge)

        val strengthOver = trainingLoad?.strengthVerdict?.value == "overreaching"
        val cardioOver = trainingLoad?.cardioVerdict?.value == "overreaching"
        val strainedRecovery = trainingLoad?.recoveryState == "strained" || tier == RecoveryTier.Low
        val anyMuchHigher = isMuchHigher(trainingLoad?.strength) || isMuchHigher(trainingLoad?.cardio)
        val isOverreaching = trainingLoad != null &&
            (strengthOver || cardioOver || (strainedRecovery && anyMuchHigher))

        // 1. Overreaching check takes safety precedence before target-locked celebration
        if (isOverreaching && trainingLoad != null) {
            val bothHigh = isElevated(trainingLoad.strength) && isElevated(trainingLoad.cardio)
            val highLane = when {
                bothHigh -> "Muscular & Cardio"
                isElevated(trainingLoad.strength) || strengthOver -> "Muscular"
                else -> "Cardio"
            }
            val rawSettle = if (isElevated(trainingLoad.strength) || strengthOver) {
                trainingLoad.strengthSettles ?: trainingLoad.cardioSettles
            } else {
                trainingLoad.cardioSettles ?: trainingLoad.strengthSettles
            }
            val settleDay = formatShortSettleDay(rawSettle, referenceDate)
            val flagged = formatFlaggedVitals(trainingLoad.flaggingOnLatestNight)
            val adjustment = if (settleDay != null) {
                "Keep strain under 9.9 · $highLane load settles back to usual by $settleDay with rest."
            } else {
                "Keep strain under 9.9 · Prioritize restorative movement, hydration & early sleep."
            }
            return DailyLoadPrescription(
                kicker = "OVERREACHING · KEEP < 9.9",
                rightBadge = settleDay?.let { "SETTLES ${it.uppercase(Locale.US)}" } ?: "KEEP < 9.9",
                headline = "Elevated $highLane load + strained overnight $flagged",
                adjustment = adjustment,
                targetMin = 0.0,
                targetMax = 9.9,
                tone = PrescriptionTone.CAUTION,
            )
        }

        // 2. Optimal target zone locked in (earned completion dopamine)
        if (charge != null &&
            dayStrain0To21 != null &&
            dayStrain0To21.isFinite() &&
            baseBand.min > 0.0 &&
            dayStrain0To21 in baseBand.min..baseBand.max
        ) {
            val minS = GooseLogic.formatStrain(baseBand.min)
            val maxS = GooseLogic.formatStrain(baseBand.max)
            val curS = GooseLogic.formatStrain(dayStrain0To21)
            return DailyLoadPrescription(
                kicker = "TARGET LOCKED · $minS–$maxS",
                rightBadge = "$curS OF $minS–$maxS",
                headline = "Optimal strain zone nailed ($curS) without redlining",
                adjustment = "Session work complete — prioritize protein, hydration & wind-down.",
                targetMin = baseBand.min,
                targetMax = baseBand.max,
                tone = PrescriptionTone.OPTIMAL_LOCKED,
            )
        }

        val freshRegion = freshMuscles.take(2).joinToString("/")
        val recRegion = recoveringMuscles.take(2).joinToString("/")
        val strengthElevated = isElevated(trainingLoad?.strength)
        val cardioElevated = isElevated(trainingLoad?.cardio)

        return when (tier) {
            RecoveryTier.High -> {
                val badge = remainingOrOptimalBadge(dayStrain0To21, 14.0, 18.0)
                when {
                    strengthElevated && !cardioElevated -> {
                        val sPct = formatSignedPct(trainingLoad?.strength?.percent) ?: "above usual"
                        val adj = buildString {
                            append("Channel today's readiness into hard aerobic / intervals")
                            if (freshRegion.isNotEmpty()) append(" or fresh $freshRegion")
                            if (recRegion.isNotEmpty()) append("; let $recRegion settle.") else append(".")
                        }
                        DailyLoadPrescription(
                            kicker = "PRIMED · AEROBIC BIAS 14.0–18.0",
                            rightBadge = badge,
                            headline = "Recovery primed, but Muscular load is elevated ($sPct)",
                            adjustment = adj,
                            targetMin = 14.0,
                            targetMax = 18.0,
                            tone = PrescriptionTone.PRIMED,
                        )
                    }
                    cardioElevated && !strengthElevated -> {
                        val cPct = formatSignedPct(trainingLoad?.cardio?.percent) ?: "above usual"
                        val liftTarget = freshRegion.ifEmpty { "compound strength" }
                        DailyLoadPrescription(
                            kicker = "PRIMED · STRENGTH BIAS 14.0–18.0",
                            rightBadge = badge,
                            headline = "Recovery primed, while Cardio load is elevated ($cPct)",
                            adjustment = "Great window for heavy $liftTarget while keeping aerobic work Zone 2.",
                            targetMin = 14.0,
                            targetMax = 18.0,
                            tone = PrescriptionTone.PRIMED,
                        )
                    }
                    else -> {
                        val liftTarget = freshRegion.ifEmpty { "compound lifts" }
                        val headline = if (trainingLoad != null && trainingLoad.statement.kind != "noHistory") {
                            "Autonomic recovery primed · Cardio & Muscular load balanced"
                        } else {
                            "Autonomic recovery primed (${charge!!.roundToInt()}%) for high output"
                        }
                        DailyLoadPrescription(
                            kicker = "PRIMED · OPTIMAL 14.0–18.0",
                            rightBadge = badge,
                            headline = headline,
                            adjustment = "Green light for threshold cardio or heavy $liftTarget.",
                            targetMin = 14.0,
                            targetMax = 18.0,
                            tone = PrescriptionTone.PRIMED,
                        )
                    }
                }
            }

            RecoveryTier.Medium -> {
                val badge = remainingOrOptimalBadge(dayStrain0To21, 10.0, 14.0)
                val isSplit = trainingLoad?.statement?.kind == "split" ||
                    (strengthElevated && !cardioElevated) ||
                    (cardioElevated && !strengthElevated)
                if (isSplit && trainingLoad != null) {
                    if (strengthElevated && !cardioElevated) {
                        val cPct = formatSignedPct(trainingLoad.cardio.percent) ?: "light"
                        val sPct = formatSignedPct(trainingLoad.strength.percent) ?: "above usual"
                        val recClause = if (recRegion.isNotEmpty()) " ($recRegion)" else ""
                        DailyLoadPrescription(
                            kicker = "SPLIT LOAD · OPTIMAL 10.0–14.0",
                            rightBadge = badge,
                            headline = "Cardio load is light ($cPct), Muscular load is elevated ($sPct)",
                            adjustment = "Recent lifting$recClause is driving recovery load — favor Zone 2 aerobic or mobility today.",
                            targetMin = 10.0,
                            targetMax = 14.0,
                            tone = PrescriptionTone.STEADY,
                        )
                    } else {
                        val cPct = formatSignedPct(trainingLoad.cardio.percent) ?: "above usual"
                        val sPct = formatSignedPct(trainingLoad.strength.percent) ?: "light"
                        val liftTarget = freshRegion.ifEmpty { "controlled strength" }
                        DailyLoadPrescription(
                            kicker = "SPLIT LOAD · OPTIMAL 10.0–14.0",
                            rightBadge = badge,
                            headline = "Cardio load is elevated ($cPct), Muscular load is light ($sPct)",
                            adjustment = "Aerobic volume is driving recovery load — favor $liftTarget or easy Zone 1 spin.",
                            targetMin = 10.0,
                            targetMax = 14.0,
                            tone = PrescriptionTone.STEADY,
                        )
                    }
                } else {
                    val liftTarget = freshRegion.ifEmpty { "balanced hypertrophy" }
                    val headline = if (trainingLoad != null && trainingLoad.statement.kind != "noHistory") {
                        "Steady baseline · Training load within 8-week corridor"
                    } else {
                        "Steady autonomic baseline (${charge!!.roundToInt()}%)"
                    }
                    DailyLoadPrescription(
                        kicker = "STEADY · OPTIMAL 10.0–14.0",
                        rightBadge = badge,
                        headline = headline,
                        adjustment = "Room for moderate aerobic work or controlled hypertrophy ($liftTarget).",
                        targetMin = 10.0,
                        targetMax = 14.0,
                        tone = PrescriptionTone.STEADY,
                    )
                }
            }

            RecoveryTier.Low -> {
                val pct = charge?.roundToInt() ?: 0
                val normalLoad = trainingLoad != null && !strengthElevated && !cardioElevated
                val headline = if (normalLoad) {
                    "Overnight recovery suppressed ($pct%) despite normal load"
                } else {
                    "Overnight recovery suppressed ($pct%) — elevated stress"
                }
                DailyLoadPrescription(
                    kicker = "RESTORATIVE · KEEP < 9.9",
                    rightBadge = "KEEP < 9.9",
                    headline = headline,
                    adjustment = "Skip high-CNS lifting & Z4–Z5 intervals; stick to walking, breathwork & early sleep.",
                    targetMin = 0.0,
                    targetMax = 9.9,
                    tone = PrescriptionTone.RESTORATIVE,
                )
            }

            RecoveryTier.Calibrating -> DailyLoadPrescription(
                kicker = "CALIBRATING · OPTIMAL 8.0–12.0",
                rightBadge = "OPTIMAL 8.0–12.0",
                headline = "Overnight recovery baseline calibrating",
                adjustment = "Train by feel at moderate effort while overnight HRV & RHR baselines lock in.",
                targetMin = 8.0,
                targetMax = 12.0,
                tone = PrescriptionTone.CALIBRATING,
            )
        }
    }
}

internal enum class CorridorBandTone {
    BELOW,
    USUAL,
    HIGHER,
    MUCH_HIGHER,
    CALIBRATING,
}

internal data class CorridorTrackGeometry(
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
    val track: CorridorTrackGeometry,
    val weekBands: List<CorridorBandTone>,
    val isRisingAdaptation: Boolean = false,
)

internal data class SessionRpeFallbackUiModel(
    val title: String,
    val subtitle: String,
)

internal data class AdaptationFooterCell(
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
    val adaptationCells: List<AdaptationFooterCell>,
    val ambiguousPair: AmbiguousPairUiModel?,
)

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

    private fun buildTrack(lane: CoreTrainingLoad.Lane): CorridorTrackGeometry {
        val tone = bandTone(lane.band)
        val usualStart = (DEFAULT_BELOW_RATIO / RATIO_SCALE_MAX).toFloat()
        val usualEnd = (DEFAULT_ABOVE_RATIO / RATIO_SCALE_MAX).toFloat()
        val wellAbove = (DEFAULT_WELL_ABOVE_RATIO / RATIO_SCALE_MAX).toFloat()
        val marker = lane.percent?.takeIf { it.isFinite() }?.let { pct ->
            val ratio = (1.0 + pct / 100.0).coerceIn(0.08, 1.92)
            (ratio / RATIO_SCALE_MAX).toFloat()
        }
        return CorridorTrackGeometry(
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
                    "Headroom: +$headroom TRIMP before Above"
                } else {
                    "Within personal 8-week aerobic corridor"
                }
            }
            "higher" -> {
                val beforeOver = room?.beforeWellAbove?.takeIf { it.isFinite() && it > 0.5 }?.roundToInt()
                when {
                    beforeOver != null && settleDay != null ->
                        "Headroom: +$beforeOver TRIMP before Overreaching · Settles $settleDay"
                    beforeOver != null ->
                        "Headroom: +$beforeOver TRIMP before Overreaching"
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
                    "Wear strap during cardio to price Edwards TRIMP"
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
            val emptyTrack = CorridorTrackGeometry(0.375f, 0.575f, 0.72f, null, CorridorBandTone.CALIBRATING)
            return DualLaneLoadUiModel(
                trailingVerdict = "CALIBRATING",
                trailingTone = CorridorBandTone.CALIBRATING,
                cardioLane = LaneCorridorUiModel(
                    title = "CARDIOVASCULAR",
                    primaryMetric = "0 TRIMP",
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
                    AdaptationFooterCell("CARDIO ADAPTATION", "Calibrating", "8w aerobic trend", CorridorBandTone.CALIBRATING),
                    AdaptationFooterCell("LIFT RESPONSE", "—", "Need ≥3 sessions/lift", CorridorBandTone.CALIBRATING),
                    AdaptationFooterCell("RECOVERY HOLD", "—", "Awaiting nights", CorridorBandTone.CALIBRATING),
                ),
                ambiguousPair = null,
            )
        }

        val (verdictText, verdictTone) = resolveOverallVerdict(load)
        val weekSlice = load.history.takeLast(8)

        val cardioLane = LaneCorridorUiModel(
            title = "CARDIOVASCULAR",
            primaryMetric = "${load.cardio.sevenDayTotal.roundToInt()} TRIMP",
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
            AdaptationFooterCell(
                label = "LIFT RESPONSE",
                value = "${load.rising} ↑ · ${load.unclear} → · ${load.falling} ↓",
                subtitle = "6w e1RM slopes",
                tone = tone,
            )
        } else {
            AdaptationFooterCell(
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
            AdaptationFooterCell(
                label = "RECOVERY HOLD",
                value = "$holding/${load.nightsRead} holding",
                subtitle = flaggedSub,
                tone = recTone,
            )
        } else {
            AdaptationFooterCell(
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
                AdaptationFooterCell("CARDIO ADAPTATION", cardioAdaptVal, cardioAdaptSub, cardioAdaptTone),
                liftCell,
                recoveryCell,
            ),
            ambiguousPair = ambiguous,
        )
    }
}

internal data class StrainScreenTrainingContext(
    val isLiveToday: Boolean,
    val prescription: DailyLoadPrescription,
    val dualLaneModel: DualLaneLoadUiModel?,
    val muscleSummary: MuscleFreshnessSummary?,
)

internal fun resolveStrainScreenTrainingContext(
    selectedDate: LocalDate,
    todayDate: LocalDate,
    charge: Double?,
    dayStrain0To21: Double?,
    trainingLoad: CoreTrainingLoad.Output?,
    strengthReport: CoreTrainingReports.Strength?,
    trainingSnapshot: CoreTraining.Snapshot?,
    nowEpochSec: Long,
    zone: java.time.ZoneId,
): StrainScreenTrainingContext {
    val isLiveToday = selectedDate == todayDate
    val liveMuscle = if (isLiveToday) {
        MuscleFreshnessResolver.resolve(
            strengthReport = strengthReport,
            snapshot = trainingSnapshot,
            nowEpochSec = nowEpochSec,
            zone = zone,
        )
    } else {
        null
    }
    val prescription = GooseTrainingPrescriptionEngine.compute(
        charge = charge,
        dayStrain0To21 = dayStrain0To21,
        trainingLoad = if (isLiveToday) trainingLoad else null,
        freshMuscles = liveMuscle?.freshDisplayNames.orEmpty(),
        recoveringMuscles = liveMuscle?.recoveringDisplayNames.orEmpty(),
        referenceDate = selectedDate,
    )
    val dualLane = if (isLiveToday) {
        GooseDualLaneLoadMapper.map(
            load = trainingLoad,
            strengthReport = strengthReport,
            snapshot = trainingSnapshot,
            referenceDate = selectedDate,
        )
    } else {
        null
    }
    return StrainScreenTrainingContext(
        isLiveToday = isLiveToday,
        prescription = prescription,
        dualLaneModel = dualLane,
        muscleSummary = liveMuscle,
    )
}
