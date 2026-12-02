package com.noop.ui.goose

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkSimilarDayMatcher
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** Shared-clock `[06:00 -> 02:00]` (20-hour) horizon span for Today dose rows (Move 5). */
internal const val PK_HORIZON_START_HOUR: Int = 6
internal const val PK_HORIZON_SPAN_HOURS: Int = 20

/**
 * Normalized `[0f, 1f]` fractions along the shared `[06:00 -> 02:00]` Today clock so every
 * row's exposure bar aligns against one common vertical bedtime tick (`23:00` = `0.85f`).
 */
data class PkHorizonBarSpan(
    val startFraction: Float,
    val peakEndFraction: Float,
    val clearFastFraction: Float,
    val clearSlowFraction: Float,
    val bedtimeTickFraction: Float,
    val isWeeklyDepot: Boolean = false,
)

/**
 * Pure JVM math mapping dose onset, peak window, fast..slow clearance, and bedtime onto the
 * shared `06:00 -> 02:00` (next-day 02:00) horizon bar. Enforces monotonic `start <= peakEnd <= fast <= slow`.
 */
internal fun computeSharedClockHorizonSpan(
    day: LocalDate,
    takenAtEpochSec: Long,
    peakEndEpochSec: Long,
    clearFastEpochSec: Long?,
    clearSlowEpochSec: Long?,
    bedtimeEpochSec: Long?,
    zone: ZoneId = ZoneId.systemDefault(),
    isWeeklyDepot: Boolean = false,
): PkHorizonBarSpan {
    val horizonStartSec = day.atTime(PK_HORIZON_START_HOUR, 0).atZone(zone).toEpochSecond()
    val spanSec = (PK_HORIZON_SPAN_HOURS * 3_600L).toDouble()
    fun frac(ts: Long): Float = ((ts - horizonStartSec).toDouble() / spanSec).toFloat().coerceIn(0f, 1f)

    val defaultBedSec = day.atTime(23, 0).atZone(zone).toEpochSecond()
    val bedFrac = frac(bedtimeEpochSec ?: defaultBedSec)
    if (isWeeklyDepot) {
        return PkHorizonBarSpan(
            startFraction = 0f,
            peakEndFraction = 1f,
            clearFastFraction = 1f,
            clearSlowFraction = 1f,
            bedtimeTickFraction = bedFrac,
            isWeeklyDepot = true,
        )
    }

    val startF = frac(takenAtEpochSec)
    val peakEndF = maxOf(startF, frac(maxOf(peakEndEpochSec, takenAtEpochSec + 1_800L)))
    val resolvedSlow = clearSlowEpochSec ?: clearFastEpochSec ?: (takenAtEpochSec + 6L * 3_600L)
    val resolvedFast = clearFastEpochSec ?: resolvedSlow
    val fastF = maxOf(peakEndF, frac(minOf(resolvedFast, resolvedSlow)))
    val slowF = maxOf(fastF, frac(maxOf(resolvedFast, resolvedSlow)))
    return PkHorizonBarSpan(
        startFraction = startF,
        peakEndFraction = peakEndF,
        clearFastFraction = fastF,
        clearSlowFraction = slowF,
        bedtimeTickFraction = bedFrac,
        isWeeklyDepot = false,
    )
}

enum class PkActivityRowVisualKind {
    KINETIC_RIBBON,
    WEEKLY_DEPOT_BAND,
    PHASE_ENVELOPE,
    CREATINE_SATURATION,
    NONE,
}

data class GoosePkActivityRowModel(
    val doseId: String,
    val compoundId: String,
    val takenAtEpochSec: Long,
    val colorRole: PkSeriesColorRole,
    val title: String,
    val subtitle: String,
    val anchoredTrailingValue: String,
    val trailingAccentRole: PkSeriesColorRole? = null,
    val isPersonalOverride: Boolean = false,
    val overlapBadge: String? = null,
    val visualKind: PkActivityRowVisualKind = PkActivityRowVisualKind.NONE,
    val miniLowPoints: List<Pair<Float, Double>> = emptyList(),
    val miniNominalPoints: List<Pair<Float, Double>> = emptyList(),
    val miniHighPoints: List<Pair<Float, Double>> = emptyList(),
    val isRibbonCollapsed: Boolean = false,
    val bedtimeTickFraction: Float? = null,
    val saturationFraction: Float? = null,
    val depotTag: String? = null,
    /** Move 5: Shared-clock `[06:00 -> 02:00]` horizontal exposure bar span. */
    val horizonSpan: PkHorizonBarSpan? = null,
    /** Move 5: Optional superposed bedtime summary when `>= 2` doses of the same compound exist today. */
    val superposedBedtimeSummary: String? = null,
)

/**
 * Pure JVM builder constructing an epistemically honest, time-anchored [GoosePkActivityRowModel]
 * across all 8 `KineticModel` variants:
 * - Always anchors trailing values with time (`"42–88 mg at bed"`, `"68–84 mg now"`, `"42–88 mg peak"`,
 *   `"0.04–0.05 g/dL at bed"`, `"Cleared 00:25–01:50"` — never bare `"42–88 mg est."`).
 * - Uses human-first titles (`"Alcohol · 2× Craft IPA (28 g)"`) and 2-decimal BAC estimates.
 * - Computes Move 5 shared-clock `[06:00 -> 02:00]` horizon bar spans for calm Editorial Dawn rows.
 * - Never fabricates curves for unknown doses, HomeostaticIntake, TissueStore, or Creatine.
 */
internal fun buildPkActivityRowModel(
    dose: DoseEvent,
    spec: PkCompoundSpec?,
    curve: PkCurveResult?,
    windowStartEpochSec: Long,
    windowEndEpochSec: Long,
    nowEpochSec: Long,
    bedtimeEpochSec: Long?,
    zone: ZoneId = ZoneId.systemDefault(),
    linkedBiomarker: BiomarkerReading? = null,
    overlapBadge: String? = null,
    colorIndex: Int = 0,
    superposedBedtimeSummary: String? = null,
): GoosePkActivityRowModel {
    val cid = spec?.id ?: dose.compoundId
    val colorRole = pkSeriesColorRoleFor(cid, colorIndex)
    val title = formatConsumerDoseTitle(dose, spec)
    val timeHm = formatEpochHm(dose.takenAtEpochSec, zone)
    val sourceBadge = formatDoseSourceBadge(dose.sourceKind, dose.userModified)
    val day = Instant.ofEpochSecond(windowStartEpochSec).atZone(zone).toLocalDate()

    if (dose.doseUnknown) {
        return GoosePkActivityRowModel(
            doseId = dose.id,
            compoundId = cid,
            takenAtEpochSec = dose.takenAtEpochSec,
            colorRole = colorRole,
            title = title,
            subtitle = "$timeHm · $sourceBadge · Excluded from summed mass",
            anchoredTrailingValue = "Unrecorded",
            overlapBadge = overlapBadge,
            visualKind = PkActivityRowVisualKind.NONE,
        )
    }

    val isTodayWindow = nowEpochSec in windowStartEpochSec..windowEndEpochSec
    return when (curve) {
        is PkCurveResult.SystemicMassCurve -> buildSystemicActivityRowModel(
            dose = dose,
            spec = spec,
            curve = curve,
            day = day,
            windowEndEpochSec = windowEndEpochSec,
            nowEpochSec = nowEpochSec,
            bedtimeEpochSec = bedtimeEpochSec,
            isTodayWindow = isTodayWindow,
            zone = zone,
            colorRole = colorRole,
            title = title,
            timeHm = timeHm,
            sourceBadge = sourceBadge,
            overlapBadge = overlapBadge,
            superposedBedtimeSummary = superposedBedtimeSummary,
        )
        is PkCurveResult.EthanolBacCurve -> buildEthanolActivityRowModel(
            dose = dose,
            cid = cid,
            curve = curve,
            day = day,
            nowEpochSec = nowEpochSec,
            bedtimeEpochSec = bedtimeEpochSec,
            isTodayWindow = isTodayWindow,
            zone = zone,
            title = title,
            timeHm = timeHm,
            sourceBadge = sourceBadge,
            overlapBadge = overlapBadge,
            superposedBedtimeSummary = superposedBedtimeSummary,
        )
        is PkCurveResult.PhaseEnvelopeCurve -> {
            val peakHm = curve.peakStartNominalEpochSec?.let { formatEpochHm(it, zone) }
            val endFast = curve.offsetEndFastEpochSec?.let { formatEpochHm(it, zone) }
            val endSlow = curve.offsetEndSlowEpochSec?.let { formatEpochHm(it, zone) }
            val windowTxt = buildString {
                if (peakHm != null) append("Peak ~$peakHm")
                if (endFast != null && endSlow != null) {
                    if (isNotEmpty()) append(" · ")
                    append("Ends $endFast–$endSlow (CC0)")
                }
                if (isEmpty()) append("Duration phase window (CC0)")
            }
            val anchored = endSlow?.let { "Ends ~$it" } ?: "Phase window"
            val horizon = computeSharedClockHorizonSpan(
                day = day,
                takenAtEpochSec = dose.takenAtEpochSec,
                peakEndEpochSec = curve.peakEndNominalEpochSec ?: (dose.takenAtEpochSec + 3_600L),
                clearFastEpochSec = curve.offsetEndFastEpochSec,
                clearSlowEpochSec = curve.offsetEndSlowEpochSec ?: curve.offsetEndNominalEpochSec,
                bedtimeEpochSec = bedtimeEpochSec,
                zone = zone,
            )
            GoosePkActivityRowModel(
                doseId = dose.id,
                compoundId = cid,
                takenAtEpochSec = dose.takenAtEpochSec,
                colorRole = colorRole,
                title = title,
                subtitle = "$timeHm · $sourceBadge · $windowTxt",
                anchoredTrailingValue = anchored,
                overlapBadge = overlapBadge,
                visualKind = PkActivityRowVisualKind.PHASE_ENVELOPE,
                isRibbonCollapsed = false,
                bedtimeTickFraction = horizon.bedtimeTickFraction,
                horizonSpan = horizon,
                superposedBedtimeSummary = superposedBedtimeSummary,
            )
        }
        is PkCurveResult.SaturationTimeline -> {
            val pct = curve.currentSaturationPct.roundToInt().coerceIn(0, 100)
            val totalDays = (spec?.model as? KineticModel.TissueSaturation)?.maintenanceDaysToSaturation ?: 28
            val estDay = ((curve.currentSaturationPct / 100.0) * totalDays).roundToInt().coerceIn(0, totalDays)
            GoosePkActivityRowModel(
                doseId = dose.id,
                compoundId = cid,
                takenAtEpochSec = dose.takenAtEpochSec,
                colorRole = PkSeriesColorRole.LAB_ACTIVE,
                title = title,
                subtitle = "$timeHm · $sourceBadge · Maintenance Day $estDay/$totalDays",
                anchoredTrailingValue = "$pct% sat. now",
                trailingAccentRole = PkSeriesColorRole.LAB_ACTIVE,
                overlapBadge = overlapBadge,
                visualKind = PkActivityRowVisualKind.CREATINE_SATURATION,
                saturationFraction = (curve.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f),
            )
        }
        is PkCurveResult.NonKinetic, null -> {
            val detail = when (val m = spec?.model) {
                is KineticModel.TissueStore -> linkedBiomarker?.let { bm ->
                    "${bm.displayName} ${bm.value.roundToInt()} ${bm.unit} (${bm.date})"
                } ?: "Tissue-stored · Tracked by intake"
                is KineticModel.HomeostaticIntake -> m.absorptionWindowHours?.let {
                    "${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)} GI window"
                } ?: "Homeostatic intake"
                else -> "Logged at $timeHm"
            }
            val qtyStr = DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
            GoosePkActivityRowModel(
                doseId = dose.id,
                compoundId = cid,
                takenAtEpochSec = dose.takenAtEpochSec,
                colorRole = colorRole,
                title = title,
                subtitle = "$timeHm · $sourceBadge · $detail",
                anchoredTrailingValue = "$qtyStr at $timeHm",
                overlapBadge = overlapBadge,
                visualKind = PkActivityRowVisualKind.NONE,
            )
        }
    }
}

private fun buildSystemicActivityRowModel(
    dose: DoseEvent,
    spec: PkCompoundSpec?,
    curve: PkCurveResult.SystemicMassCurve,
    day: LocalDate,
    windowEndEpochSec: Long,
    nowEpochSec: Long,
    bedtimeEpochSec: Long?,
    isTodayWindow: Boolean,
    zone: ZoneId,
    colorRole: PkSeriesColorRole,
    title: String,
    timeHm: String,
    sourceBadge: String,
    overlapBadge: String?,
    superposedBedtimeSummary: String?,
): GoosePkActivityRowModel {
    val cid = spec?.id ?: dose.compoundId
    val isWeeklyLongActing = spec != null &&
        (spec.halfLifeHours ?: 0.0) > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS
    val unit = curve.displayUnit
    val doseHour = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).hour
    val anchorEpoch: Long
    val anchorSuffix: String
    if (isWeeklyLongActing) {
        anchorEpoch = if (isTodayWindow) nowEpochSec else windowEndEpochSec
        anchorSuffix = "active"
    } else if (bedtimeEpochSec != null && doseHour >= 12 && bedtimeEpochSec >= dose.takenAtEpochSec) {
        anchorEpoch = bedtimeEpochSec
        anchorSuffix = "at bed"
    } else if (isTodayWindow && nowEpochSec >= dose.takenAtEpochSec) {
        anchorEpoch = nowEpochSec
        anchorSuffix = "now"
    } else {
        anchorEpoch = curve.points.maxByOrNull { it.centralCanonical }?.epochSec ?: dose.takenAtEpochSec
        anchorSuffix = "peak"
    }

    val samplePt = curve.points.minByOrNull { kotlin.math.abs(it.epochSec - anchorEpoch) }
    val lo = samplePt?.centralLowCanonical ?: samplePt?.centralCanonical ?: 0.0
    val nom = samplePt?.centralCanonical ?: 0.0
    val hi = samplePt?.centralHighCanonical ?: nom
    val anchored = "${formatRangeForUnit(lo, nom, hi, unit, curve.isRibbonCollapsed)} $anchorSuffix"

    if (isWeeklyLongActing) {
        val postDays = ((anchorEpoch - dose.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
        val phaseNote = if (postDays in 1..4) "Peak window" else "Active depot"
        val qty = DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
        val horizon = computeSharedClockHorizonSpan(
            day = day,
            takenAtEpochSec = dose.takenAtEpochSec,
            peakEndEpochSec = windowEndEpochSec,
            clearFastEpochSec = null,
            clearSlowEpochSec = null,
            bedtimeEpochSec = bedtimeEpochSec,
            zone = zone,
            isWeeklyDepot = true,
        )
        return GoosePkActivityRowModel(
            doseId = dose.id,
            compoundId = cid,
            takenAtEpochSec = dose.takenAtEpochSec,
            colorRole = colorRole,
            title = title,
            subtitle = "Day $postDays post-$qty · $phaseNote · $sourceBadge",
            anchoredTrailingValue = anchored,
            trailingAccentRole = colorRole,
            isPersonalOverride = curve.isRibbonCollapsed && (spec?.isUserOverride == true),
            overlapBadge = overlapBadge,
            visualKind = PkActivityRowVisualKind.WEEKLY_DEPOT_BAND,
            depotTag = "D$postDays · $qty",
            bedtimeTickFraction = horizon.bedtimeTickFraction,
            horizonSpan = horizon,
            superposedBedtimeSummary = superposedBedtimeSummary,
        )
    }

    val clearNote = buildSystemicClearanceSubtitle(curve, spec, unit, zone)
    val tmaxSec = when (val m = spec?.model) {
        is KineticModel.Bateman1Comp -> (m.timeToPeakHours * 3_600.0).toLong().coerceAtLeast(1_800L)
        is KineticModel.BimodalRelease -> ((m.erLagHours + m.erDurationHours) * 3_600.0).toLong().coerceAtLeast(1_800L)
        else -> 3_600L
    }
    val defaultClearSec = dose.takenAtEpochSec + ((spec?.halfLifeHours ?: 4.0) * 2.5 * 3_600.0).toLong()
    val horizon = computeSharedClockHorizonSpan(
        day = day,
        takenAtEpochSec = dose.takenAtEpochSec,
        peakEndEpochSec = dose.takenAtEpochSec + tmaxSec,
        clearFastEpochSec = curve.clearBelowLowEpochSec ?: curve.clearBelowThresholdEpochSec ?: defaultClearSec,
        clearSlowEpochSec = curve.clearBelowHighEpochSec ?: curve.clearBelowThresholdEpochSec ?: defaultClearSec,
        bedtimeEpochSec = bedtimeEpochSec,
        zone = zone,
    )
    return GoosePkActivityRowModel(
        doseId = dose.id,
        compoundId = cid,
        takenAtEpochSec = dose.takenAtEpochSec,
        colorRole = colorRole,
        title = title,
        subtitle = "$timeHm · $sourceBadge · $clearNote",
        anchoredTrailingValue = anchored,
        isPersonalOverride = curve.isRibbonCollapsed && (spec?.isUserOverride == true || dose.overrideHalfLifeHours != null),
        overlapBadge = overlapBadge,
        visualKind = PkActivityRowVisualKind.KINETIC_RIBBON,
        isRibbonCollapsed = curve.isRibbonCollapsed,
        bedtimeTickFraction = horizon.bedtimeTickFraction,
        horizonSpan = horizon,
        superposedBedtimeSummary = superposedBedtimeSummary,
    )
}

private fun buildEthanolActivityRowModel(
    dose: DoseEvent,
    cid: String,
    curve: PkCurveResult.EthanolBacCurve,
    day: LocalDate,
    nowEpochSec: Long,
    bedtimeEpochSec: Long?,
    isTodayWindow: Boolean,
    zone: ZoneId,
    title: String,
    timeHm: String,
    sourceBadge: String,
    overlapBadge: String?,
    superposedBedtimeSummary: String?,
): GoosePkActivityRowModel {
    val anchorEpoch = when {
        bedtimeEpochSec != null && bedtimeEpochSec >= dose.takenAtEpochSec -> bedtimeEpochSec
        isTodayWindow && nowEpochSec >= dose.takenAtEpochSec -> nowEpochSec
        else -> curve.points.maxByOrNull { it.michaelisMentenGdL }?.epochSec ?: dose.takenAtEpochSec
    }
    val anchorSuffix = when {
        bedtimeEpochSec != null && anchorEpoch == bedtimeEpochSec -> "at bed"
        isTodayWindow && anchorEpoch == nowEpochSec -> "now"
        else -> "peak"
    }
    val pt = curve.points.minByOrNull { kotlin.math.abs(it.epochSec - anchorEpoch) }
    val nom = pt?.michaelisMentenGdL ?: 0.0
    val lo = pt?.mmLowGdL ?: nom
    val hi = pt?.mmHighGdL ?: nom
    val fastTs = curve.clearedByFastEpochSec
    val slowTs = curve.clearedBySlowEpochSec ?: curve.clearedByEpochSec
    val clearSpan = if (fastTs != null && slowTs != null) {
        "Cleared ${formatEpochHm(fastTs, zone)}–${formatEpochHm(slowTs, zone)}"
    } else if (slowTs != null) {
        "Cleared ~${formatEpochHm(slowTs, zone)}"
    } else {
        "Clearance estimate"
    }
    val anchored = if (hi >= 0.005) {
        "${formatBacRange2Dec(lo, nom, hi)} $anchorSuffix"
    } else {
        clearSpan
    }
    val horizon = computeSharedClockHorizonSpan(
        day = day,
        takenAtEpochSec = dose.takenAtEpochSec,
        peakEndEpochSec = dose.takenAtEpochSec + 2_700L,
        clearFastEpochSec = fastTs,
        clearSlowEpochSec = slowTs,
        bedtimeEpochSec = bedtimeEpochSec,
        zone = zone,
    )
    return GoosePkActivityRowModel(
        doseId = dose.id,
        compoundId = cid,
        takenAtEpochSec = dose.takenAtEpochSec,
        colorRole = PkSeriesColorRole.WARNING,
        title = title,
        subtitle = "$timeHm · $sourceBadge · $clearSpan",
        anchoredTrailingValue = anchored,
        trailingAccentRole = PkSeriesColorRole.WARNING,
        overlapBadge = overlapBadge,
        visualKind = PkActivityRowVisualKind.KINETIC_RIBBON,
        isRibbonCollapsed = false,
        bedtimeTickFraction = horizon.bedtimeTickFraction,
        horizonSpan = horizon,
        superposedBedtimeSummary = superposedBedtimeSummary,
    )
}

/** Builds chronological [GoosePkActivityRowModel] items for every logged dose in [snapshot]. */
internal fun buildPkActivityRowModelsFromSnapshot(
    snapshot: Pk24hSnapshot,
    nowEpochSec: Long = Instant.now().epochSecond,
    zone: ZoneId = ZoneId.systemDefault(),
    linkedBiomarkers: Map<String, BiomarkerReading> = emptyMap(),
    overlapBadgesByDoseId: Map<String, String> = emptyMap(),
): List<GoosePkActivityRowModel> {
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val bedtime = snapshot.nocturnalNadir.sleepStartEpochSec
        ?: snapshot.day.atTime(23, 0).atZone(zone).toEpochSecond()
    val sortedToday = snapshot.todayDoses.sortedByDescending { it.takenAtEpochSec }

    // Move 5: Compute superposed bedtime summary when >= 2 non-unknown kinetic doses of the same compound exist today.
    val countByCompound = mutableMapOf<String, Int>()
    for (d in sortedToday) {
        if (d.doseUnknown) continue
        val resolvedId = resolveCanonicalPkCompoundId(d.compoundId, snapshot.allCompounds) ?: d.compoundId
        countByCompound[resolvedId] = (countByCompound[resolvedId] ?: 0) + 1
    }
    val seenMultiSummary = mutableSetOf<String>()

    return sortedToday.mapIndexed { idx, dose ->
        val resolvedId = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
        val spec = specsById[resolvedId]
        val curve = snapshot.curvesByCompoundId[resolvedId]
        val superposedSummary = if ((countByCompound[resolvedId] ?: 0) >= 2 && seenMultiSummary.add(resolvedId)) {
            formatSuperposedBedtimeSummary(curve, bedtime)
        } else {
            null
        }
        buildPkActivityRowModel(
            dose = dose,
            spec = spec,
            curve = curve,
            windowStartEpochSec = snapshot.windowStartEpochSec,
            windowEndEpochSec = snapshot.windowEndEpochSec,
            nowEpochSec = nowEpochSec,
            bedtimeEpochSec = bedtime,
            zone = zone,
            linkedBiomarker = linkedBiomarkers[resolvedId],
            overlapBadge = overlapBadgesByDoseId[dose.id],
            colorIndex = idx,
            superposedBedtimeSummary = superposedSummary,
        )
    }
}

private fun formatSuperposedBedtimeSummary(curve: PkCurveResult?, bedtimeEpochSec: Long): String? {
    return when (curve) {
        is PkCurveResult.SystemicMassCurve -> {
            val pt = curve.points.minByOrNull { kotlin.math.abs(it.epochSec - bedtimeEpochSec) } ?: return null
            val hi = pt.centralHighCanonical ?: pt.centralCanonical
            if (hi <= 0.5) null else {
                val lo = pt.centralLowCanonical ?: pt.centralCanonical
                val range = formatRangeForUnit(lo, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                "Total $range at bed"
            }
        }
        is PkCurveResult.EthanolBacCurve -> {
            val pt = curve.points.minByOrNull { kotlin.math.abs(it.epochSec - bedtimeEpochSec) } ?: return null
            val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
            if (hi < 0.005) null else {
                val lo = pt.mmLowGdL ?: pt.michaelisMentenGdL
                "Total ${formatBacRange2Dec(lo, pt.michaelisMentenGdL, hi)} at bed"
            }
        }
        else -> null
    }
}

private fun buildSystemicClearanceSubtitle(
    curve: PkCurveResult.SystemicMassCurve,
    spec: PkCompoundSpec?,
    unit: DoseUnit,
    zone: ZoneId,
): String {
    val threshold = (spec?.clearanceThresholdCanonical ?: spec?.bedtimeCautionCanonicalMg)?.let {
        "<${formatCanonicalForUnit(it, unit)}"
    }
    val loTs = curve.clearBelowLowEpochSec
    val hiTs = curve.clearBelowHighEpochSec
    val nomTs = curve.clearBelowThresholdEpochSec
    return when {
        curve.isRibbonCollapsed && nomTs != null -> {
            val hl = spec?.halfLifeHours?.let { "Personal t½ ${formatCompactHours(it)} · " }.orEmpty()
            val lbl = threshold?.let { "Clear $it ${formatEpochHm(nomTs, zone)}" } ?: "Clear ${formatEpochHm(nomTs, zone)}"
            "$hl$lbl"
        }
        loTs != null && hiTs != null && hiTs > loTs -> {
            val range = "${formatEpochHm(loTs, zone)}–${formatEpochHm(hiTs, zone)}"
            if (threshold != null) "Clear $threshold $range est." else "Clear $range est."
        }
        nomTs != null -> {
            val hm = formatEpochHm(nomTs, zone)
            if (threshold != null) "Clear $threshold ~$hm est." else "Clear ~$hm est."
        }
        else -> curve.halfLifeRangeHoursUsed?.let {
            "Pop. t½ ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}"
        } ?: "Pop. estimate"
    }
}

/**
 * Activity-grade dose row mirroring `GooseActivityRow` / `GooseHairlineRow` rhythm (`28dp` leading
 * column, `0` tinted icon boxes, `0.985f` press spring) so workouts and doses sit cleanly on one
 * chronological day spine.
 */
@Composable
internal fun GoosePkActivityRow(
    model: GoosePkActivityRowModel,
    onClick: (() -> Unit)? = null,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dotColor = resolvePkSeriesColor(model.colorRole, tokens)
    val trailingColor = model.trailingAccentRole?.let { resolvePkSeriesColor(it, tokens) }
        ?: if (model.anchoredTrailingValue == "Unrecorded") tokens.contentTertiary else tokens.contentPrimary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onClick)
                else Modifier,
            )
            .padding(vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(28.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            PkActivityRowTextBlock(
                model = model,
                trailingColor = trailingColor,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = tokens.contentTertiary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (!compact && model.visualKind != PkActivityRowVisualKind.NONE) {
            Spacer(Modifier.height(6.dp))
            PkActivityRowVisualSlot(
                model = model,
                modifier = Modifier.padding(start = 28.dp, end = if (onClick != null) 22.dp else 0.dp),
            )
        }
    }
}

@Composable
private fun PkActivityRowTextBlock(
    model: GoosePkActivityRowModel,
    trailingColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = model.title,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(
                text = model.anchoredTrailingValue,
                style = GooseType.MonoValue.copy(color = trailingColor),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = model.subtitle,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (model.isPersonalOverride) {
                Text(
                    text = "PERSONAL t½",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                )
            } else if (!model.overlapBadge.isNullOrBlank()) {
                Text(
                    text = model.overlapBadge,
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PkActivityRowVisualSlot(
    model: GoosePkActivityRowModel,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (!model.superposedBedtimeSummary.isNullOrBlank()) {
            Text(
                text = model.superposedBedtimeSummary,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (model.visualKind) {
            PkActivityRowVisualKind.KINETIC_RIBBON,
            PkActivityRowVisualKind.PHASE_ENVELOPE,
            PkActivityRowVisualKind.WEEKLY_DEPOT_BAND,
            -> {
                val span = model.horizonSpan
                if (span != null) {
                    GoosePkHorizonBar(
                        span = span,
                        colorRole = model.colorRole,
                        isCollapsedOverride = model.isRibbonCollapsed,
                    )
                }
            }
            PkActivityRowVisualKind.CREATINE_SATURATION -> {
                GooseMicroTickBar(
                    fraction = model.saturationFraction ?: 0f,
                    accent = tokens.signalLabActive,
                    segments = 20,
                    height = 6.dp,
                )
            }
            PkActivityRowVisualKind.NONE -> Unit
        }
    }
}

/**
 * Move 5: Sleek `6dp` shared-clock `06:00 -> 02:00` horizontal exposure bar (`drawWithCache`).
 * Renders solid peak window -> translucent fast..slow clearance fade aligned against one
 * common vertical bedtime tick (`23:00`) across all Today activity rows.
 */
@Composable
internal fun GoosePkHorizonBar(
    span: PkHorizonBarSpan,
    colorRole: PkSeriesColorRole,
    isCollapsedOverride: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val seriesColor = resolvePkSeriesColor(colorRole, tokens)
    val drawMod = remember(span, seriesColor, isCollapsedOverride, tokens) {
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .drawWithCache {
                val w = size.width.coerceAtLeast(1f)
                val h = size.height
                val corner = CornerRadius(h / 2f, h / 2f)
                val bedX = span.bedtimeTickFraction.coerceIn(0f, 1f) * w
                val startX = span.startFraction.coerceIn(0f, 1f) * w
                val peakEndX = maxOf(startX + 4.dp.toPx(), span.peakEndFraction.coerceIn(0f, 1f) * w).coerceAtMost(w)
                val fastX = maxOf(peakEndX, span.clearFastFraction.coerceIn(0f, 1f) * w)
                val slowX = maxOf(fastX, span.clearSlowFraction.coerceIn(0f, 1f) * w)
                val fadeEndX = if (isCollapsedOverride) fastX else slowX
                val fadeBrush = if (!span.isWeeklyDepot && fadeEndX > peakEndX + 1f) {
                    val midStop = if (fadeEndX > peakEndX) {
                        ((fastX - peakEndX) / (fadeEndX - peakEndX)).coerceIn(0.05f, 0.95f)
                    } else 0.5f
                    Brush.horizontalGradient(
                        colorStops = arrayOf(
                            0f to seriesColor.copy(alpha = 0.50f),
                            midStop to seriesColor.copy(alpha = 0.24f),
                            1f to seriesColor.copy(alpha = 0.04f),
                        ),
                        startX = peakEndX,
                        endX = fadeEndX,
                    )
                } else {
                    null
                }
                val tickStroke = 1.dp.toPx()

                onDrawBehind {
                    drawRoundRect(
                        color = tokens.borderHairline,
                        topLeft = Offset.Zero,
                        size = Size(w, h),
                        cornerRadius = corner,
                    )
                    if (span.isWeeklyDepot) {
                        drawRoundRect(
                            color = seriesColor.copy(alpha = 0.24f),
                            topLeft = Offset.Zero,
                            size = Size(w, h),
                            cornerRadius = corner,
                        )
                    } else {
                        if (fadeBrush != null) {
                            drawRoundRect(
                                brush = fadeBrush,
                                topLeft = Offset(peakEndX, 0f),
                                size = Size((fadeEndX - peakEndX).coerceAtLeast(1f), h),
                                cornerRadius = corner,
                            )
                        }
                        if (peakEndX > startX) {
                            drawRoundRect(
                                color = seriesColor.copy(alpha = 0.85f),
                                topLeft = Offset(startX, 0f),
                                size = Size((peakEndX - startX).coerceAtLeast(2.dp.toPx()), h),
                                cornerRadius = corner,
                            )
                        }
                    }
                    drawLine(
                        color = tokens.signalSleep.copy(alpha = 0.72f),
                        start = Offset(bedX, 0f),
                        end = Offset(bedX, h),
                        strokeWidth = tickStroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
    }
    Box(modifier = modifier.then(drawMod))
}

/**
 * Compact 1-tap recurring schedule confirmation strip for Today & PK Screen.
 * Unconfirmed schedules remain strictly optional until explicitly tapped.
 */
@Composable
internal fun PkPendingScheduleStrip(
    pendingItems: List<PkPendingScheduleItem>,
    onConfirmItem: (PkPendingScheduleItem) -> Unit,
    onConfirmAll: (List<PkPendingScheduleItem>) -> Unit,
    onDismissItem: ((PkPendingScheduleItem) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = pendingItems.isNotEmpty(),
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier.fillMaxWidth(),
    ) {
        if (pendingItems.size == 1) {
            PkSinglePendingScheduleCard(
                item = pendingItems.first(),
                onConfirm = { onConfirmItem(pendingItems.first()) },
                onDismiss = onDismissItem?.let { dismiss -> { dismiss(pendingItems.first()) } },
            )
        } else if (pendingItems.size > 1) {
            PkMultiPendingStackCard(
                items = pendingItems,
                onConfirmAll = { onConfirmAll(pendingItems) },
                onConfirmItem = onConfirmItem,
                onDismissItem = onDismissItem,
            )
        }
    }
}

@Composable
private fun PkSinglePendingScheduleCard(
    item: PkPendingScheduleItem,
    onConfirm: () -> Unit,
    onDismiss: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
    val qty = item.doseQuantity.formatCompact()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tokens.signalLabActive),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$displayName · $qty",
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Due today · ${item.stepLabel.ifBlank { "Step ${item.stepIndex + 1}" }}",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PkConfirmSchedulePill(
            label = "✓ CONFIRM",
            onClick = onConfirm,
        )
        if (onDismiss != null) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(GooseShapes.Pill)
                    .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss schedule",
                    tint = tokens.contentTertiary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun PkMultiPendingStackCard(
    items: List<PkPendingScheduleItem>,
    onConfirmAll: () -> Unit,
    onConfirmItem: (PkPendingScheduleItem) -> Unit,
    onDismissItem: ((PkPendingScheduleItem) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(tokens.signalLabActive),
                )
                Text(
                    text = "Morning Stack · ${items.size} due",
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PkConfirmSchedulePill(
                label = "✓ CONFIRM ALL (${items.size})",
                onClick = onConfirmAll,
            )
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(
                items = items,
                key = { idx, item -> "pending_sched_${item.slotKey}_$idx" },
                contentType = { _, _ -> "pending_sched_chip" },
            ) { _, item ->
                PkPendingStackItemChip(
                    item = item,
                    onConfirm = { onConfirmItem(item) },
                    onDismiss = onDismissItem?.let { dismiss -> { dismiss(item) } },
                )
            }
        }
    }
}

@Composable
private fun PkConfirmSchedulePill(
    label: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.signalLabActive, GooseShapes.Pill)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

@Composable
private fun PkPendingStackItemChip(
    item: PkPendingScheduleItem,
    onConfirm: () -> Unit,
    onDismiss: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val shortName = formatConsumerCompoundName(item.compoundId, item.compoundName)
    Row(
        modifier = Modifier
            .heightIn(min = 34.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onConfirm)
            .padding(start = 10.dp, end = if (onDismiss != null) 4.dp else 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "$shortName ${item.doseQuantity.formatCompact()}",
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
        if (onDismiss != null) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(GooseShapes.Pill)
                    .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss $shortName",
                    tint = tokens.contentTertiary,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

/**
 * Plain-language day context badge strip (`"Also that day"`) keeping crisp factual tags
 * (`LATE MEAL`, `ALCOHOL`, `HIGH STRAIN`, `REST MODE`) unmistakable without clinical jargon.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PkConfounderBadgeRow(
    tags: Set<String>,
    prefixLabel: String? = "Also that day",
    showEmptyNote: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    if (tags.isEmpty()) {
        if (showEmptyNote) {
            Text(
                text = "No other day factors noted",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                modifier = modifier,
            )
        }
        return
    }
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!prefixLabel.isNullOrBlank()) {
            Text(
                text = prefixLabel.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
        tags.sorted().forEach { tag ->
            Box(
                modifier = Modifier
                    .heightIn(min = 20.dp)
                    .clip(GooseShapes.Subtle)
                    .background(tokens.signalWarning.copy(alpha = 0.14f))
                    .border(0.5.dp, tokens.signalWarning.copy(alpha = 0.65f), GooseShapes.Subtle)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = PkDayContextTag.displayLabel(tag),
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    maxLines = 1,
                )
            }
        }
    }
}
