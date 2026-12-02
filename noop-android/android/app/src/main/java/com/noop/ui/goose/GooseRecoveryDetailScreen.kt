package com.noop.ui.goose

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.analytics.ChargeModelConstants
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreChargeRange
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// =============================================================================
// 1. RECOVERY DETAIL SCREEN — LAYER B (BRAUN / LEICA INSTRUMENT MODE)
// =============================================================================

private data class RecoveryDetailData(
    val day: CoreRead.Day?,
    val baselines: Map<CoreRead.Metric, Double>,
    val drivers: CoreChargeDrivers.Output?,
    val chargeProvenance: ChargeProvenance?,
    val usualRanges: Map<String, CoreChargeRange.Range>,
    val provenance: GooseDayProvenance?,
)

@Composable
fun GooseRecoveryDetailScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    onJumpToDay: (LocalDate) -> Unit = {},
    initialRange: GooseChartRange = GooseChartRange.D14,
    onRangeChanged: (GooseChartRange) -> Unit = {},
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
) {
    val context = LocalContext.current
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var data by remember(selectedDate) { mutableStateOf<RecoveryDetailData?>(null) }

    LaunchedEffect(selectedDate, coreRevision) {
        data = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val priorFrom = selectedDate.minusDays(30).toString()
            val priorTo = selectedDate.minusDays(1).toString()
            val to = selectedDate.toString()
            val baseFrom = selectedDate.minusDays(7).toString()
            val baseTo = selectedDate.minusDays(1).toString()
            val baselines = listOf(
                CoreRead.Metric.Hrv, CoreRead.Metric.RestingHr, CoreRead.Metric.RespRate, CoreRead.Metric.Rest,
            ).mapNotNull { m ->
                CoreRead.series(m, baseFrom, baseTo).map { it.value }.takeIf { it.isNotEmpty() }?.let { m to it.average() }
            }.toMap()
            val day = CoreRead.day(to)
            val drivers = CoreChargeDrivers.forDay(to)
            val chargeProv = GooseChargeProvenanceText.forHeadline(CoreChargeProvenance.forDay(to), day)
            val ranges = buildMap {
                day?.hrv?.let { v ->
                    val before = CoreRead.series(CoreRead.Metric.Hrv, priorFrom, priorTo).map { it.value }
                    CoreChargeRange.of(v, before)?.let { put("hrv", it) }
                }
                day?.restingHr?.toDouble()?.let { v ->
                    val before = CoreRead.series(CoreRead.Metric.RestingHr, priorFrom, priorTo).map { it.value }
                    CoreChargeRange.of(v, before)?.let { put("rhr", it) }
                }
                day?.respRate?.let { v ->
                    val before = CoreRead.series(CoreRead.Metric.RespRate, priorFrom, priorTo).map { it.value }
                    CoreChargeRange.of(v, before)?.let { put("resp", it) }
                }
                day?.rest?.let { v ->
                    val before = CoreRead.series(CoreRead.Metric.Rest, priorFrom, priorTo).map { it.value }
                    CoreChargeRange.of(v, before)?.let { put("sleep", it) }
                }
            }
            val provenance = viewModel.resolveDayProvenance(to, day?.heroSource.orEmpty())
            RecoveryDetailData(
                day = day,
                baselines = baselines,
                drivers = drivers,
                chargeProvenance = chargeProv,
                usualRanges = ranges,
                provenance = provenance,
            )
        }
    }

    val tokens = GooseTheme.tokens
    val day = data?.day
    val baselines = data?.baselines.orEmpty()
    val recoveryState = remember(data) {
        RecoveryStateReducer.reduce(
            loading = data == null,
            day = data?.day,
            drivers = data?.drivers,
            provenance = data?.chargeProvenance,
        )
    }
    val askCoachAllowed = rememberAskCoachAllowed()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            GooseSubpageHeader(
                title = "Recovery",
                subtitle = "$selectedDate · RECOVERY",
                onBack = onBack,
                instrumentMode = true,
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 32.dp),
                ) {
                    item(key = "hero_charge_readiness", contentType = "panel") {
                        RecoveryHeroPanel(
                            recoveryState = recoveryState,
                            day = day,
                            baselines = baselines,
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                    item(key = "deviation_radar", contentType = "panel") {
                        val scored = recoveryState as? RecoveryUiState.Scored
                        GooseDeviationRadarHost(
                            selectedDate = selectedDate,
                            viewModel = viewModel,
                            feverFlagged = scored?.feverFlagged == true,
                            skinTempDevOverride = day?.skinTempDev,
                            recoveryTier = scored?.tier,
                            collapsibleWhenNominal = true,
                            onOpenMetric = { metric -> onOpenMetric(metric, GooseChartRange.D30) },
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                    item(key = "recovery_trend_panels", contentType = "trend_panels") {
                        GooseRecoveryTrendPanels(
                            selectedDate = selectedDate,
                            coreRevision = coreRevision,
                            onJumpToDay = onJumpToDay,
                            onOpenMetric = { metric -> onOpenMetric(metric, GooseChartRange.D30) },
                            initialRange = initialRange,
                            onRangeChanged = onRangeChanged,
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                    item(key = "recovery_contributors", contentType = "panel") {
                        RecoveryContributorsPanel(
                            recoveryState = recoveryState,
                            day = day,
                            drivers = data?.drivers,
                            usualRanges = data?.usualRanges.orEmpty(),
                            baselines = baselines,
                            provenance = data?.chargeProvenance,
                            onOpenMetric = { metric -> onOpenMetric(metric, GooseChartRange.D30) },
                        )
                    }

                    item(key = "last_night_pk_load", contentType = "panel") {
                        RecoveryLastNightPkHost(
                            selectedDate = selectedDate,
                            coreRevision = coreRevision,
                            onOpenDoseDetail = onOpenDoseDetail,
                            onOpenBodyLoadPk = onOpenBodyLoadPk,
                        )
                    }

                    if (onAskCoach != null && askCoachAllowed && day != null) {
                        item(key = "ask_coach", contentType = "action_row") {
                            RecoveryAskCoachItem(
                                selectedDate = selectedDate,
                                day = day,
                                baselines = baselines,
                                drivers = data?.drivers,
                                onAskCoach = onAskCoach,
                            )
                        }
                    }

                    item(key = "provenance_caption", contentType = "caption") {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                            GooseProvenanceCaption(provenance = data?.provenance)
                        }
                    }
                }
                GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
private fun RecoveryHeroPanel(
    recoveryState: RecoveryUiState,
    day: CoreRead.Day?,
    baselines: Map<CoreRead.Metric, Double>,
) {
    val tokens = GooseTheme.tokens
    val scoredScore = (recoveryState as? RecoveryUiState.Scored)?.score
    val accent = GooseColors.forRecovery(scoredScore)
    val tierCode = when (recoveryState) {
        RecoveryUiState.Loading -> "LOADING"
        is RecoveryUiState.Settling -> "SETTLING"
        is RecoveryUiState.WarmingUp -> "WARMING UP · ${recoveryState.validNights}/${recoveryState.target}"
        is RecoveryUiState.Unscored -> when (recoveryState.reason) {
            UnscoredRecoveryReason.MISSING_SLEEP -> "NO SLEEP"
            UnscoredRecoveryReason.LOW_COVERAGE -> "LOW COVERAGE"
            UnscoredRecoveryReason.OFF_WRIST -> "OFF WRIST"
            UnscoredRecoveryReason.HRV_MISSING -> "NO HRV"
            UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT -> "HRV OVER-COUNT"
            UnscoredRecoveryReason.RHR_MISSING -> "NO RHR"
            UnscoredRecoveryReason.INVALID_INPUT -> "OUT OF RANGE"
            UnscoredRecoveryReason.REFUSED_OTHER -> "UNSCORED"
        }
        is RecoveryUiState.Scored -> {
            val base = when (recoveryState.tier) {
                RecoveryTier.High -> "GREEN · PRIMED"
                RecoveryTier.Medium -> "YELLOW · STEADY"
                RecoveryTier.Low -> "RED · LOW"
                RecoveryTier.Calibrating -> "CALIBRATING"
            }
            recoveryState.confidenceSuffix?.let { "$base $it" } ?: base
        }
    }

    GooseInstrumentPanel(
        title = "CHARGE READINESS",
        trailing = tierCode,
        trailingColor = accent,
    ) {
        when (recoveryState) {
            is RecoveryUiState.Settling -> {
                GooseStatusStrip(
                    title = recoveryState.message,
                    detail = "Recovery publishes once overnight sleep settles",
                    dotColor = tokens.signalSleep,
                )
            }
            is RecoveryUiState.WarmingUp -> {
                Text(
                    text = "—",
                    style = GooseType.MonoHero.copy(fontSize = 44.sp, lineHeight = 48.sp),
                )
                Spacer(Modifier.height(12.dp))
                GooseMicroTickBar(
                    fraction = recoveryState.validNights.toFloat() / recoveryState.target.toFloat(),
                    accent = tokens.contentSecondary,
                    segments = recoveryState.target,
                    height = 14.dp,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Baseline warming up · ${recoveryState.validNights} of ${recoveryState.target} nights",
                    style = GooseType.Body.copy(color = tokens.contentSecondary),
                )
            }
            is RecoveryUiState.Unscored -> {
                GooseStatusStrip(
                    title = when (recoveryState.reason) {
                        UnscoredRecoveryReason.MISSING_SLEEP -> "No overnight sleep recorded"
                        UnscoredRecoveryReason.LOW_COVERAGE -> "Insufficient overnight HR/HRV coverage"
                        UnscoredRecoveryReason.OFF_WRIST -> "Strap off wrist overnight"
                        UnscoredRecoveryReason.HRV_MISSING -> "Overnight HRV unavailable"
                        UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT -> "Overnight HRV refused · over-count"
                        UnscoredRecoveryReason.RHR_MISSING -> "Resting HR unavailable"
                        UnscoredRecoveryReason.INVALID_INPUT -> "Overnight input out of range"
                        UnscoredRecoveryReason.REFUSED_OTHER -> "Charge not computed"
                    },
                    detail = "Recovery requires a settled overnight sleep window",
                    dotColor = tokens.contentTertiary,
                )
            }
            RecoveryUiState.Loading -> {
                Text(
                    text = "—",
                    style = GooseType.MonoHero.copy(fontSize = 44.sp, lineHeight = 48.sp),
                )
            }
            is RecoveryUiState.Scored -> {
                Text(
                    text = GooseLogic.formatPercent(recoveryState.score),
                    style = GooseType.MonoHero.copy(fontSize = 44.sp, lineHeight = 48.sp),
                )
                Spacer(Modifier.height(14.dp))
                GooseMicroTickBar(
                    fraction = (recoveryState.score / 100.0).toFloat(),
                    accent = accent,
                    segments = 20,
                    height = 16.dp,
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = GooseLogic.dayInsight(day, baselines),
                    style = GooseType.Body.copy(color = tokens.contentSecondary),
                )
            }
        }
    }
}

@Composable
private fun RecoveryAskCoachItem(
    selectedDate: LocalDate,
    day: CoreRead.Day,
    baselines: Map<CoreRead.Metric, Double>,
    drivers: CoreChargeDrivers.Output?,
    onAskCoach: (title: String, summary: String) -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        GooseAskCoachRow(
            title = "Ask Coach about today's recovery",
            subtitle = "Charge %, HRV/RHR vs 7d & drivers",
            onClick = {
                val driverLines = drivers?.drivers.orEmpty().map { d ->
                    "${d.label}: ${d.valueText} (${if (d.deltaPoints > 0) "+" else ""}${d.deltaPoints} pts)"
                }
                val summary = buildRecoveryAskCoachSummary(
                    dateLabel = selectedDate.toString(),
                    chargePct = day.charge,
                    hrvMs = day.hrv,
                    hrv7d = baselines[CoreRead.Metric.Hrv],
                    restingHr = day.restingHr,
                    rhr7d = baselines[CoreRead.Metric.RestingHr],
                    respRate = day.respRate,
                    restPct = day.rest,
                    driverLines = driverLines,
                )
                onAskCoach("Recovery · $selectedDate", summary)
            },
        )
        GooseHairlineDivider()
    }
}

internal fun metricKeyForContributorTerm(termId: String): GooseMetricKey = when (termId.trim().lowercase(Locale.US)) {
    "rest", "sleep" -> GooseMetricKey.SleepMinutes
    else -> GooseMetricKey.fromVitalKey(termId)
}

internal fun buildInlineContributorProvenanceRows(
    term: ChargeTermProvenance,
): List<ProvenanceDrawerRow> {
    val zValue = if (term.rawZ != null) {
        val rawStr = GooseChargeProvenanceText.signedDecimal(term.rawZ, 2)
        if (term.saturatedZ != null && abs(term.rawZ - term.saturatedZ) > 0.05) {
            "$rawStr → ${GooseChargeProvenanceText.signedDecimal(term.saturatedZ, 2)}"
        } else {
            rawStr
        }
    } else "—"
    val wtValue = term.effectiveWeight?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
    val wtMeta = term.baseline?.let { "${it.nightsUsed}N · ${it.status.uppercase(Locale.US)}" }
        ?: GooseChargeProvenanceText.inputQualityLabel(term.quality)
    val impactValue = term.sensitivity?.let { s ->
        if (s.plus1Sigma != null || s.minus1Sigma != null) {
            val pStr = s.plus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
            val mStr = s.minus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
            "$pStr / $mStr pts"
        } else "—"
    } ?: "—"
    return listOf(
        ProvenanceDrawerRow(key = "Z", value = zValue, meta = GooseChargeProvenanceText.inputQualityLabel(term.quality)),
        ProvenanceDrawerRow(key = "WT", value = wtValue, meta = wtMeta),
        ProvenanceDrawerRow(key = "±1σ IMPACT", value = impactValue),
    )
}

/**
 * Unified inline Layer B Recovery Contributors panel (`SM-17`):
 * Replaces separate WEIGHTED CONTRIBUTORS, BASELINES, and modal breakdown sheet with
 * inline `UsualRangeTrack` + signed `±pts` delta + tap-to-expand 3-row provenance (`Z`, `WT`, `±1σ IMPACT`)
 * and direct `›` metric drilldown.
 */
@Composable
private fun RecoveryContributorsPanel(
    recoveryState: RecoveryUiState,
    day: CoreRead.Day?,
    drivers: CoreChargeDrivers.Output?,
    usualRanges: Map<String, CoreChargeRange.Range>,
    baselines: Map<CoreRead.Metric, Double>,
    provenance: ChargeProvenance?,
    onOpenMetric: (GooseMetricKey) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var expandedTermId by remember(day?.day) { mutableStateOf<String?>(null) }
    val termsById = remember(provenance) {
        provenance?.terms?.associateBy { it.id }.orEmpty()
    }
    val lowCauseLines = remember(provenance) {
        provenance?.let { GooseChargeProvenanceText.lowConfidenceCauseLines(it) }.orEmpty()
    }
    val missingRow = remember(provenance, recoveryState) {
        if (recoveryState is RecoveryUiState.Scored) null
        else provenance?.let { GooseChargeProvenanceText.missingChargeRow(it) }
    }
    val driverList = drivers?.drivers.orEmpty()
    val omittedTerms = remember(provenance) {
        provenance?.terms?.filter { it.effectiveWeight == null && it.quality != "absent" }.orEmpty()
    }
    val shadowRows = remember(provenance) {
        provenance?.let { GooseChargeProvenanceText.shadowStripRows(it) }.orEmpty()
    }
    val baselineCount = provenance?.terms?.firstOrNull { it.id == "hrv" }?.baseline?.nightsUsed
        ?: drivers?.baselineNights
        ?: day?.chargeBaselineNights
    val panelTrailing = provenance?.let { GooseChargeProvenanceText.baselinesPanelTrailing(it) }
        ?: baselineCount?.takeIf { it > 0 }?.let { "${it}D BASELINE" }

    GooseInstrumentPanel(
        title = "RECOVERY CONTRIBUTORS",
        trailing = panelTrailing,
        trailingColor = tokens.contentTertiary,
    ) {
        if (lowCauseLines.isNotEmpty()) {
            GooseStatusStrip(
                title = "LOW CONFIDENCE",
                detail = lowCauseLines.joinToString("\n"),
                dotColor = tokens.signalWarning,
            )
            GooseHairlineDivider()
            Spacer(Modifier.height(10.dp))
        }

        if (missingRow != null) {
            GooseInstrumentKvRow(
                key = missingRow.first,
                value = missingRow.second,
                delta = "",
                showRule = false,
            )
            Spacer(Modifier.height(10.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(10.dp))
        }

        if (driverList.isNotEmpty()) {
            driverList.forEachIndexed { idx, d ->
                val termId = GooseChargeProvenanceText.termIdForDriverLabel(d.label)
                val rangeKey = GooseChargeProvenanceText.usualRangeKeyForTermId(termId)
                val term = termsById[termId]
                val isExpanded = term != null && expandedTermId == termId
                val metricKey = metricKeyForContributorTerm(termId)
                InlineContributorRow(
                    driver = d,
                    range = usualRanges[rangeKey],
                    rangeKey = rangeKey,
                    term = term,
                    expanded = isExpanded,
                    onToggle = if (term != null) {
                        { expandedTermId = if (isExpanded) null else termId }
                    } else null,
                    onOpenMetric = { onOpenMetric(metricKey) },
                )
                if (idx < driverList.lastIndex) {
                    Spacer(Modifier.height(12.dp))
                    GooseHairlineDivider()
                    Spacer(Modifier.height(12.dp))
                }
            }
        } else {
            val fallbackRows = remember(day, baselines) {
                listOf(
                    Triple("HRV (RMSSD)", GooseLogic.formatHrvMs(day?.hrv), Triple(GooseLogic.formatSignedDelta(day?.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms") ?: "—", "hrv", GooseMetricKey.Hrv)),
                    Triple("RESTING HR", GooseLogic.formatBpm(day?.restingHr), Triple(GooseLogic.formatSignedDelta(day?.restingHr?.toDouble(), baselines[CoreRead.Metric.RestingHr], 0, "bpm") ?: "—", "rhr", GooseMetricKey.RestingHr)),
                    Triple("RESPIRATORY RATE", GooseLogic.formatRespRate(day?.respRate), Triple(GooseLogic.formatSignedDelta(day?.respRate, baselines[CoreRead.Metric.RespRate], 1, "rpm") ?: "—", "resp", GooseMetricKey.RespRate)),
                    Triple("SLEEP PERFORMANCE", GooseLogic.formatPercent(day?.rest), Triple(day?.sleepMinutes?.let { GooseLogic.formatDurationMinutes(it) } ?: "—", "sleep", GooseMetricKey.SleepMinutes)),
                )
            }
            fallbackRows.forEachIndexed { idx, (label, v, meta) ->
                val (deltaText, rangeKey, metricKey) = meta
                GooseInstrumentKvRow(
                    key = label,
                    value = v,
                    delta = deltaText,
                    showRule = usualRanges[rangeKey] == null && idx < fallbackRows.lastIndex,
                    onClick = { onOpenMetric(metricKey) },
                )
                usualRanges[rangeKey]?.let { r ->
                    Spacer(Modifier.height(4.dp))
                    UsualRangeTrack(range = r, rangeKey = rangeKey, accent = tokens.contentSecondary)
                    if (idx < fallbackRows.lastIndex) {
                        Spacer(Modifier.height(8.dp))
                        GooseHairlineDivider()
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
        }

        if (omittedTerms.isNotEmpty() && driverList.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(8.dp))
            omittedTerms.forEachIndexed { idx, t ->
                val (label, status) = GooseChargeProvenanceText.omittedTermRow(t)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
                    Text(status, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
                }
                if (idx < omittedTerms.lastIndex) Spacer(Modifier.height(2.dp))
            }
        }

        if (shadowRows.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(8.dp))
            Text(
                text = "SHADOW",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
            Spacer(Modifier.height(4.dp))
            shadowRows.forEach { s ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = s.label,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = s.status,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = s.sigmaText,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                }
            }
        }
    }
}

internal fun formatUsualRangeBound(rangeKey: String, value: Double): String {
    if (!value.isFinite()) return "—"
    return when (rangeKey) {
        "hrv" -> "${value.roundToInt()} ms"
        "rhr" -> "${value.roundToInt()} bpm"
        "resp" -> String.format(Locale.US, "%.1f rpm", value)
        "sleep" -> "${value.roundToInt()}%"
        "skin" -> GooseMetricKey.SkinTemp.formatValue(value)
        else -> String.format(Locale.US, "%.1f", value)
    }
}

internal data class ProvenanceDrawerRow(
    val key: String,
    val value: String,
    val meta: String? = null,
)

internal fun buildProvenanceDrawerRows(
    term: ChargeTermProvenance,
    constants: ChargeModelConstants = ChargeModelConstants.V1,
): List<ProvenanceDrawerRow> {
    val rows = mutableListOf<ProvenanceDrawerRow>()
    if (term.effectiveWeight != null) {
        when (term.id) {
            "rest" -> {
                val restCenterPct = (constants.restCenter * 100.0).roundToInt()
                val restScalePct = (constants.restScale * 100.0).roundToInt()
                rows += ProvenanceDrawerRow("CENTRE", "$restCenterPct%", "SCALE $restScalePct%")
            }
            "hrv" -> term.baseline?.let { b ->
                rows += ProvenanceDrawerRow(
                    key = "BASELINE",
                    value = "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} ms",
                    meta = "${b.nightsUsed}N · ${b.status.uppercase(Locale.US)}",
                )
            }
            "rhr" -> term.baseline?.let { b ->
                rows += ProvenanceDrawerRow(
                    key = "BASELINE",
                    value = "${b.meanDisplay.roundToInt()} ± ${b.sigmaDisplayPlus.roundToInt()} bpm",
                    meta = "${b.nightsUsed}N · ${b.status.uppercase(Locale.US)}",
                )
            }
            "resp" -> term.baseline?.let { b ->
                rows += ProvenanceDrawerRow(
                    key = "BASELINE",
                    value = String.format(Locale.US, "%.1f ± %.1f rpm", b.meanDisplay, b.sigmaDisplayPlus),
                    meta = "${b.nightsUsed}N · ${b.status.uppercase(Locale.US)}",
                )
            }
            "skin" -> term.baseline?.let { b ->
                rows += ProvenanceDrawerRow(
                    key = "BASELINE",
                    value = String.format(Locale.US, "%.1f ± %.1f °C", b.meanDisplay, b.sigmaDisplayPlus),
                    meta = "${b.nightsUsed}N · ${b.status.uppercase(Locale.US)}",
                )
            }
        }
        if (term.rawZ != null) {
            val rawStr = GooseChargeProvenanceText.signedDecimal(term.rawZ, 2)
            val zValue = if (term.saturatedZ != null && abs(term.rawZ - term.saturatedZ) > 0.05) {
                "$rawStr → ${GooseChargeProvenanceText.signedDecimal(term.saturatedZ, 2)}"
            } else {
                rawStr
            }
            rows += ProvenanceDrawerRow(
                key = "Z-SCORE",
                value = zValue,
                meta = String.format(Locale.US, "WT %.2f", term.effectiveWeight),
            )
        }
        term.sensitivity?.let { s ->
            if (s.plus1Sigma != null || s.minus1Sigma != null) {
                val pStr = s.plus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
                val mStr = s.minus1Sigma?.let { GooseChargeProvenanceText.signedDecimal(it, 1) } ?: "—"
                rows += ProvenanceDrawerRow(
                    key = "±1σ IMPACT",
                    value = "$pStr / $mStr pts",
                )
            }
        }
    }
    rows += ProvenanceDrawerRow(
        key = "INPUT",
        value = GooseChargeProvenanceText.inputQualityLabel(term.quality),
    )
    return rows
}

@Composable
private fun InlineContributorRow(
    driver: CoreChargeDrivers.Driver,
    range: CoreChargeRange.Range?,
    rangeKey: String = "",
    term: ChargeTermProvenance? = null,
    expanded: Boolean = false,
    onToggle: (() -> Unit)? = null,
    onOpenMetric: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val deltaColor = when {
        driver.deltaPoints > 0 -> tokens.signalRecoveryHigh
        driver.deltaPoints < 0 -> tokens.signalRecoveryLow
        else -> tokens.contentSecondary
    }
    val deltaStr = when {
        driver.deltaPoints > 0 -> "+${driver.deltaPoints} pts"
        driver.deltaPoints < 0 -> "${driver.deltaPoints} pts"
        else -> "0 pts"
    }
    // Map delta (-25..+25) cleanly onto a 16-tick bar centered at 0.5
    val tickFraction = ((driver.deltaPoints + 25.0) / 50.0).coerceIn(0.06, 1.0).toFloat()

    val cleanValue = driver.valueText.replace("-0.0 ", "0.0 ")
    val baselinePart = driver.baselineText.trim()
    val valueLine = when {
        baselinePart.isEmpty() -> cleanValue
        baselinePart.contains("base", ignoreCase = true) -> "$cleanValue · $baselinePart"
        else -> "$cleanValue · base $baselinePart"
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .then(
                        if (onToggle != null) {
                            Modifier
                                .semantics {
                                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                                }
                                .clickable(role = Role.Button, onClick = onToggle)
                        } else Modifier,
                    ),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = driver.label.uppercase(Locale.US),
                        style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = deltaStr,
                        style = GooseType.MonoValue.copy(color = deltaColor, fontSize = 13.sp),
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = valueLine,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 40.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Open ${driver.label} history" }
                    .clickable(role = Role.Button, onClick = onOpenMetric),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    text = "›",
                    style = GooseType.MonoValue.copy(color = tokens.contentTertiary),
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        if (range != null) {
            UsualRangeTrack(range = range, rangeKey = rangeKey, accent = deltaColor)
        } else {
            val centerTickColor = tokens.contentSecondary
            val centerTickModifier = remember(centerTickColor) {
                Modifier.drawWithCache {
                    val stroke = 1.dp.toPx()
                    val lineColor = centerTickColor.copy(alpha = 0.78f)
                    val centerX = size.width / 2f
                    onDrawBehind {
                        drawLine(
                            color = lineColor,
                            start = Offset(centerX, 0f),
                            end = Offset(centerX, size.height),
                            strokeWidth = stroke,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp),
                contentAlignment = Alignment.Center,
            ) {
                GooseMicroTickBar(
                    fraction = tickFraction,
                    accent = deltaColor,
                    segments = 16,
                    height = 8.dp,
                )
                Box(modifier = Modifier.matchParentSize().then(centerTickModifier))
            }
        }

        if (term != null) {
            val drawerRows = remember(term) { buildInlineContributorProvenanceRows(term) }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(180)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(180)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .semantics(mergeDescendants = true) {},
                ) {
                    GooseHairlineDivider()
                    Spacer(Modifier.height(6.dp))
                    drawerRows.forEachIndexed { idx, row ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = row.key,
                                style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                                modifier = Modifier.width(82.dp),
                                maxLines = 1,
                            )
                            Text(
                                text = row.value,
                                style = GooseType.MonoCaption.copy(fontSize = 11.sp, color = tokens.contentPrimary),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!row.meta.isNullOrBlank()) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = row.meta,
                                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                                    textAlign = TextAlign.End,
                                    maxLines = 1,
                                )
                            }
                        }
                        if (idx < drawerRows.lastIndex) {
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UsualRangeTrack(
    range: CoreChargeRange.Range,
    rangeKey: String,
    accent: Color,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val boundStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val lowLabel = remember(rangeKey, range.low) { formatUsualRangeBound(rangeKey, range.low) }
    val highLabel = remember(rangeKey, range.high) { formatUsualRangeBound(rangeKey, range.high) }
    val borderHairline = tokens.borderHairline
    val contentSecondary = tokens.contentSecondary
    val contentTertiary = tokens.contentTertiary
    val surfaceInstrument = tokens.surfaceInstrument
    val trackModifier = remember(
        range.bandLow,
        range.bandHigh,
        range.position,
        lowLabel,
        highLabel,
        accent,
        borderHairline,
        contentSecondary,
        contentTertiary,
        surfaceInstrument,
        boundStyle,
        textMeasurer,
    ) {
        Modifier.drawWithCache {
            val midY = 7.dp.toPx()
            val trackH = 3.dp.toPx()
            val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            val bandStart = (range.bandLow / 100.0).coerceIn(0.0, 1.0).toFloat() * size.width
            val bandEnd = (range.bandHigh / 100.0).coerceIn(0.0, 1.0).toFloat() * size.width
            val hasBand = bandEnd > bandStart
            val bandColor = contentSecondary.copy(alpha = 0.28f)
            val tickColor = contentTertiary.copy(alpha = 0.7f)
            val tickStroke = 0.75.dp.toPx()
            val tickBottom = midY + trackH + 3.dp.toPx()
            val posX = (range.position / 100.0).coerceIn(0.02, 0.98).toFloat() * size.width
            val outerR = 5.dp.toPx()
            val innerR = 3.5.dp.toPx()

            // Personal usual-range bound labels measured once in drawWithCache (zero draw-phase measure)
            val lowMeasured = textMeasurer.measure(lowLabel, style = boundStyle)
            val highMeasured = textMeasurer.measure(highLabel, style = boundStyle)
            val labelY = midY + trackH + 4.dp.toPx()
            val minGap = 8.dp.toPx()
            var lowX = (bandStart - lowMeasured.size.width / 2f)
                .coerceIn(0f, (size.width - lowMeasured.size.width).coerceAtLeast(0f))
            var highX = (bandEnd - highMeasured.size.width / 2f)
                .coerceIn(0f, (size.width - highMeasured.size.width).coerceAtLeast(0f))
            if (lowX + lowMeasured.size.width + minGap > highX) {
                val mid = ((bandStart + bandEnd) / 2f).coerceIn(
                    lowMeasured.size.width + minGap / 2f,
                    (size.width - highMeasured.size.width - minGap / 2f).coerceAtLeast(lowMeasured.size.width + minGap / 2f),
                )
                lowX = (mid - minGap / 2f - lowMeasured.size.width).coerceAtLeast(0f)
                highX = (mid + minGap / 2f).coerceAtMost((size.width - highMeasured.size.width).coerceAtLeast(0f))
            }

            onDrawBehind {
                drawRoundRect(
                    color = borderHairline,
                    topLeft = Offset(0f, midY - trackH / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = r,
                )
                if (hasBand) {
                    drawRoundRect(
                        color = bandColor,
                        topLeft = Offset(bandStart, midY - trackH),
                        size = Size(bandEnd - bandStart, trackH * 2f),
                        cornerRadius = r,
                    )
                    drawLine(
                        color = tickColor,
                        start = Offset(bandStart, midY + trackH),
                        end = Offset(bandStart, tickBottom),
                        strokeWidth = tickStroke,
                    )
                    drawLine(
                        color = tickColor,
                        start = Offset(bandEnd, midY + trackH),
                        end = Offset(bandEnd, tickBottom),
                        strokeWidth = tickStroke,
                    )
                }
                drawCircle(color = surfaceInstrument, radius = outerR, center = Offset(posX, midY))
                drawCircle(color = accent, radius = innerR, center = Offset(posX, midY))
                drawText(lowMeasured, topLeft = Offset(lowX, labelY))
                drawText(highMeasured, topLeft = Offset(highX, labelY))
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .then(trackModifier),
        )
    }
}
