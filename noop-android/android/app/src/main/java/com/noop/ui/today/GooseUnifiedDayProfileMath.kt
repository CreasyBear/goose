package com.noop.ui.today

import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.EpochWindow
import com.noop.ui.biohack.GoosePkLuminanceMath
import com.noop.ui.goose.PlotX
import com.noop.ui.goose.PreparedTimedSeries
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.biohack.formatActivePkSummaryAtEpoch
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.hasUnknownPkDose
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.sleep.GooseNocturnalNadirMath
import com.noop.ui.sleep.computeNocturnalRhrNadirOffsetHours
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val UNIFIED_NOW_FRESH_S: Long = 30L * 60L

/** Today's heart-rate axis: gridlines fixed at 40/80/120/160, widened only when the day's own range falls outside. */
internal fun unifiedHrAxis(d: YAxisDomain): YAxisDomain =
    YAxisDomain(
        min(40.0, floor(d.low / 40.0) * 40.0),
        max(160.0, ceil(d.high / 40.0) * 40.0),
    )

/** "now 68 bpm": the last heart rate at or before [nowEpochSec], when it is recent enough to be "now"; else null. */
internal fun unifiedNowReading(prepared: PreparedUnifiedDayProfile, nowEpochSec: Long?): String? {
    if (nowEpochSec == null) return null
    val last = prepared.dayChart.hrSeries.validSamples
        .lastOrNull { it.ts <= nowEpochSec && it.state.numericValue != null }
        ?.takeIf { nowEpochSec - it.ts <= UNIFIED_NOW_FRESH_S } ?: return null
    return "now ${last.state.numericValue?.roundToInt()} bpm"
}

object GooseUnifiedDayProfileMath {

    fun computeVerticalDimensions(
        availableHeightPx: Float,
        density: Float,
        hasLowerRail: Boolean,
        fullScreenLandscape: Boolean,
        upperHeightDp: Float = UNIFIED_UPPER_HEIGHT_DP,
    ): UnifiedVerticalDimensions {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val railDensity = if (hasLowerRail) safeDensity else 0f
        val topPad = 6f * safeDensity
        val seam = UNIFIED_SEAM_HEIGHT_DP * railDensity
        val lower = UNIFIED_LOWER_HEIGHT_DP * railDensity
        val upper = if (fullScreenLandscape) {
            val available = availableHeightPx.takeIf { it.isFinite() } ?: (240f * safeDensity)
            (available - topPad - 4f * safeDensity - seam - lower).coerceAtLeast(0f)
        } else upperHeightDp * safeDensity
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

    fun isWeeklyDepotSpec(spec: PkCompoundSpec?): Boolean {
        if (spec == null) return false
        return spec.category == PkCompoundCategory.GLP1_INCRETIN || (spec.halfLifeHours ?: 0.0) >= 72.0
    }

    fun extractWeeklyDepotCrown(pkSnapshot: Pk24hSnapshot?): UnifiedWeeklyDepotCrown? {
        if (pkSnapshot == null || pkSnapshot.curvesByCompoundId.isEmpty()) return null
        val specsById = pkSnapshot.allCompounds.associateBy { it.id }
        val midEpoch = pkSnapshot.windowStartEpochSec +
            ((pkSnapshot.windowEndEpochSec - pkSnapshot.windowStartEpochSec).coerceAtLeast(0L) / 2L)

        for ((cid, curve) in pkSnapshot.curvesByCompoundId) {
            val spec = specsById[cid] ?: continue
            if (!isWeeklyDepotSpec(spec)) continue
            val massCurve = curve as? PkCurveResult.SystemicMassCurve ?: continue
            val thresh = (spec.clearanceThresholdCanonical ?: 0.05).coerceAtLeast(0.01)
            if (massCurve.peakCanonical < thresh) continue

            val lastDose = pkSnapshot.lookbackDoses
                .filter { resolveCanonicalPkCompoundId(it.compoundId, pkSnapshot.allCompounds) == cid }
                .maxByOrNull { it.takenAtEpochSec }
                ?: continue
            val postDoseDay = ((midEpoch - lastDose.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
            val isPeak = postDoseDay in 1..4
            val name = formatConsumerCompoundName(spec.id, spec.name)
            val label = if (isPeak) "$name · D$postDoseDay peak" else "$name · D$postDoseDay"
            return UnifiedWeeklyDepotCrown(
                compoundId = spec.id,
                label = label,
                postDoseDay = postDoseDay,
                isPeakWindow = isPeak,
            )
        }
        return null
    }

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
            val epochSec = if (pt.start > 1_000_000_000.0) center.roundToLong() else dayWindow.startS + center.roundToLong()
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
        return UnifiedBurnSeries(fracPts, pairs, domain, listOf(0.0, hi * 0.5, hi), peak)
    }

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
            ) s.ts to v else null
        }
        if (hrPairs.isEmpty()) return null
        val offsetH = computeNocturnalRhrNadirOffsetHours(mainNight.startTs, mainNight.endTs, hrPairs) ?: return null
        val targetTs = (mainNight.startTs + (offsetH * 3_600.0).roundToLong()).coerceIn(mainNight.startTs, mainNight.endTs)
        if (targetTs !in dayWindow.startS..dayWindow.endS) return null
        val nearest = hrPairs.minByOrNull { abs(it.first - targetTs) } ?: return null
        val dur = dayWindow.durationS.coerceAtLeast(1L).toDouble()
        val xFrac = ((nearest.first - dayWindow.startS).toDouble() / dur).toFloat().coerceIn(0f, 1f)
        return UnifiedNadirPoint(nearest.first, xFrac, nearest.second, offsetH)
    }

    internal fun prepare(
        dayChart: PreparedDayData,
        pkSnapshot: Pk24hSnapshot? = null,
        meals: List<CoreFood.Meal> = emptyList(),
        burnPoints: List<CoreEnergyDetail.Point> = emptyList(),
        mainNight: CoreRead.Night? = null,
        eveningSleepOnsetEpochSec: Long? = null,
        zone: ZoneId = dayChart.zone,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): PreparedUnifiedDayProfile {
        val weeklyDepot = extractWeeklyDepotCrown(pkSnapshot)
        val inputs = pkSnapshot?.let(GoosePkLuminanceMath::laneInputsFrom24h).orEmpty()
        val effectiveSleepOnset = eveningSleepOnsetEpochSec ?: pkSnapshot?.nocturnalNadir?.sleepStartEpochSec
        val pkStrip = GoosePkLuminanceMath.buildStrip(
            inputs, dayChart.dayWindow.startS, dayChart.dayWindow.endS,
            effectiveSleepOnset ?: pkSnapshot?.plannedBedtimeEpochSec,
        )
        val ethanol = inputs.map { it.curve }.filterIsInstance<PkCurveResult.EthanolBacCurve>().firstOrNull()
        val mealStems = buildMealStems(meals, dayChart.dayWindow, effectiveSleepOnset)
        val burnSeries = buildBurnSeries(burnPoints, dayChart.dayWindow)
        val nadir = computeNadirPoint(dayChart.dayWindow, mainNight, dayChart.hrSeries)
        val onBoard = GooseDayOnBoardMath.build(
            snapshot = pkSnapshot,
            windowStartEpochSec = dayChart.dayWindow.startS,
            windowEndEpochSec = dayChart.dayWindow.endS,
            sleepOnsetEpochSec = effectiveSleepOnset,
            zone = zone,
            dates = dates,
        )?.takeUnless { it.isEmpty }
        val hasLowerRail = pkStrip != null || mealStems.isNotEmpty() || weeklyDepot != null || onBoard != null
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
            onBoard = onBoard,
        )
    }

    internal fun readoutAtOffset(
        prepared: PreparedUnifiedDayProfile,
        offsetS: Double,
        activeLens: UnifiedDayLens,
        maxHr: Int = 190,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): UnifiedDayScrubReadout {
        val base = GooseDayChartMath.readoutAtOffset(prepared.dayChart, offsetS, maxHr, dates)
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

        val hudPrimary = if (base.activeWindow != null) "${base.timeText} · ${base.activeWindow.title}" else base.timeText
        val hudValue = when {
            !hasAnySignal -> "—"
            activeLens == UnifiedDayLens.BURN && burnRate != null -> String.format(Locale.US, "%.1f kcal/m", burnRate)
            base.hrBpm != null -> "${base.hrBpm.roundToInt()} bpm"
            activeLens == UnifiedDayLens.STRESS && base.stressLevel != null -> String.format(Locale.US, "%.1f", base.stressLevel)
            !pkSummary.isNullOrBlank() -> pkSummary.substringBefore(" ·")
            else -> "—"
        }
        val hudDelta = if (!hasAnySignal) "No data" else when (activeLens) {
            UnifiedDayLens.STRESS -> when {
                base.stressMaskReason != null -> base.stressMaskReason.label
                base.stressLevel != null -> String.format(Locale.US, "Stress %.1f / 3.0", base.stressLevel)
                else -> prepared.dayChart.hrGrainTag
            }
            UnifiedDayLens.BURN -> if (base.hrBpm != null) "${base.hrBpm.roundToInt()} bpm" else "Burn rate"
        }
        val contextLine = parts.joinToString(" · ").ifEmpty { "No data" }
        val summaryLine = "${base.timeText} · $contextLine"
        return UnifiedDayScrubReadout(
            timestampS = base.timestampS, timeText = base.timeText, xFraction = xFrac,
            activeLens = activeLens, hrBpm = base.hrBpm, stressLevel = base.stressLevel,
            stressMaskReason = base.stressMaskReason, burnKcalPerMin = burnRate, pkSummary = pkSummary,
            nearbyMeal = nearbyMeal, activeWindow = base.activeWindow, isGapOnly = !hasAnySignal,
            hudPrimaryLabel = hudPrimary, hudContextLabel = contextLine, hudValueText = hudValue,
            hudDeltaTag = hudDelta, formattedSummaryLine = summaryLine,
        )
    }

    internal fun formatMealKindLabel(kind: String): String = when (kind.trim().lowercase(Locale.US)) {
        "breakfast" -> "Breakfast"
        "lunch" -> "Lunch"
        "dinner" -> "Dinner"
        "snack" -> "Snack"
        else -> kind.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }.ifEmpty { "Meal" }
    }

    internal fun formatMealHudContext(meal: UnifiedMealStem, scrubEpochSec: Long): String {
        val kcalTxt = if (meal.kcal > 0.0) " ${meal.kcal.roundToInt()} kcal" else ""
        val isPost = scrubEpochSec > meal.startEpochSec + 900L
        val prefix = if (isPost) "Post-${meal.mealLabel.lowercase(Locale.US)}" else meal.mealLabel
        return "$prefix$kcalTxt"
    }
}
