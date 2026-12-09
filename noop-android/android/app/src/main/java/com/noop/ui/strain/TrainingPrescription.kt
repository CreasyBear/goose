package com.noop.ui.strain

import com.noop.ui.GooseLogic
import com.noop.ui.RecoveryTier
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.key
import kotlin.math.max
import kotlin.math.min
import com.noop.core.CoreTrainingLoad
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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

    private val dates = com.noop.ui.designsystem.GooseDateFormats(is24Hour = false, locale = Locale.US)

    fun formatShortSettleDay(dayIso: String?, referenceDate: LocalDate? = null): String? {
        if (dayIso.isNullOrBlank()) return null
        val date = runCatching { LocalDate.parse(dayIso) }.getOrNull() ?: return null
        if (referenceDate != null) {
            val diff = ChronoUnit.DAYS.between(referenceDate, date)
            if (diff > 7L) return dates.dayMonth(date)
        }
        return date.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)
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

    internal fun formatFlaggedVitals(flags: List<String>): String {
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
