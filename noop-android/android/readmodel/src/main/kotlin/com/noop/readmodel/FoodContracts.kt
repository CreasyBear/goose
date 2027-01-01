package com.noop.readmodel

public enum class MealAction { remove, repeatMeal, copy, recipe }

public enum class PageAction {
    selectDay,
    selectItem,
    selectWindow,
    selectHour,
    openTimeline,
    openSleep,
    openMealDetail,
    openQuickNote,
    edit,
    save,
    retry,
    cancel,
    confirm,
    delete,
    undo,
    restore,
    revoke,
    requestPermission,
    start,
    pause,
    seek,
    compare,
    rotate,
    dismiss,
    back,
}

public enum class PagePhase {
    loading,
    ready,
    empty,
    sparse,
    unavailable,
    denied,
    stale,
    failed,
    partialCommit,
}

public data class PageStatus(
    val generation: Long,
    val phase: PagePhase,
    val failureCode: String? = null,
    val retryAllowed: Boolean = false,
    val commitId: String? = null,
)

public data class FoodMealSummary(
    val id: String,
    val title: String,
    val epochSec: Long,
    val kcal: Double,
    val proteinG: Double? = null,
    val carbsG: Double? = null,
    val fatG: Double? = null,
    val slot: String? = null,
)

/** Shared ordinate for chart values and numeric ticks. No minimum bar height. */
public class FoodKcalScale(vararg series: List<Double?>) {
    private val maximum = series.asSequence().flatten().filterNotNull().filter { it.isFinite() && it > 0 }.maxOrNull()
    private val step = when {
        maximum == null -> 1.0
        maximum < 200 -> 20.0
        maximum <= 2000 -> 200.0
        else -> 500.0
    }
    private val top = maximum?.let { kotlin.math.ceil(it / step) * step }
    val ticks: List<Double> = top?.let { listOf(0.0, it / 2, it) }.orEmpty()
    fun fraction(kcal: Double): Float = top?.let { (kcal / it).toFloat().coerceIn(0f, 1f) } ?: 0f
}

/** Native cumulative energy. estimatedGap describes the segment ending at this point. */
public data class FoodBurnPoint(val epochSec: Long, val kcal: Double, val estimatedGap: Boolean)

public data class FoodEnergyTimeline(
    val dayStartSec: Long,
    val dayEndSec: Long,
    val cutoffSec: Long?,
    val bedtimeSec: Long?,
    val totalKcal: Double?,
    val coveredSec: Long?,
    val coveredKcal: Double?,
    val uncoveredBasalKcal: Double?,
    val elapsedCoverage: Double?,
    val rateKcalPerHour: Double?,
    val points: List<FoodBurnPoint>,
    val confidenceLabel: String? = null,
) {
    val nowSec: Long? get() = cutoffSec?.takeIf { it in dayStartSec until dayEndSec }

    fun fraction(epochSec: Long): Float? {
        if (dayEndSec <= dayStartSec || epochSec !in dayStartSec..dayEndSec) return null
        return (epochSec - dayStartSec).toFloat() / (dayEndSec - dayStartSec)
    }
}

public data class FoodDayRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val fromSec: Long,
    val throughSec: Long,
    val bedtimeSec: Long? = null,
)

public data class FoodDayProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealIds: List<String>,
    val energyKcal: Double?,
    val proteinG: Double?,
    val goalKcal: Double?,
    val mealTimesSec: List<Long?>,
    val fedState: List<Double?>,
    val traceEpochSec: List<Long>,
    val eatenKcal: List<Double?>,
    val burnedKcal: List<Double?>,
    val complete: Boolean,
    val undoTokens: List<String>,
    val meals: List<FoodMealSummary> = emptyList(),
    val timeline: FoodEnergyTimeline? = null,
    val hasDietPlan: Boolean = false,
)

public data class FoodDayState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealIds: List<String>,
    val energyKcal: Double?,
    val proteinG: Double?,
    val goalKcal: Double?,
    val mealTimesSec: List<Long?>,
    val fedState: List<Double?>,
    val traceEpochSec: List<Long>,
    val eatenKcal: List<Double?>,
    val burnedKcal: List<Double?>,
    val complete: Boolean,
    val undoTokens: List<String>,
    val meals: List<FoodMealSummary> = emptyList(),
    val timeline: FoodEnergyTimeline? = null,
    val hasDietPlan: Boolean = false,
) {
    val latestMealEpochSec: Long?
        get() = meals.maxOfOrNull { it.epochSec } ?: mealTimesSec.filterNotNull().maxOrNull()

    val hasLoggedMeals: Boolean
        get() = mealIds.isNotEmpty() || meals.isNotEmpty() || (energyKcal ?: 0.0) > 0.0

    val totalKcal: Double
        get() = energyKcal ?: meals.sumOf { it.kcal }
}

public data class FoodDayIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class FoodCaptureRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val entryId: String?,
    val consent: Boolean,
    val selectedEpochSec: Long?,
    val query: String?,
    val stagedLineIds: List<String>,
)

public data class FoodCaptureProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val draftId: String?,
    val barcode: String?,
    val requiresConsent: Boolean,
    val canSubmit: Boolean,
    val rankedIds: List<String>,
    val portionsG: List<Double?>,
    val sources: List<String>,
    val warnings: List<String>,
)

public data class FoodCaptureState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val draftId: String?,
    val barcode: String?,
    val requiresConsent: Boolean,
    val canSubmit: Boolean,
    val rankedIds: List<String>,
    val portionsG: List<Double?>,
    val sources: List<String>,
    val warnings: List<String>,
)

public data class FoodCaptureIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class FoodCommitRequest(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val draftId: String,
    val lineIds: List<String>,
    val selectedEpochSec: Long?,
)

public data class MealReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val mealId: String?,
    val pendingDoseId: String?,
)

public data class QuickNoteRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val draftId: String?,
    val captureEpochSec: Long,
    val text: String?,
    val attachmentId: String?,
)

public data class QuickNoteProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val draftId: String?,
    val note: String,
    val canSubmit: Boolean,
    val itemIds: List<String>,
    val itemKinds: List<String>,
    val evidenceLabels: List<String>,
    val unrecognised: List<String> = emptyList(),
)

public data class QuickNoteState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val draftId: String?,
    val note: String,
    val canSubmit: Boolean,
    val itemIds: List<String>,
    val itemKinds: List<String>,
    val evidenceLabels: List<String>,
    val unrecognised: List<String> = emptyList(),
    val editable: Boolean = true,
)

public data class QuickNoteIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
    val reviewedItemIds: List<String> = emptyList(),
)

public data class NoteCommitRequest(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val draftId: String,
    val confirmedItemIds: List<String>,
)

public data class NoteReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val actionReceiptIds: List<String>,
)

public data class MealEditRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val mealId: String,
    val expectedRevision: Long,
    val grams: Double?,
    val kcal: Double?,
    val proteinG: Double?,
    val fatG: Double?,
    val carbsG: Double?,
    val instantSec: Long?,
    val slotId: String?,
)

public data class MealEditProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealId: String,
    val revision: Long,
    val title: String,
    val kcal: Double?,
    val fieldErrors: List<String>,
)

public data class MealEditState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealId: String,
    val revision: Long,
    val title: String,
    val kcal: Double?,
    val fieldErrors: List<String>,
)

public data class MealEditIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class VersionedMealChange(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val mealId: String,
    val draftId: String,
)

public data class MealEditReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val previousVersion: Long,
    val updatedVersion: Long,
    val mirrored: Boolean,
)

public data class MealDetailRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val mealId: String,
    val itemId: String?,
)

public data class MealDetailProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealId: String,
    val title: String,
    val kcal: Double?,
    val proteinG: Double?,
    val entryIds: List<String>,
    val historyIds: List<String>,
    val channels: List<Double?>,
    val capabilities: List<String>,
)

public data class MealDetailState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val mealId: String,
    val title: String,
    val kcal: Double?,
    val proteinG: Double?,
    val entryIds: List<String>,
    val historyIds: List<String>,
    val channels: List<Double?>,
    val capabilities: List<String>,
)

public data class MealDetailIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class MealActionRequest(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val mealId: String,
    val action: MealAction,
    val targetDayISO: String?,
)

public data class MealActionReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val resultId: String?,
)

public data class FoodWeekRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val calendarWeek: Boolean,
)

public data class FoodWeekProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val days: List<String>,
    val kcal: List<Double?>,
    val measuredDays: Int,
    val meanKcal: Double?,
    val burnKcal: List<Double?>,
    val targetsKcal: List<Double?>,
    val complete: List<Boolean>,
    val openDayISO: String? = null,
    val cutoffSec: Long? = null,
    val hasDietPlan: Boolean = false,
)

public data class FoodWeekState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val days: List<String>,
    val kcal: List<Double?>,
    val measuredDays: Int,
    val meanKcal: Double?,
    val burnKcal: List<Double?>,
    val targetsKcal: List<Double?>,
    val complete: List<Boolean>,
    val calendarWeek: Boolean? = null,
    val openDayISO: String? = null,
    val cutoffSec: Long? = null,
    val hasDietPlan: Boolean = false,
) {
    /** A net is defined only over dates with both intake and burn. */
    private val pairs = days.indices.mapNotNull { i ->
        val intake = kcal.getOrNull(i) ?: return@mapNotNull null
        val burn = burnKcal.getOrNull(i) ?: return@mapNotNull null
        intake to burn
    }
    val pairedCount: Int get() = pairs.size
    val meanPairedIntake: Double? = pairs.takeIf { it.isNotEmpty() }?.map { it.first }?.average()
    val meanPairedBurn: Double? = pairs.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
    val meanPairedNet: Double? = pairs.takeIf { it.isNotEmpty() }?.map { it.first - it.second }?.average()
}

public data class FoodWeekIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class FoodEnergyRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val profileId: String,
    val comparisonDayISO: String?,
    val bedtimeSec: Long? = null,
)

public data class FoodEnergyProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val consumedKcal: Double?,
    val expendedKcal: Double?,
    val balanceKcal: Double?,
    val rate: Double?,
    val measuredKcal: Double?,
    val predictedKcal: Double?,
    val coverage: Double?,
    val assumptions: List<String>,
    val bands: List<String>,
    /** Fraction of this biological day covered by rate points, independent of plan history. */
    val dayCoverage: Double? = null,
    val traceEpochSec: List<Long> = emptyList(),
    val eatenKcal: List<Double?> = emptyList(),
    val burnedKcal: List<Double?> = emptyList(),
    val timeline: FoodEnergyTimeline? = null,
    val formulaTdeeKcal: Double? = null,
    val sourceLabel: String? = null,
    val hasDietPlan: Boolean = false,
)

public enum class FoodEnergyWindow(public val id: String, public val days: Int) {
    Day("day", 1), Week("7d", 7), Month("30d", 30),
}

public data class FoodEnergyState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val consumedKcal: Double?,
    val expendedKcal: Double?,
    val balanceKcal: Double?,
    val rate: Double?,
    val measuredKcal: Double?,
    val predictedKcal: Double?,
    val coverage: Double?,
    val assumptions: List<String>,
    val bands: List<String>,
    val traceEpochSec: List<Long> = emptyList(),
    val eatenKcal: List<Double?> = emptyList(),
    val burnedKcal: List<Double?> = emptyList(),
    val timeline: FoodEnergyTimeline? = null,
    val formulaTdeeKcal: Double? = null,
    val sourceLabel: String? = null,
    val hasDietPlan: Boolean = false,
    val window: FoodEnergyWindow = FoodEnergyWindow.Day,
    val history: FoodWeekState? = null,
)

public data class FoodEnergyIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class DietPlanRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val personId: String,
    val planRevision: Long,
    val burnBasis: String,
    val trainingDays: List<String>,
)

public data class DietPlanProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val revision: Long,
    val targetKcal: Double?,
    val changePending: Boolean,
    val advice: List<String>,
    val trainingGoals: List<Double?>,
    val weighInsKg: List<Double>,
    val weeklyChangeKg: Double?,
)

public data class DietPlanState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val revision: Long,
    val targetKcal: Double?,
    val changePending: Boolean,
    val advice: List<String>,
    val trainingGoals: List<Double?>,
    val weighInsKg: List<Double>,
    val weeklyChangeKg: Double?,
)

public data class DietPlanIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class PlanChange(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val draftId: String,
    val burnRevision: Long,
)

public data class DietPlanReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val burnRevision: Long,
)

public data class DietQualityRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val sexCode: String?,
    val scoreKey: String,
    val nutrientDays: Int,
)

/** FoodScore.Component identifiers in the order used by the seven-day index. */
public enum class DietComponent(public val isLimit: Boolean = false) {
    vegetables, fruit, wholeGrains, sugaryDrinks(true), nutsLegumes, redMeat(true),
    fishOmega3, polyFats, sodium(true), alcohol(true),
}

public enum class ScoreGap { tooFewDays, missingInputs, unavailable }

public data class DietScorePart(
    val component: DietComponent,
    val points: Double?,
    val amountPerDay: Double?,
    val gap: ScoreGap? = null,
    val partial: Boolean = false,
)

public data class DietNutrient(
    val id: String,
    val value: Double?,
    val coverage: Double?,
    val reference: Double?,
    val referenceKind: String? = null,
    val referenceSource: String? = null,
    val estimatedShare: Double? = null,
    val modelShare: Double? = null,
    val known: Boolean = value != null,
    val partial: Boolean = false,
)

public data class DietQualityProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val daysMeasured: Int,
    val ahei: Double?,
    val usesDefaults: Boolean,
    val parts: List<DietScorePart>,
    val processedShare: Double?,
    val nutrients: List<DietNutrient>,
    val nutrientLoggedDays: Int,
    val weekNeeded: Int,
    val today: Boolean,
) {
    public val components: List<Double?> get() = parts.map { it.points }
    public val nutrientIds: List<String> get() = nutrients.map { it.id }
    public val averages: List<Double?> get() = nutrients.map { it.value }
    public val references: List<Double?> get() = nutrients.map { it.reference }
}

public data class DietQualityState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val daysMeasured: Int,
    val ahei: Double?,
    val parts: List<DietScorePart>,
    val processedShare: Double?,
    val nutrients: List<DietNutrient>,
    val nutrientLoggedDays: Int,
    val weekNeeded: Int,
    val today: Boolean,
    val usesDefaults: Boolean = false,
)

public data class DietQualityIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class FoodSettingsRequest(
    val generation: Long,
    val sessionId: String,
    val sourceRevision: Long,
    val nowSec: Long,
    val dayISO: String,
    val zoneID: String,
    val localeId: String,
    val capabilities: List<String>,
    val granted: List<Boolean>,
)

public data class FoodSettingsProjection(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val consent: Boolean,
    val metric: Boolean,
    val revision: Long,
    val packCounts: List<Int>,
    val countries: List<String>,
    val pinnedNutrients: List<String>,
    val online: Boolean,
    val estimates: Boolean,
    val writeBack: Boolean,
)

public data class FoodSettingsState(
    val generation: Long,
    val sourceRevision: Long,
    val dayISO: String,
    val zoneID: String,
    val source: String?,
    val missingReasons: List<String>,
    val consent: Boolean,
    val metric: Boolean,
    val revision: Long,
    val packCounts: List<Int>,
    val countries: List<String>,
    val pinnedNutrients: List<String>,
    val online: Boolean,
    val estimates: Boolean,
    val writeBack: Boolean,
)

public data class FoodSettingsIntent(
    val action: PageAction,
    val generation: Long,
    val dayISO: String? = null,
    val entityId: String? = null,
    val selectedEpochSec: Long? = null,
    val draftId: String? = null,
    val operationId: String? = null,
)

public data class FoodSettingChange(
    val sessionId: String,
    val generation: Long,
    val dayISO: String,
    val zoneID: String,
    val operationId: String,
    val expectedRevision: Long,
    val draftId: String,
)

public data class FoodSettingReceipt(
    val generation: Long,
    val operationId: String,
    val revision: Long,
    val undoToken: String?,
    val settingId: String,
)
