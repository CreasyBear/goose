package com.noop.ui.today

import com.noop.biohack.Pk24hSnapshot
import com.noop.ui.goose.ChartWindow
import com.noop.ui.goose.ExclusionReason
import com.noop.ui.designsystem.PkLuminanceStripModel
import com.noop.ui.goose.YAxisDomain

internal const val UNIFIED_LEFT_GUTTER_DP = 34f
internal const val UNIFIED_RIGHT_GUTTER_DP = 34f
internal const val UNIFIED_UPPER_HEIGHT_DP = 164f
internal const val UNIFIED_COMPACT_UPPER_HEIGHT_DP = 100f
internal const val UNIFIED_SEAM_HEIGHT_DP = 4f
internal const val UNIFIED_LOWER_HEIGHT_DP = 26f
internal const val UNIFIED_CROWN_HEIGHT_DP = 6f
internal const val UNIFIED_PK_STRIP_HEIGHT_DP = 8f
internal const val UNIFIED_MEAL_STRIP_HEIGHT_DP = 10f
internal const val UNIFIED_RAIL_ROW_GAP_DP = 1f
internal const val UNIFIED_CLOCK_STRIP_HEIGHT_DP = 16f

/** Meals taken strictly less than 3 hours (`10,800s`) before sleep onset flag copper (`signalWarning`). */
internal const val UNIFIED_PRE_BED_MEAL_WINDOW_SEC = 3L * 3_600L
internal const val UNIFIED_MEAL_ENERGY_SCALE_KCAL = 1_200.0
internal const val UNIFIED_MEAL_HUD_MATCH_WINDOW_SEC = 3_600L

/** Secondary axis lens selector for the 24h physiological profile (`<= 2` Y-axes). */
enum class UnifiedDayLens(val label: String) {
    STRESS("Stress"),
    BURN("Burn"),
}

/** Calm top depot summary for active weekly GLP-1 / long-acting depots (never a fake intraday wave). */
data class UnifiedWeeklyDepotCrown(
    val compoundId: String,
    val label: String,
    val postDoseDay: Int,
    val isPeakWindow: Boolean,
)

/** Proportional meal energy marker along the 24h day window. */
data class UnifiedMealStem(
    val startEpochSec: Long,
    val xFraction: Float,
    val kcal: Double,
    val heightFraction: Float,
    val mealLabel: String,
    val isPreBedLate: Boolean,
)

/** Overnight lowest-HR anchor on the measured HR trace. */
data class UnifiedNadirPoint(
    val timestampS: Long,
    val xFraction: Float,
    val bpm: Double,
    val offsetHours: Double,
)

/** Intraday energy expenditure curve (`kcal/min`) for the `Burn` lens. */
data class UnifiedBurnSeries(
    val points: List<Pair<Float, Double>>,
    val epochPoints: List<Pair<Long, Double>>,
    val domain: YAxisDomain,
    val yTicks: List<Double>,
    val peakKcalPerMin: Double,
)

/** Unified prepared 24h profile backing Today's compact strip, Day Clock, and Food/Energy. */
internal data class PreparedUnifiedDayProfile(
    val dayChart: PreparedDayData,
    val pkSnapshot: Pk24hSnapshot?,
    val pkStrip: PkLuminanceStripModel?,
    val ethanolDisclaimer: String?,
    val hasUnknownDose: Boolean,
    val weeklyDepot: UnifiedWeeklyDepotCrown?,
    val meals: List<UnifiedMealStem>,
    val burnSeries: UnifiedBurnSeries?,
    val nadirPoint: UnifiedNadirPoint?,
    val hasLowerRail: Boolean,
    val lowerRailHeightDp: Float,
    val seamHeightDp: Float,
    val totalCanvasHeightDp: Float,
    /** Every modelled compound with its dose marks on the chart's own window; null when nothing was dosed. */
    val onBoard: OnBoardModel? = null,
)

/** Single synchronized scrub readout combining timestamp, HR, active lens, active compounds, and nearby meal. */
data class UnifiedDayScrubReadout(
    val timestampS: Long,
    val timeText: String,
    val xFraction: Float,
    val activeLens: UnifiedDayLens,
    val hrBpm: Double?,
    val stressLevel: Double?,
    val stressMaskReason: ExclusionReason?,
    val burnKcalPerMin: Double?,
    val pkSummary: String?,
    val nearbyMeal: UnifiedMealStem?,
    val activeWindow: ChartWindow?,
    val isGapOnly: Boolean,
    val hudPrimaryLabel: String,
    val hudContextLabel: String,
    val hudValueText: String,
    val hudDeltaTag: String,
    val formattedSummaryLine: String,
)

/** Vertical pixel allocation kept for pure layout math callers. */
data class UnifiedVerticalDimensions(
    val topPadPx: Float,
    val upperHeightPx: Float,
    val seamHeightPx: Float,
    val lowerHeightPx: Float,
    val crownHeightPx: Float,
    val pkStripHeightPx: Float,
    val mealStripHeightPx: Float,
    val rowGapPx: Float,
)
