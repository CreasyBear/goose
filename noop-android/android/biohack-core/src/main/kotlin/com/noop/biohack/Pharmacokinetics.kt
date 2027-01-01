package com.noop.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * First-order pharmacokinetic reference profile for a supplement, nootropic, or stimulant.
 * Retained for 100% source compatibility with existing callers; new callers should prefer
 * [com.noop.biohack.pk.PkCompoundSpec] and [com.noop.biohack.pk.ClinicalCatalog].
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

/** What the columns of a dose's row still say, when the rest of the row cannot be read (Swift `UnreadableDose`). */
data class UnreadableDose(val amount: Double? = null, val unit: String? = null)

/** Whether a stored dose carried an explicit known route, omitted the key, or held an unknown code (Swift `DoseRouteOrigin`). */
sealed interface DoseRouteOrigin {
    val recordedRoute: Route?

    data class Recorded(val route: Route) : DoseRouteOrigin {
        override val recordedRoute: Route get() = route
    }

    data object Omitted : DoseRouteOrigin {
        override val recordedRoute: Route? get() = null
    }

    data class Unrecognized(val rawCode: String) : DoseRouteOrigin {
        override val recordedRoute: Route? get() = null
    }
}

/** Stands where the amount of a dose would, when its row cannot be read (Swift `DoseEvent.unreadableText`). */
const val DOSE_CANNOT_BE_READ = "cannot be read"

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
    val injectionSite: String? = null,
    val injectionSiteSource: String? = null,
    val lotId: String? = null,
    val presetId: String? = null,
    val programId: String? = null,
    val scheduleStepIndex: Int? = null,
    /**
     * Set when the dose's row is there and cannot be read (Swift `DoseEvent.unreadable`). [doseUnknown] is true then as well, so
     * no level and no sum takes it. The core refuses to change or delete it.
     */
    val unreadable: UnreadableDose? = null,
    /**
     * Non-null only when the stored payload omitted `"route"` or carried an unknown route code. Null means [route] was recorded,
     * keeping `.copy(route = ...)` synchronized on recorded-route instances.
     */
    val routeOriginOverride: DoseRouteOrigin? = null,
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

    val routeOrigin: DoseRouteOrigin
        get() = if (routeOriginOverride != null && route == Route.ORAL) routeOriginOverride else DoseRouteOrigin.Recorded(route)

    val recordedRoute: Route? get() = routeOrigin.recordedRoute

    fun withRecordedRoute(newRoute: Route): DoseEvent = copy(route = newRoute, routeOriginOverride = null)

    fun withRouteOrigin(origin: DoseRouteOrigin): DoseEvent = when (origin) {
        is DoseRouteOrigin.Recorded -> withRecordedRoute(origin.route)
        else -> copy(route = Route.ORAL, routeOriginOverride = origin)
    }

    /** Returns the dose's recorded capture offset [ZoneId], falling back to [fallback] when unset. */
    fun captureZoneOr(fallback: ZoneId): ZoneId =
        utcOffsetSeconds?.let(ZoneOffset::ofTotalSeconds) ?: fallback

    /**
     * The mass a dose typed in mL held, worked out from the strength of its own vial when it was saved (Swift `DoseEvent.heldMg`). Null for a
     * dose in any other unit, and when no vial says how strong it was.
     */
    val heldMg: Double? get() = doseMg.takeIf { doseUnit.family == UnitFamily.VOLUME && lotId != null && !doseUnknown && it > 0.0 }

    /** Converts this persisted [DoseEvent] into a typed [PkDoseInput]. */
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
        isUnreadable = unreadable != null,
        heldMg = heldMg,
        isRouteUnrecorded = recordedRoute == null,
    )
}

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
 * Shared compound reference defaults and physiological meal-timing classification relative to
 * nocturnal resting heart rate (RHR) nadir.
 *
 * Pharmacokinetic level arithmetic is owned exclusively by the Swift core (`CorePk` / `CoreBiohack`, ADR-002).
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
