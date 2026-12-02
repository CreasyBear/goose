package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.PkActiveCompoundWindowItem
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.PkStepMarker
import com.noop.biohack.PkWeeklyDepotStatus
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure helper formatting a bounded-window compound's anchored start value (`68–84 mg at start`, `0.04–0.05 g/dL at 23:00`). */
internal fun formatActiveItemAnchoredRange(
    item: PkActiveCompoundWindowItem,
    anchorLabel: String,
): String = when {
    item.isEthanol -> {
        if (item.startHigh >= 0.005) {
            "${formatBacRange2Dec(item.startLow, item.startNominal, item.startHigh)} $anchorLabel"
        } else {
            "Cleared $anchorLabel"
        }
    }
    item.isPhaseEnvelope -> {
        val lo = (item.startLow * 100.0).roundToInt().coerceIn(0, 100)
        val hi = (item.startHigh * 100.0).roundToInt().coerceIn(0, 100)
        if (lo == hi) "$hi% phase $anchorLabel" else "$lo–$hi% phase $anchorLabel"
    }
    !item.isKinetic -> {
        val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
        "$qty logged"
    }
    item.displayUnit != null -> {
        val unit = item.displayUnit
        val range = formatRangeForUnit(
            lowCanonical = item.startLow,
            nominalCanonical = item.startNominal,
            highCanonical = item.startHigh,
            unit = unit,
            isCollapsed = item.isRibbonCollapsed,
        )
        "$range $anchorLabel"
    }
    else -> "${formatTrimmedPlotNumber(item.startNominal)} ${item.unitLabel} $anchorLabel"
}

/** Returns true when `GooseWorkoutPkContextPanel` must render the mandatory ethanol sobriety disclaimer (M1). */
internal fun workoutPanelRequiresEthanolDisclaimer(snapshot: PkActiveWindowSnapshot): Boolean =
    snapshot.activeCompounds.any { it.isEthanol }

/**
 * Bidirectional zero-chart PK context panel for `GooseWorkoutDetailScreen` (`ACTIVE DURING SESSION · POP. EST.`).
 * Move 3 (One Time Axis Per Screen): omits any secondary `[start-2h, end+2h]` mismatched-axis mini-ribbon;
 * displays crisp active-range KV rows + mandatory ethanol sobriety disclaimer (M1).
 * Collapses cleanly to 1 muted hairline row when no compounds were active.
 */
@Composable
internal fun GooseWorkoutPkContextPanel(
    snapshot: PkActiveWindowSnapshot,
    epochDay: Long,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    onLogDose: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "ACTIVE DURING SESSION · POP. EST.",
        trailing = "24H LOAD ›",
        onTrailingClick = onOpenBodyLoadPk,
        modifier = modifier,
    ) {
        if (snapshot.activeCompounds.isEmpty()) {
            PkQuietEmptyContextRow(
                message = "No active compounds estimated during this session",
                actionLabel = if (onLogDose != null) "LOG DOSE ›" else null,
                onAction = onLogDose,
            )
            return@GooseInstrumentPanel
        }

        snapshot.activeCompounds.forEachIndexed { idx, item ->
            val role = pkSeriesColorRoleFor(item.compoundId, idx)
            val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
            val targetEpochDay = if (item.primaryDoseTakenAtEpochSec > 0L) {
                Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate().toEpochDay()
            } else {
                epochDay
            }
            val keyText = if (item.isLongActingWeekly && item.postDoseDay != null) {
                val phase = if (item.postDoseDay in 1..4) "DAY ${item.postDoseDay} PEAK" else "DAY ${item.postDoseDay}"
                "${displayName.uppercase(Locale.US)} · $phase"
            } else {
                val hm = formatEpochHm(item.primaryDoseTakenAtEpochSec, zone)
                val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
                "${displayName.uppercase(Locale.US)} · $hm ($qty)"
            }
            val hl = item.halfLifeRangeHours
            val deltaText = when {
                item.isRibbonCollapsed -> "Personal t½ ›"
                hl != null ->
                    "Pop. t½ ${formatCompactHours(hl.start)}–${formatCompactHours(hl.endInclusive)} ›"
                item.isPhaseEnvelope -> "CC0 phase ›"
                else -> "›"
            }
            GooseInstrumentKvRow(
                key = keyText,
                value = formatActiveItemAnchoredRange(item, "at start"),
                valueColor = if (item.isEthanol) tokens.signalWarning else tokens.contentPrimary,
                delta = deltaText,
                leadingDotColor = resolvePkSeriesColor(role, tokens),
                showRule = idx < snapshot.activeCompounds.lastIndex,
                onClick = { onOpenDoseDetail(item.primaryDoseId, targetEpochDay) },
            )
        }

        if (workoutPanelRequiresEthanolDisclaimer(snapshot)) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = PkEthanolModel.EPISTEMIC_DISCLAIMER,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
    }
}

/**
 * Formats active overnight PK compounds at [epochSec] for `GooseSleepScrubberPanel`'s unified scrub HUD
 * (e.g., `"Caffeine 42–68 mg est."`, `"Alcohol 0.03–0.04 g/dL"`), or null when zero compounds are active.
 */
internal fun formatOvernightPkSummaryAtEpoch(
    snapshot: PkPreSleepContextSnapshot?,
    epochSec: Long,
): String? {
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
                    val lo = pt.centralLowCanonical ?: pt.centralCanonical
                    val range = formatRangeForUnit(lo, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    val suffix = if (curve.isRibbonCollapsed) range else "$range est."
                    parts.add("$name $suffix")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) {
                    val lo = pt.mmLowGdL ?: pt.michaelisMentenGdL
                    parts.add("$name ${formatBacRange2Dec(lo, pt.michaelisMentenGdL, hi)}")
                }
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hiPct = ((pt.centralHighCanonical ?: pt.centralCanonical) * 100.0).roundToInt().coerceIn(0, 100)
                if (hiPct >= 5) {
                    val loPct = ((pt.centralLowCanonical ?: pt.centralCanonical) * 100.0).roundToInt().coerceIn(0, 100)
                    val txt = if (loPct == hiPct) "$hiPct%" else "$loPct–$hiPct%"
                    parts.add("$name $txt phase")
                }
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/**
 * Card-free docked overnight PK details rendered directly inside `GooseSleepScrubberPanel` below
 * the shared bottom clock strip — eliminating the separate rounded-card gap between Sleep and PK.
 */
@Composable
internal fun GooseSleepDockedPkDetails(
    snapshot: PkPreSleepContextSnapshot,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val sleepStartHm = remember(snapshot.nightStartEpochSec, zone) {
        formatEpochHm(snapshot.nightStartEpochSec, zone)
    }
    val mealSummary = formatLastMealGapLine(snapshot.lastMealEpochSec, snapshot.lastMealToBedMinutes, zone)

    Column(modifier = modifier.fillMaxWidth()) {
        Spacer(Modifier.height(10.dp))
        GooseHairlineDivider()
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ACTIVE OVERNIGHT · POP. EST.",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "24H LOAD ›",
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                modifier = Modifier
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOpenBodyLoadPk)
                    .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
            )
        }
        Spacer(Modifier.height(4.dp))

        if (snapshot.activeCompounds.isEmpty() && snapshot.weeklyDepots.isEmpty()) {
            val emptyText = if (mealSummary != null) {
                "No active compounds estimated overnight · $mealSummary"
            } else {
                "No active compounds estimated overnight"
            }
            PkQuietEmptyContextRow(message = emptyText)
            return
        }

        snapshot.activeCompounds.forEachIndexed { idx, item ->
            val role = pkSeriesColorRoleFor(item.compoundId, idx)
            val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
            val hm = formatEpochHm(item.primaryDoseTakenAtEpochSec, zone)
            val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
            val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
            val ethFast = snapshot.ethanolClearedFastEpochSec
            val ethSlow = snapshot.ethanolClearedSlowEpochSec
            val hlRange = item.halfLifeRangeHours
            val deltaText = when {
                item.isEthanol && ethFast != null && ethSlow != null ->
                    "Clears ${formatEpochHm(ethFast, zone)}–${formatEpochHm(ethSlow, zone)}"
                hlRange != null && !item.isRibbonCollapsed ->
                    "Pop. t½ ${formatCompactHours(hlRange.start)}–${formatCompactHours(hlRange.endInclusive)}"
                else -> null
            }
            PkActiveLoadContextRow(
                title = "$displayName · $hm ($qty)",
                value = formatActiveItemAnchoredRange(item, "at $sleepStartHm"),
                valueColor = if (item.isEthanol) tokens.signalWarning else tokens.contentPrimary,
                meta = deltaText,
                leadingDotColor = resolvePkSeriesColor(role, tokens),
                showRule = idx < snapshot.activeCompounds.lastIndex,
                onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
            )
        }

        if (mealSummary != null || snapshot.contextTags.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            if (mealSummary != null) {
                Text(
                    text = mealSummary,
                    style = GooseType.MonoCaption.copy(
                        color = if (snapshot.isLateMeal) tokens.signalWarning else tokens.contentSecondary,
                    ),
                )
            }
            if (snapshot.contextTags.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                PkConfounderBadgeRow(tags = snapshot.contextTags, prefixLabel = "Also that day")
            }
        }

        val sleepEthDisc = snapshot.ethanolDisclaimer
        if (!sleepEthDisc.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = sleepEthDisc,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
    }
}

/**
 * Recovery Detail panel (`LAST NIGHT'S ACTIVE LOAD · POP. EST.`) strictly anchored to last night's
 * sleep onset and prior evening — never to today's morning coffee.
 * Places `"Also that day"` badges FIRST so co-occurring factors (`ALCOHOL`, `LATE MEAL`, `HIGH STRAIN`,
 * `REST MODE`) are read before individual compound numbers.
 */
@Composable
internal fun GooseRecoveryLastNightPkPanel(
    snapshot: PkPreSleepContextSnapshot,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenPriorEveningPk: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val sleepStartHm = remember(snapshot.nightStartEpochSec, zone) {
        formatEpochHm(snapshot.nightStartEpochSec, zone)
    }

    GooseInstrumentPanel(
        title = "LAST NIGHT'S ACTIVE LOAD · POP. EST.",
        trailing = "PRIOR EVENING ›",
        onTrailingClick = onOpenPriorEveningPk,
        modifier = modifier,
    ) {
        val hasAnyData = snapshot.activeCompounds.isNotEmpty() ||
            snapshot.weeklyDepots.isNotEmpty() ||
            snapshot.contextTags.isNotEmpty() ||
            snapshot.lastMealToBedMinutes != null ||
            snapshot.rhrNadirOffsetHours != null

        if (!hasAnyData) {
            PkQuietEmptyContextRow(message = "No active compounds or timing factors noted last night")
            return@GooseInstrumentPanel
        }

        if (snapshot.contextTags.isNotEmpty()) {
            PkConfounderBadgeRow(
                tags = snapshot.contextTags,
                prefixLabel = "Also that day",
            )
            Spacer(Modifier.height(10.dp))
        }

        val weeklyIds = snapshot.weeklyDepots.map { it.compoundId }.toSet()
        val nonWeeklyItems = snapshot.activeCompounds.filter { it.compoundId !in weeklyIds }

        nonWeeklyItems.forEachIndexed { idx, item ->
            PkRecoveryCompoundRow(
                item = item,
                sleepStartHm = sleepStartHm,
                ethanolFast = snapshot.ethanolClearedFastEpochSec,
                ethanolSlow = snapshot.ethanolClearedSlowEpochSec ?: snapshot.ethanolClearedNominalEpochSec,
                zone = zone,
                colorIndex = idx,
                onOpenDoseDetail = onOpenDoseDetail,
            )
        }

        snapshot.weeklyDepots.forEach { depot ->
            PkRecoveryWeeklyDepotRow(
                depot = depot,
                priorEveningEpochDay = snapshot.priorEveningDay.toEpochDay(),
                onOpenDoseDetail = onOpenDoseDetail,
            )
        }

        val mealGapMin = snapshot.lastMealToBedMinutes
        val mealEpoch = snapshot.lastMealEpochSec
        if (mealGapMin != null && mealEpoch != null) {
            val gap = formatMealGapDuration(mealGapMin)
            val mealHm = formatEpochHm(mealEpoch, zone)
            GooseInstrumentKvRow(
                key = "LAST MEAL TO BED",
                value = "$gap ($mealHm → $sleepStartHm)",
                valueColor = if (snapshot.isLateMeal) tokens.signalWarning else tokens.contentPrimary,
                showRule = snapshot.rhrNadirOffsetHours != null,
            )
        }

        snapshot.rhrNadirOffsetHours?.let { nadirH ->
            val nadirEpoch = snapshot.nightStartEpochSec + (nadirH * 3_600.0).toLong()
            GooseInstrumentKvRow(
                key = "RHR NADIR OFFSET",
                value = "+${String.format(Locale.US, "%.1f", nadirH)}h (${formatEpochHm(nadirEpoch, zone)})",
                valueColor = if (nadirH >= 4.5) tokens.signalWarning else tokens.contentPrimary,
                showRule = false,
            )
        }

        val recEthDisc = snapshot.ethanolDisclaimer
        if (!recEthDisc.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = recEthDisc.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER },
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
    }
}

@Composable
private fun PkRecoveryCompoundRow(
    item: PkActiveCompoundWindowItem,
    sleepStartHm: String,
    ethanolFast: Long?,
    ethanolSlow: Long?,
    zone: ZoneId,
    colorIndex: Int,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val role = pkSeriesColorRoleFor(item.compoundId, colorIndex)
    val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
    val hm = formatEpochHm(item.primaryDoseTakenAtEpochSec, zone)
    val qty = DoseQuantity(item.primaryDoseAmount, item.primaryDoseUnit).formatCompact()
    val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
    val deltaText = when {
        item.isEthanol && ethanolFast != null && ethanolSlow != null ->
            "Clears ~${formatEpochHm(ethanolFast, zone)}–${formatEpochHm(ethanolSlow, zone)}"
        item.isEthanol && ethanolSlow != null ->
            "Clears ~${formatEpochHm(ethanolSlow, zone)}"
        else -> null
    }
    PkActiveLoadContextRow(
        title = "$displayName · $hm ($qty)",
        value = formatActiveItemAnchoredRange(item, "at $sleepStartHm"),
        valueColor = if (item.isEthanol) tokens.signalWarning else tokens.contentPrimary,
        meta = deltaText,
        leadingDotColor = resolvePkSeriesColor(role, tokens),
        showRule = true,
        onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
    )
}

/**
 * Two-line Braun/Leica active-load row preventing compound-name truncation (`ALC...` / `Alco...`)
 * on Sleep & Recovery context panels when anchored value + clearance window share the row.
 */
@Composable
private fun PkActiveLoadContextRow(
    title: String,
    value: String,
    valueColor: Color,
    meta: String?,
    leadingDotColor: Color,
    showRule: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onClick)
                .padding(vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier.width(10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(leadingDotColor),
                    )
                }
                Text(
                    text = title,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "›",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = value,
                    style = GooseType.MonoValue.copy(color = valueColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                if (!meta.isNullOrBlank()) {
                    Text(
                        text = meta,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (showRule) {
            GooseHairlineDivider()
        }
    }
}

@Composable
private fun PkRecoveryWeeklyDepotRow(
    depot: PkWeeklyDepotStatus,
    priorEveningEpochDay: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val displayName = formatConsumerCompoundName(depot.compoundId, depot.compoundName)
    val qty = DoseQuantity(depot.lastDoseAmount, depot.lastDoseUnit).formatCompact()
    val phase = if (depot.isPeakWindow) "Peak window ›" else "Active ›"
    GooseInstrumentKvRow(
        key = "${displayName.uppercase(Locale.US)} · $qty",
        value = "Day ${depot.postDoseDay} post-dose",
        delta = phase,
        leadingDotColor = tokens.signalLabActive,
        onClick = { onOpenDoseDetail(depot.primaryDoseId, priorEveningEpochDay) },
    )
}

/**
 * Multi-week titration step-up legend strip for Weeks-timescale surfaces (`GooseMetricDrilldownScreen`,
 * `GooseTrendsHealthScreen`) with 1-tap `"OPEN 30D–90D OVERLAY ›"` bridge.
 */
@Composable
internal fun GooseTrendsPkLegendStrip(
    snapshot: PkMultiWeekStepMarkersSnapshot,
    onOpenTrendsOverlay: () -> Unit,
    selectedDayIso: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val selectedTags = selectedDayIso?.let { snapshot.dayContextTagsByIso[it] }.orEmpty()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "DOSE STEP MARKERS · ${snapshot.windowDays}D",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOpenTrendsOverlay)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "OPEN 30D–90D OVERLAY ›",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }

        if (snapshot.markers.isEmpty()) {
            Text(
                text = "No titration steps recorded in this ${snapshot.windowDays}d window.",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        } else {
            snapshot.markers.takeLast(4).forEach { marker ->
                PkTrendStepMarkerRow(marker)
            }
        }

        selectedDayIso?.let { dayIso ->
            val regimen = snapshot.activeRegimenSummaryByDayIso[dayIso]
            if (!regimen.isNullOrBlank()) {
                Text(
                    text = "${formatDayShort(dayIso)} · $regimen",
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selectedTags.isNotEmpty()) {
            PkConfounderBadgeRow(tags = selectedTags, prefixLabel = "Also that day")
        }
    }
}

@Composable
private fun PkTrendStepMarkerRow(marker: PkStepMarker) {
    val tokens = GooseTheme.tokens
    val dotColor = if (marker.isWarning) tokens.signalWarning else tokens.signalLabActive
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = "${formatDayShort(marker.dayIso)} · ${marker.detailLabel}",
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = marker.shortLabel,
            style = GooseType.MonoLabel.copy(color = dotColor),
            maxLines = 1,
        )
    }
}

/**
 * Compact panel wrapping today's `GoosePkActivityRow` list for `GooseStrainDetailScreen`
 * (`PHARMACOKINETIC ACTIVITIES`).
 */
@Composable
internal fun GooseStrainPkSection(
    rows: List<GoosePkActivityRowModel>,
    epochDay: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GooseInstrumentPanel(
        title = "PHARMACOKINETIC ACTIVITIES",
        trailing = "24H LOAD ›",
        onTrailingClick = onOpenBodyLoadPk,
        modifier = modifier,
    ) {
        if (rows.isEmpty()) {
            PkQuietEmptyContextRow(message = "No doses logged for this day")
            return@GooseInstrumentPanel
        }
        rows.forEachIndexed { idx, row ->
            GoosePkActivityRow(
                model = row,
                onClick = { onOpenDoseDetail(row.doseId, epochDay) },
            )
            if (idx < rows.lastIndex) {
                GooseHairlineDivider()
            }
        }
    }
}

@Composable
private fun PkQuietEmptyContextRow(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .then(
                if (onAction != null) Modifier.goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onAction)
                else Modifier,
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        if (!actionLabel.isNullOrBlank()) {
            Text(
                text = actionLabel,
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
    }
}

private fun formatLastMealGapLine(
    lastMealEpochSec: Long?,
    gapMinutes: Long?,
    zone: ZoneId,
): String? {
    if (lastMealEpochSec == null || gapMinutes == null) return null
    return "Last meal ${formatEpochHm(lastMealEpochSec, zone)} (${formatMealGapDuration(gapMinutes)} pre-bed)"
}
