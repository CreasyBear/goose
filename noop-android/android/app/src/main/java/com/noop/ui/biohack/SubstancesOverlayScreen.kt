package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import java.util.Locale
import kotlin.math.roundToInt

internal fun LazyListScope.substancesOverlayItems(
    overlayCompounds: List<PkCompoundSpec>,
    overlaySnapshot: PkOverlaySnapshot?,
    selectedCompoundId: String,
    onSelectCompound: (String) -> Unit,
    window: PkOverlayWindow,
    onSelectWindow: (PkOverlayWindow) -> Unit,
    metric: PkBiometricMetric,
    onSelectMetric: (PkBiometricMetric) -> Unit,
    showForecast: Boolean,
    onToggleForecast: (Boolean) -> Unit,
    dayContextTagsByIso: Map<String, Set<String>>,
    revision: Long,
    zoneId: String,
    activeScheduleSuggestion: Pair<DoseSchedule, PkScheduledDoseSuggestion>?,
    onConfirmScheduled: (PkScheduledDoseSuggestion, PkCompoundSpec) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    honestyCards: List<PkHonestyCardModel>,
    onOpenBiomarkers: (() -> Unit)?,
    onLogDose: () -> Unit,
) {
    if (overlayCompounds.isEmpty()) {
        item(key = "pk_overlay_empty", contentType = "pk_overlay_empty") {
            GooseSection(title = "30d–90d trends", trailingDoor = "+ Log dose", onTrailingClick = onLogDose) {
                Text(
                    text = "Log a recurring compound to see 30d–90d trends",
                    style = GooseType.Body.copy(color = GooseTheme.tokens.contentSecondary),
                )
            }
        }
        return
    }

    item(key = "pk_overlay_chart", contentType = "pk_overlay_chart") {
        SubstancesOverlayMainView(
            snapshot = overlaySnapshot,
            selectableCompounds = overlayCompounds,
            selectedCompoundId = selectedCompoundId,
            onSelectCompound = onSelectCompound,
            window = window,
            onSelectWindow = onSelectWindow,
            metric = metric,
            onSelectMetric = onSelectMetric,
            showForecast = showForecast,
            onToggleForecast = onToggleForecast,
            dayContextTagsByIso = dayContextTagsByIso,
            revision = revision,
            zoneId = zoneId,
        )
    }

    if (activeScheduleSuggestion != null && overlaySnapshot != null) {
        val (schedule, suggestion) = activeScheduleSuggestion
        item(key = "pk_overlay_sched_card", contentType = "pk_sched_card") {
            GooseSection(
                title = "Active titration schedule",
                trailingDoor = "Remove",
                onTrailingClick = { onDeleteSchedule(schedule.id) },
            ) {
                Text("${suggestion.compoundName} · ${suggestion.stepLabel}", style = GooseType.Body.copy(color = GooseTheme.tokens.contentPrimary))
                Text("${suggestion.dueLabel} · ${schedule.steps.size} steps", style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary))
                Spacer(Modifier.height(GooseSpacing.S8))
                GoosePrimaryButton(
                    text = "Log scheduled dose (${suggestion.quantity.formatCompact()})",
                    onClick = { onConfirmScheduled(suggestion, overlaySnapshot.compound) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (honestyCards.isNotEmpty()) {
        item(key = "pk_overlay_honesty_hdr", contentType = "section_header") {
            Text(
                text = "Saturation, tissue store & non-kinetic profiles",
                style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            )
        }
        itemsIndexed(
            items = honestyCards,
            key = { idx, c -> "pk_ov_honesty_${c.compoundId}_$idx" },
            contentType = { _, _ -> "pk_honesty_card" },
        ) { _, card ->
            OverlayHonestySummary(
                card = card,
                onOpenBiomarkers = if (card.kind == PkHonestyCardKind.TISSUE_STORE) onOpenBiomarkers else null,
            )
        }
    }
}

@Composable
private fun SubstancesOverlayMainView(
    snapshot: PkOverlaySnapshot?,
    selectableCompounds: List<PkCompoundSpec>,
    selectedCompoundId: String,
    onSelectCompound: (String) -> Unit,
    window: PkOverlayWindow,
    onSelectWindow: (PkOverlayWindow) -> Unit,
    metric: PkBiometricMetric,
    onSelectMetric: (PkBiometricMetric) -> Unit,
    showForecast: Boolean,
    onToggleForecast: (Boolean) -> Unit,
    dayContextTagsByIso: Map<String, Set<String>>,
    revision: Long,
    zoneId: String,
) {
    val tokens = GooseTheme.tokens
    var activeScrubIdx by remember(selectedCompoundId, window, metric, showForecast) { mutableStateOf<Int?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseUnderlineTabs(
                items = PkOverlayWindow.entries.map { it to it.label },
                selected = window,
                onSelect = onSelectWindow,
            )
            if (snapshot?.forecastTail != null) {
                GooseTextDoor(
                    text = if (showForecast) "+14d on" else "+14d off",
                    onClick = { onToggleForecast(!showForecast) },
                )
            }
        }
        GooseUnderlineTabs(
            items = PkBiometricMetric.entries.map { it to it.label },
            selected = metric,
            onSelect = onSelectMetric,
        )
        GooseUnderlineTabs(
            items = selectableCompounds.map { it.id to formatPkChipLabel(it) },
            selected = selectedCompoundId,
            onSelect = onSelectCompound,
        )

        if (snapshot == null) {
            Text(
                text = "Select a compound to inspect 30d–90d accumulation vs. RHR/HRV.",
                style = GooseType.Body.copy(color = tokens.contentSecondary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
            )
            return
        }
        if (snapshot.saturationTimeline != null) {
            val sat = snapshot.saturationTimeline
            val pct = sat.currentSaturationPct.roundToInt().coerceIn(0, 100)
            GooseSection(title = "Intramuscular saturation · ${snapshot.compound.name}") {
                Text("$pct% estimated muscle saturation · Washout ~${sat.estimatedWashoutDays}d", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                Spacer(Modifier.height(GooseSpacing.S8))
                GooseProportionTrack(shares = listOf(GooseProportionShare((pct / 100f).coerceIn(0f, 1f), tokens.signalLabActive)))
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(
                    text = "Tracked as multi-week intramuscular phosphocreatine saturation rather than acute plasma exponential decay.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
            return
        }
        if (snapshot.nonKineticResult != null) {
            val nk = snapshot.nonKineticResult
            val biomarker = snapshot.linkedBiomarkerReading
            GooseSection(title = "Non-kinetic compound · ${snapshot.compound.name}") {
                Text(
                    text = if (biomarker != null) {
                        "Latest ${biomarker.displayName}: ${biomarker.value.roundToInt()} ${biomarker.unit} (${biomarker.date})"
                    } else {
                        nk.linkedBiomarkerKey?.let { "Linked to Bloodwork ($it)" } ?: "Tracked by daily intake cadence"
                    },
                    style = GooseType.Body.copy(color = tokens.contentPrimary),
                )
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(text = nk.reason, style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
            return
        }

        val (series, model) = remember(snapshot, metric, showForecast, dayContextTagsByIso, revision, zoneId) {
            GooseLongitudinalOverlayMath.buildPkOverlaySeries(
                snapshot = snapshot,
                metric = metric,
                showForecast = showForecast,
                dayContextTagsByIso = dayContextTagsByIso,
                revision = revision,
                zoneId = zoneId,
            )
        }

        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            val activeTags = activeScrubIdx?.let { idx -> model.days.getOrNull(idx)?.contextTags.orEmpty() }.orEmpty()
            if (activeTags.isNotEmpty()) {
                DayContextTagsLine(tags = activeTags, prefixLabel = "Also that day")
                Spacer(Modifier.height(GooseSpacing.S8))
            }
            GooseScrubbableChart(
                series = series,
                plotHeight = GoosePlotHeight.Standard,
                showRangeStrip = false,
                onActiveIndexChanged = { activeScrubIdx = it },
                customReadoutFor = { _, pt ->
                    val base = defaultScrubReadout(series, pt)
                    GooseLongitudinalOverlayMath.enrichReadoutWithDepot(
                        base = base,
                        overlay = series.longitudinalOverlay,
                        xFraction = pt.xFraction.toFloat(),
                    )
                },
            )
            if (!model.labelReferenceNote.isNullOrBlank()) {
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(model.labelReferenceNote, style = GooseType.Caption.copy(color = tokens.contentTertiary))
            }
        }

        val deltaColor = when {
            model.deltaFormatted == "—" -> tokens.contentTertiary
            model.metric == PkBiometricMetric.RHR && model.deltaFormatted.startsWith("+") -> tokens.signalWarning
            model.metric == PkBiometricMetric.HRV && model.deltaFormatted.startsWith("-") -> tokens.signalWarning
            else -> tokens.signalLabActive
        }
        GooseStatStrip(
            listOf(
                GooseStatCell("Pre-start base", model.preStartBaseFormatted),
                GooseStatCell("Current 14d", model.current14dFormatted),
                GooseStatCell("Delta", model.deltaFormatted, valueColor = deltaColor),
            ),
        )

        if (model.titrationMarkers.isNotEmpty()) {
            GooseSection(title = "Titration steps") {
                model.titrationMarkers.takeLast(4).forEach { m ->
                    Text("${formatDayShort(m.dayIso)} · ${m.summary}", style = GooseType.Caption.copy(color = tokens.contentPrimary))
                }
            }
        }
    }
}

@Composable
private fun OverlayHonestySummary(
    card: PkHonestyCardModel,
    onOpenBiomarkers: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val accent = GooseCompoundColors.forCompound(card.compoundId, tokens)
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = card.compoundName,
            subtitle = "${card.detail} · ${card.footer}",
            subtitleMaxLines = 3,
            trailingText = onOpenBiomarkers?.let { "Biomarkers ›" } ?: card.headline,
            trailingColor = if (onOpenBiomarkers != null) tokens.contentPrimary else accent,
            onClick = onOpenBiomarkers,
            showChevron = onOpenBiomarkers != null,
            belowContent = card.progressFraction?.let { frac ->
                { GooseProportionTrack(shares = listOf(GooseProportionShare(frac.coerceIn(0f, 1f), accent))) }
            },
        )
    }
}
