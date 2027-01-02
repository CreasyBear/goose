package com.noop.ui.biohack

import com.noop.biohack.pk.PkClearanceHorizon

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.biohack.Bedtime
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.ui.journal.JournalDoses
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkSimilarDayMatcher
import com.noop.domain.GooseChartColorRole
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt


data class PkHorizonBarSpan(
    val startFraction: Float,
    val peakEndFraction: Float,
    val clearFastFraction: Float,
    val clearSlowFraction: Float,
    val bedtimeTickFraction: Float,
    val isWeeklyDepot: Boolean = false,
)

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
    // The bar's window is the engine's, DST included.
    val horizon = PkClearanceHorizon.barWindow(day, zone)
    val horizonStartSec = horizon.first
    val spanSec = (horizon.last - horizon.first).toDouble()
    fun frac(ts: Long): Float = ((ts - horizonStartSec).toDouble() / spanSec).toFloat().coerceIn(0f, 1f)

    val bedFrac = frac(bedtimeEpochSec ?: BiologicalDayWindow.assumedBedtime(day, zone))
    if (isWeeklyDepot) return PkHorizonBarSpan(0f, 1f, 1f, 1f, bedFrac, isWeeklyDepot = true)

    val startF = frac(takenAtEpochSec)
    val peakEndF = maxOf(startF, frac(maxOf(peakEndEpochSec, takenAtEpochSec + 1_800L)))
    // A dose whose clearance the engine could not place draws no clearance tail, rather than a made-up six hours.
    val resolvedSlow = clearSlowEpochSec ?: clearFastEpochSec
    val resolvedFast = clearFastEpochSec ?: resolvedSlow
    val fastF = if (resolvedFast == null || resolvedSlow == null) peakEndF else maxOf(peakEndF, frac(minOf(resolvedFast, resolvedSlow)))
    val slowF = if (resolvedFast == null || resolvedSlow == null) fastF else maxOf(fastF, frac(maxOf(resolvedFast, resolvedSlow)))
    return PkHorizonBarSpan(startF, peakEndF, fastF, slowF, bedFrac, isWeeklyDepot = false)
}

enum class PkActivityRowVisualKind {
    KINETIC_RIBBON, WEEKLY_DEPOT_BAND, PHASE_ENVELOPE, CREATINE_SATURATION, NONE,
}

data class GoosePkActivityRowModel(
    val doseId: String,
    val compoundId: String,
    val takenAtEpochSec: Long,
    val title: String,
    val subtitle: String,
    val anchoredTrailingValue: String,
    val trailingAccentRole: GooseChartColorRole? = null,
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
    val horizonSpan: PkHorizonBarSpan? = null,
    val superposedBedtimeSummary: String? = null,
    val stack: DoseStack? = null,
)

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
    val cid = spec?.id ?: resolveCanonicalPkCompoundId(dose.compoundId) ?: dose.compoundId
    val title = formatConsumerDoseTitle(dose, spec)
    val timeHm = formatEpochHm(dose.takenAtEpochSec, zone)
    val sourceBadge = formatDoseSourceBadge(dose.sourceKind, dose.userModified)
    val day = Instant.ofEpochSecond(windowStartEpochSec).atZone(zone).toLocalDate()

    if (dose.journalQuantity != null) return GoosePkActivityRowModel(dose.id, cid, dose.takenAtEpochSec, title, timeHm, "")
    if (dose.doseUnknown) {
        return GoosePkActivityRowModel(
            doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
            title = title, subtitle = "$timeHm · $sourceBadge · Excluded from summed mass",
            anchoredTrailingValue = if (dose.unreadable != null) "Cannot be read" else "Unrecorded", overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.NONE,
        )
    }

    val isTodayWindow = nowEpochSec in windowStartEpochSec..windowEndEpochSec
    return when (curve) {
        is PkCurveResult.SystemicMassCurve -> buildSystemicActivityRowModel(
            dose, spec, curve, day, windowEndEpochSec, nowEpochSec, bedtimeEpochSec, isTodayWindow,
            zone, title, timeHm, sourceBadge, overlapBadge, superposedBedtimeSummary,
        )
        is PkCurveResult.EthanolBacCurve -> buildEthanolActivityRowModel(
            dose, cid, curve, day, nowEpochSec, bedtimeEpochSec, isTodayWindow, zone, title, timeHm, sourceBadge, overlapBadge, superposedBedtimeSummary,
        )
        is PkCurveResult.PhaseEnvelopeCurve -> {
            val peakHm = curve.peakStartNominalEpochSec?.let { formatEpochHm(it, zone) }
            val endFast = curve.offsetEndFastEpochSec?.let { formatEpochHm(it, zone) }
            val endSlow = curve.offsetEndSlowEpochSec?.let { formatEpochHm(it, zone) }
            val windowTxt = buildString {
                if (peakHm != null) append("Peak ~$peakHm")
                if (endFast != null && endSlow != null) { if (isNotEmpty()) append(" · "); append("Ends $endFast–$endSlow (CC0)") }
                if (isEmpty()) append("Duration phase window (CC0)")
            }
            val horizon = computeSharedClockHorizonSpan(
                day, dose.takenAtEpochSec, curve.peakEndNominalEpochSec ?: (dose.takenAtEpochSec + 3_600L),
                curve.offsetEndFastEpochSec, curve.offsetEndSlowEpochSec ?: curve.offsetEndNominalEpochSec, bedtimeEpochSec, zone,
            )
            GoosePkActivityRowModel(
                doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
                title = title, subtitle = "$timeHm · $sourceBadge · $windowTxt",
                anchoredTrailingValue = endSlow?.let { "Ends ~$it" } ?: "Phase window",
                overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.PHASE_ENVELOPE,
                bedtimeTickFraction = horizon.bedtimeTickFraction, horizonSpan = horizon, superposedBedtimeSummary = superposedBedtimeSummary,
            )
        }
        is PkCurveResult.SaturationTimeline -> {
            val pct = curve.currentSaturationPct.roundToInt().coerceIn(0, 100)
            val totalDays = (spec?.model as? KineticModel.TissueSaturation)?.maintenanceDaysToSaturation ?: 28
            val estDay = ((curve.currentSaturationPct / 100.0) * totalDays).roundToInt().coerceIn(0, totalDays)
            GoosePkActivityRowModel(
                doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
                title = title, subtitle = "$timeHm · $sourceBadge · Maintenance Day $estDay/$totalDays",
                anchoredTrailingValue = "$pct% sat. now", trailingAccentRole = GooseChartColorRole.LAB,
                overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.CREATINE_SATURATION,
                saturationFraction = (curve.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f),
            )
        }
        is PkCurveResult.NonKinetic, null -> {
            val detail = when (val m = spec?.model) {
                is KineticModel.TissueStore -> linkedBiomarker?.let { "${it.displayName} ${it.value.roundToInt()} ${it.unit} (${it.date})" } ?: "Tissue-stored · Tracked by intake"
                is KineticModel.HomeostaticIntake -> m.absorptionWindowHours?.let { "${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)} GI window" } ?: "Homeostatic intake"
                else -> "Logged at $timeHm"
            }
            val qtyStr = JournalDoses.amount(dose).text
            GoosePkActivityRowModel(
                doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
                title = title, subtitle = "$timeHm · $sourceBadge · $detail", anchoredTrailingValue = "$qtyStr at $timeHm",
                overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.NONE,
            )
        }
    }
}

private fun buildSystemicActivityRowModel(
    dose: DoseEvent, spec: PkCompoundSpec?, curve: PkCurveResult.SystemicMassCurve, day: LocalDate,
    windowEndEpochSec: Long, nowEpochSec: Long, bedtimeEpochSec: Long?, isTodayWindow: Boolean,
    zone: ZoneId, title: String, timeHm: String, sourceBadge: String,
    overlapBadge: String?, superposedBedtimeSummary: String?,
): GoosePkActivityRowModel {
    val cid = spec?.id ?: dose.compoundId
    val isWeeklyLongActing = spec != null && (spec.halfLifeHours ?: 0.0) > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS
    val unit = curve.displayUnit
    val doseHour = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).hour
    val (anchorEpoch, anchorSuffix) = when {
        isWeeklyLongActing -> (if (isTodayWindow) nowEpochSec else windowEndEpochSec) to "active"
        bedtimeEpochSec != null && doseHour >= 12 && bedtimeEpochSec >= dose.takenAtEpochSec && curve.reaches(bedtimeEpochSec) -> bedtimeEpochSec to "at bed"
        isTodayWindow && nowEpochSec >= dose.takenAtEpochSec -> nowEpochSec to "now"
        else -> (curve.points.maxByOrNull { it.centralCanonical }?.epochSec ?: dose.takenAtEpochSec) to "peak"
    }
    val samplePt = curve.points.minByOrNull { abs(it.epochSec - anchorEpoch) }
    val nom = samplePt?.centralCanonical ?: 0.0
    val anchored = "${formatRangeForUnit(samplePt?.centralLowCanonical ?: nom, nom, samplePt?.centralHighCanonical ?: nom, unit, curve.isRibbonCollapsed)} $anchorSuffix"

    if (isWeeklyLongActing) {
        val postDays = ((anchorEpoch - dose.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
        val qty = JournalDoses.amount(dose).text
        val horizon = computeSharedClockHorizonSpan(day, dose.takenAtEpochSec, windowEndEpochSec, null, null, bedtimeEpochSec, zone, isWeeklyDepot = true)
        return GoosePkActivityRowModel(
            doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
            title = title, subtitle = "Day $postDays post-$qty · ${if (postDays in 1..4) "Peak window" else "Active depot"} · $sourceBadge",
            anchoredTrailingValue = anchored, trailingAccentRole = GooseChartColorRole.LAB,
            isPersonalOverride = curve.isRibbonCollapsed && (spec?.isUserOverride == true),
            overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.WEEKLY_DEPOT_BAND,
            depotTag = "D$postDays · $qty", bedtimeTickFraction = horizon.bedtimeTickFraction,
            horizonSpan = horizon, superposedBedtimeSummary = superposedBedtimeSummary,
        )
    }

    val clearNote = buildSystemicClearanceSubtitle(curve, spec, unit, zone)
    val peakSec = when (val m = spec?.model) {
        is KineticModel.Bateman1Comp -> (m.timeToPeakHours * 3_600.0).toLong().coerceAtLeast(1_800L)
        is KineticModel.BimodalRelease -> ((m.erLagHours + m.erDurationHours) * 3_600.0).toLong().coerceAtLeast(1_800L)
        else -> 3_600L
    }
    // Where the engine drew no clearance, the engine's own horizon for this compound's half-life stands in; a
    // compound with no half-life has no horizon at all, rather than a made-up four hours (Gate 1 P0-1).
    val defaultClearSec = PkClearanceHorizon.clearedByEpochSec(spec?.halfLifeHours, dose.takenAtEpochSec)
    val horizon = computeSharedClockHorizonSpan(
        day, dose.takenAtEpochSec, dose.takenAtEpochSec + peakSec,
        curve.clearBelowLowEpochSec ?: curve.clearBelowThresholdEpochSec ?: defaultClearSec,
        curve.clearBelowHighEpochSec ?: curve.clearBelowThresholdEpochSec ?: defaultClearSec,
        bedtimeEpochSec, zone,
    )
    return GoosePkActivityRowModel(
        doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
        title = title, subtitle = "$timeHm · $sourceBadge · $clearNote", anchoredTrailingValue = anchored,
        isPersonalOverride = curve.isRibbonCollapsed && (spec?.isUserOverride == true || dose.overrideHalfLifeHours != null),
        overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.KINETIC_RIBBON,
        isRibbonCollapsed = curve.isRibbonCollapsed, bedtimeTickFraction = horizon.bedtimeTickFraction,
        horizonSpan = horizon, superposedBedtimeSummary = superposedBedtimeSummary,
    )
}

private fun buildEthanolActivityRowModel(
    dose: DoseEvent, cid: String, curve: PkCurveResult.EthanolBacCurve, day: LocalDate,
    nowEpochSec: Long, bedtimeEpochSec: Long?, isTodayWindow: Boolean, zone: ZoneId,
    title: String, timeHm: String, sourceBadge: String, overlapBadge: String?, superposedBedtimeSummary: String?,
): GoosePkActivityRowModel {
    val anchorEpoch = when {
        bedtimeEpochSec != null && bedtimeEpochSec >= dose.takenAtEpochSec && curve.reaches(bedtimeEpochSec) -> bedtimeEpochSec
        isTodayWindow && nowEpochSec >= dose.takenAtEpochSec -> nowEpochSec
        else -> curve.points.maxByOrNull { it.michaelisMentenGdL }?.epochSec ?: dose.takenAtEpochSec
    }
    val anchorSuffix = when {
        bedtimeEpochSec != null && anchorEpoch == bedtimeEpochSec -> "at bed"
        isTodayWindow && anchorEpoch == nowEpochSec -> "now"
        else -> "peak"
    }
    val pt = curve.points.minByOrNull { abs(it.epochSec - anchorEpoch) }
    val nom = pt?.michaelisMentenGdL ?: 0.0
    val hi = pt?.mmHighGdL ?: nom
    val fastTs = curve.clearedByFastEpochSec
    val slowTs = curve.clearedBySlowEpochSec ?: curve.clearedByEpochSec
    val clearSpan = when {
        fastTs != null && slowTs != null -> "Cleared ${formatEpochHm(fastTs, zone)}–${formatEpochHm(slowTs, zone)}"
        slowTs != null -> "Cleared ~${formatEpochHm(slowTs, zone)}"
        else -> "Clearance estimate"
    }
    val horizon = computeSharedClockHorizonSpan(day, dose.takenAtEpochSec, dose.takenAtEpochSec + 2_700L, fastTs, slowTs, bedtimeEpochSec, zone)
    return GoosePkActivityRowModel(
        doseId = dose.id, compoundId = cid, takenAtEpochSec = dose.takenAtEpochSec,
        title = title, subtitle = "$timeHm · $sourceBadge · $clearSpan",
        // The level, by the one rule, at every level: under the clear threshold it used to read the clear time
        // (`Cleared ~22:55`) instead of the level. The clear time stays in the subtitle.
        anchoredTrailingValue = "${formatBacRange2Dec(pt?.mmLowGdL ?: nom, nom, hi)} $anchorSuffix",
        trailingAccentRole = GooseChartColorRole.WARNING, overlapBadge = overlapBadge,
        visualKind = PkActivityRowVisualKind.KINETIC_RIBBON, bedtimeTickFraction = horizon.bedtimeTickFraction,
        horizonSpan = horizon, superposedBedtimeSummary = superposedBedtimeSummary,
    )
}

internal fun buildPkActivityRowModelsFromSnapshot(
    snapshot: Pk24hSnapshot,
    nowEpochSec: Long = Instant.now().epochSecond,
    zone: ZoneId = ZoneId.systemDefault(),
    linkedBiomarkers: Map<String, BiomarkerReading> = emptyMap(),
    overlapBadgesByDoseId: Map<String, String> = emptyMap(),
): List<GoosePkActivityRowModel> {
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val givenBedtime = snapshot.nocturnalNadir.sleepStartEpochSec ?: snapshot.plannedBedtimeEpochSec
    val bedtime = givenBedtime ?: BiologicalDayWindow.assumedBedtime(snapshot.day, zone)
    val sortedToday = snapshot.todayDoses.sortedByDescending { it.takenAtEpochSec }
    val countByCompound = mutableMapOf<String, Int>()
    for (d in sortedToday) {
        if (d.doseUnknown) continue
        val resolvedId = resolveCanonicalPkCompoundId(d.compoundId, snapshot.allCompounds) ?: d.compoundId
        countByCompound[resolvedId] = (countByCompound[resolvedId] ?: 0) + 1
    }
    val seenMultiSummary = mutableSetOf<String>()

    return sortedToday.mapIndexed { idx, dose ->
        val resolvedId = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
        val curve = snapshot.curvesByCompoundId[resolvedId]
        val superposedSummary = if ((countByCompound[resolvedId] ?: 0) >= 2 && seenMultiSummary.add(resolvedId)) {
            formatSuperposedBedtimeSummary(curve, bedtime)
        } else null
        buildPkActivityRowModel(
            dose, specsById[resolvedId], curve, snapshot.windowStartEpochSec, snapshot.windowEndEpochSec,
            nowEpochSec, bedtime, zone, linkedBiomarkers[resolvedId], overlapBadgesByDoseId[dose.id], idx, superposedSummary,
        ).copy(stack = dose.stack).let { row ->
            val isAtBed = row.anchoredTrailingValue.endsWith("at bed") || superposedSummary != null
            if (givenBedtime == null && isAtBed) row.copy(subtitle = "${row.subtitle} · Bedtime ${Bedtime.withoutNights(snapshot.day, zone, null).words}") else row
        }
    }
}

/**
 * Whether the curve still has a level at [epochSec]. It ends with the day, at 04:00, and its last point is no level of a later hour. One
 * step of the curve past that point still counts.
 */
private fun PkCurveResult.reaches(epochSec: Long): Boolean {
    val times = when (this) {
        is PkCurveResult.SystemicMassCurve -> points.map { it.epochSec }
        is PkCurveResult.EthanolBacCurve -> points.map { it.epochSec }
        else -> return false
    }
    val last = times.lastOrNull() ?: return false
    return epochSec <= last + (if (times.size > 1) last - times[times.size - 2] else 0L)
}

private fun formatSuperposedBedtimeSummary(curve: PkCurveResult?, bedtimeEpochSec: Long): String? {
    if (curve?.reaches(bedtimeEpochSec) != true) return null
    return when (curve) {
        is PkCurveResult.SystemicMassCurve -> {
            val pt = curve.points.minByOrNull { abs(it.epochSec - bedtimeEpochSec) } ?: return null
            val hi = pt.centralHighCanonical ?: pt.centralCanonical
            if (hi <= 0.5) null else "Total ${formatRangeForUnit(pt.centralLowCanonical ?: pt.centralCanonical, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)} at bed"
        }
        is PkCurveResult.EthanolBacCurve -> {
            val pt = curve.points.minByOrNull { abs(it.epochSec - bedtimeEpochSec) } ?: return null
            val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
            if (hi < 0.005) null else "Total ${formatBacRange2Dec(pt.mmLowGdL ?: pt.michaelisMentenGdL, pt.michaelisMentenGdL, hi)} at bed"
        }
        else -> null
    }
}

private fun buildSystemicClearanceSubtitle(curve: PkCurveResult.SystemicMassCurve, spec: PkCompoundSpec?, unit: DoseUnit, zone: ZoneId): String {
    val threshold = (spec?.clearanceThresholdCanonical ?: spec?.bedtimeCautionCanonicalMg)?.let { "<${formatCanonicalForUnit(it, unit)}" }
    val loTs = curve.clearBelowLowEpochSec
    val hiTs = curve.clearBelowHighEpochSec
    val nomTs = curve.clearBelowThresholdEpochSec
    return when {
        curve.isRibbonCollapsed && nomTs != null -> {
            val hl = spec?.halfLifeHours?.let { "Custom half-life ${formatCompactHours(it)} · " }.orEmpty()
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
        else -> curve.halfLifeRangeHoursUsed?.let { "Half-life ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}" } ?: "Estimated"
    }
}

@Composable
internal fun DoseActivityItem(
    model: GoosePkActivityRowModel,
    onClick: (() -> Unit)? = null,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = GooseTheme.colors
    val dotColor = GooseCompoundColors.forCompound(model.compoundId)
    val sub = buildList {
        add(model.subtitle)
        if (model.isPersonalOverride) add("Custom half-life")
        else if (!model.overlapBadge.isNullOrBlank()) add(model.overlapBadge.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) })
        if (!compact && !model.superposedBedtimeSummary.isNullOrBlank()) add(model.superposedBedtimeSummary)
    }.joinToString(" · ")

    GooseCoreNavRow(
        title = model.title,
        subtitle = sub,
        leadingDotColor = dotColor,
        valueText = model.anchoredTrailingValue,
        chevron = onClick != null,
        onClick = onClick,
        modifier = modifier,
        belowContent = if (!compact && model.visualKind != PkActivityRowVisualKind.NONE) {
            {
                when (model.visualKind) {
                    PkActivityRowVisualKind.CREATINE_SATURATION -> GooseMeter(
                        MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf((model.saturationFraction ?: 0f).toDouble().coerceIn(0.0, 1.0)),
                            domain = 0.0..1.0,
                            signal = Signal.Neutral,
                            spoken = "Saturation",
                            colorOverride = dotColor,
                        ),
                    )
                    PkActivityRowVisualKind.KINETIC_RIBBON,
                    PkActivityRowVisualKind.PHASE_ENVELOPE,
                    PkActivityRowVisualKind.WEEKLY_DEPOT_BAND,
                    -> model.horizonSpan?.let { span ->
                        val frac = if (span.isWeeklyDepot) 1.0 else (if (model.isRibbonCollapsed) span.clearFastFraction else span.clearSlowFraction).toDouble().coerceIn(0.0, 1.0)
                        GooseMeter(
                            MeterSpec(
                                mode = MeterSpec.Mode.Track,
                                samples = listOf(frac),
                                domain = 0.0..1.0,
                                signal = Signal.Warning,
                                spoken = model.title,
                                colorOverride = dotColor.takeUnless { model.trailingAccentRole == GooseChartColorRole.WARNING },
                            ),
                        )
                    }
                    PkActivityRowVisualKind.NONE -> Unit
                }
            }
        } else null,
    )
}

@Composable
internal fun DayContextTagsLine(
    tags: Set<String>,
    prefixLabel: String? = "Also that day",
    showEmptyNote: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = GooseTheme.colors
    if (tags.isEmpty()) {
        if (showEmptyNote) CoreText("No other day factors noted", size = 12, color = colors.coreMeta, modifier = modifier)
        return
    }
    val text = buildString {
        if (!prefixLabel.isNullOrBlank()) append("$prefixLabel: ")
        append(tags.sorted().joinToString(" · ") { PkDayContextTag.displayLabel(it) })
    }
    GooseCoreStatusRow(title = text, dotColor = colors.signalWarning, modifier = modifier.padding(vertical = GooseSpacing.S4))
}
