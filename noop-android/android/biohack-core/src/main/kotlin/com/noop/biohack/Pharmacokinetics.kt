package com.noop.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSolver
import com.noop.biohack.pk.Route
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.pow

/**
 * First-order pharmacokinetic reference profile for a supplement, nootropic, or stimulant.
 * Retained for 100% source compatibility with existing callers; new callers should prefer
 * [com.noop.biohack.pk.PkCompoundSpec] and [com.noop.biohack.pk.PkCompoundCatalog].
 */
data class CompoundPkProfile(
    val id: String,
    val name: String,
    val halfLifeHours: Double,
    val timeToPeakHours: Double,
    val defaultDoseMg: Double,
    val bedtimeCautionMg: Double? = null,
    val bedtimeHighRiskMg: Double? = null,
) {
    init {
        require(halfLifeHours > 0.0) { "halfLifeHours must be positive" }
        require(timeToPeakHours >= 0.0) { "timeToPeakHours must be >= 0" }
    }
}

/** An amount entered in the wearer's own unit, retained independently of model inputs. */
data class JournalQuantity(val amount: String, val unit: String) {
    init {
        require(isValid(amount, unit))
    }

    fun times(count: Int): JournalQuantity = if (count == 1) this else
        copy(amount = amount.toBigDecimal().multiply(count.toBigDecimal()).toPlainString())

    override fun toString(): String = "$amount $unit"

    companion object {
        fun isValid(amount: String, unit: String): Boolean = unit.isNotBlank() &&
            amount.all { it in '0'..'9' || it == '.' } && amount.toBigDecimalOrNull()?.signum() == 1
    }
}

/**
 * Logged dose event. Original 6 fields are preserved unchanged for full backward compatibility
 * with `BiohackStore`, `GooseLabScreen`, `GooseJournalCheckIn`, and Mac Bridge queries.
 * Additive v2 fields default to immediate-release oral mg doses.
 */
data class DoseEvent(
    val id: String,
    val compoundId: String,
    val compoundName: String,
    val doseMg: Double,
    val takenAtEpochSec: Long,
    val halfLifeHours: Double,
    val doseAmount: Double = doseMg,
    val doseUnit: DoseUnit = DoseUnit.MG,
    val route: Route = Route.ORAL,
    val formulation: Formulation = Formulation.IMMEDIATE_RELEASE,
    val fedState: FedState = FedState.AUTO,
    val scheduleId: String? = null,
    val doseUnknown: Boolean = false,
    val note: String = "",
    val overrideHalfLifeHours: Double? = null,
    val sourceKind: DoseSourceKind = DoseSourceKind.MANUAL,
    val externalRefId: String? = null,
    val userModified: Boolean = false,
    val journalQuantity: JournalQuantity? = null,
    val utcOffsetSeconds: Int? = null,
    val stack: DoseStack? = null,
) {
    init {
        require(utcOffsetSeconds == null || utcOffsetSeconds in -64_800..64_800)
        require(journalQuantity == null || (doseUnknown && doseMg == 0.0 && doseAmount == 0.0))
        require(doseMg >= 0.0) { "doseMg must be >= 0" }
        require(doseAmount >= 0.0) { "doseAmount must be >= 0" }
        require(halfLifeHours >= 0.0) { "halfLifeHours must be >= 0" }
        if (overrideHalfLifeHours != null) {
            require(overrideHalfLifeHours.isFinite() && overrideHalfLifeHours > 0.0) {
                "overrideHalfLifeHours must be finite and > 0"
            }
        }
    }

    /** Returns the dose's recorded capture offset [ZoneId], falling back to [fallback] when unset. */
    fun captureZoneOr(fallback: ZoneId): ZoneId =
        utcOffsetSeconds?.let(ZoneOffset::ofTotalSeconds) ?: fallback

    /** Converts this persisted [DoseEvent] into a typed [PkDoseInput] for [PkEngine]. */
    fun toPkDoseInput(): PkDoseInput = PkDoseInput(
        id = id,
        compoundId = compoundId,
        quantity = DoseQuantity(doseAmount, doseUnit),
        takenAtEpochSec = takenAtEpochSec,
        route = route,
        formulation = formulation,
        fedState = fedState,
        doseUnknown = doseUnknown,
        overrideHalfLifeHours = overrideHalfLifeHours,
        scheduleId = scheduleId,
        utcOffsetSeconds = utcOffsetSeconds,
    )
}

internal data class PkCurvePoint(
    val epochSec: Long,
    val remainingMg: Double,
)

enum class CaffeineRiskTier(val label: String) {
    LOW("CLEAR"),
    MODERATE("CAUTION"),
    HIGH("DISRUPTIVE"),
}

data class CaffeineBedtimeAssessment(
    val residualMgAtBedtime: Double,
    val totalDailyMg: Double,
    val riskTier: CaffeineRiskTier,
    val hoursSinceLastDose: Double?,
    val summary: String,
)

/**
 * Extended Bateman 1-compartment caffeine bedtime assessment exposing systemic `A_central`,
 * unabsorbed GI depot `A_depot`, threshold clearance timestamp, and provenance tier.
 */
data class CaffeineBatemanAssessment(
    val base: CaffeineBedtimeAssessment,
    val depotMgAtBedtime: Double,
    val totalBodyMgAtBedtime: Double,
    val clearBelowCautionEpochSec: Long?,
    val hasUnknownDose: Boolean,
    val provenanceTier: PkProvenanceTier,
)

enum class MealTimingClass(val label: String) {
    OPTIMAL_FASTED("OPTIMAL FAST"),
    BORDERLINE("BORDERLINE"),
    LATE_MEAL("LATE MEAL"),
}

enum class MealTimingSource(val label: String) {
    FOOD_LOG("FOOD LOG"),
    MANUAL_OVERRIDE("MANUAL"),
}

data class ResolvedMealTiming(
    val lastMealEpochSec: Long,
    val source: MealTimingSource,
    val assessment: MealTimingAssessment,
)

data class MealTimingAssessment(
    val lastMealToBedtimeHours: Double,
    val classification: MealTimingClass,
    val countsAsConfounder: Boolean,
    val rhrNadirOffsetHours: Double?,
    val nadirDelayed: Boolean?,
    val summary: String,
)

/**
 * Compound half-life & active-window decay curves plus physiological meal-timing classification
 * relative to nocturnal resting heart rate (RHR) nadir.
 *
 * Existing methods preserve 100% backward compatibility with `:app` callers while new Bateman
 * 1-compartment helpers delegate directly to [com.noop.biohack.pk.PkEngine] and [com.noop.biohack.pk.PkSolver].
 */
object Pharmacokinetics {

    const val CAFFEINE_HALF_LIFE_HOURS: Double = 5.5
    internal const val CAFFEINE_CAUTION_BEDTIME_MG: Double = 50.0
    internal const val CAFFEINE_HIGH_RISK_BEDTIME_MG: Double = 100.0

    val CAFFEINE = CompoundPkProfile(
        id = "caffeine",
        name = "Caffeine",
        halfLifeHours = CAFFEINE_HALF_LIFE_HOURS,
        timeToPeakHours = 0.75,
        defaultDoseMg = 100.0,
        bedtimeCautionMg = CAFFEINE_CAUTION_BEDTIME_MG,
        bedtimeHighRiskMg = CAFFEINE_HIGH_RISK_BEDTIME_MG,
    )

    internal val L_THEANINE = CompoundPkProfile(
        id = "l_theanine",
        name = "L-Theanine",
        halfLifeHours = 1.1,
        timeToPeakHours = 0.75,
        defaultDoseMg = 200.0,
    )

    internal val MAGNESIUM_THREONATE = CompoundPkProfile(
        id = "magnesium_l_threonate",
        name = "Magnesium L-Threonate",
        halfLifeHours = 6.0,
        timeToPeakHours = 2.0,
        defaultDoseMg = 144.0,
    )

    internal val MELATONIN = CompoundPkProfile(
        id = "melatonin",
        name = "Melatonin",
        halfLifeHours = 0.75,
        timeToPeakHours = 0.5,
        defaultDoseMg = 0.3,
    )

    internal val CREATINE = CompoundPkProfile(
        id = "creatine",
        name = "Creatine Monohydrate",
        halfLifeHours = 3.0,
        timeToPeakHours = 1.5,
        defaultDoseMg = 5000.0,
    )

    internal val OMEGA_3 = CompoundPkProfile(
        id = "omega_3",
        name = "Omega-3 EPA/DHA",
        halfLifeHours = 12.0,
        timeToPeakHours = 4.0,
        defaultDoseMg = 2000.0,
    )

    internal val DEFAULT_CATALOG: List<CompoundPkProfile> = listOf(
        CAFFEINE,
        L_THEANINE,
        MAGNESIUM_THREONATE,
        CREATINE,
        OMEGA_3,
        MELATONIN,
    )

    /**
     * Exact instantaneous / IV first-order exponential decay: `doseMg * 0.5^(elapsedHours / halfLifeHours)`.
     * Returns `0.0` for timestamps prior to ingestion.
     */
    fun instantaneousDecayFromSingleDose(
        doseMg: Double,
        takenAtEpochSec: Long,
        targetEpochSec: Long,
        halfLifeHours: Double,
    ): Double {
        require(halfLifeHours > 0.0) { "halfLifeHours must be positive" }
        if (doseMg <= 0.0 || targetEpochSec < takenAtEpochSec) return 0.0
        val elapsedHours = (targetEpochSec - takenAtEpochSec) / 3600.0
        return doseMg * 0.5.pow(elapsedHours / halfLifeHours)
    }

    /** Legacy alias for [instantaneousDecayFromSingleDose]. */
    internal fun residualFromSingleDose(
        doseMg: Double,
        takenAtEpochSec: Long,
        targetEpochSec: Long,
        halfLifeHours: Double,
    ): Double = instantaneousDecayFromSingleDose(
        doseMg = doseMg,
        takenAtEpochSec = takenAtEpochSec,
        targetEpochSec = targetEpochSec,
        halfLifeHours = halfLifeHours,
    )

    /** Additive instantaneous residual mg across all doses of a given compound (or all provided doses). */
    internal fun residualMgAt(
        doses: List<DoseEvent>,
        targetEpochSec: Long,
        compoundIdFilter: String? = null,
    ): Double = doses
        .asSequence()
        .filter { !it.doseUnknown && it.halfLifeHours > 0.0 }
        .filter { compoundIdFilter == null || it.compoundId == compoundIdFilter }
        .sumOf { d ->
            instantaneousDecayFromSingleDose(
                doseMg = d.doseMg,
                takenAtEpochSec = d.takenAtEpochSec,
                targetEpochSec = targetEpochSec,
                halfLifeHours = d.overrideHalfLifeHours ?: d.halfLifeHours,
            )
        }

    /** Generates a sampled active-window decay curve between [startEpochSec] and [endEpochSec]. */
    internal fun decayCurve(
        doses: List<DoseEvent>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepMinutes: Int = 30,
        compoundIdFilter: String? = null,
    ): List<PkCurvePoint> {
        require(stepMinutes >= 1) { "stepMinutes must be >= 1" }
        if (endEpochSec < startEpochSec) return emptyList()
        val stepSec = stepMinutes * 60L
        val points = mutableListOf<PkCurvePoint>()
        var t = startEpochSec
        while (t <= endEpochSec) {
            points.add(PkCurvePoint(t, residualMgAt(doses, t, compoundIdFilter)))
            t += stepSec
        }
        if (points.lastOrNull()?.epochSec != endEpochSec) {
            points.add(PkCurvePoint(endEpochSec, residualMgAt(doses, endEpochSec, compoundIdFilter)))
        }
        return points
    }

    /**
     * Evaluates residual caffeine burden at planned [bedtimeEpochSec] using Goose's legacy
     * instantaneous 5.5 h half-life decay for full backward compatibility with existing `:app` callers.
     * New callers wanting oral absorption (`Tmax = 0.75 h`, `F = 0.99`, fed lag, clear-by timestamp)
     * should call [assessCaffeineAtBedtimeBateman].
     */
    fun assessCaffeineAtBedtime(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
        cautionThresholdMg: Double = CAFFEINE_CAUTION_BEDTIME_MG,
        highRiskThresholdMg: Double = CAFFEINE_HIGH_RISK_BEDTIME_MG,
    ): CaffeineBedtimeAssessment {
        val caffeineDoses = doses.filter {
            it.compoundId.equals("caffeine", ignoreCase = true) && it.takenAtEpochSec <= bedtimeEpochSec
        }
        val residual = residualMgAt(caffeineDoses, bedtimeEpochSec)
        val total = caffeineDoses.filter { !it.doseUnknown }.sumOf { it.doseMg }
        val lastDoseSec = caffeineDoses.maxOfOrNull { it.takenAtEpochSec }
        val hoursSinceLast = lastDoseSec?.let { (bedtimeEpochSec - it) / 3600.0 }
        return buildCaffeineAssessment(
            residual = residual,
            total = total,
            hoursSinceLast = hoursSinceLast,
            cautionThresholdMg = cautionThresholdMg,
            highRiskThresholdMg = highRiskThresholdMg,
        )
    }

    /**
     * Evaluates residual systemic caffeine `A_central(bedtime)` using the clean-room 1-compartment
     * Bateman oral absorption model (`Tmax = 0.75 h`, `t½ = 5.5 h` or optional personal `USER_OVERRIDE`,
     * `F = 0.99`, optional `CoreFood` meal-lag integration).
     */
    fun assessCaffeineAtBedtimeBateman(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
        mealEpochsSec: List<Long> = emptyList(),
        overrideHalfLifeHours: Double? = null,
        cautionThresholdMg: Double = CAFFEINE_CAUTION_BEDTIME_MG,
        highRiskThresholdMg: Double = CAFFEINE_HIGH_RISK_BEDTIME_MG,
    ): CaffeineBatemanAssessment {
        val caffeineEvents = doses.filter {
            it.compoundId.equals("caffeine", ignoreCase = true) && it.takenAtEpochSec <= bedtimeEpochSec
        }
        val baseSpec = if (overrideHalfLifeHours != null) {
            PkCompoundCatalog.CAFFEINE.withUserOverrideHalfLife(overrideHalfLifeHours)
        } else {
            PkCompoundCatalog.CAFFEINE
        }
        val inputs = caffeineEvents.map { ev ->
            val explicitOverride = ev.overrideHalfLifeHours
                ?: ev.halfLifeHours.takeIf { it > 0.0 && kotlin.math.abs(it - CAFFEINE_HALF_LIFE_HOURS) > 1e-6 }
            ev.toPkDoseInput().copy(
                overrideHalfLifeHours = overrideHalfLifeHours ?: explicitOverride,
            )
        }
        val resolved = inputs.mapNotNull { PkSolver.resolveDoseKinetics(baseSpec, it, mealEpochsSec) }
        val (centralAtBed, totalBodyAtBed) = PkSolver.evaluateSuperpositionAt(resolved, bedtimeEpochSec)
        val depotAtBed = (totalBodyAtBed - centralAtBed).coerceAtLeast(0.0)
        val clearBelowCaution = PkSolver.findClearBelowEpochSec(
            resolvedDoses = resolved,
            thresholdCanonical = cautionThresholdMg,
            referenceEpochSec = caffeineEvents.minOfOrNull { it.takenAtEpochSec } ?: bedtimeEpochSec,
        )
        val total = inputs.filter { !it.doseUnknown }.sumOf { it.quantity.toCanonical() }
        val lastDoseSec = caffeineEvents.maxOfOrNull { it.takenAtEpochSec }
        val hoursSinceLast = lastDoseSec?.let { (bedtimeEpochSec - it) / 3600.0 }
        val tier = if (overrideHalfLifeHours != null || resolved.any { it.dose.overrideHalfLifeHours != null }) {
            PkProvenanceTier.USER_OVERRIDE
        } else {
            baseSpec.provenance.sourceTier
        }
        val base = buildCaffeineAssessment(
            residual = centralAtBed,
            total = total,
            hoursSinceLast = hoursSinceLast,
            cautionThresholdMg = cautionThresholdMg,
            highRiskThresholdMg = highRiskThresholdMg,
        )
        return CaffeineBatemanAssessment(
            base = base,
            depotMgAtBedtime = depotAtBed,
            totalBodyMgAtBedtime = totalBodyAtBed,
            clearBelowCautionEpochSec = clearBelowCaution,
            hasUnknownDose = caffeineEvents.any { it.doseUnknown },
            provenanceTier = tier,
        )
    }

    private fun buildCaffeineAssessment(
        residual: Double,
        total: Double,
        hoursSinceLast: Double?,
        cautionThresholdMg: Double,
        highRiskThresholdMg: Double,
    ): CaffeineBedtimeAssessment {
        val tier = when {
            residual >= highRiskThresholdMg -> CaffeineRiskTier.HIGH
            residual >= cautionThresholdMg -> CaffeineRiskTier.MODERATE
            else -> CaffeineRiskTier.LOW
        }
        val summary = when (tier) {
            CaffeineRiskTier.LOW ->
                "${"%.0f".format(residual)} mg residual at bedtime · below sleep-architecture threshold"
            CaffeineRiskTier.MODERATE ->
                "${"%.0f".format(residual)} mg residual at bedtime · may blunt slow-wave deep sleep"
            CaffeineRiskTier.HIGH ->
                "${"%.0f".format(residual)} mg residual at bedtime · elevated adenosine blockade risk"
        }
        return CaffeineBedtimeAssessment(
            residualMgAtBedtime = residual,
            totalDailyMg = total,
            riskTier = tier,
            hoursSinceLastDose = hoursSinceLast,
            summary = summary,
        )
    }

    /**
     * Classifies last-meal-to-bedtime delta against autonomic digestion recovery and optional
     * nocturnal RHR nadir timing (hours after sleep onset; early nadir <= 4.0h indicates smooth
     * parasympathetic shift, delayed >= 4.5h flags late thermic/digestive load).
     */
    fun classifyMealTiming(
        lastMealEpochSec: Long,
        bedtimeEpochSec: Long,
        rhrNadirOffsetHours: Double? = null,
    ): MealTimingAssessment {
        val deltaHours = (bedtimeEpochSec - lastMealEpochSec) / 3600.0
        val classification = when {
            deltaHours >= 3.0 -> MealTimingClass.OPTIMAL_FASTED
            deltaHours >= 2.0 -> MealTimingClass.BORDERLINE
            else -> MealTimingClass.LATE_MEAL
        }
        val nadirDelayed = rhrNadirOffsetHours?.let { it >= 4.5 }
        val countsAsConfounder = classification == MealTimingClass.LATE_MEAL
        val deltaStr = String.format(java.util.Locale.US, "%.1fh", deltaHours.coerceAtLeast(0.0))
        val summary = when {
            classification == MealTimingClass.LATE_MEAL && nadirDelayed == true ->
                "$deltaStr pre-bed meal coincided with delayed RHR nadir (${"%.1f".format(rhrNadirOffsetHours)}h post-onset)."
            classification == MealTimingClass.LATE_MEAL ->
                "$deltaStr pre-bed (<2h) · digestive load elevates early-night RHR (confounder flagged)."
            classification == MealTimingClass.BORDERLINE ->
                "$deltaStr pre-bed (2–3h) · moderate digestion buffer before sleep onset."
            rhrNadirOffsetHours != null && nadirDelayed == false ->
                "$deltaStr fasted pre-bed · aligned with early RHR nadir (${"%.1f".format(rhrNadirOffsetHours)}h post-onset)."
            else ->
                "$deltaStr fasted pre-bed (>=3h) · optimal window for early nocturnal RHR nadir."
        }
        return MealTimingAssessment(
            lastMealToBedtimeHours = deltaHours,
            classification = classification,
            countsAsConfounder = countsAsConfounder,
            rhrNadirOffsetHours = rhrNadirOffsetHours,
            nadirDelayed = nadirDelayed,
            summary = summary,
        )
    }

    /**
     * Resolves the effective last-meal timestamp for [classifyMealTiming]:
     * uses [manualOverrideEpochSec] when explicitly set, otherwise auto-populates from
     * [foodLogLastMealEpochSec] (from `CoreFood.day(dayKey)`). Returns `null` if neither is logged.
     */
    fun resolveMealTiming(
        foodLogLastMealEpochSec: Long?,
        manualOverrideEpochSec: Long?,
        bedtimeEpochSec: Long,
        rhrNadirOffsetHours: Double? = null,
    ): ResolvedMealTiming? {
        val manual = manualOverrideEpochSec?.takeIf { it > 0L }
        val food = foodLogLastMealEpochSec?.takeIf { it > 0L }
        val (effectiveSec, source) = when {
            manual != null -> manual to MealTimingSource.MANUAL_OVERRIDE
            food != null -> food to MealTimingSource.FOOD_LOG
            else -> return null
        }
        return ResolvedMealTiming(
            lastMealEpochSec = effectiveSec,
            source = source,
            assessment = classifyMealTiming(
                lastMealEpochSec = effectiveSec,
                bedtimeEpochSec = bedtimeEpochSec,
                rhrNadirOffsetHours = rhrNadirOffsetHours,
            ),
        )
    }
}
