package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.biohack.PkActiveCompoundWindowItem
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.WeekEntryPage
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun formatActiveItemAnchoredRange(item: PkActiveCompoundWindowItem, anchorLabel: String): String = when {
    item.isEthanol -> if (item.startHigh >= 0.005) "${formatBacRange2Dec(item.startLow, item.startNominal, item.startHigh)} $anchorLabel" else "Cleared $anchorLabel"
    item.isPhaseEnvelope -> {
        val lo = (item.startLow * 100.0).roundToInt().coerceIn(0, 100)
        val hi = (item.startHigh * 100.0).roundToInt().coerceIn(0, 100)
        if (lo == hi) "$hi% phase $anchorLabel" else "$lo–$hi% phase $anchorLabel"
    }
    !item.isKinetic -> "${DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()} logged"
    item.displayUnit != null -> "${formatRangeForUnit(item.startLow, item.startNominal, item.startHigh, item.displayUnit, item.isRibbonCollapsed)} $anchorLabel"
    else -> "${formatTrimmedPlotNumber(item.startNominal)} ${item.unitLabel} $anchorLabel"
}

internal fun workoutPanelRequiresEthanolDisclaimer(snapshot: PkActiveWindowSnapshot): Boolean =
    snapshot.activeCompounds.any { it.isEthanol }

@Composable
internal fun WorkoutSubstancesBlock(
    snapshot: PkActiveWindowSnapshot,
    epochDay: Long,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    onLogDose: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    GooseSection(title = "Active during session", trailingDoor = "${GooseGlossary.ON_BOARD} ›", onTrailingClick = onOpenBodyLoadPk, modifier = modifier) {
        if (snapshot.activeCompounds.isEmpty()) {
            GooseEmptyState(
                title = "No active compounds estimated during this session",
                actionLabel = if (onLogDose != null) "Log dose" else null,
                onAction = onLogDose,
            )
            return@GooseSection
        }
        snapshot.activeCompounds.forEachIndexed { idx, item ->
            val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
            val targetEpochDay = if (item.primaryDoseTakenAtEpochSec > 0L) {
                Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate().toEpochDay()
            } else epochDay
            val primaryHm = dates.time(item.primaryDoseTakenAtEpochSec, zone)
            val keyText = if (item.isLongActingWeekly && item.postDoseDay != null) {
                val phase = if (item.postDoseDay in 1..4) "Day ${item.postDoseDay} peak" else "Day ${item.postDoseDay}"
                "$displayName · $phase"
            } else "$displayName · $primaryHm"
            val deltaText = when {
                item.isRibbonCollapsed -> "Custom half-life"
                item.isPhaseEnvelope -> "CC0 phase"
                else -> null
            }
            GooseKeyValueRow(
                key = keyText,
                value = formatActiveItemAnchoredRange(item, "at start"),
                valueColor = if (item.isEthanol) tokens.signalWarning else tokens.contentPrimary,
                delta = deltaText,
                showChevron = true,
                showRule = idx < snapshot.activeCompounds.lastIndex,
                onClick = { onOpenDoseDetail(item.primaryDoseId, targetEpochDay) },
            )
        }
        if (workoutPanelRequiresEthanolDisclaimer(snapshot)) {
            Spacer(Modifier.height(GooseSpacing.S8))
            Text(PkEthanolModel.EPISTEMIC_DISCLAIMER, style = GooseType.Caption.copy(color = tokens.signalWarning))
        }
    }
}

internal fun formatOvernightPkSummaryAtEpoch(snapshot: PkPreSleepContextSnapshot?, epochSec: Long): String? {
    if (snapshot == null || snapshot.activeCompounds.isEmpty()) return null
    val parts = mutableListOf<String>()
    for (item in snapshot.activeCompounds) {
        if (!item.isKinetic) continue
        val name = formatConsumerCompoundName(item.compoundId, item.compoundName)
        when (val curve = item.curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.centralHighCanonical ?: pt.centralCanonical
                if (hi >= 0.05) {
                    val range = formatRangeForUnit(pt.centralLowCanonical ?: pt.centralCanonical, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    parts.add("$name ${if (curve.isRibbonCollapsed) range else "$range est."}")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) parts.add("$name ${formatBacRange2Dec(pt.mmLowGdL ?: pt.michaelisMentenGdL, pt.michaelisMentenGdL, hi)}")
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hiPct = ((pt.centralHighCanonical ?: pt.centralCanonical) * 100.0).roundToInt().coerceIn(0, 100)
                if (hiPct >= 5) {
                    val loPct = ((pt.centralLowCanonical ?: pt.centralCanonical) * 100.0).roundToInt().coerceIn(0, 100)
                    parts.add("$name ${if (loPct == hiPct) "$hiPct%" else "$loPct–$hiPct%"} phase")
                }
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

internal val PkPreSleepContextSnapshot.hasOvernightEntries: Boolean
    get() = activeCompounds.isNotEmpty() || nightDoses.isNotEmpty() || weeklyDepots.isNotEmpty() || lastMealEpochSec != null

internal val PkPreSleepContextSnapshot.hasOvernightContent: Boolean
    get() = hasOvernightEntries || contextTags.isNotEmpty()

internal fun PkPreSleepContextSnapshot.hasLoggedContext(): Boolean =
    activeCompounds.isNotEmpty() || weeklyDepots.isNotEmpty() || ethanolActiveDuringSleep || lastMealEpochSec != null ||
        PkDayContextTag.ALCOHOL in contextTags || PkDayContextTag.LATE_MEAL in contextTags

@Composable
internal fun SleepOvernightSummary(
    snapshot: PkPreSleepContextSnapshot,
    zone: ZoneId,
    onOpenDoseDetail: (String, Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
) {
    if (!snapshot.hasOvernightContent) return
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val onset = dates.time(snapshot.nightStartEpochSec, zone)
    Column(Modifier.fillMaxWidth()) {
        snapshot.bedtimeLoad.forEach { item ->
            val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
            val fast = snapshot.ethanolClearedFastEpochSec
            val slow = snapshot.ethanolClearedSlowEpochSec
            val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
            val primaryHm = dates.time(item.primaryDoseTakenAtEpochSec, zone)
            GooseRecordRow(
                title = formatConsumerCompoundName(item.compoundId, item.compoundName),
                subtitle = "$primaryHm ($qty)" +
                    if (item.isEthanol && fast != null && slow != null) "\nClear between ${dates.time(fast, zone)} and ${dates.time(slow, zone)}" else "",
                subtitleMaxLines = 2,
                trailingText = if (item.isEthanol && item.startHigh in 0.005..0.02) "Trace at $onset" else formatActiveItemAnchoredRange(item, "at $onset"),
                trailingColor = tokens.contentPrimary,
                leadingDotColor = GooseCompoundColors.forCompound(item.compoundId, tokens),
                onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
            )
        }
        snapshot.nightDoses.forEach { dose ->
            val nightHm = dates.time(dose.takenAtEpochSec, zone)
            GooseRecordRow(
                title = formatConsumerCompoundName(dose.compoundId, dose.compoundName),
                subtitle = "$nightHm (${DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()})",
                trailingText = "Taken during the night",
                onClick = { onOpenDoseDetail(dose.id, Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate().toEpochDay()) },
            )
        }
        snapshot.lastMealEpochSec?.let { mealAt ->
            GooseKeyValueRow(
                key = "Last meal",
                value = dates.time(mealAt, zone) + (snapshot.lastMealToBedMinutes?.let { " · ${formatMealGapDuration(it)} before bed" } ?: ""),
                valueColor = if (snapshot.isLateMeal) tokens.signalWarning else tokens.contentPrimary,
            )
        }
        if (snapshot.contextTags.isNotEmpty()) {
            GooseKeyValueRow(
                key = "Day",
                value = snapshot.contextTags.sorted().joinToString(", ") { PkDayContextTag.displayLabel(it).lowercase(Locale.US) }.replaceFirstChar { it.titlecase(Locale.US) },
            )
        }
        if (snapshot.bedtimeLoad.isNotEmpty() || snapshot.nightDoses.isNotEmpty()) {
            GooseRecordRow(title = "Evening ${GooseGlossary.ON_BOARD.lowercase(Locale.US)}", onClick = onOpenBodyLoadPk)
        }
    }
}

@Composable
internal fun RecoveryLastNightBlock(
    snapshot: PkPreSleepContextSnapshot,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenPriorEveningPk: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val sleepStartHm = remember(snapshot.nightStartEpochSec, zone, dates) { dates.time(snapshot.nightStartEpochSec, zone) }
    var open by rememberSaveable(snapshot.priorEveningDay) { mutableStateOf(false) }

    if (!snapshot.hasLoggedContext()) {
        if (snapshot.contextTags.isEmpty() && snapshot.rhrNadirOffsetHours == null) return
        GooseSection(title = "Overnight context", modifier = modifier) {
            if (snapshot.contextTags.isNotEmpty()) {
                Text(snapshot.contextTags.sorted().joinToString(" · ", transform = PkDayContextTag::displayLabel), style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
            snapshot.rhrNadirOffsetHours?.let { offsetH ->
                val lowestEpoch = snapshot.nightStartEpochSec + (offsetH * 3_600.0).toLong()
                GooseKeyValueRow(
                    key = "Lowest RHR offset",
                    value = "+${String.format(Locale.US, "%.1f", offsetH)}h (${dates.time(lowestEpoch, zone)})",
                    valueColor = if (offsetH >= 4.5) tokens.signalWarning else tokens.contentPrimary,
                    showRule = false,
                )
            }
        }
        return
    }

    val names = (snapshot.bedtimeLoad.map { formatConsumerCompoundName(it.compoundId, it.compoundName) } + snapshot.weeklyDepots.map { formatConsumerCompoundName(it.compoundId, it.compoundName) }).distinct()
    Column(modifier.fillMaxWidth()) {
        GooseRecordRow(
            title = "Last night’s ${GooseGlossary.ON_BOARD.lowercase(Locale.US)}",
            subtitle = names.joinToString(" · ").ifBlank { dates.weekdayDayMonth(snapshot.priorEveningDay) },
            showChevron = false,
            expanded = open,
            onClick = { open = !open },
        )
        if (open) {
            GooseSection(title = "At sleep onset · $sleepStartHm", trailingDoor = "Prior evening ›", onTrailingClick = onOpenPriorEveningPk) {
                if (snapshot.contextTags.isNotEmpty()) {
                    Text(snapshot.contextTags.sorted().joinToString(" · ", transform = PkDayContextTag::displayLabel), style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
                val weeklyIds = snapshot.weeklyDepots.map { it.compoundId }.toSet()
                snapshot.bedtimeLoad.filter { it.compoundId !in weeklyIds }.forEach { item ->
                    val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
                    val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
                    val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
                    val fast = snapshot.ethanolClearedFastEpochSec
                    val slow = snapshot.ethanolClearedSlowEpochSec ?: snapshot.ethanolClearedNominalEpochSec
                    val meta = when {
                        item.isEthanol && fast != null && slow != null -> "Clears ~${dates.time(fast, zone)}–${dates.time(slow, zone)}"
                        item.isEthanol && slow != null -> "Clears ~${dates.time(slow, zone)}"
                        else -> null
                    }
                    val primaryHm = dates.time(item.primaryDoseTakenAtEpochSec, zone)
                    GooseRecordRow(
                        title = "$displayName · $primaryHm ($qty)",
                        subtitle = meta,
                        leadingDotColor = GooseCompoundColors.forCompound(item.compoundId, tokens),
                        trailingText = formatActiveItemAnchoredRange(item, "at $sleepStartHm"),
                        trailingColor = if (item.isEthanol) tokens.signalWarning else tokens.contentPrimary,
                        onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
                    )
                }
                snapshot.weeklyDepots.forEach { depot ->
                    val displayName = formatConsumerCompoundName(depot.compoundId, depot.compoundName)
                    val qty = DoseQuantity(depot.lastDoseAmount, depot.lastDoseUnit).formatCompact()
                    GooseKeyValueRow(
                        key = "$displayName · $qty",
                        value = "Day ${depot.postDoseDay} post-dose",
                        delta = if (depot.isPeakWindow) "Peak window" else "Active",
                        showChevron = true,
                        onClick = { onOpenDoseDetail(depot.primaryDoseId, snapshot.priorEveningDay.toEpochDay()) },
                    )
                }
                val mealGapMin = snapshot.lastMealToBedMinutes
                val mealEpoch = snapshot.lastMealEpochSec
                if (mealGapMin != null && mealEpoch != null) {
                    GooseKeyValueRow(
                        key = "Last meal to bed",
                        value = "${formatMealGapDuration(mealGapMin)} (${dates.time(mealEpoch, zone)} → $sleepStartHm)",
                        valueColor = if (snapshot.isLateMeal) tokens.signalWarning else tokens.contentPrimary,
                        showRule = snapshot.rhrNadirOffsetHours != null,
                    )
                }
                snapshot.rhrNadirOffsetHours?.let { offsetH ->
                    val lowestEpoch = snapshot.nightStartEpochSec + (offsetH * 3_600.0).toLong()
                    GooseKeyValueRow(
                        key = "Lowest RHR offset",
                        value = "+${String.format(Locale.US, "%.1f", offsetH)}h (${dates.time(lowestEpoch, zone)})",
                        valueColor = if (offsetH >= 4.5) tokens.signalWarning else tokens.contentPrimary,
                        showRule = false,
                    )
                }
                snapshot.ethanolDisclaimer?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
            }
        }
    }
}

@Composable
internal fun TrendsStepMarkersBlock(
    snapshot: PkMultiWeekStepMarkersSnapshot,
    onOpenTrendsOverlay: () -> Unit,
    selectedDayIso: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val selectedTags = selectedDayIso?.let { snapshot.dayContextTagsByIso[it] }.orEmpty()
    GooseSection(title = "Dose step markers · ${snapshot.windowDays}d", trailingDoor = "30–90d overlay ›", onTrailingClick = onOpenTrendsOverlay, modifier = modifier) {
        if (snapshot.markers.isEmpty()) {
            Text("No titration steps recorded in this ${snapshot.windowDays}d window.", style = GooseType.Caption.copy(color = tokens.contentSecondary))
        } else {
            snapshot.markers.takeLast(4).forEach { marker ->
                val dotColor = if (marker.isWarning) tokens.signalWarning else tokens.signalLabActive
                GooseRecordRow(
                    title = "${formatDayShort(marker.dayIso)} · ${marker.detailLabel}",
                    leadingDotColor = dotColor,
                    trailingText = marker.shortLabel,
                    trailingColor = dotColor,
                    showChevron = false,
                )
            }
        }
        selectedDayIso?.let { dayIso ->
            snapshot.activeRegimenSummaryByDayIso[dayIso]?.takeIf { it.isNotBlank() }?.let { regimen ->
                Text("${formatDayShort(dayIso)} · $regimen", style = GooseType.Caption.copy(color = tokens.contentPrimary))
            }
        }
        if (selectedTags.isNotEmpty()) DayContextTagsLine(tags = selectedTags, prefixLabel = "Also that day")
    }
}

@Composable
internal fun StrainSubstancesBlock(
    rows: List<GoosePkActivityRowModel>,
    epochDay: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    modifier: Modifier = Modifier,
    carryover: String? = null,
) {
    if (rows.isEmpty() && carryover == null) return
    GooseSection(title = GooseGlossary.DOSES, trailingDoor = "${GooseGlossary.ON_BOARD} ›", onTrailingClick = onOpenBodyLoadPk, modifier = modifier) {
        if (rows.isEmpty()) {
            GooseRecordRow(title = "Active carryover", subtitle = carryover, onClick = onOpenBodyLoadPk)
            return@GooseSection
        }
        WeekEntryPage(rows, epochDay, GooseGlossary.DOSES).forEach { row ->
            DoseActivityItem(model = row, onClick = { onOpenDoseDetail(row.doseId, epochDay) })
        }
    }
}
