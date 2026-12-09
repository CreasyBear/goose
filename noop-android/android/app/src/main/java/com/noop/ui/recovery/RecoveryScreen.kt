package com.noop.ui.recovery

import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.ChargeProvenance
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreChargeRange
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.biohack.RecoveryLastNightPkHost
import com.noop.ui.RecoveryStateReducer
import com.noop.ui.RecoveryUiState
import com.noop.ui.today.buildRecoveryAskCoachSummary
import com.noop.ui.today.rememberAskCoachAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/** Everything the Recovery page shows for one day, read once off the main thread. */
internal data class RecoveryDetailData(
    val day: CoreRead.Day?,
    val baselines: Map<CoreRead.Metric, Double>,
    val drivers: CoreChargeDrivers.Output?,
    val chargeProvenance: ChargeProvenance?,
    val usualRanges: Map<String, CoreChargeRange.Range>,
)

@Composable
fun RecoveryScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange, LocalDate) -> Unit = { _, _, _ -> },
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
            val baselines = listOf(
                CoreRead.Metric.Hrv, CoreRead.Metric.RestingHr, CoreRead.Metric.RespRate, CoreRead.Metric.Rest,
            ).mapNotNull { m -> GooseBaselines.sevenDayBaseline(m, selectedDate)?.let { m to it } }.toMap()
            val day = com.noop.ui.GooseLogic.withReconciledSleep(
                CoreRead.day(to),
                runCatching {
                    com.noop.data.readWakeDateNights(selectedDate, java.time.ZoneId.systemDefault())
                        .maxByOrNull { it.endTs - it.startTs }
                }.getOrNull(),
            )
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
            RecoveryDetailData(
                day = day,
                baselines = baselines,
                drivers = drivers,
                chargeProvenance = chargeProv,
                usualRanges = ranges,
            )
        }
    }

    val askCoachAllowed = rememberAskCoachAllowed()
    val history = rememberRecoveryHistory(selectedDate, coreRevision, initialRange)
    RecoveryContent(
        selectedDate = selectedDate, data = data, history = history, onBack = onBack,
        onOpenMetric = onOpenMetric, onJumpToDay = onJumpToDay, onRangeChanged = onRangeChanged,
        onAskCoach = onAskCoach.takeIf { askCoachAllowed },
        vitals = { state ->
            val scored = state as? RecoveryUiState.Scored
            VitalsInRangeHost(
                selectedDate = selectedDate,
                viewModel = viewModel,
                feverFlagged = scored?.feverFlagged == true,
                skinTempDevOverride = data?.day?.skinTempDev,
                recoveryTier = scored?.tier,
                onOpenMetric = { metric -> onOpenMetric(metric, GooseChartRange.D30, selectedDate) },
                terms = data?.chargeProvenance?.terms?.associateBy { it.id }.orEmpty(),
            )
        },
        lastNightContext = {
            RecoveryLastNightPkHost(
                selectedDate = selectedDate,
                coreRevision = coreRevision,
                onOpenDoseDetail = onOpenDoseDetail,
                onOpenBodyLoadPk = onOpenBodyLoadPk,
            )
        },
    )
}

/** The page, stateless: the Recovery major, then the window's figures, vitals, driver trends and scoring. */
@Composable
internal fun RecoveryContent(
    selectedDate: LocalDate,
    data: RecoveryDetailData?,
    history: RecoveryHistoryState,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange, LocalDate) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onRangeChanged: (GooseChartRange) -> Unit,
    onAskCoach: ((title: String, summary: String) -> Unit)?,
    vitals: @Composable (RecoveryUiState) -> Unit,
    lastNightContext: @Composable () -> Unit,
) {
    val day = data?.day
    val baselines = data?.baselines.orEmpty()
    val temp = UnitPrefs.temperature(LocalContext.current)
    val recoveryState = remember(data, temp) {
        RecoveryStateReducer.reduce(
            loading = data == null, day = data?.day, drivers = data?.drivers, provenance = data?.chargeProvenance, temp = temp,
        )
    }
    val headline = remember(recoveryState, day, baselines) { recoveryHeadlineModel(recoveryState, day, baselines) }
    val source = remember(data?.chargeProvenance, day) { recoverySourceFooter(data?.chargeProvenance, day) }
    val loaded = history.payload
    val scrubbed = history.scrubbedDay()
    val inspectedDay = scrubbed ?: selectedDate
    val inspected = loaded?.provByDay?.get(inspectedDay)
    GoosePageShell(
        title = GooseGlossary.RECOVERY, subtitle = formatGrammarDay(selectedDate), onBack = onBack,
        major = { RecoveryMajor(headline, history, source, onRangeChanged, onJumpToDay) },
    ) {
        item(key = "recovery_figures", contentType = "strip") { RecoveryFigures(history, selectedDate, onOpenMetric) }
        item(key = "recovery_vitals", contentType = "panel") { vitals(recoveryState) }
        if (loaded != null && loaded.days.isNotEmpty()) {
            item(key = "recovery_driver_trends", contentType = "panel") {
                RecoveryDriverTrends(loaded, scrubbed, onOpenMetric = { onOpenMetric(it, history.range, inspectedDay) })
            }
        }
        if (inspected != null) {
            item(key = "recovery_day_scoring", contentType = "panel") { RecoveryDayScoring(inspectedDay, selectedDate, inspected) }
        }
        item(key = "recovery_contributors", contentType = "panel") {
            RecoveryExpandable("${GooseGlossary.RECOVERY} contributors", contributorsSummary(data?.drivers) ?: "What moved today's ${GooseGlossary.RECOVERY}") {
                RecoveryContributors(
                    recoveryState = recoveryState, day = day, drivers = data?.drivers,
                    usualRanges = data?.usualRanges.orEmpty(), baselines = baselines, provenance = data?.chargeProvenance,
                    onOpenMetric = { onOpenMetric(it, GooseChartRange.D30, selectedDate) },
                )
            }
        }
        // Only for a person who logged something before that night: nothing dose-shaped otherwise.
        item(key = "last_night_doses", contentType = "panel") { lastNightContext() }
        if (onAskCoach != null && day != null) {
            item(key = "ask_coach", contentType = "action_row") {
                GooseRecordRow(
                    title = "Ask Coach about today's recovery",
                    subtitle = "${GooseGlossary.RECOVERY} %, HRV and RHR ${GooseBaselines.SEVEN_DAY_LABEL}, drivers",
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    onClick = {
                        val driverLines = data?.drivers?.drivers.orEmpty().map { d ->
                            "${d.label}: ${d.valueText} (${if (d.deltaPoints > 0) "+" else ""}${d.deltaPoints} pts)"
                        }
                        val summary = buildRecoveryAskCoachSummary(
                            dateLabel = selectedDate.toString(), chargePct = day.charge, hrvMs = day.hrv,
                            hrv7d = baselines[CoreRead.Metric.Hrv], restingHr = day.restingHr,
                            rhr7d = baselines[CoreRead.Metric.RestingHr], respRate = day.respRate, restPct = day.rest,
                            driverLines = driverLines,
                        )
                        onAskCoach("${GooseGlossary.RECOVERY} · $selectedDate", summary)
                    },
                )
                GooseHairlineDivider()
            }
        }
    }
}

/** "+12 pts", "−3 pts", "0 pts": a driver's effect on today's Recovery, with a real minus sign. */
internal fun formatDriverPoints(deltaPoints: Int): String = when {
    deltaPoints > 0 -> "+$deltaPoints pts"
    deltaPoints < 0 -> "\u2212${-deltaPoints} pts"
    else -> "0 pts"
}

/** The closed contributors row's value: each driver with its points, so the row says what is inside. */
internal fun contributorsSummary(drivers: CoreChargeDrivers.Output?): String? =
    drivers?.drivers?.takeIf { it.isNotEmpty() }?.joinToString(" · ") { "${it.label} ${formatDriverPoints(it.deltaPoints)}" }


internal fun metricKeyForContributorTerm(termId: String): GooseMetricKey = when (termId.trim().lowercase(Locale.US)) {
    "rest", "sleep" -> GooseMetricKey.SleepMinutes
    else -> GooseMetricKey.fromVitalKey(termId)
}

