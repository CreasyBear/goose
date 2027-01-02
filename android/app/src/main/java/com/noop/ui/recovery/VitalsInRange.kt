package com.noop.ui.recovery

import com.noop.ui.recovery.VitalBandsBridge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.VitalBands
import com.noop.prefs.TemperatureUnit
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.VitalDirection
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.glossary.GooseDataSourceKind
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.VitalDisplayStatusTone
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.vitals.Spo2HonestyGuard
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Whether last night's vitals sit in the person's usual range: one plain sentence, then one usual-range track per
 * vital. A vital with scoring working expands in place to show it ([terms], keyed by term id); the rest open their page.
 */
@Composable
internal fun VitalsInRange(
    model: GooseDeviationRadarMath.DeviationRadarUiModel,
    isToday: Boolean = true,
    savingRestMode: Boolean = false,
    onToggleRestMode: () -> Unit,
    onToggleSickTag: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
    terms: Map<String, ChargeTermProvenance> = emptyMap(),
    temp: TemperatureUnit = TemperatureUnit.CELSIUS,
    restFailed: Boolean = false,
    sickNote: String? = null,
) {
    val tokens = GooseTheme.tokens
    val statusSignal = when (model.statusTier) {
        GooseDeviationRadarMath.StatusTier.ALL_IN_RANGE -> Signal.Recovery
        GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED -> Signal.Warning
        GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH ->
            if (model.shiftedCount >= 2 || model.feverFlagged) Signal.Danger else Signal.Warning
        GooseDeviationRadarMath.StatusTier.PROTECTIVE_REST_ACTIVE -> Signal.Strain
    }
    var openKey by rememberSaveable(model.selectedDate.toEpochDay()) { mutableStateOf<String?>(null) }
    RecoveryExpandable(
        title = "Vitals",
        subtitle = vitalsRangeSummary(model),
        modifier = modifier,
        trailingText = model.statusBadge,
        initiallyOpen = model.autoExpanded,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            model.lanes.forEach { lane ->
                val term = terms[lane.key]
                val open = term != null && openKey == lane.key
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = lane.label,
                        subtitle = listOfNotNull(lane.deltaText, lane.provenanceBadge).joinToString(" · "),
                        accessory = RowSpec.Accessory.Value(lane.currentText),
                    ),
                    leading = {},
                    trailing = {},
                ) {
                    if (term != null) openKey = if (open) null else lane.key else onOpenMetric(lane.metricKey)
                }
                if (lane.hasData && lane.zIllnessward?.isFinite() == true) GooseMeter(
                    model = MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf((lane.normalizedPosition * 100f).toDouble()),
                        domain = 0.0..100.0,
                        signal = if (lane.isOutsideBand) Signal.Warning else Signal.Recovery,
                        spoken = "${lane.label} range position",
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (term != null && open) {
                    val working = GooseMethodWorking.recoveryDriver(term, temp)
                    CoreText(working.summary, size = 12, color = tokens.contentSecondary)
                    working.rows.forEach { (key, value) ->
                        GooseRow(RowSpec(RowSpec.Mode.Compact, key, accessory = RowSpec.Accessory.Value(value)), {}, {}) {}
                    }
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("vital_${lane.key}", "Open ${lane.label} history")))) {
                        onOpenMetric(lane.metricKey)
                    }
                }
            }
            if (model.trajectory7d.size >= 2) {
                val vals = model.trajectory7d.map { it.distance }
                val lo = vals.minOrNull() ?: 0.0
                val hi = (vals.maxOrNull() ?: 1.0).coerceAtLeast(lo + 1.0)
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = "Last 7 days",
                        subtitle = model.trajectoryHeadline,
                    ),
                    leading = {},
                    trailing = {
                        GooseMeter(
                            MeterSpec(MeterSpec.Mode.Spark, vals, lo..hi, statusSignal, "7 day vital distance"),
                        )
                    },
                ) {}
            }
            if (isToday) {
                GooseRow(
                    RowSpec(
                        RowSpec.Mode.Standard,
                        "Rest mode",
                        subtitle = "Couldn’t update Rest mode".takeIf { restFailed },
                        accessory = RowSpec.Accessory.Switch(
                            model.restModeActive,
                            Action("vitals_rest_toggle", "Rest mode", enabled = !savingRestMode, selected = model.restModeActive),
                        ),
                    ),
                    {},
                    {},
                ) { if (!savingRestMode) onToggleRestMode() }
            }
            GooseRow(
                RowSpec(
                    RowSpec.Mode.Standard,
                    sickToggleLabel(model.taggedSickToday, isToday),
                    subtitle = sickNote,
                    accessory = RowSpec.Accessory.Switch(
                        model.taggedSickToday,
                        Action("vitals_sick_toggle", "Fever or sick day tag", selected = model.taggedSickToday),
                    ),
                ),
                {},
                {},
            ) { onToggleSickTag() }
        }
    }
}

internal data class HealthVitalReading(
    val label: String,
    val range: String,
    val value: String,
    val signal: Signal,
    val position: Float?,
    val population: Boolean = false,
    val trusted: Boolean = true,
    val bandStartFraction: Float? = null,
    val bandEndFraction: Float? = null,
    val valueFraction: Float? = null,
    val axisMinLabel: String? = null,
    val axisMaxLabel: String? = null,
    val centerFraction: Float? = null,
    val centerLabel: String? = null,
    val onClick: () -> Unit,
)

/**
 * Maps overnight [HealthMonitorUiModel] and Core-backed [VitalBandsBridge.VitalBulletBounds] into Core-14
 * [HealthVitalReading] items, preserving SpO₂ honesty, log-space HRV sigma, and native units.
 */
internal fun buildVitalDeviationModels(
    model: HealthMonitorUiModel,
    bullets: Map<String, VitalBandsBridge.VitalBulletBounds?>,
    hasRawSpo2: Boolean,
    temp: TemperatureUnit,
    tokens: GooseTokens,
    onOpenVital: (GooseMetricKey) -> Unit,
): List<HealthVitalReading> {
    val spo2 = model.spo2HonestyState.state
    return model.vitals.map { vital ->
        val isOxygen = vital.key == "spo2"
        val allowSpo2 = !isOxygen || VitalBandsBridge.allowSpo2Plot(
            isEstimate = vital.isEstimate,
            isNoData = vital.direction == VitalDirection.NO_DATA,
            state = spo2,
        )
        val spo2SourceShort = if (isOxygen) when (spo2) {
            Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED -> null
            Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT -> "HC"
            Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY -> "CSV"
            else -> GooseSourceLabel.footerLabel(GooseDataSourceKind.MODEL_ESTIMATE).takeIf { hasRawSpo2 && allowSpo2 }
        } else null

        val display = resolveHealthMonitorVitalDisplay(
            vital = vital,
            captionOverride = model.spo2Caption.takeIf { isOxygen },
            spo2State = spo2,
        )
        val bullet = bullets[vital.key]
        val isPersonal = bullet?.isPersonalBand == true
        val isPopulation = !isPersonal && isOxygen && bullet != null && allowSpo2

        val actual = vital.value?.takeIf { it.isFinite() && allowSpo2 && vital.direction != VitalDirection.NO_DATA }
        val position: Float? = when {
            actual == null || bullet == null -> null
            // Both positions are `VitalBands`': the z-score against the wearer's own band (in the log domain for
            // HRV) and the fraction across a population band. The screen places a mark, it does not score.
            isPersonal -> VitalBands.personalZPosition(
                value = actual, lowerEdge = bullet.lowerEdge, upperEdge = bullet.upperEdge,
                center = bullet.center, isLogDomain = vital.key == "hrv",
            ).toFloat()
            isPopulation -> VitalBands.populationPosition(
                value = actual, lowerEdge = bullet.lowerEdge, upperEdge = bullet.upperEdge,
            ).toFloat()
            else -> null
        }

        val rangeText = when {
            isPersonal && bullet != null -> formatPersonalEdges(vital.key, bullet.lowerEdge, bullet.upperEdge, temp)
            isPopulation && bullet != null -> "${bullet.lowerEdge.roundToInt()}–${bullet.upperEdge.roundToInt()} pop."
            isOxygen && !allowSpo2 -> display.captionLine
            model.warmingUpBaselineNights != null -> "Calibrating ${model.warmingUpBaselineNights}/14"
            else -> display.captionLine
        }

        val label = when (vital.key) {
            "hrv" -> "HRV · RMSSD"
            "rhr" -> "Resting HR"
            "spo2" -> listOfNotNull("SpO₂", spo2SourceShort).joinToString(" · ")
            "skin" -> "Skin temp"
            else -> display.title
        }

        val signal = when {
            display.statusTone == VitalDisplayStatusTone.WARNING -> Signal.Warning
            vital.key == "hrv" -> Signal.Recovery
            vital.key == "rhr" -> Signal.Neutral
            vital.key == "resp" -> Signal.Strain
            vital.key == "spo2" -> Signal.Recovery
            vital.key == "skin" -> Signal.Warning
            else -> Signal.Neutral
        }

        // SpO₂ with no reading is `Unavailable (—)` in a neutral tone, never `0%` and never a green pass.
        val spo2Readout = if (isOxygen) {
            com.noop.ui.trends.healthMonitorSpo2Readout(vital.value, allowSpo2 && vital.direction != VitalDirection.NO_DATA, display.valueText)
        } else {
            null
        }
        val axis = bullet?.let { computeVitalRangeAxis(vital.key, it.lowerEdge, it.upperEdge, actual, temp) }
        val axisSpan = axis?.let { (it.max - it.min).coerceAtLeast(1e-6) }
        val bandStartFrac = if (bullet != null && axis != null && axisSpan != null) {
            ((bullet.lowerEdge - axis.min) / axisSpan).toFloat().coerceIn(0f, 1f)
        } else null
        val bandEndFrac = if (bullet != null && axis != null && axisSpan != null) {
            ((bullet.upperEdge - axis.min) / axisSpan).toFloat().coerceIn(bandStartFrac ?: 0f, 1f)
        } else null
        val valueFrac = if (actual != null && axis != null && axisSpan != null) {
            ((actual - axis.min) / axisSpan).toFloat().coerceIn(0f, 1f)
        } else null
        HealthVitalReading(
            label = label,
            range = rangeText,
            value = spo2Readout?.valueText ?: display.valueText,
            signal = spo2Readout?.takeIf { !it.available }?.signal ?: signal,
            position = position,
            population = isPopulation,
            trusted = isPersonal,
            bandStartFraction = bandStartFrac,
            bandEndFraction = bandEndFrac,
            valueFraction = valueFrac,
            axisMinLabel = axis?.minLabel,
            axisMaxLabel = axis?.maxLabel,
            centerFraction = axis?.centerFraction,
            centerLabel = axis?.centerLabel,
            onClick = { onOpenVital(GooseMetricKey.fromVitalKey(vital.key)) },
        )
    }
}

private data class VitalRangeAxis(
    val min: Double,
    val max: Double,
    val minLabel: String,
    val maxLabel: String,
    val centerFraction: Float?,
    val centerLabel: String?,
)

/** Computes expanded physiological axis bounds for Health Monitor ruled IQR tracks. */
private fun computeVitalRangeAxis(
    key: String,
    bandLo: Double,
    bandHi: Double,
    actual: Double?,
    temp: TemperatureUnit,
): VitalRangeAxis {
    val span = (bandHi - bandLo).coerceAtLeast(1e-6)
    val loVal = if (actual != null) minOf(bandLo, actual) else bandLo
    val hiVal = if (actual != null) maxOf(bandHi, actual) else bandHi

    return when (key) {
        "hrv" -> {
            val axisMin = (floor(minOf(bandLo - span * 0.45, loVal - span * 0.15) / 10.0) * 10.0).coerceAtLeast(0.0)
            val axisMax = ceil(maxOf(bandHi + span * 0.45, hiVal + span * 0.15) / 10.0) * 10.0
            VitalRangeAxis(
                min = axisMin,
                max = axisMax.coerceAtLeast(axisMin + 10.0),
                minLabel = "${axisMin.roundToInt()}",
                maxLabel = "${axisMax.roundToInt()}",
                centerFraction = null,
                centerLabel = null,
            )
        }
        "rhr" -> {
            val axisMin = (floor(minOf(bandLo - span * 0.45, loVal - span * 0.15) / 4.0) * 4.0).coerceAtLeast(30.0)
            val axisMax = ceil(maxOf(bandHi + span * 0.45, hiVal + span * 0.15) / 4.0) * 4.0
            VitalRangeAxis(
                min = axisMin,
                max = axisMax.coerceAtLeast(axisMin + 8.0),
                minLabel = "${axisMin.roundToInt()}",
                maxLabel = "${axisMax.roundToInt()}",
                centerFraction = null,
                centerLabel = null,
            )
        }
        "resp" -> {
            val pad = maxOf(span * 0.6, 1.5)
            val axisMin = floor(minOf(bandLo - pad, loVal - 0.5)).coerceAtLeast(4.0)
            val axisMax = ceil(maxOf(bandHi + pad, hiVal + 0.5))
            VitalRangeAxis(
                min = axisMin,
                max = axisMax.coerceAtLeast(axisMin + 4.0),
                minLabel = "${axisMin.roundToInt()}",
                maxLabel = "${axisMax.roundToInt()}",
                centerFraction = null,
                centerLabel = null,
            )
        }
        "spo2" -> {
            val rawMin = if (actual != null) minOf(92.0, floor(actual - 1.5)) else 92.0
            val axisMin = rawMin.coerceAtLeast(70.0)
            val axisMax = 100.0
            VitalRangeAxis(
                min = axisMin,
                max = axisMax,
                minLabel = "${axisMin.roundToInt()}",
                maxLabel = "${axisMax.roundToInt()}",
                centerFraction = null,
                centerLabel = null,
            )
        }
        "skin" -> {
            if (VitalBands.isAbsoluteSkinTemp(actual ?: bandLo)) {
                val pad = maxOf(span * 0.5, 0.4)
                val axisMin = floor(minOf(bandLo - pad, loVal - 0.2) * 2.0) / 2.0
                val axisMax = ceil(maxOf(bandHi + pad, hiVal + 0.2) * 2.0) / 2.0
                VitalRangeAxis(
                    min = axisMin,
                    max = axisMax.coerceAtLeast(axisMin + 1.0),
                    minLabel = formatSkinEdge(axisMin, temp),
                    maxLabel = formatSkinEdge(axisMax, temp),
                    centerFraction = null,
                    centerLabel = null,
                )
            } else {
                val maxAbs = maxOf(abs(loVal), abs(hiVal), 0.5)
                val half = ceil((maxAbs * 1.35) / 0.2) * 0.2
                VitalRangeAxis(
                    min = -half,
                    max = half,
                    minLabel = formatSkinEdge(-half, temp),
                    maxLabel = formatSkinEdge(half, temp),
                    centerFraction = 0.5f,
                    centerLabel = "0.0",
                )
            }
        }
        else -> {
            val axisMin = minOf(bandLo - span * 0.45, loVal - span * 0.15)
            val axisMax = maxOf(bandHi + span * 0.45, hiVal + span * 0.15)
            VitalRangeAxis(
                min = axisMin,
                max = axisMax.coerceAtLeast(axisMin + 1.0),
                minLabel = String.format(Locale.US, "%.1f", axisMin),
                maxLabel = String.format(Locale.US, "%.1f", axisMax),
                centerFraction = null,
                centerLabel = null,
            )
        }
    }
}

private fun formatPersonalEdges(key: String, lo: Double, hi: Double, temp: TemperatureUnit): String = when (key) {
    "hrv", "rhr", "spo2" -> "${lo.roundToInt()}–${hi.roundToInt()}"
    "resp" -> String.format(Locale.US, "%.1f–%.1f", lo, hi)
    "skin" -> "${formatSkinEdge(lo, temp)} – ${formatSkinEdge(hi, temp)}"
    else -> String.format(Locale.US, "%.1f–%.1f", lo, hi)
}

private fun formatSkinEdge(value: Double, temp: TemperatureUnit): String {
    val shown = GooseGlossary.skinTempMagnitude(value, temp)
    return if (VitalBands.isAbsoluteSkinTemp(value)) {
        String.format(Locale.US, "%.1f", shown)
    } else if (abs(shown) < 0.05) {
        "0.0"
    } else {
        String.format(Locale.US, "%s%.1f", if (shown > 0) "+" else "−", abs(shown))
    }
}

/** "All 4 vitals in your usual range", "2 of 4 vitals outside usual range", or the alert headline when one applies. */
internal fun vitalsRangeSummary(model: GooseDeviationRadarMath.DeviationRadarUiModel): String =
    GooseDeviationRadarMath.formatRangeSummary(
        statusTier = model.statusTier,
        statusHeadline = model.statusHeadline,
        measuredCount = model.measuredCount,
        shiftedCount = model.shiftedCount,
        illness = model.illnessResult?.level,
    )
