package com.noop.ui.recovery

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.ui.AppViewModel
import com.noop.ui.VitalDirection
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.glossary.GooseDataSourceKind
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.trends.GooseHealthMonitorBody
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.trends.VitalDisplayStatusTone
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate

/** The Health page's major: how many overnight vitals sit in range, then each vital on its usual-range track. */
@Composable
internal fun HealthVitalsMajor(
    model: HealthMonitorUiModel,
    bullets: Map<String, VitalRangeMath.VitalBulletBounds?>,
    hasRawSpo2: Boolean,
    range: GooseChartRange,
    onRangeChanged: (GooseChartRange) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val spo2 = model.spo2HonestyState.state
    val scored = model.vitals.filter { v ->
        v.direction != VitalDirection.NO_DATA && (v.key != "spo2" || VitalRangeMath.allowSpo2Plot(
            isEstimate = v.isEstimate, isNoData = false, state = spo2,
        ))
    }
    val inside = scored.count { it.direction == VitalDirection.IN_RANGE || it.direction == VitalDirection.FAVORABLE }
    val baseline = model.warmingUpBaselineNights
    GooseMajorInstrument(
        kicker = "Vitals in range",
        value = if (scored.isEmpty()) "—" else "$inside",
        unit = "of ${scored.size}".takeIf { scored.isNotEmpty() },
        comparison = when {
            baseline != null -> "Baseline $baseline/14 nights"
            model.outOfRangeCount > 0 -> "${model.outOfRangeCount} outside usual"
            else -> "30-day baseline"
        },
        tabs = {
            GooseUnderlineTabs(
                items = listOf(GooseChartRange.D14, GooseChartRange.D30).map { it to it.label },
                selected = range, onSelect = onRangeChanged,
            )
        },
        plot = {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                model.vitals.forEach { vital ->
                    val isOxygen = vital.key == "spo2"
                    val source = if (isOxygen) when (spo2) {
                        Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED -> null
                        Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT -> GooseSourceLabel.footerLabel(GooseDataSourceKind.HEALTH_CONNECT)
                        Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY -> GooseSourceLabel.footerLabel(GooseDataSourceKind.IMPORTED_HISTORY)
                        else -> GooseSourceLabel.footerLabel(GooseDataSourceKind.MODEL_ESTIMATE).takeIf { hasRawSpo2 }
                    } else null
                    val display = remember(vital, model.spo2Caption, spo2) {
                        resolveHealthMonitorVitalDisplay(vital = vital, captionOverride = model.spo2Caption.takeIf { isOxygen }, spo2State = spo2)
                    }
                    val statusColor = when (display.statusTone) {
                        VitalDisplayStatusTone.POSITIVE -> tokens.signalRecoveryHigh
                        VitalDisplayStatusTone.WARNING -> tokens.signalWarning
                        VitalDisplayStatusTone.NEUTRAL -> tokens.contentTertiary
                    }
                    val bullet = bullets[vital.key]
                    GooseRecordRow(
                        title = listOfNotNull(display.title, source).joinToString(" · "),
                        subtitle = listOfNotNull(vital.asOfLabel, display.captionLine).joinToString(" · "),
                        subtitleMaxLines = 3,
                        subtitleColor = if (display.isCaveatWarning) tokens.signalWarning else null,
                        trailingText = listOfNotNull(display.formattedDelta, display.valueText).joinToString("  "),
                        leadingDotColor = statusColor,
                        onClick = { onOpenMetric(GooseMetricKey.fromVitalKey(vital.key), range) },
                        modifier = Modifier.semantics { contentDescription = display.accessibilityDescription },
                        belowContent = bullet?.let { b ->
                            { GooseProportionTrack(band = b.bandStartFraction..b.bandEndFraction, marker = b.valueFraction, markerColor = statusColor) }
                        },
                    )
                    GooseHairlineDivider()
                }
                if (scored.isEmpty()) GooseRecordRow(title = "Strap", subtitle = "Awaiting overnight baseline nights", onClick = onOpenStrapHub)
            }
        },
    )
}

/** Health as a pushed page: the same body as Trends' Health tab under a back header. */
@Composable
internal fun HealthScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenBodyLoadPkOverlay: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val listState = rememberLazyListState()
    GoosePageShell(title = "Health", subtitle = formatGrammarDay(selectedDate), onBack = onBack) {
        // shortcut: the Health body is still Trends' own list, so it fills the shell's viewport; make it shell items when Trends moves.
        item(key = "health_body") {
            Box(Modifier.fillParentMaxHeight()) {
                GooseHealthMonitorBody(
                    selectedDate = selectedDate,
                    viewModel = viewModel,
                    listState = listState,
                    onOpenMetric = onOpenMetric,
                    onOpenLiveHrStress = onOpenLiveHrStress,
                    onOpenEcg = onOpenEcg,
                    onOpenBackupExport = onOpenBackupExport,
                    onOpenBloodworkVault = onOpenBloodworkVault,
                    onOpenBodyLoadPkOverlay = onOpenBodyLoadPkOverlay,
                    onOpenStrapHub = onOpenStrapHub,
                    bottomPadding = GooseSpacing.Section,
                )
            }
        }
    }
}
