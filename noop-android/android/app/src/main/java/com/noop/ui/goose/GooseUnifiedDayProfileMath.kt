package com.noop.ui.goose

import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// =============================================================================
// UNIFIED 24H DAILY PROFILE — PURE JVM MODELS & MATH (ZERO COMPOSE IMPORTS)
// =============================================================================

internal const val UNIFIED_LEFT_GUTTER_DP = 34f
internal const val UNIFIED_RIGHT_GUTTER_DP = 34f
internal const val UNIFIED_UPPER_HEIGHT_DP = 164f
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

/** Right Y-axis 1-tap lens selector for the upper Physiological Response Stage (`<= 2` Y-axes). */
enum class UnifiedDayLens(val label: String) {
    STRESS("STRESS"),
    BURN("BURN"),
}

/** Calm `6dp` top crown strip for active weekly GLP-1 / long-acting depots (never a fake intraday wave). */
data class UnifiedWeeklyDepotCrown(
    val compoundId: String,
    val label: String,
    val colorRole: PkSeriesColorRole,
    val postDoseDay: Int,
    val isPeakWindow: Boolean,
)

/** Proportional meal energy stem rendered along the `10dp` lower baseline. */
data class UnifiedMealStem(
    val startEpochSec: Long,
    val xFraction: Float,
    val kcal: Double,
    val heightFraction: Float,
    val mealLabel: String,
    val isPreBedLate: Boolean,
)

/** Nocturnal RHR Nadir hollow ring anchor stamped directly on the measured HR trace. */
data class UnifiedNadirPoint(
    val timestampS: Long,
    val xFraction: Float,
    val bpm: Double,
    val offsetHours: Double,
)

/** Intraday energy expenditure curve (`kcal/min`) for the `BURN` lens. */
data class UnifiedBurnSeries(
    val points: List<Pair<Float, Double>>,
    val epochPoints: List<Pair<Long, Double>>,
    val domain: YAxisDomain,
    val yTicks: List<Double>,
    val peakKcalPerMin: Double,
)

/** Unified prepared 24h profile backing the day timeline and energy chart. */
internal data class PreparedUnifiedDayProfile(
    val dayChart: GooseDayChartMath.PreparedDayChart,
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
)

/** Single synchronized crosshair scrub readout combining timestamp, HR, active lens, PK, and nearby meal. */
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

/** Vertical pixel allocation for upper physiological stage and docked lower rail in portrait or full-screen landscape. */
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

object GooseUnifiedDayProfileMath {

    /** The lower rail uses the same fixed row heights in portrait and full-screen landscape. */
    fun computeVerticalDimensions(
        availableHeightPx: Float,
        density: Float,
        hasLowerRail: Boolean,
        fullScreenLandscape: Boolean,
    ): UnifiedVerticalDimensions {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val railDensity = if (hasLowerRail) safeDensity else 0f
        val topPad = 6f * safeDensity
        val seam = UNIFIED_SEAM_HEIGHT_DP * railDensity
        val lower = UNIFIED_LOWER_HEIGHT_DP * railDensity
        val upper = if (fullScreenLandscape) {
            val available = availableHeightPx.takeIf { it.isFinite() } ?: (240f * safeDensity)
            (available - topPad - 4f * safeDensity - seam - lower).coerceAtLeast(0f)
        } else UNIFIED_UPPER_HEIGHT_DP * safeDensity
        return UnifiedVerticalDimensions(
            topPadPx = topPad,
            upperHeightPx = upper,
            seamHeightPx = seam,
            lowerHeightPx = lower,
            crownHeightPx = UNIFIED_CROWN_HEIGHT_DP * railDensity,
            pkStripHeightPx = UNIFIED_PK_STRIP_HEIGHT_DP * railDensity,
            mealStripHeightPx = UNIFIED_MEAL_STRIP_HEIGHT_DP * railDensity,
            rowGapPx = UNIFIED_RAIL_ROW_GAP_DP * railDensity,
        )
    }

    /**
     * Computes the ONE shared [PlotX] for upper aperture, lower docked rail, bottom clock strip,
     * and horizontal scrub gesture mapping (`leftGutter = 34.dp`, `right = width - 34.dp`).
     */
    fun computePlotX(
        totalWidthPx: Float,
        leftGutterPx: Float,
        rightGutterPx: Float,
    ): PlotX {
        if (!totalWidthPx.isFinite() || !leftGutterPx.isFinite() || !rightGutterPx.isFinite()) {
            return PlotX(0.0, 0.0)
        }
        if (totalWidthPx <= leftGutterPx + rightGutterPx + 1f) {
            return PlotX(0.0, 0.0)
        }
        val right = (totalWidthPx - rightGutterPx).coerceAtLeast(leftGutterPx + 1f)
        return PlotX(leftGutterPx.toDouble(), right.toDouble())
    }

    /** Returns true when a compound represents a calm weekly depot rather than an intraday wave. */
    fun isWeeklyDepotSpec(spec: PkCompoundSpec?): Boolean {
        if (spec == null) return false
        return spec.category == PkCompoundCategory.GLP1_INCRETIN || (spec.halfLifeHours ?: 0.0) >= 72.0
    }

    /**
     * Extracts the active weekly GLP-1 depot crown (`TIRZEPATIDE · D2 PEAK`) from [pkSnapshot]
     * without inventing an intraday wave.
     */
    fun extractWeeklyDepotCrown(pkSnapshot: Pk24hSnapshot?): UnifiedWeeklyDepotCrown? {
        if (pkSnapshot == null || pkSnapshot.curvesByCompoundId.isEmpty()) return null
        val specsById = pkSnapshot.allCompounds.associateBy { it.id }
        val midEpoch = pkSnapshot.windowStartEpochSec +
            ((pkSnapshot.windowEndEpochSec - pkSnapshot.windowStartEpochSec).coerceAtLeast(0L) / 2L)

        var idx = 0
        for ((cid, curve) in pkSnapshot.curvesByCompoundId) {
            val spec = specsById[cid] ?: continue
            if (!isWeeklyDepotSpec(spec)) {
                idx++
                continue
            }
            val massCurve = curve as? PkCurveResult.SystemicMassCurve ?: continue
            val thresh = (spec.clearanceThresholdCanonical ?: 0.05).coerceAtLeast(0.01)
            if (massCurve.peakCanonical < thresh) continue

            val lastDose = pkSnapshot.lookbackDoses
                .filter { resolveCanonicalPkCompoundId(it.compoundId, pkSnapshot.allCompounds) == cid }
                .maxByOrNull { it.takenAtEpochSec }
                ?: continue
            val postDoseDay = ((midEpoch - lastDose.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
            val isPeak = postDoseDay in 1..4
            val name = formatConsumerCompoundName(spec.id, spec.name).uppercase(Locale.US)
            val label = if (isPeak) "$name · D$postDoseDay PEAK" else "$name · D$postDoseDay"
            return UnifiedWeeklyDepotCrown(
                compoundId = spec.id,
                label = label,
                colorRole = pkSeriesColorRoleFor(spec.id, idx),
                postDoseDay = postDoseDay,
                isPeakWindow = isPeak,
            )
        }
        return null
    }

    /**
     * Projects [meals] onto [dayWindow] as proportional energy stems (`kcal / 1200`),
     * flagging any meal strictly `< 3h` before [sleepOnsetEpochSec] as pre-bed copper.
     */
    fun buildMealStems(
        meals: List<CoreFood.Meal>,
        dayWindow: EpochWindow,
        sleepOnsetEpochSec: Long?,
    ): List<UnifiedMealStem> {
        if (meals.isEmpty() || !dayWindow.isValid) return emptyList()
        val dur = dayWindow.durationS.coerceAtLeast(1L).toDouble()
        return meals
            .filter { it.start in dayWindow.startS..dayWindow.endS }
            .sortedBy { it.start }
            .map { meal ->
                val kcal = (meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 })
                    .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val xFrac = ((meal.start - dayWindow.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)
                val heightFrac = if (kcal > 0.0) {
                    (kcal / UNIFIED_MEAL_ENERGY_SCALE_KCAL).coerceIn(0.18, 1.0).toFloat()
                } else {
                    0.18f
                }
                val isPreBed = sleepOnsetEpochSec != null &&
                    meal.start < sleepOnsetEpochSec &&
                    (sleepOnsetEpochSec - meal.start) < UNIFIED_PRE_BED_MEAL_WINDOW_SEC
                UnifiedMealStem(
                    startEpochSec = meal.start,
                    xFraction = xFrac,
                    kcal = kcal,
                    heightFraction = heightFrac,
                    mealLabel = formatMealKindLabel(meal.kind),
                    isPreBedLate = isPreBed,
                )
            }
    }

    /** Builds intraday `kcal/min` burn series aligned to [dayWindow]. */
    fun buildBurnSeries(
        burnPoints: List<CoreEnergyDetail.Point>,
        dayWindow: EpochWindow,
    ): UnifiedBurnSeries? {
        if (burnPoints.isEmpty() || !dayWindow.isValid) return null
        val dur = dayWindow.durationS.coerceAtLeast(1L).toDouble()
        val pairs = ArrayList<Pair<Long, Double>>(burnPoints.size)
        for (pt in burnPoints) {
            if (!pt.kcalPerMinute.isFinite() || pt.kcalPerMinute < 0.0) continue
            val center = pt.start + pt.duration * 0.5
            val epochSec = if (pt.start > 1_000_000_000.0) {
                center.roundToLong()
            } else {
                dayWindow.startS + center.roundToLong()
            }
            if (epochSec in dayWindow.startS..dayWindow.endS) {
                pairs.add(epochSec to pt.kcalPerMinute)
            }
        }
        if (pairs.isEmpty()) return null
        pairs.sortBy { it.first }
        val peak = pairs.maxOf { it.second }
        val hi = (peak * 1.12).coerceAtLeast(2.0)
        val domain = YAxisDomain(0.0, hi)
        val fracPts = pairs.map { (ts, rate) ->
            (((ts - dayWindow.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)) to rate
        }
        val ticks = listOf(0.0, hi * 0.5, hi)
        return UnifiedBurnSeries(
            points = fracPts,
            epochPoints = pairs,
            domain = domain,
            yTicks = ticks,
            peakKcalPerMin = peak,
        )
    }

    /** Computes nocturnal RHR Nadir point on the measured HR trace inside [mainNight]. */
    fun computeNadirPoint(
        dayWindow: EpochWindow,
        mainNight: CoreRead.Night?,
        hrSeries: PreparedTimedSeries,
    ): UnifiedNadirPoint? {
        if (mainNight == null || !dayWindow.isValid || mainNight.endTs <= mainNight.startTs) return null
        val hrPairs = hrSeries.validSamples.mapNotNull { s ->
            val v = s.state.numericValue ?: return@mapNotNull null
            if (s.ts in mainNight.startTs..mainNight.endTs &&
                v in GooseNocturnalNadirMath.MIN_VALID_HR_BPM..GooseNocturnalNadirMath.MAX_VALID_HR_BPM
            ) {
                s.ts to v
            } else null
        }
        if (hrPairs.isEmpty()) return null
        val offsetH = computeNocturnalRhrNadirOffsetHours(mainNight.startTs, mainNight.endTs, hrPairs) ?: return null
        val targetTs = (mainNight.startTs + (offsetH * 3_600.0).roundToLong())
            .coerceIn(mainNight.startTs, mainNight.endTs)
        if (targetTs !in dayWindow.startS..dayWindow.endS) return null
        val nearest = hrPairs.minByOrNull { abs(it.first - targetTs) } ?: return null
        val dur = dayWindow.durationS.coerceAtLeast(1L).toDouble()
        val xFrac = ((nearest.first - dayWindow.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)
        return UnifiedNadirPoint(
            timestampS = nearest.first,
            xFraction = xFrac,
            bpm = nearest.second,
            offsetHours = offsetH,
        )
    }

    /** Assembles the complete unified 24h profile model. */
    internal fun prepare(
        dayChart: GooseDayChartMath.PreparedDayChart,
        pkSnapshot: Pk24hSnapshot? = null,
        meals: List<CoreFood.Meal> = emptyList(),
        burnPoints: List<CoreEnergyDetail.Point> = emptyList(),
        mainNight: CoreRead.Night? = null,
        eveningSleepOnsetEpochSec: Long? = null,
        zone: ZoneId = dayChart.zone,
    ): PreparedUnifiedDayProfile {
        val weeklyDepot = extractWeeklyDepotCrown(pkSnapshot)
        val inputs = pkSnapshot?.let(GoosePkLuminanceMath::laneInputsFrom24h).orEmpty()
        val effectiveSleepOnset = eveningSleepOnsetEpochSec
            ?: pkSnapshot?.nocturnalNadir?.sleepStartEpochSec
        val pkStrip = GoosePkLuminanceMath.buildStrip(inputs, dayChart.dayWindow.startS, dayChart.dayWindow.endS,
            effectiveSleepOnset ?: pkSnapshot?.plannedBedtimeEpochSec)
        val ethanol = inputs.map { it.curve }.filterIsInstance<PkCurveResult.EthanolBacCurve>().firstOrNull()
        val mealStems = buildMealStems(
            meals = meals,
            dayWindow = dayChart.dayWindow,
            sleepOnsetEpochSec = effectiveSleepOnset,
        )
        val burnSeries = buildBurnSeries(burnPoints, dayChart.dayWindow)
        val nadir = computeNadirPoint(dayChart.dayWindow, mainNight, dayChart.hrSeries)

        val hasLowerRail = pkStrip != null || mealStems.isNotEmpty() || weeklyDepot != null
        val lowerH = if (hasLowerRail) UNIFIED_LOWER_HEIGHT_DP else 0f
        val seamH = if (hasLowerRail) UNIFIED_SEAM_HEIGHT_DP else 0f
        return PreparedUnifiedDayProfile(
            dayChart = dayChart,
            pkSnapshot = pkSnapshot,
            pkStrip = pkStrip,
            ethanolDisclaimer = ethanol?.disclaimer?.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER },
            hasUnknownDose = inputs.any { it.curve.hasUnknownPkDose() },
            weeklyDepot = weeklyDepot,
            meals = mealStems,
            burnSeries = burnSeries,
            nadirPoint = nadir,
            hasLowerRail = hasLowerRail,
            lowerRailHeightDp = lowerH,
            seamHeightDp = seamH,
            totalCanvasHeightDp = UNIFIED_UPPER_HEIGHT_DP + seamH + lowerH,
        )
    }

    /**
     * Resolves a synchronized scrub readout at [offsetS] across HR, Stress, PK, Burn, and Meals.
     * Never substitutes a daily mean inside a gap.
     */
    internal fun readoutAtOffset(
        prepared: PreparedUnifiedDayProfile,
        offsetS: Double,
        activeLens: UnifiedDayLens,
        maxHr: Int = 190,
    ): UnifiedDayScrubReadout {
        val base = GooseDayChartMath.readoutAtOffset(prepared.dayChart, offsetS, maxHr)
        val dayWin = prepared.dayChart.dayWindow
        val dur = dayWin.durationS.coerceAtLeast(1L).toDouble()
        val xFrac = ((base.timestampS - dayWin.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)

        val burnRate = prepared.burnSeries?.epochPoints
            ?.minByOrNull { abs(it.first - base.timestampS) }
            ?.takeIf { abs(it.first - base.timestampS) <= 900L }
            ?.second

        val pkSummary = formatActivePkSummaryAtEpoch(prepared.pkSnapshot, base.timestampS)

        val nearbyMeal = prepared.meals
            .minByOrNull { abs(it.startEpochSec - base.timestampS) }
            ?.takeIf { abs(it.startEpochSec - base.timestampS) <= UNIFIED_MEAL_HUD_MATCH_WINDOW_SEC }

        val hasAnySignal = !base.isGapOnly || burnRate != null || pkSummary != null || nearbyMeal != null
        val mealPhrase = nearbyMeal?.let { formatMealHudContext(it, base.timestampS) }

        val parts = ArrayList<String>(5)
        if (base.hrBpm != null) parts.add("HR ${base.hrBpm.roundToInt()} bpm")
        when (activeLens) {
            UnifiedDayLens.STRESS -> when {
                base.stressMaskReason != null -> parts.add(base.stressMaskReason.label)
                base.stressLevel != null -> parts.add(String.format(Locale.US, "Stress %.1f", base.stressLevel))
                else -> Unit
            }
            UnifiedDayLens.BURN -> if (burnRate != null) {
                parts.add(String.format(Locale.US, "%.1f kcal/min", burnRate))
            }
        }
        if (!pkSummary.isNullOrBlank()) parts.add(pkSummary)
        if (!mealPhrase.isNullOrBlank()) parts.add(mealPhrase)

        val hudPrimary = if (base.activeWindow != null) {
            "${base.timeText} · ${base.activeWindow.title}"
        } else {
            base.timeText
        }
        val hudValue = when {
            !hasAnySignal -> "—"
            activeLens == UnifiedDayLens.BURN && burnRate != null -> String.format(Locale.US, "%.1f kcal/m", burnRate)
            base.hrBpm != null -> "${base.hrBpm.roundToInt()} bpm"
            activeLens == UnifiedDayLens.STRESS && base.stressLevel != null -> String.format(Locale.US, "%.1f", base.stressLevel)
            !pkSummary.isNullOrBlank() -> pkSummary.substringBefore(" ·")
            else -> "—"
        }
        val hudDelta = if (!hasAnySignal) {
            "NO DATA"
        } else {
            when (activeLens) {
                UnifiedDayLens.STRESS -> when {
                    base.stressMaskReason != null -> base.stressMaskReason.label
                    base.stressLevel != null -> String.format(Locale.US, "STRESS %.1f / 3.0", base.stressLevel)
                    else -> prepared.dayChart.hrGrainTag
                }
                UnifiedDayLens.BURN -> if (base.hrBpm != null) "${base.hrBpm.roundToInt()} bpm" else "BURN RATE"
            }
        }
        val contextLine = parts.joinToString(" · ").ifEmpty { "NO DATA" }
        val summaryLine = "${base.timeText} · $contextLine"

        return UnifiedDayScrubReadout(
            timestampS = base.timestampS,
            timeText = base.timeText,
            xFraction = xFrac,
            activeLens = activeLens,
            hrBpm = base.hrBpm,
            stressLevel = base.stressLevel,
            stressMaskReason = base.stressMaskReason,
            burnKcalPerMin = burnRate,
            pkSummary = pkSummary,
            nearbyMeal = nearbyMeal,
            activeWindow = base.activeWindow,
            isGapOnly = !hasAnySignal,
            hudPrimaryLabel = hudPrimary,
            hudContextLabel = contextLine,
            hudValueText = hudValue,
            hudDeltaTag = hudDelta,
            formattedSummaryLine = summaryLine,
        )
    }

    internal fun formatMealKindLabel(kind: String): String = when (kind.trim().lowercase(Locale.US)) {
        "breakfast" -> "Breakfast"
        "lunch" -> "Lunch"
        "dinner" -> "Dinner"
        "snack" -> "Snack"
        else -> kind.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
            .ifEmpty { "Meal" }
    }

    internal fun formatMealHudContext(meal: UnifiedMealStem, scrubEpochSec: Long): String {
        val kcalTxt = if (meal.kcal > 0.0) " ${meal.kcal.roundToInt()} kcal" else ""
        val isPost = scrubEpochSec > meal.startEpochSec + 900L
        val prefix = if (isPost) "Post-${meal.mealLabel.lowercase(Locale.US)}" else meal.mealLabel
        return "$prefix$kcalTxt"
    }
}
