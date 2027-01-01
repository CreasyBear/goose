package com.noop.readmodel

import java.time.LocalDate

/** Units and nullability are retained even when a dose or a strength is not known. */
enum class SupplyUnit { MCG, MG, G, ML, IU }

data class SupplyCompound(val id: String, val name: String, val halfLifeHours: Double?)
data class SupplyCatalog(val compounds: List<SupplyCompound>, val deleted: Set<String>)

data class InventoryVial(
    val id: String, val compoundId: String, val presetId: String?, val label: String,
    val initialAmount: Double, val remainingAmount: Double, val unitLabel: String,
    val diluentMl: Double?, val reconstitutedAtEpochSec: Long?, val isActiveDraw: Boolean,
    val closedAtEpochSec: Long?, val lastDayIso: String?, val note: String?,
)

data class VialStrength(val perMl: Double, val unit: SupplyUnit)
data class VialDraw(
    val units: Double, val milliliters: Double, val concentrationMgPerMl: Double?,
    val strength: VialStrength?, val lotId: String, val lotLabel: String,
)
data class VialProgram(
    val scheduleId: String, val programId: String?, val doseAmount: Double, val doseUnit: SupplyUnit, val draw: VialDraw?,
)
data class DosesLeft(val count: Int, val limit: String, val useByIso: String?)
data class VialStatus(
    val lotId: String, val strength: VialStrength?, val doseAmount: Double?, val doseUnit: SupplyUnit?,
    val draw: VialDraw?, val dosesLeft: DosesLeft?, val programs: List<VialProgram>?,
)

sealed interface SupplyState

data class VialListState(
    val lots: List<InventoryVial>, val supplies: Map<String, VialStatus>,
    val expired: Set<String>, val low: Set<String>, val open: List<String>,
    val catalog: SupplyCatalog, val recipes: Int, val now: Long,
) : SupplyState

data class CompoundLibraryState(
    val compounds: List<SupplyCompound>, val overrides: Map<String, Double>,
    val lastTaken: Map<String, Long>, val vials: Map<String, List<String>>,
) : SupplyState

data class ProgramChoice(val id: String, val title: String, val isProgram: Boolean)
data class DoseShare(val taken: Int, val due: Int, val percent: Double?)
data class AdherenceDay(
    val dayIso: String, val stateCode: String, val dueCount: Int, val takenCount: Int,
    val lateCount: Int = 0, val skippedCount: Int = 0, val openCount: Int = 0,
) {
    val missed: Int get() = maxOf(0, dueCount - takenCount - skippedCount - openCount)
}

enum class CalendarResult { taken, takenLate, skipped, missed, due, comingUp }
data class CalendarSlot(
    val slotKey: String, val scheduleId: String, val programId: String?, val compoundId: String,
    val day: LocalDate, val dueAtSec: Long, val amount: Double, val unit: SupplyUnit,
    val result: CalendarResult, val doseId: String?,
)
data class CalendarDose(
    val id: String, val compoundId: String, val takenAtEpochSec: Long, val day: LocalDate,
    val amount: Double?, val unit: SupplyUnit?, val injectionSite: String?, val utcOffsetSeconds: Int?,
)
data class CalendarDetails(
    val programs: List<ProgramChoice>, val slots: List<CalendarSlot>, val doses: List<CalendarDose>,
    val unreadable: List<String>,
)
data class CalendarState(
    val days: List<AdherenceDay>, val month: DoseShare?, val last7: DoseShare?, val last28: DoseShare?,
    val details: CalendarDetails, val catalog: SupplyCatalog, val only: ProgramChoice?,
) : SupplyState {
    /** A late dose fills the day it was due. Only the unfiltered calendar also lists unscheduled doses. */
    fun extraDoses(day: LocalDate): List<CalendarDose> {
        if (only != null) return emptyList()
        val filled = details.slots.mapNotNullTo(hashSetOf()) { it.doseId }
        return details.doses.filter { it.day == day && it.id !in filled }
            .sortedWith(compareByDescending<CalendarDose> { it.takenAtEpochSec }.thenByDescending { it.id })
    }
}

enum class RecipeProblem { compoundGone, unitDoesNotFit, onlyVialExpired }
data class RecipeItem(
    val compoundId: String, val doseAmount: Double, val doseUnit: SupplyUnit, val route: String,
    val formulation: String, val presetId: String?, val timingOffsetMinutes: Int, val sitePolicy: String?,
)
data class RecipeDose(
    val index: Int, val compoundId: String, val compoundName: String?, val amount: Double,
    val unit: SupplyUnit, val route: String, val formulation: String, val presetId: String?, val problem: RecipeProblem?,
)
data class RecipeState(
    val id: String, val name: String, val signature: String, val timingLabel: String, val defaultHourMin: Int?,
    val active: Boolean, val pinned: Boolean, val items: List<RecipeItem>, val goneCompoundIds: List<String>,
    val compoundNames: Map<String, String>, val doses: List<RecipeDose>,
)
data class RecipesState(val recipes: List<RecipeState>, val catalog: SupplyCatalog, val programsRunning: Int) : SupplyState

enum class DoseOrigin { Program, Own, Saved, None }
enum class VialQuestion { None, FarStrength, AmountIsWhatIsLeft }
enum class MissingVialField { Compound, Amount, Water, Dose }
data class VialAssessment(
    val name: String, val nameTakenBy: String?, val compoundId: String?, val unit: SupplyUnit,
    val amount: Double?, val left: Double?, val drawn: Double, val leftBefore: Double?, val leastAmount: Double?,
    val strengthPerMl: Double?, val doseAmount: Double?, val doseUnit: SupplyUnit?, val doseFrom: DoseOrigin,
    val programScheduleId: String?, val programId: String?, val programStepLabel: String?, val programCount: Int,
    val drawUnits: Double?, val drawMl: Double?, val dosesLeft: Int?, val dosesLeftLimit: String?,
    val dosesLeftUseByIso: String?, val mixedDayIso: String?, val lastDayIso: String?, val useWithinDays: Int,
    val compareVialId: String?, val compareName: String?, val compareStrengthPerMl: Double?,
    val compareUnitsPerDose: Double?, val ask: VialQuestion, val missing: List<MissingVialField>,
)
data class VialDraftState(val now: VialAssessment, val before: VialAssessment?, val other: VialAssessment?) : SupplyState
