package com.noop.ui.biohack

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkSimilarDayMatcher
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.ScrubReadout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val PK_HORIZON_START_HOUR: Int = 6
internal const val PK_HORIZON_SPAN_HOURS: Int = 20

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
    val horizonStartSec = day.atTime(PK_HORIZON_START_HOUR, 0).atZone(zone).toEpochSecond()
    val spanSec = (PK_HORIZON_SPAN_HOURS * 3_600L).toDouble()
    fun frac(ts: Long): Float = ((ts - horizonStartSec).toDouble() / spanSec).toFloat().coerceIn(0f, 1f)

    val defaultBedSec = day.atTime(23, 0).atZone(zone).toEpochSecond()
    val bedFrac = frac(bedtimeEpochSec ?: defaultBedSec)
    if (isWeeklyDepot) return PkHorizonBarSpan(0f, 1f, 1f, 1f, bedFrac, isWeeklyDepot = true)

    val startF = frac(takenAtEpochSec)
    val peakEndF = maxOf(startF, frac(maxOf(peakEndEpochSec, takenAtEpochSec + 1_800L)))
    val resolvedSlow = clearSlowEpochSec ?: clearFastEpochSec ?: (takenAtEpochSec + 6L * 3_600L)
    val resolvedFast = clearFastEpochSec ?: resolvedSlow
    val fastF = maxOf(peakEndF, frac(minOf(resolvedFast, resolvedSlow)))
    val slowF = maxOf(fastF, frac(maxOf(resolvedFast, resolvedSlow)))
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
            anchoredTrailingValue = "Unrecorded", overlapBadge = overlapBadge, visualKind = PkActivityRowVisualKind.NONE,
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
            val qtyStr = DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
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
        bedtimeEpochSec != null && doseHour >= 12 && bedtimeEpochSec >= dose.takenAtEpochSec -> bedtimeEpochSec to "at bed"
        isTodayWindow && nowEpochSec >= dose.takenAtEpochSec -> nowEpochSec to "now"
        else -> (curve.points.maxByOrNull { it.centralCanonical }?.epochSec ?: dose.takenAtEpochSec) to "peak"
    }
    val samplePt = curve.points.minByOrNull { abs(it.epochSec - anchorEpoch) }
    val nom = samplePt?.centralCanonical ?: 0.0
    val anchored = "${formatRangeForUnit(samplePt?.centralLowCanonical ?: nom, nom, samplePt?.centralHighCanonical ?: nom, unit, curve.isRibbonCollapsed)} $anchorSuffix"

    if (isWeeklyLongActing) {
        val postDays = ((anchorEpoch - dose.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
        val qty = DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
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
    val defaultClearSec = dose.takenAtEpochSec + ((spec?.halfLifeHours ?: 4.0) * 2.5 * 3_600.0).toLong()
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
        bedtimeEpochSec != null && bedtimeEpochSec >= dose.takenAtEpochSec -> bedtimeEpochSec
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
        anchoredTrailingValue = if (hi >= 0.005) "${formatBacRange2Dec(pt?.mmLowGdL ?: nom, nom, hi)} $anchorSuffix" else clearSpan,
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
    val bedtime = snapshot.nocturnalNadir.sleepStartEpochSec ?: snapshot.day.atTime(23, 0).atZone(zone).toEpochSecond()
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
        ).copy(stack = dose.stack)
    }
}

private fun formatSuperposedBedtimeSummary(curve: PkCurveResult?, bedtimeEpochSec: Long): String? {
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
    val tokens = GooseTheme.tokens
    val dotColor = GooseCompoundColors.forCompound(model.compoundId, tokens)
    val trailingColor = model.trailingAccentRole?.let { role ->
        if (role == GooseChartColorRole.WARNING) tokens.signalWarning else dotColor
    } ?: if (model.anchoredTrailingValue == "Unrecorded") tokens.contentTertiary else tokens.contentPrimary
    val sub = buildList {
        add(model.subtitle)
        if (model.isPersonalOverride) add("Custom half-life")
        else if (!model.overlapBadge.isNullOrBlank()) add(model.overlapBadge.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) })
        if (!compact && !model.superposedBedtimeSummary.isNullOrBlank()) add(model.superposedBedtimeSummary)
    }.joinToString(" · ")

    GooseRecordRow(
        title = model.title,
        subtitle = sub,
        subtitleMaxLines = 2,
        leadingDotColor = dotColor,
        trailingText = model.anchoredTrailingValue,
        trailingColor = trailingColor,
        showChevron = onClick != null,
        onClick = onClick,
        modifier = modifier,
        belowContent = if (!compact && model.visualKind != PkActivityRowVisualKind.NONE) {
            {
                when (model.visualKind) {
                    PkActivityRowVisualKind.CREATINE_SATURATION -> GooseProportionTrack(
                        shares = listOf(GooseProportionShare(model.saturationFraction ?: 0f, tokens.signalLabActive)),
                    )
                    PkActivityRowVisualKind.KINETIC_RIBBON,
                    PkActivityRowVisualKind.PHASE_ENVELOPE,
                    PkActivityRowVisualKind.WEEKLY_DEPOT_BAND,
                    -> model.horizonSpan?.let { span ->
                        val shares = if (span.isWeeklyDepot) listOf(GooseProportionShare(1f, dotColor.copy(alpha = 0.4f)))
                        else {
                            val fadeEnd = if (model.isRibbonCollapsed) span.clearFastFraction else span.clearSlowFraction
                            listOf(
                                GooseProportionShare(span.startFraction, Color.Transparent),
                                GooseProportionShare((span.peakEndFraction - span.startFraction).coerceAtLeast(0.02f), dotColor),
                                GooseProportionShare((fadeEnd - span.peakEndFraction).coerceAtLeast(0f), dotColor.copy(alpha = 0.35f)),
                            )
                        }
                        GooseProportionTrack(shares = shares, marker = span.bedtimeTickFraction, markerColor = tokens.signalSleep)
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
    val tokens = GooseTheme.tokens
    if (tags.isEmpty()) {
        if (showEmptyNote) Text("No other day factors noted", style = GooseType.Caption.copy(color = tokens.contentTertiary), modifier = modifier)
        return
    }
    val text = buildString {
        if (!prefixLabel.isNullOrBlank()) append("$prefixLabel: ")
        append(tags.sorted().joinToString(" · ") { PkDayContextTag.displayLabel(it) })
    }
    GooseStatusStrip(title = text, dotColor = tokens.signalWarning, modifier = modifier.padding(vertical = GooseSpacing.S4))
}

internal fun defaultScrubReadout(series: GooseChartSeries, pt: ChartPoint): ScrubReadout {
    val dates = ModelClock.formats
    val primaryLabel = when {
        series.isBucketedAggregate && pt.day != null && pt.endDay != null ->
            "${dates.dayMonth(pt.day).uppercase(Locale.US)} – ${dates.dayMonth(pt.endDay).uppercase(Locale.US)} · ${pt.observedDays} OF ${pt.expectedDays} ${series.coverageUnit}"
        pt.day != null -> dates.weekdayDayMonth(pt.day).uppercase(Locale.US)
        else -> pt.xKey.uppercase(Locale.US)
    }
    val contextLabel = buildString {
        append(series.kicker)
        if (pt.secondaryValue != null && series.secondaryLabel != null) {
            append(" · ${series.secondaryLabel} ${pt.secondaryValue.roundToInt()} ${series.secondaryUnit.orEmpty()}".trimEnd())
        }
    }
    val isGap = !pt.isMeasured || pt.value == null
    val valueText = if (isGap) "—" else series.valueFormatter(pt.value!!)
    val deltaOrTag = when {
        isGap -> pt.qualityTag ?: "No data"
        pt.qualityTag != null && pt.quality != PointQuality.SCORED -> pt.qualityTag
        series.isBucketedAggregate && pt.min != null && pt.max != null -> "${series.valueFormatter(pt.min)}–${series.valueFormatter(pt.max)}"
        else -> pt.deltaText ?: pt.qualityTag
    }
    val actionLabel = when {
        !series.supportsDayJump -> null
        series.isBucketedAggregate && pt.endDay != null -> "Zoom ›"
        pt.day != null -> "Open day ›"
        else -> null
    }
    return ScrubReadout(
        primaryLabel = primaryLabel,
        contextLabel = contextLabel,
        valueText = valueText,
        deltaOrTag = deltaOrTag,
        isGapOrMissing = isGap,
        isWarning = pt.isOutOfRange,
        valueColorRole = if (series.colorRole == GooseChartColorRole.RECOVERY && !isGap) GooseChartColorRole.RECOVERY else null,
        actionLabel = actionLabel,
        actionDay = pt.endDay ?: pt.day,
    )
}
