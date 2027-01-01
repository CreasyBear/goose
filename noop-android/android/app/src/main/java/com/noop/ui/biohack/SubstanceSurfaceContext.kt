package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.WeekEntryPage
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import com.noop.biohack.format.GooseFormatter

internal fun formatActiveItemAnchoredRange(item: PkActiveCompoundWindowItem, anchorLabel: String): String = when {
    // The level by the one rule at every level (it read `Cleared <anchor>` under the clear threshold).
    item.isEthanol -> "${formatBacRange2Dec(item.startLow, item.startNominal, item.startHigh)} $anchorLabel"
    item.isPhaseEnvelope -> {
        val lo = (item.startLow * 100.0).roundToInt().coerceIn(0, 100)
        val hi = (item.startHigh * 100.0).roundToInt().coerceIn(0, 100)
        if (lo == hi) "$hi% phase $anchorLabel" else "$lo–$hi% phase $anchorLabel"
    }
    !item.isKinetic -> "${GooseFormatter.amount(item.primaryDoseAmount, item.primaryDoseUnit).text} logged"
    item.displayUnit != null -> "${formatRangeForUnit(item.startLow, item.startNominal, item.startHigh, item.displayUnit, item.isRibbonCollapsed)} $anchorLabel"
    else -> "${com.noop.ui.journal.JournalFormat.level(item.startNominal)} ${item.unitLabel} $anchorLabel"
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
    val colors = GooseTheme.colors
    val dates = BindModelClock()
    GooseSurface(Tier.Slab, Wash.None, false, (modifier).fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        val tr = "${GooseGlossary.ON_BOARD} ›"; val tc = onOpenBodyLoadPk; if (!("Active during session").isNullOrBlank() || !tr.isNullOrBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText(("Active during session").orEmpty(), role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); if (!tr.isNullOrBlank()) if (tc != null) GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("section_trailing", tr)))) { tc() } else CoreText(tr, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) }
        if (snapshot.activeCompounds.isEmpty()) {
            GooseState(
                StateSpec(
                    kind = StateSpec.Kind.Empty,
                    message = "No active compounds estimated during this session",
                    action = if (onLogDose != null) Action("log_dose", "Log dose") else null,
                ),
            ) { if (onLogDose != null) onLogDose() }
            return@Column
        }
        snapshot.activeCompounds.forEach { item ->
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
            val anchored = formatActiveItemAnchoredRange(item, "at start")
            GooseCoreNavRow(
                title = keyText,
                subtitle = deltaText,
                valueText = anchored,
                chevron = true,
                onClick = { onOpenDoseDetail(item.primaryDoseId, targetEpochDay) },
            )
        }
        if (workoutPanelRequiresEthanolDisclaimer(snapshot)) {
            Spacer(Modifier.height(GooseSpacing.S8))
            CoreText(PkEthanolModel.EPISTEMIC_DISCLAIMER, size = 12, color = colors.signalWarning, modifier = Modifier.fillMaxWidth())
        }
    }}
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
    val dates = BindModelClock()
    val onset = dates.time(snapshot.nightStartEpochSec, zone)
    Column(Modifier.fillMaxWidth()) {
        snapshot.bedtimeLoad.forEach { item ->
            val qty = GooseFormatter.amount(item.primaryDoseAmount, item.primaryDoseUnit).text
            val fast = snapshot.ethanolClearedFastEpochSec
            val slow = snapshot.ethanolClearedSlowEpochSec
            val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
            val primaryHm = dates.time(item.primaryDoseTakenAtEpochSec, zone)
            GooseCoreNavRow(
                title = formatConsumerCompoundName(item.compoundId, item.compoundName),
                subtitle = "$primaryHm ($qty)" +
                    if (item.isEthanol && fast != null && slow != null) "\nClear between ${dates.time(fast, zone)} and ${dates.time(slow, zone)}" else "",
                valueText = if (item.isEthanol && item.startHigh in 0.005..0.02) "Trace at $onset" else formatActiveItemAnchoredRange(item, "at $onset"),
                leadingDotColor = GooseCompoundColors.forCompound(item.compoundId),
                chevron = true,
                onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
            )
        }
        snapshot.nightDoses.forEach { dose ->
            val nightHm = dates.time(dose.takenAtEpochSec, zone)
            GooseCoreNavRow(
                title = formatConsumerCompoundName(dose.compoundId, dose.compoundName),
                subtitle = "$nightHm (${GooseFormatter.amount(dose.doseAmount, dose.doseUnit).text})",
                valueText = "Taken during the night",
                chevron = true,
                onClick = { onOpenDoseDetail(dose.id, Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate().toEpochDay()) },
            )
        }
        snapshot.lastMealEpochSec?.let { mealAt ->
            GooseCoreNavRow(
                title = "Last meal",
                valueText = dates.time(mealAt, zone) + (snapshot.lastMealToBedMinutes?.let { " · ${formatMealGapDuration(it)} before bed" } ?: ""),
            )
        }
        if (snapshot.contextTags.isNotEmpty()) {
            GooseCoreNavRow(
                title = "Day",
                valueText = snapshot.contextTags.sorted().joinToString(", ") { PkDayContextTag.displayLabel(it).lowercase(Locale.US) }.replaceFirstChar { it.titlecase(Locale.US) },
            )
        }
        if (snapshot.bedtimeLoad.isNotEmpty() || snapshot.nightDoses.isNotEmpty()) {
            GooseCoreNavRow(title = "Evening ${GooseGlossary.ON_BOARD.lowercase(Locale.US)}", chevron = true, onClick = onOpenBodyLoadPk)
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
    val colors = GooseTheme.colors
    val dates = BindModelClock()
    val sleepStartHm = remember(snapshot.nightStartEpochSec, zone, dates) { dates.time(snapshot.nightStartEpochSec, zone) }
    // With no recorded night the doses are read at the planned bedtime, and the page says that is what the time is.
    val anchorWords = if (snapshot.nightRecorded) "At sleep onset · $sleepStartHm" else "No night recorded · at planned bedtime $sleepStartHm"
    var open by rememberSaveable(snapshot.priorEveningDay) { mutableStateOf(false) }

    if (!snapshot.hasLoggedContext()) {
        if (snapshot.contextTags.isEmpty() && snapshot.rhrNadirOffsetHours == null) return
        GooseSurface(Tier.Slab, Wash.None, false, (modifier).fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
            CoreText("Overnight context", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
            if (snapshot.contextTags.isNotEmpty()) {
                CoreText(snapshot.contextTags.sorted().joinToString(" · ", transform = PkDayContextTag::displayLabel), size = 12, color = colors.contentSecondary)
            }
            snapshot.rhrNadirOffsetHours?.let { offsetH ->
                val lowestEpoch = snapshot.nightStartEpochSec + (offsetH * 3_600.0).toLong()
                GooseCoreNavRow(
                    title = "Lowest RHR offset",
                    valueText = "+${String.format(Locale.US, "%.1f", offsetH)}h (${dates.time(lowestEpoch, zone)})",
                )
            }
        }}
        return
    }

    val names = (snapshot.bedtimeLoad.map { formatConsumerCompoundName(it.compoundId, it.compoundName) } + snapshot.weeklyDepots.map { formatConsumerCompoundName(it.compoundId, it.compoundName) }).distinct()
    Column(modifier.fillMaxWidth()) {
        GooseCoreNavRow(
            title = "${if (snapshot.nightRecorded) "Last night’s" else "Last evening’s"} ${GooseGlossary.ON_BOARD.lowercase(Locale.US)}",
            subtitle = names.joinToString(" · ").ifBlank { dates.weekdayDayMonth(snapshot.priorEveningDay) },
            valueText = if (open) "Hide" else "Show",
            onClick = { open = !open },
        )
        if (open) {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                val tr = "Prior evening ›"; val tc = onOpenPriorEveningPk; if (!(anchorWords).isNullOrBlank() || !tr.isNullOrBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText((anchorWords).orEmpty(), role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); if (!tr.isNullOrBlank()) if (tc != null) GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("section_trailing", tr)))) { tc() } else CoreText(tr, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) }
                if (snapshot.contextTags.isNotEmpty()) {
                    CoreText(snapshot.contextTags.sorted().joinToString(" · ", transform = PkDayContextTag::displayLabel), size = 12, color = colors.contentSecondary)
                }
                val weeklyIds = snapshot.weeklyDepots.map { it.compoundId }.toSet()
                snapshot.bedtimeLoad.filter { it.compoundId !in weeklyIds }.forEach { item ->
                    val displayName = formatConsumerCompoundName(item.compoundId, item.compoundName)
                    val qty = GooseFormatter.amount(item.primaryDoseAmount, item.primaryDoseUnit).text
                    val doseDay = Instant.ofEpochSecond(item.primaryDoseTakenAtEpochSec).atZone(zone).toLocalDate()
                    val fast = snapshot.ethanolClearedFastEpochSec
                    val slow = snapshot.ethanolClearedSlowEpochSec ?: snapshot.ethanolClearedNominalEpochSec
                    val meta = when {
                        item.isEthanol && fast != null && slow != null -> "Clears ~${dates.time(fast, zone)}–${dates.time(slow, zone)}"
                        item.isEthanol && slow != null -> "Clears ~${dates.time(slow, zone)}"
                        else -> null
                    }
                    val primaryHm = dates.time(item.primaryDoseTakenAtEpochSec, zone)
                    GooseCoreNavRow(
                        title = "$displayName · $primaryHm ($qty)",
                        subtitle = meta,
                        leadingDotColor = GooseCompoundColors.forCompound(item.compoundId),
                        valueText = formatActiveItemAnchoredRange(item, "at $sleepStartHm"),
                        chevron = true,
                        onClick = { onOpenDoseDetail(item.primaryDoseId, doseDay.toEpochDay()) },
                    )
                }
                snapshot.weeklyDepots.forEach { depot ->
                    val displayName = formatConsumerCompoundName(depot.compoundId, depot.compoundName)
                    val qty = GooseFormatter.amount(depot.lastDoseAmount, depot.lastDoseUnit).text
                    GooseCoreNavRow(
                        title = "$displayName · $qty",
                        subtitle = if (depot.isPeakWindow) "Peak window" else "Active",
                        valueText = "Day ${depot.postDoseDay} post-dose",
                        chevron = true,
                        onClick = { onOpenDoseDetail(depot.primaryDoseId, snapshot.priorEveningDay.toEpochDay()) },
                    )
                }
                val mealGapMin = snapshot.lastMealToBedMinutes
                val mealEpoch = snapshot.lastMealEpochSec
                if (mealGapMin != null && mealEpoch != null) {
                    GooseCoreNavRow(
                        title = "Last meal to bed",
                        valueText = "${formatMealGapDuration(mealGapMin)} (${dates.time(mealEpoch, zone)} → $sleepStartHm)",
                    )
                }
                snapshot.rhrNadirOffsetHours?.let { offsetH ->
                    val lowestEpoch = snapshot.nightStartEpochSec + (offsetH * 3_600.0).toLong()
                    GooseCoreNavRow(
                        title = "Lowest RHR offset",
                        valueText = "+${String.format(Locale.US, "%.1f", offsetH)}h (${dates.time(lowestEpoch, zone)})",
                    )
                }
                snapshot.ethanolDisclaimer?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    CoreText(it, size = 12, color = colors.signalWarning)
                }
            }}
        }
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
    GooseSurface(Tier.Slab, Wash.None, false, (modifier).fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        val tr = "${GooseGlossary.ON_BOARD} ›"; val tc = onOpenBodyLoadPk; if (!(GooseGlossary.DOSES).isNullOrBlank() || !tr.isNullOrBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText((GooseGlossary.DOSES).orEmpty(), role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); if (!tr.isNullOrBlank()) if (tc != null) GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("section_trailing", tr)))) { tc() } else CoreText(tr, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) }
        if (rows.isEmpty()) {
            GooseCoreNavRow(title = "Active carryover", subtitle = carryover, chevron = true, onClick = onOpenBodyLoadPk)
            return@Column
        }
        WeekEntryPage(rows, epochDay, GooseGlossary.DOSES).forEach { row ->
            DoseActivityItem(model = row, onClick = { onOpenDoseDetail(row.doseId, epochDay) })
        }
    }}
}
