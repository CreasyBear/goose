package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.noop.core.CoreBody
import com.noop.core.CoreEnergyDetail
import com.noop.core.DayKey
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.YAxisDomain
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val PLAN_WEIGHT_CHART_TAG = "plan-weight-chart"

internal fun energyMajorReadout(
    day: UnifiedEnergyHistoryDay?,
    selected: CoreEnergyDetail.Summary?,
    selectedDay: String,
    eatenKcal: Double?,
): String {
    if (day == null) {
        val burn = selected?.total ?: return "${GooseFoodEnergyModels.formatShortDayLabel(selectedDay)} · no burn measured"
        return buildList {
            add(GooseFoodEnergyModels.formatShortDayLabel(selectedDay))
            add("${burnedWord(selectedDay)} ${formatFoodKcal(burn)} kcal")
            eatenKcal?.takeIf { it > 0.0 }?.let { add("eaten ${formatFoodKcal(it)}") }
        }.joinToString(" · ")
    }
    return buildList {
        add(GooseFoodEnergyModels.formatShortDayLabel(day.dayKey))
        add(day.totalBurnKcal?.let { "${burnedWord(day.dayKey)} ${formatFoodKcal(it)} kcal" } ?: "no burn measured")
        day.intakeKcal?.let { add("eaten ${formatFoodKcal(it)}") }
        day.scaleWeightKg?.let { add(String.format(Locale.US, "%.1f kg", it)) }
    }.joinToString(" · ")
}

internal fun energyBalanceContext(eatenKcal: Double?, burnKcal: Double?): String? {
    val eaten = eatenKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    val burn = burnKcal?.takeIf { it.isFinite() && it > 0.0 } ?: return "eaten ${formatFoodKcal(eaten)} kcal"
    val diff = (eaten - burn).roundToInt()
    return "eaten ${formatFoodKcal(eaten)} · " + when {
        diff > 0 -> "${formatFoodKcal(diff.toDouble())} over burn"
        diff < 0 -> "${formatFoodKcal(abs(diff).toDouble())} under burn"
        else -> "level with burn"
    }
}

private fun energyHistorySeries(model: UnifiedEnergyHistoryModel, zoneId: String): GooseChartSeries {
    val points = model.days.map { d ->
        ChartPoint(
            xKey = d.dayKey,
            xFraction = ((d.slotIdx + 0.5) / 30.0).coerceIn(0.0, 1.0),
            day = DayKey.parseOrNull(d.dayKey),
            value = d.totalBurnKcal,
            secondaryValue = d.intakeKcal ?: d.scaleWeightKg,
        )
    }
    val hasIntake = model.days.any { it.intakeKcal != null }
    val secondary = if (!hasIntake) emptyList() else points.map { p ->
        val dayIntake = model.days.firstOrNull { it.dayKey == p.xKey }?.intakeKcal
        p.copy(value = dayIntake, min = dayIntake, max = dayIntake, quality = if (dayIntake != null) PointQuality.SCORED else PointQuality.GAP)
    }
    val ticks = listOf(
        PositionedXTick(0.02, GooseFoodEnergyModels.formatShortDayLabel(model.firstDateIso)),
        PositionedXTick(0.98, GooseFoodEnergyModels.formatShortDayLabel(model.lastDateIso)),
    )
    return GooseChartSeries(
        datasetKey = DatasetKey("energy", "history30d", model.todayKey, zoneId, model.days.size.toLong()),
        kicker = "BURNED",
        title = "30 days",
        unit = "kcal",
        markStyle = ChartMarkStyle.BAR,
        colorRole = GooseChartColorRole.STRAIN,
        points = points,
        secondaryPoints = secondary,
        secondaryLabel = "EATEN".takeIf { secondary.isNotEmpty() },
        secondaryUnit = "kcal".takeIf { secondary.isNotEmpty() },
        targetLineValue = model.usualBurnKcal,
        targetLineLabel = model.usualBurnKcal?.let { "USUAL ${formatFoodKcal(it)}" },
        xTicks = ticks,
        explicitYDomain = YAxisDomain(0.0, model.burnMaxKcal),
        yFormatter = { formatFoodKcal(it) },
        valueFormatter = { formatFoodKcal(it) },
        supportsNudge = true,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FoodEnergyMajor(
    detail: CoreEnergyDetail.Detail?,
    bodySnapshot: CoreBody.Snapshot?,
    dayKey: String,
    eatenKcal: Double?,
    segment: FoodEnergySegment,
    onSegment: (FoodEnergySegment) -> Unit,
    onSelectDay: (String) -> Unit,
    onOpenDay: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val selected = detail?.selected
    val model = remember(detail, bodySnapshot) { detail?.let { GooseFoodEnergyModels.buildUnifiedEnergyHistory30d(it, bodySnapshot) } }
    var scrubbedIdx by remember(detail?.day, model) { mutableStateOf<Int?>(null) }
    val activeDay = remember(scrubbedIdx, model, detail?.day) {
        val idx = scrubbedIdx
        if (idx != null) model?.days?.getOrNull(idx) else model?.days?.firstOrNull { it.dayKey == detail?.day }
    }
    val isToday = detail != null && detail.day == detail.today
    val projected = if (isToday && selected?.projectedLow != null && selected.projectedHigh != null) {
        "projected ${formatFoodKcal(selected.projectedLow)}–${formatFoodKcal(selected.projectedHigh)}"
    } else null
    val context = listOfNotNull(projected, energyBalanceContext(eatenKcal, selected?.total)).joinToString(" · ")
        .ifEmpty { if (selected?.total == null) "No heart-rate or profile burn for ${GooseFoodEnergyModels.formatShortDayLabel(dayKey)}" else null }
    val readoutDay = activeDay?.dayKey ?: dayKey

    GooseMajorInstrument(
        kicker = "ENERGY IN AND OUT · 30 DAYS",
        value = selected?.total?.let(::formatFoodKcal) ?: "—",
        unit = if (isToday) "kcal burned so far" else "kcal burned",
        statusRight = selected?.confidenceLabel?.takeIf { it.isNotBlank() }?.lowercase(Locale.US) ?: "measured",
        comparison = detail?.usualTotal?.let { "usual ${formatFoodKcal(it)}" },
        contextLine = context,
        tabs = { FoodSegmentNav(segment, onSegment) },
        plot = { plotMod ->
            Box(plotMod) {
                if (model == null || model.days.isEmpty()) {
                    Text("No energy or weight recorded in these 30 days", Modifier.align(Alignment.Center), style = GooseType.Caption.copy(color = tokens.contentTertiary))
                } else {
                    val series = remember(model) { energyHistorySeries(model, ZoneId.systemDefault().id) }
                    Column(Modifier.fillMaxWidth()) {
                        GooseScrubbableChart(
                            series = series,
                            plotHeight = GoosePlotHeight.Compact,
                            showReadout = false,
                            showRangeStrip = false,
                            expandToFillParent = true,
                            onActiveIndexChanged = { idx ->
                                scrubbedIdx = idx
                                idx?.let { model.days.getOrNull(it)?.dayKey }?.let(onSelectDay)
                            },
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S4),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            UnifiedHistoryLegendItem(color = tokens.signalSleep, label = "Basal")
                            UnifiedHistoryLegendItem(color = tokens.signalStrain, label = "Active")
                            if (model.days.any { it.intakeKcal != null }) UnifiedHistoryLegendItem(color = tokens.signalRecoveryHigh, label = "EATEN")
                            if (model.weightDomainKg != null) UnifiedHistoryLegendItem(color = tokens.contentPrimary, label = "Scale kg")
                            if (model.usualBurnKcal != null) UnifiedHistoryLegendItem(color = tokens.contentSecondary, label = "Usual")
                        }
                    }
                }
            }
        },
        readout = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = energyMajorReadout(activeDay, selected, dayKey, eatenKcal),
                    modifier = Modifier.weight(1f),
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                GooseTextDoor("Open day ›", onClick = { onOpenDay(readoutDay) })
            }
        },
        source = selected?.compactLine?.takeIf { it.isNotBlank() } ?: selected?.sourceLabel?.takeIf { it.isNotBlank() } ?: "No strap energy for this day",
    )
}

internal data class PlanWeighIn(val day: String, val kg: Double)

internal fun planWeighIns(snapshot: CoreBody.Snapshot?, todayKey: String): List<PlanWeighIn> {
    val today = DayKey.parseOrNull(todayKey)
    val from = today?.minusDays(89)?.let { DayKey.format(it) }
    return snapshot?.weighIns.orEmpty()
        .filter { it.value.isFinite() && it.value > 0.0 }
        .sortedWith(compareBy<CoreBody.Reading> { it.day }.thenBy { it.takenAt ?: 0L })
        .associateBy { it.day }.values
        .map { PlanWeighIn(it.day, it.value) }
        .sortedBy { it.day }
        .filter { from == null || (it.day >= from && it.day <= todayKey) }
}

internal fun planReadout(weighIn: PlanWeighIn?): String =
    weighIn?.let { "${GooseFoodEnergyModels.formatShortDayLabel(it.day)} · ${String.format(Locale.US, "%.1f kg", it.kg)} · weigh-in" }
        ?: "No weigh-ins in the last 90 days"

@Composable
internal fun PlanNoWeighInsItem(snap: FoodEnergySnapshot) {
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = "Weight",
            trailingText = "No weigh-ins",
            showChevron = false,
            subtitle = snap.dietPlanDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }?.let {
                "${foodTargetText(it, snap.dietPlanDay.takeIf { d -> d.isTrainingDay }?.activeBonusKcal)} kcal plan"
            },
        )
    }
}

internal fun planWeightSeries(weighIns: List<PlanWeighIn>, todayKey: String, zoneId: String): GooseChartSeries {
    val today = DayKey.parseOrNull(todayKey) ?: LocalDate.now()
    val start = today.minusDays(89)
    val points = weighIns.map { wi ->
        val day = DayKey.parseOrNull(wi.day)
        val offset = day?.let { ChronoUnit.DAYS.between(start, it).toDouble() } ?: 0.0
        ChartPoint(xKey = wi.day, xFraction = ((offset + 0.5) / 90.0).coerceIn(0.0, 1.0), day = day, value = wi.kg)
    }
    return GooseChartSeries(
        datasetKey = DatasetKey("body", "plan_weight", todayKey, zoneId, weighIns.size.toLong()),
        kicker = "WEIGHT",
        title = "Weigh-ins · 90 days",
        unit = "kg",
        markStyle = ChartMarkStyle.LINE_WITH_DOTS,
        colorRole = GooseChartColorRole.PRIMARY,
        points = points,
        domainPolicy = DomainPolicy(minPadding = 0.5, paddingFraction = 0.2),
        yFormatter = { String.format(Locale.US, "%.1f", it) },
        valueFormatter = { String.format(Locale.US, "%.1f", it) },
        supportsNudge = true,
    )
}

@Composable
internal fun FoodPlanMajor(
    snap: FoodEnergySnapshot,
    segment: FoodEnergySegment,
    onSegment: (FoodEnergySegment) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val weighIns = remember(snap.bodySnapshot, snap.todayKey) { planWeighIns(snap.bodySnapshot, snap.todayKey) }
    var pinned by remember(weighIns) { mutableStateOf<Int?>(null) }
    val shown = pinned?.let { weighIns.getOrNull(it) } ?: weighIns.lastOrNull()
    val trend = snap.dietPlanDay?.trendKgPerWeek?.takeIf { it.isFinite() }

    val canonical = remember(snap) { snap.canonicalEnergy() }

    if (weighIns.isEmpty()) {
        val score = (snap.aheiScore ?: snap.week?.score)?.takeIf { it.loggedDays > 0 && it.score.isFinite() }
        val ledger = remember(score, snap.profileSex) {
            score?.let { GooseFoodPlanModels.buildAheiLedger(it, snap.profileSex == "male") }
        }
        val bars = remember(ledger) {
            ledger?.let(GooseFoodPlanModels::buildAheiButterflyBars).orEmpty()
                .sortedByDescending { abs(it.signedPoints) }
                .take(4)
        }
        val qualityContext = listOfNotNull(
            ledger?.nova4Text,
            canonical.targetProteinG?.let { "protein ${it.roundToInt()} g/day" }.takeIf { snap.dietPlanDay != null },
            GooseFoodEnergyModels.formatPlanDayContextLine(snap.dietPlanDay)?.lowercase(Locale.US),
        ).joinToString(" · ").ifEmpty {
            if (ledger == null) "${snap.week?.loggedDays ?: 0} of 7 days logged" else null
        }
        val qualityComparison = ledger?.scoreLabel
            ?: snap.dietPlanDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }?.let {
                "${foodTargetText(it, snap.dietPlanDay.takeIf { d -> d.isTrainingDay }?.activeBonusKcal)} kcal"
            } ?: "no plan"

        GooseMajorInstrument(
            kicker = "Diet quality",
            value = ledger?.scoreInt?.toString() ?: "—",
            unit = if (ledger != null) "/ 100" else null,
            useMonumentOdometer = true,
            statusRight = if (ledger != null) "${ledger.loggedDays}d logged" else "7d window",
            comparison = qualityComparison,
            contextLine = qualityContext,
            tabs = { FoodSegmentNav(segment, onSegment) },
            plot = { plotMod ->
                Box(plotMod) {
                    if (bars.isEmpty()) {
                        Text(
                            text = "Log meals across 5 days to unlock diet quality",
                            modifier = Modifier.align(Alignment.Center),
                            style = GooseType.Caption.copy(color = tokens.contentTertiary),
                        )
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().align(Alignment.Center),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        ) {
                            bars.forEach { bar ->
                                val barColor = if (bar.isDeduction) tokens.signalWarning else tokens.signalRecoveryHigh
                                val signedNorm = (bar.signedPoints / 10.0).coerceIn(-1.0, 1.0)
                                Column(Modifier.fillMaxWidth()) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            text = bar.displayName,
                                            style = GooseType.Caption.copy(color = tokens.contentPrimary),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${bar.amountText} · ${bar.signedPointsText}",
                                            style = GooseType.Caption.copy(color = barColor),
                                            maxLines = 1,
                                        )
                                    }
                                    Spacer(Modifier.height(GooseSpacing.S4))
                                    GooseDivergingEffectBar(value = signedNorm, color = barColor)
                                }
                            }
                        }
                    }
                }
            },
            readout = {
                Text(
                    text = if (ledger != null) {
                        "${ledger.adds.size} positive factors · ${ledger.costs.size} limit deductions"
                    } else {
                        "Add meals to unlock diet quality breakdown"
                    },
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            source = "Diet quality · 7-day food log",
        )
        return
    }

    val context = listOfNotNull(
        trend?.let { String.format(Locale.US, "%+.2f kg/wk trend", it) },
        canonical.targetProteinG?.let { "protein ${it.roundToInt()} g/day" }.takeIf { snap.dietPlanDay != null },
        GooseFoodEnergyModels.formatPlanDayContextLine(snap.dietPlanDay)?.lowercase(Locale.US),
    ).joinToString(" · ").ifEmpty { "${weighIns.size} weigh-ins" }

    GooseMajorInstrument(
        kicker = "Weight and plan · 90 days",
        value = weighIns.lastOrNull()?.let { String.format(Locale.US, "%.1f", it.kg) } ?: "—",
        unit = "kg latest",
        statusRight = "measured",
        comparison = snap.dietPlanDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }?.let {
            "${foodTargetText(it, snap.dietPlanDay.takeIf { d -> d.isTrainingDay }?.activeBonusKcal)} kcal"
        } ?: "no plan",
        contextLine = context,
        tabs = { FoodSegmentNav(segment, onSegment) },
        plot = { plotMod ->
            val series = remember(weighIns, snap.todayKey) { planWeightSeries(weighIns, snap.todayKey, ZoneId.systemDefault().id) }
            Box(plotMod) {
                GooseScrubbableChart(
                    series = series,
                    modifier = Modifier.testTag(PLAN_WEIGHT_CHART_TAG),
                    plotHeight = GoosePlotHeight.Standard,
                    showReadout = false,
                    showRangeStrip = false,
                    expandToFillParent = true,
                    onActiveIndexChanged = { pinned = it },
                )
            }
        },
        readout = {
            Text(planReadout(shown), style = GooseType.Caption.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        source = "Scale weigh-ins · ${weighIns.size} in 90 days",
    )
}
