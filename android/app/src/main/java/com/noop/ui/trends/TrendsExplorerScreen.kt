package com.noop.ui.trends

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.rememberLazyListState
import com.noop.domain.ChartDoseMarkTarget
import com.noop.domain.TrendsSegment
import com.noop.ui.recovery.HealthScreen
import com.noop.ui.recovery.MonitorVitals
import com.noop.ui.today.rememberVitalsSource
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.captureWindowSec
import com.noop.ui.trends.TrendRegimeShiftFinding
import com.noop.ui.trends.TrendRollingDeltaItem
import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs

import com.noop.domain.GooseLogic

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.data.CoreReadNight
import com.noop.data.CoreReadNightStage
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.FoodMealDay
import com.noop.data.HrBucket
import com.noop.core.CoreStoreError
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.core.Result as CoreResult
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.VitalCount
import com.noop.ui.VitalDirection
import com.noop.data.TrendsDto
import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GOOSE_SPARKLINE_TAG
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.components.GooseSheet as ModalSheet
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockResult
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.chartRoleColor
import com.noop.ui.designsystem.goosePressable
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberPlotSyncCursor
import com.noop.ui.device.healthspanDoorVisible
import com.noop.ui.glossary.GooseGlossary
import com.noop.domain.logicalDay
import com.noop.ui.presenter.GooseActiveFocus
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.TrendLaneBaselineIqr
import com.noop.ui.presenter.TrendPeltMarker
import com.noop.ui.presenter.TrendsPresenter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Test tag of the Trends tab's one major: the five lanes with their summary and controls. */
internal const val TRENDS_MAJOR_TAG = "trends_major"

private fun signedText(delta: Double, decimals: Int = 0, unit: String = ""): String {
    val magnitude = if (decimals == 0) abs(delta).roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", abs(delta))
    val sign = if (delta < 0 && magnitude.any { it in '1'..'9' }) "−" else "+"
    return "$sign$magnitude$unit"
}

/** Logged caffeine per day on the lanes' axis, in milligrams; null when no caffeine was logged in the window. */
internal fun caffeineOverlayAmounts(doses: List<Pair<Long, Double?>>, anchor: LocalDate, window: SpacetimeTrendWindow, zone: ZoneId): List<Double?>? {
    val first = anchor.minusDays((window.days - 1).toLong())
    val totals = DoubleArray(window.days)
    var any = false
    for ((takenAtSec, milligrams) in doses) {
        // A dose with no amount adds no height.
        if (milligrams == null || !milligrams.isFinite() || milligrams <= 0.0) continue
        val index = (logicalDay(Instant.ofEpochSecond(takenAtSec).atZone(zone)).toEpochDay() - first.toEpochDay()).toInt()
        if (index in 0 until window.days) {
            totals[index] += milligrams
            any = true
        }
    }
    return if (any) totals.map { it.takeIf { v -> v > 0.0 } } else null
}

/** Keep the tab's assessed cohort and warm-up state. Health uses the selected day's usual ranges. */
internal fun trendsHealthSummary(model: HealthMonitorUiModel, health: MonitorVitals?): String? {
    model.warmingUpBaselineNights?.let { return "$it of 14 nights" }
    val scored = model.vitals.count { it.direction != VitalDirection.NO_DATA }
    if (scored == 0) return null
    val inside = model.inRangeOrFavorableCount
    val better = model.vitals.filter { vital ->
        if (!vital.direction.inRangeOrBetter) return@filter false
        // A carried measurement must not borrow today's classification.
        val metric = GooseMetricKey.fromVitalKey(vital.key)
        val sameReading = health?.items?.firstOrNull {
            it.metric == metric && it.evaluation.day.toString() == vital.readingDay &&
                it.evaluation.value == vital.value
        }
        val direction = sameReading?.evaluation?.direction?.takeUnless { it == VitalDirection.NO_DATA } ?: vital.direction
        direction == VitalDirection.FAVORABLE
    }.map { it.label }
    return GooseFormatter.inRange(inside, scored) + VitalCount(inside, scored, better).qualifier
}

/**
 * The doors under the metric rows. The legacy behaviours route is called `Behaviours` (the `Journal` tab is doses
 * and food), and Healthspan appears only when More would show it too.
 */
internal fun trendsDoors(
    vitalsInRange: String?,
    behaviourDays: Int?,
    healthspanVisible: Boolean,
    onOpenHealthMonitor: () -> Unit,
    onOpenBehaviours: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenHealthspan: () -> Unit,
): List<TrendsDoor> = listOfNotNull(
    TrendsDoor("Health Monitor", vitalsInRange ?: "—", onClick = onOpenHealthMonitor),
    TrendsDoor("Behaviours", behaviourDays?.let { "$it of 30 days" }, onClick = onOpenBehaviours),
    TrendsDoor("Bloodwork Vault", null, onClick = onOpenBloodworkVault),
    healthspanDoor(onOpenHealthspan).takeIf { healthspanVisible },
)

/** The store, core and food reads behind the Trends layers, each bounded to what one window or one night needs. */
private class AndroidTrendsLayerSource(
    private val context: android.content.Context,
    private val sandbox: Boolean,
) : TrendsLayerSource {
    override fun sandboxFixture(anchor: LocalDate, zone: ZoneId) =
        if (sandbox || com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
            com.noop.ui.today.GooseSampleSandbox.fixtureFor(context, anchor, zone)
        } else null

    override suspend fun caffeineDoses(startSec: Long, endSec: Long): List<Pair<Long, Double?>> {
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
            val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context)
            return fixture.biohackStore.listDosesInWindow(startSec * 1000L, endSec * 1000L, ClinicalCatalog.CAFFEINE.id)
                .map { it.takenAtEpochSec to it.doseMg.takeIf { mg -> mg > 0.0 } }
        }
        return TrendsAndPhysiologyStore.readCaffeineDoses(context, startSec, endSec)
    }

    override suspend fun nights(fromSec: Long, toSec: Long): List<CoreReadNight> {
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
            val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context)
            return fixture.days
                .filter { it.sleepEndSec >= fromSec && it.sleepStartSec <= toSec }
                .map { rec ->
                    CoreReadNight(
                        startTs = rec.sleepStartSec,
                        endTs = rec.sleepEndSec,
                        efficiency = rec.efficiency,
                        restingHr = rec.restingHr,
                        hrv = rec.hrv,
                        edited = false,
                        stages = rec.sleepStages.map { st -> CoreReadNightStage(st.stage, st.startSec, st.endSec) },
                    )
                }
        }
        return TrendsAndPhysiologyStore.readNights(context, fromSec, toSec)
    }

    override suspend fun lowestHeartRates(nights: List<CoreReadNight>, zone: ZoneId): Map<Long, com.noop.core.CoreRead.LowestHeartRate> {
        // Sample data has no core, so it has no lowest heart rate.
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) return emptyMap()
        val out = HashMap<Long, com.noop.core.CoreRead.LowestHeartRate>()
        nights.groupBy { java.time.Instant.ofEpochSecond(it.endTs).atZone(zone).toLocalDate() }.forEach { (day, ofThatDay) ->
            val answer = TrendsAndPhysiologyStore.readNightOfDay(context, day) ?: return@forEach
            ofThatDay.forEach { night -> answer.lowestOf(night)?.let { out[night.startTs] = it } }
        }
        return out
    }

    override suspend fun hrBucketsForNights(strapId: String, windows: List<LongRange>, bucketWidthSec: Long): CoreResult<List<List<HrBucket>>, CoreStoreError> {
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
            val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context)
            return CoreResult.Ok(windows.map { range ->
                fixture.heartRateInRange(range.first, range.last).map { (ts, bpm) ->
                    HrBucket(bucket = ts, avgBpm = bpm, minBpm = bpm - 2.0, maxBpm = bpm + 2.0)
                }
            })
        }
        return TrendsAndPhysiologyStore.readHrBucketsForNights(context, strapId, windows, bucketWidthSec)
    }

    override suspend fun mealsInRange(firstDay: LocalDate, lastDay: LocalDate): List<FoodMealDay>? {
        if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
            val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context)
            return fixture.days
                .filter { !it.date.isBefore(firstDay) && !it.date.isAfter(lastDay) }
                .map { rec ->
                    FoodMealDay(
                        day = rec.date,
                        meals = rec.foodDay.meals.map { m -> FoodMealDay.Meal(m.kind, m.start) },
                    )
                }
        }
        return TrendsAndPhysiologyStore.readFoodDaysInRange(context, firstDay, lastDay)
    }
}

/** Reuse a reader's night and analysis caches only for the lifetime of that source. */
private data class TrendsReader(val scope: String, val session: String, val mutation: Long, val zone: ZoneId)

private object TrendsExplorerLoaders {
    private var shared: Pair<TrendsReader, TrendsExplorerLoader>? = null

    @Synchronized
    fun get(context: android.content.Context, reader: TrendsReader): TrendsExplorerLoader {
        shared?.takeIf { it.first == reader }?.let { return it.second }
        return TrendsExplorerLoader(AndroidTrendsLayerSource(context.applicationContext, reader.session != "live")).also { shared = reader to it }
    }
}

internal fun buildAlignedNightInputsFromCoreRead(
    nights: List<CoreReadNight>,
    buckets: List<HrBucket>,
    caffeineDoseSecs: List<Long>,
    meals: List<AlignedMeal>,
    zone: ZoneId,
    lowest: Map<Long, com.noop.core.CoreRead.LowestHeartRate> = emptyMap(),
): List<PhaseLockNight> = buildAlignedNights(
    nights = nights.map { night ->
        AlignedNightSpan(
            startSec = night.startTs,
            endSec = night.endTs,
            restingHrBpm = night.restingHr?.toDouble(),
            hrvMs = night.hrv,
            sleepMinutes = night.minutes?.let { (it["deep"] ?: 0.0) + (it["rem"] ?: 0.0) + (it["light"] ?: 0.0) },
            stages = night.stages.map { AlignedStageSpan(it.stage, it.start, it.end) },
            lowest = lowest[night.startTs],
        )
    },
    hrSamples = buckets.map { it.bucket to it.avgBpm },
    caffeineDoseSecs = caffeineDoseSecs,
    meals = meals,
    zone = zone,
)

/** The exact metric-history window for this Trends selection. */
internal val SpacetimeTrendWindow.chartRange: GooseChartRange
    get() = when (this) {
        SpacetimeTrendWindow.D21 -> GooseChartRange.D21
        SpacetimeTrendWindow.D90 -> GooseChartRange.D90
    }

internal fun openTrendsMetric(
    metric: GooseMetricKey,
    window: SpacetimeTrendWindow,
    onOpenMetricWindow: ((GooseMetricKey, SpacetimeTrendWindow) -> Unit)?,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    if (onOpenMetricWindow != null) onOpenMetricWindow(metric, window)
    else onOpenMetric(metric, window.chartRange)
}

@Composable
internal fun TrendsExplorer(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    initialWindow: SpacetimeTrendWindow,
    onOpenHealthMonitor: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenMetricWindow: ((GooseMetricKey, SpacetimeTrendWindow) -> Unit)?,
    onOpenHealthspan: () -> Unit,
    onOpenDeltas: (() -> Unit)? = null,
    onLevels: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val zone = ZoneId.of(inputs.zoneId)

    var window by rememberSaveable(initialWindow) { mutableStateOf(initialWindow) }
    var alignedTrigger by rememberSaveable { mutableStateOf(PhaseLockTrigger.SleepOnset) }
    var alignedDetailOpen by rememberSaveable { mutableStateOf(false) }
    var peltDetailOpen by rememberSaveable { mutableStateOf(false) }
    var deltasDetailOpen by rememberSaveable { mutableStateOf(false) }
    var dec14Restored by rememberSaveable { mutableStateOf(false) }
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()

    val reader = TrendsReader(inputs.readerScope, inputs.sampleSessionToken, inputs.sampleMutationRevision, zone)
    val loader = remember(context, reader) { TrendsExplorerLoaders.get(context, reader) }
    val layerRequest = TrendsLayerRequest(activeStrapId, selectedDate, window, zone, coreRevision, inputs.biohackGeneration, inputs.foodRevision)
    var layerInputs by remember(loader, layerRequest) { mutableStateOf(TrendsLayerInputs()) }
    var retry by remember(loader, layerRequest) { mutableStateOf(0) }
    LaunchedEffect(loader, layerRequest, retry) {
        layerInputs = loader.loadLayer(layerRequest)
    }
    val isSample = inputs.sampleSessionToken != "live"
    var healthspanVisible by remember(reader) { mutableStateOf(false) }
    LaunchedEffect(coreRevision, reader) {
        healthspanVisible = if (isSample) {
            false
        } else {
            val (featureEnabled, hasStoredWeeks) = TrendsAndPhysiologyStore.readHealthspanGateState(context)
            healthspanDoorVisible(
                featureEnabled = featureEnabled,
                hasStoredWeeks = hasStoredWeeks,
            )
        }
    }

    val axisStartDay = remember(selectedDate, window) { selectedDate.minusDays((window.days - 1).toLong()) }
    var logicalDoses by remember(axisStartDay, selectedDate, inputs.biohackGeneration, reader) {
        mutableStateOf<List<com.noop.biohack.DoseEvent>>(emptyList())
    }
    LaunchedEffect(axisStartDay, selectedDate, inputs.biohackGeneration, reader) {
        logicalDoses = if (isSample) {
            val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
            fixture.biohackStore.listDosesInWindow(
                captureWindowSec(axisStartDay.minusDays(1), zone).first * 1000L,
                (captureWindowSec(selectedDate, zone).last + 1L) * 1000L,
            )
        } else {
            TrendsAndPhysiologyStore.readDosesByLogicalWindow(context, axisStartDay.minusDays(1), selectedDate, zone)
                .values.flatten()
        }
    }

    val focus by GooseActiveFocus.state.collectAsStateWithLifecycle()
    val query = com.noop.corebridge.TrendsQuery(selectedDate, zone, window.days, focus.focusedCompoundId)
    var result by remember(selectedDate, reader, coreRevision, inputs.biohackGeneration, inputs.foodRevision, recentDays) { mutableStateOf<TrendsPresenter.Window?>(null) }
    var failed by remember(selectedDate, reader, coreRevision, inputs.biohackGeneration, inputs.foodRevision, recentDays) { mutableStateOf(false) }
    LaunchedEffect(recentDays, selectedDate, inputs.biohackGeneration, inputs.foodRevision, coreRevision, reader, retry) {
        failed = false
        result = runCatchingCancellable {
            // Include the six days before the longest axis so day one can have a complete rolling week.
            val metrics = listOf(GooseMetricKey.Hrv, GooseMetricKey.RestingHr, GooseMetricKey.SleepMinutes,
                GooseMetricKey.Charge, GooseMetricKey.Strain, GooseMetricKey.SpO2)
            val rawByMetricId = metrics.associate { metric ->
                val points = GooseMetricSeriesLoader.loadDayPoints(context, viewModel, metric, selectedDate,
                    coreRevision, zone, days = 96L)
                metric.name to points.mapNotNull { point ->
                    val day = LocalDate.parse(point.day)
                    point.value.takeIf { it.isFinite() && day <= selectedDate }?.let { day to it }
                }
            }
            com.noop.corebridge.TrendsAdapter.trends<TrendsPresenter.Window>(query, { it.snapshot.endDayIso }) {
                TrendsPresenter.loadWindow(context, rawByMetricId, selectedDate, zone)
            }
        }.getOrNull()
        failed = result == null
    }
    val coreTrends = result?.snapshot
    val openNights = result?.openNights.orEmpty()
    val excluded = remember(coreTrends) { coreTrends?.daysLeftOut?.map { LocalDate.parse(it) }?.toSet() }
    // Lanes, personal IQR, shift detection and the rolling deltas are analysed on Dispatchers.Default, keyed on value data only.
    val analysisKey = remember(recentDays, selectedDate, window, layerInputs.caffeineDoses, zone, result) {
        TrendsAnalysisKey(recentDays, selectedDate, window, layerInputs.caffeineDoses, zone, coreTrends, openNights, excluded, result?.days)
    }
    var analysed by remember(loader, analysisKey) { mutableStateOf(loader.cachedAnalysis(analysisKey)) }
    LaunchedEffect(loader, analysisKey) { if (coreTrends != null) analysed = loader.analyse(analysisKey) }
    val analysis = analysed?.takeIf { it.anchor == selectedDate && it.window == window }
        ?: remember(selectedDate, window) { TrendsAnalysis.pending(selectedDate, window) }

    val rollingDeltas = analysis.rollingDeltas
    val alignedView = layerInputs.view(alignedTrigger)

    val rows = rememberTrendsRowsSnapshot(viewModel, selectedDate)
    val health = rememberHealthModelBundle(viewModel, selectedDate)
    val source = rememberVitalsSource()
    var monitor by remember(selectedDate, source, reader, coreRevision) { mutableStateOf<MonitorVitals?>(null) }
    val needsQualifier = health.model.warmingUpBaselineNights == null && health.model.inRangeOrFavorableCount > 0
    LaunchedEffect(selectedDate, source, reader, coreRevision, needsQualifier) {
        if (!needsQualifier || !source.canRead || isSample && !source.sample) return@LaunchedEffect
        monitor = runCatchingCancellable {
            if (!source.sample) TrendsAndPhysiologyStore.openCoreRead(context)
            withContext(Dispatchers.IO) {
                TrendsAndPhysiologyStore.withReaderScope {
                    val iso = selectedDate.toString()
                    val day = CoreRead.day(iso) ?: return@withReaderScope null
                    val ranges = CoreUsualRange.forDay(iso) ?: return@withReaderScope null
                    MonitorVitals(selectedDate, day, ranges.byKey)
                }
            }
        }.getOrNull()
    }
    val vitalsInRange = remember(health, monitor) { trendsHealthSummary(health.model, monitor) }
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val hasRowData = rows?.byMetric?.values?.any { it.latest != null || it.spark.isNotEmpty() } == true
    val rowViews = GooseMetricKey.trendsSwitcherMetrics.filter { m ->
        val summary = rows?.byMetric?.get(m)
        !hasRowData || summary?.latest != null || summary?.spark?.isNotEmpty() == true ||
            (m == GooseMetricKey.SleepDebt && rows?.sleepDebtBalance != null)
    }.map { m ->
        val summary = rows?.byMetric?.get(m)
        TrendsRowView(
            metric = m,
            value = trendsRowValueText(m, summary, rows?.sleepDebtBalance, GooseMetricSeriesLoader.unitSystemFor(context, m), tempUnit),
            accent = chartRoleColor(m.colorRole, tokens, summary?.latest),
            onChart = true,
            onOpen = { openTrendsMetric(m, window, onOpenMetricWindow, onOpenMetric) },
            sparkValues = summary?.spark.orEmpty(),
        )
    }

    // Door 3: one history (every compound logged in the window, any id) and one exposure × physiology model, with the
    // Core's program rollups (`biohack.programResponseRollup`) and the wearer's lab intervals between draws.
    var door3Rollups by remember(reader) { mutableStateOf<List<com.noop.data.ProgramRollupDto>>(emptyList()) }
    var door3Panels by remember(reader) { mutableStateOf<List<com.noop.biohack.BiomarkerPanel>>(emptyList()) }
    LaunchedEffect(selectedDate, inputs.biohackGeneration, coreRevision, reader) {
        door3Rollups = if (isSample) emptyList() else runCatchingCancellable {
            com.noop.data.ProgramReads.rollups(context, zone, com.noop.domain.GooseSessionClocks.current().nowSec())
        }.getOrDefault(emptyList())
        door3Panels = runCatchingCancellable {
            com.noop.ui.presenter.ToolsAndMorePresenter.loadBloodworkSnapshot(context, viewModel, selectedDate).orNull()?.panels.orEmpty()
        }.getOrDefault(emptyList())
    }
    val door3Days = remember(result, axisStartDay, selectedDate) {
        result?.days.orEmpty().mapNotNull { row ->
            val day = LocalDate.parse(row.dayIso)
            if (day !in axisStartDay..selectedDate || row.nightIsOpen) null
            else TrendsDay(day, row.hrvMs, row.restingHrBpm, row.sleepMinutes, row.recoveryPct)
        }
    }
    // Which night each dose is read against, from the core. Until it answers, or if it cannot, the cards say how few they have.
    var door3Nights by remember(reader, logicalDoses, door3Days, selectedDate, window) { mutableStateOf<Map<String, TrendsDoseNights>?>(null) }
    LaunchedEffect(logicalDoses, door3Days, selectedDate, window, reader, zone, retry) {
        door3Nights = runCatchingCancellable {
            TrendsNights.load(logicalDoses.map { it.compoundId to it.takenAtEpochSec }, door3Days, selectedDate, zone, axisStartDay)
        }.getOrNull()
    }
    val door3History = remember(logicalDoses, door3Days, zone, door3Rollups, door3Panels, door3Nights) {
        TrendsHistory.live(
            logicalDoses.map { it.compoundId to it.takenAtEpochSec }, door3Days, zone, door3Nights.orEmpty(), nightsUnavailable = door3Nights == null,
            biomarkerDeltas = TrendsBloodwork.intervals(door3Panels, door3Rollups),
            programRollups = door3Rollups,
        )
    }
    val peltFindings = analysis.peltFindings
    val door3Model = remember(result, analysis, door3History, recentDays, window.days) {
        val shifts = peltFindings.map { TrendsShiftMarker(it.dayIndex, it.compactDeltaText) }
        coreTrends?.let { dto ->
            ExposurePhysiologyModel.fromGolden(
                trends = dto,
                days = window.days,
                compounds = door3History.compounds,
                calibrated = door3History.calibration.isCalibrated,
                shifts = shifts,
                openNights = openNights, openStrain = result?.openStrain.orEmpty(),
            )
        } ?: door3FallbackModel(analysis, recentDays, door3History)
    }
    if (coreTrends == null || analysed == null) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
            CoreText(if (failed) "These days did not load" else "Reading trends", role = GooseType.Body, color = tokens.contentSecondary)
            if (failed) GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("retry", "Try again")))) { retry++ }
        }
        return
    }


    Box(Modifier.fillMaxSize()) {
        TrendsExplorerCoreContent(
            listState = listState,
            model = door3Model,
            history = door3History,
            onSelectWindow = { days -> window = if (days >= 90) SpacetimeTrendWindow.D90 else SpacetimeTrendWindow.D21 },
            selectedCompound = focus.focusedCompoundId,
            onSelectCompound = { GooseActiveFocus.focusCompound(it, GooseDoor.Trends) },
            focusedCompoundId = focus.focusedCompoundId,
            onFocusCompound = { GooseActiveFocus.focusCompound(it, GooseDoor.Trends) },
            peltFindings = peltFindings,
            onOpenPeltDetail = { peltDetailOpen = true },
            onOpenDeltas = { deltasDetailOpen = true },
            onOpenLongDeltas = onOpenDeltas,
            onLevels = onLevels,
            onOpenAlignedDetail = { alignedDetailOpen = true },
            onOpenBloodworkVault = onOpenBloodworkVault,
            rowViews = rowViews,
            doors = trendsDoors(
                vitalsInRange = vitalsInRange,
                behaviourDays = rows?.journalDays,
                healthspanVisible = healthspanVisible,
                onOpenHealthMonitor = onOpenHealthMonitor,
                onOpenBehaviours = onOpenJournal,
                onOpenBloodworkVault = onOpenBloodworkVault,
                onOpenHealthspan = onOpenHealthspan,
            ),
            dates = dates,
            dec14Restored = dec14Restored,
            onToggleDec14Restored = { dec14Restored = !dec14Restored },
            showDoopDec14Chrome = isSample,
            isSample = isSample,
            vitalsInRange = vitalsInRange,
            onOpenHealthMonitor = onOpenHealthMonitor,
            onOpenJournal = onOpenJournal,
            onOpenHealthspan = onOpenHealthspan,
        )

        if (alignedDetailOpen) {
            GooseSheet(
                model = SheetSpec(
                    kind = SheetSpec.Kind.Drawer,
                    sessionId = "trends_aligned_detail",
                    stackKeys = listOf("aligned"),
                    dirty = false,
                    keyboardInset = 0.dp,
                    canCommit = false,
                    titles = mapOf("aligned" to Core14Type.Title("Aligned nights")),
                ),
                pane = {
                    Column(Modifier.fillMaxWidth()) {
                    AlignedComparison(door3History, focus.focusedCompoundId, window.days,
                        { GooseActiveFocus.focusCompound(it, GooseDoor.Trends) },
                        { window = if (it == 21) SpacetimeTrendWindow.D21 else SpacetimeTrendWindow.D90 })
                    if (layerInputs.nightFailure != null) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CoreText("Couldn’t load overnight heart rate.", role = GooseType.Body, color = GooseTheme.tokens.contentPrimary)
                            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("retry", "Try again")))) { retry++ }
                        }
                    } else AlignedNightsDetail(
                        nights = layerInputs.nights,
                        trigger = alignedTrigger,
                        onSelectTrigger = { alignedTrigger = it },
                        onClose = { alignedDetailOpen = false },
                        view = alignedView,
                        windowLabel = "Last ${window.days} nights",
                        storeGeneration = inputs.biohackGeneration,
                        coreStoreRevision = coreRevision,
                        journalRevision = inputs.biohackGeneration,
                        foodRevision = inputs.foodRevision,
                    )
                    }
                },
                footer = {},
            ) { ev ->
                if (ev.command is Event.Command.Dismiss) alignedDetailOpen = false
            }
        }
        if (peltDetailOpen) {
            TrendsChangesSheet(analysis, onWindow = { window = it }, dismiss = { peltDetailOpen = false })
        }
        if (deltasDetailOpen) {
            GooseSheet(
                model = SheetSpec(
                    kind = SheetSpec.Kind.Drawer,
                    sessionId = "trends_deltas_detail",
                    stackKeys = listOf("deltas"),
                    dirty = false,
                    keyboardInset = 0.dp,
                    canCommit = false,
                    titles = mapOf("deltas" to Core14Type.Title("7-day rolling deltas")),
                ),
                pane = {
                    TrendsRollingDeltaBody(
                        items = rollingDeltas,
                        onOpenMetric = { metric ->
                            deltasDetailOpen = false
                            openTrendsMetric(metric, window, onOpenMetricWindow, onOpenMetric)
                        },
                    )
                },
                footer = {},
            ) { ev ->
                if (ev.command is Event.Command.Dismiss) deltasDetailOpen = false
            }
        }
    }
}

/** The dock is drawn above the tab. Present the comparison in Goose's modal window with its own scroll and fade. */
@Composable
internal fun TrendsChangesSheet(analysis: TrendsAnalysis, onWindow: (SpacetimeTrendWindow) -> Unit, dismiss: () -> Unit) {
    ModalSheet(title = "Trend changes", dismiss = dismiss, footer = {}) {
        val ink = GooseTheme.tokens.contentPrimary
        val plots = analysis.regime.plots.map { (lane, labels, note, guides) ->
            com.noop.ui.TrendPlot(lane.label, "", lane.values, emptyList(), labels, ink, note, guides)
        }
        val read = com.noop.ui.NightComparisonRead(analysis.window.days, analysis.regime.rows, plots = plots)
        com.noop.ui.RegimePage(read) { intent ->
            when (intent) {
                is com.noop.ui.RegimePageIntent.Window -> onWindow(SpacetimeTrendWindow.forDays(intent.days))
            }
        }
    }
}

@Composable
internal fun TrendsExplorerCoreContent(
    listState: LazyListState,
    model: ExposurePhysiologyModel,
    history: TrendsHistory,
    onSelectWindow: (Int) -> Unit,
    selectedCompound: String?,
    onSelectCompound: (String) -> Unit,
    peltFindings: List<TrendRegimeShiftFinding>,
    onOpenPeltDetail: () -> Unit,
    onOpenDeltas: () -> Unit,
    onOpenLongDeltas: (() -> Unit)? = null,
    onOpenAlignedDetail: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    rowViews: List<TrendsRowView>,
    doors: List<TrendsDoor>,
    dates: GooseDateFormats,
    focusedCompoundId: String? = selectedCompound,
    onFocusCompound: ((String?) -> Unit)? = { onSelectCompound(it.orEmpty()) },
    dec14Restored: Boolean = false,
    onToggleDec14Restored: (() -> Unit)? = null,
    showDoopDec14Chrome: Boolean = false,
    isSample: Boolean = false,
    vitalsInRange: String? = null,
    onOpenHealthMonitor: (() -> Unit)? = null,
    onOpenJournal: (() -> Unit)? = null,
    onOpenHealthspan: (() -> Unit)? = null,
    onLevels: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val strongestShift = remember(peltFindings) { peltFindings.maxByOrNull { it.snr } }
    val shiftNote = strongestShift?.let { "Shift detected · ${it.laneLabel} ${it.unitDeltaText}" }
    val compound = (focusedCompoundId ?: selectedCompound)?.let(TrendsCompounds::key)
        ?: history.compounds.firstOrNull()
    val matched = remember(model, compound, history) { MatchedNightsReading(model, compound, history.calibration, compound?.let(history::nightDays)) }
    val system = UnitPrefs.system(LocalContext.current)
    val rollups = remember(history, system) { history.programRollups.map { ProgramRollupReading(it, system = system) } }
    val bloodwork = remember(history) { history.biomarkerDeltas.map { BloodworkReading(it, history) } }
    TrendsTabContent(
        listState = listState,
        metricKicker = "",
        headline = "",
        headlineUnit = null,
        windowCaption = "",
        isZoomed = false,
        onReset = {},
        onSelectMetric = {},
        ranges = emptyList(),
        selectedRange = (if (model.days >= 90) SpacetimeTrendWindow.D90 else SpacetimeTrendWindow.D21).chartRange,
        onSelectRange = {},
        chart = {},
        figures = emptyList(),
        instrument = {
            ExposurePhysiologyInstrument(
                model = model,
                dates = dates,
                onSelectWindow = onSelectWindow,
                shiftNote = shiftNote,
                onOpenShift = onOpenPeltDetail,
                onOpenDeltas = onOpenDeltas,
                onOpenLongDeltas = onOpenLongDeltas,
                onLevels = onLevels,
                focusedCompoundId = focusedCompoundId,
                onFocusCompound = onFocusCompound,
                dec14Restored = dec14Restored,
                onToggleDec14Restored = onToggleDec14Restored,
                showDoopDec14Chrome = showDoopDec14Chrome,
                isSample = isSample,
            )
        },
        belowMajor = {
            Column(
                Modifier.fillMaxWidth().padding(start = GooseSpacing.PageEdge, end = GooseSpacing.PageEdge, top = GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
            ) {
                AlignedNightsInstrument(
                    history = history,
                    selected = compound,
                    onSelect = onSelectCompound,
                    dates = dates,
                    onOpenHeartRateTiming = onOpenAlignedDetail,
                )
                MatchedNightsInstrument(matched)
                ProgramRollupsInstrument(rollups, dates)
                BloodworkExposureInstrument(bloodwork, dates, onOpenVault = onOpenBloodworkVault)
            }
        },
        rows = rowViews,
        more = doors,
    )
}

/** The daily rows as Aligned Nights reads them: one entry per stored day, unmeasured values `null`. */
internal fun door3DaysFrom(rows: List<DailyMetric>): List<TrendsDay> = rows.mapNotNull { row ->
    val day = runCatching { LocalDate.parse(row.day) }.getOrNull() ?: return@mapNotNull null
    TrendsDay(
        day = day,
        hrvMs = row.avgHrv?.takeIf { it.isFinite() && it > 0 },
        restingHrBpm = row.restingHr?.toDouble()?.takeIf { it > 0 },
        sleepMinutes = row.totalSleepMin?.takeIf { it.isFinite() && it > 0 },
        recoveryPct = row.recovery?.takeIf { it.isFinite() },
    )
}

/**
 * The live window as the unified instrument draws it: the analysed lanes, strain, and each compound's daily total.
 * The store keeps a day's load as the 0 to 100 Effort; the strain lane reads it once here as the 0 to 21 Strain
 * ([GooseLogic.effortToWhoopStrain]), with no other filter. (The golden path, `ExposurePhysiologyModel.fromGolden`,
 * already carries 0 to 21 and does not come through here.)
 */
internal fun door3FallbackModel(
    analysis: TrendsAnalysis,
    rows: List<DailyMetric>,
    history: TrendsHistory,
): ExposurePhysiologyModel {
    val byMetric = analysis.lanes.associateBy { it.metric }
    val byDay = rows.associateBy { it.day }
    val rawLanes = mapOf(
        com.noop.data.TrendLane.HRV.name to byMetric[GooseMetricKey.Hrv]?.values,
        com.noop.data.TrendLane.RESTING_HR.name to byMetric[GooseMetricKey.RestingHr]?.values,
        com.noop.data.TrendLane.SLEEP.name to byMetric[GooseMetricKey.SleepMinutes]?.values,
        com.noop.data.TrendLane.RECOVERY.name to byMetric[GooseMetricKey.Charge]?.values,
        com.noop.data.TrendLane.SPO2.name to byMetric[GooseMetricKey.SpO2]?.values,
        com.noop.data.TrendMetric.STRAIN.name to analysis.axis.map { day ->
            byDay[day.toString()]?.strain?.takeIf { it.isFinite() }?.let(GooseLogic::effortToWhoopStrain)
        },
    )
    val n = analysis.axis.size
    val physiology = ExposurePhysiologyModel.laneKeys.map { key ->
        val values = rawLanes[key].orEmpty().let { v -> List(n) { i -> v.getOrNull(i)?.takeIf { it.isFinite() } } }
        PhysioSeries(
            key = key,
            title = ExposurePhysiologyModel.physioTitle(key),
            unit = ExposurePhysiologyModel.physioUnit(key),
            signal = ExposurePhysiologyModel.physioSignal(key),
            values = values,
            rolling7 = emptyList(),
        )
    }
    val shifts = analysis.peltFindings.map { TrendsShiftMarker(it.dayIndex, it.compactDeltaText) }
    return ExposurePhysiologyModel(
        days = n,
        startDay = analysis.axis.firstOrNull() ?: LocalDate.ofEpochDay(0),
        physiology = physiology,
        exposure = emptyList(),
        compounds = history.compounds,
        showsBands = history.calibration.isCalibrated,
        shifts = shifts,
    )
}

@Composable
internal fun TrendsRegimeShiftBody(
    window: SpacetimeTrendWindow,
    axis: List<LocalDate>,
    lanes: List<TrendLaneSeries>,
    findings: List<TrendRegimeShiftFinding>,
    dayFormatter: (LocalDate) -> String,
) {
    val tokens = GooseTheme.tokens
    val quiet = remember(lanes, findings) {
        lanes.filter { lane -> findings.none { it.laneId == lane.metric.name } }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        CoreText("Trend changes · last ${window.days} days (HRV = RMSSD)", role = GooseType.TabularSmall, color = tokens.contentSecondary)
        if (findings.isEmpty()) {
            CoreText("No shifts detected", role = GooseType.TabularSmall, color = tokens.contentSecondary)
        } else {
            val shiftSeries = remember(findings, lanes) {
                findings.mapNotNull { finding ->
                    val lane = lanes.firstOrNull { it.metric.name == finding.laneId } ?: return@mapNotNull null
                    val signal = when (lane.metric) {
                        GooseMetricKey.Hrv -> Signal.Recovery
                        GooseMetricKey.RestingHr -> Signal.Strain
                        GooseMetricKey.SleepMinutes -> Signal.Sleep
                        else -> Signal.Oxygen
                    }
                    TrendRegimeShiftSeries(
                        finding = finding,
                        days = axis,
                        values = lane.values,
                        signal = signal,
                    )
                }
            }
            if (shiftSeries.isNotEmpty()) {
                TrendsRegimeShiftDetailContent(
                    series = shiftSeries,
                    windowDays = window.days,
                    dayFormatter = dayFormatter,
                )
            }
        }
        if (quiet.isNotEmpty()) {
            CoreText("No change detected", role = GooseType.TabularSmall, color = tokens.contentSecondary)
            quiet.forEach { lane ->
                val scored = lane.values.count { it != null && it.isFinite() }
                GooseRow(
                    RowSpec(RowSpec.Mode.Compact, lane.label, accessory = RowSpec.Accessory.Value("$scored/${window.days}")),
                    {},
                    {},
                ) {}
            }
        }
    }
}

@Composable
internal fun TrendsRollingDeltaBody(
    items: List<TrendRollingDeltaItem>,
    onOpenMetric: (GooseMetricKey) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        CoreText("7-day rolling deltas · vs prior 7d & 30d", role = GooseType.TabularSmall, color = GooseTheme.tokens.contentSecondary)
        items.forEach { item ->
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = item.laneLabel,
                    subtitle = "${item.vsPriorSevenDayText} · ${item.vsThirtyDayText}",
                    accessory = RowSpec.Accessory.Value(item.recentSevenDayText),
                ),
                leading = {},
                trailing = {},
            ) { onOpenMetric(item.metric) }
        }
    }
}

/** The "More" row that opens the Healthspan page (pace of aging and daily rhythm). */
internal fun healthspanDoor(onOpen: () -> Unit) = TrendsDoor("Healthspan", null, subtitle = "Pace of aging & rhythm", onClick = onOpen)

@Composable
internal fun TrendsTabContent(
    listState: LazyListState,
    metricKicker: String,
    headline: String,
    headlineUnit: String?,
    windowCaption: String,
    isZoomed: Boolean,
    onReset: () -> Unit,
    onSelectMetric: (GooseMetricKey) -> Unit,
    ranges: List<GooseChartRange>,
    selectedRange: GooseChartRange,
    onSelectRange: (GooseChartRange) -> Unit,
    chart: @Composable (Modifier) -> Unit,
    chartReadout: (@Composable () -> Unit)? = null,
    figures: List<com.noop.ui.designsystem.GooseStatCell>,
    rows: List<TrendsRowView>,
    more: List<TrendsDoor>,
    instrument: (@Composable () -> Unit)? = null,
    belowMajor: (@Composable () -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "trends_major", contentType = "trends_major") {
            if (instrument != null) {
                Box(Modifier.fillMaxWidth().testTag(TRENDS_MAJOR_TAG)) {
                    instrument()
                }
            } else {
                GooseSurface(
                    tier = Tier.Slab,
                    wash = Wash.Active(Signal.Recovery),
                    cornerMark = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)
                        .testTag(TRENDS_MAJOR_TAG),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        CoreText(metricKicker, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseNumeral(headline, headlineUnit, Core14Type.Focal(32), "$metricKicker $headline ${headlineUnit.orEmpty()}")
                        }
                        if (windowCaption.isNotBlank()) {
                            CoreText(windowCaption, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                        }
                        if (ranges.isNotEmpty()) {
                            GoosePill(
                                PillSpec(
                                    PillSpec.Kind.Segmented,
                                    ranges.map { Action(it.name, it.label, selected = it == selectedRange) },
                                    selectedId = selectedRange.name,
                                ),
                                Modifier.fillMaxWidth(),
                            ) { ev ->
                                val id = (ev.command as? Event.Command.Select)?.optionId ?: return@GoosePill
                                ranges.firstOrNull { it.name == id }?.let(onSelectRange)
                            }
                        }
                        chart(Modifier.fillMaxWidth())
                        if (isZoomed || chartReadout != null) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                if (chartReadout != null) Box(Modifier.weight(1f)) { chartReadout() }
                                if (isZoomed) {
                                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("reset", "Reset window")))) { onReset() }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (belowMajor != null) {
            item(key = "below_major", contentType = "below_major") { belowMajor() }
        }
        if (instrument == null && figures.isNotEmpty()) {
            item(key = "figures", contentType = "stat_strip") {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                    figures.chunked(2).forEach { pair ->
                        if (pair.size == 2) {
                            GooseBentoPair(
                                first = {
                                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12)) {
                                            CoreText(pair[0].label, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                                            GooseNumeral(pair[0].value, null, Core14Type.Focal(20), "${pair[0].label} ${pair[0].value}")
                                        }
                                    }
                                },
                                second = {
                                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12)) {
                                            CoreText(pair[1].label, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                                            GooseNumeral(pair[1].value, null, Core14Type.Focal(20), "${pair[1].label} ${pair[1].value}")
                                        }
                                    }
                                },
                                modifier = Modifier.padding(vertical = GooseSpacing.S4),
                            )
                        } else {
                            GooseRow(RowSpec(RowSpec.Mode.Standard, pair[0].label, accessory = RowSpec.Accessory.Value(pair[0].value)), {}, {}) {}
                        }
                    }
                }
            }
        }

        rows.groupBy { it.metric.group }.forEach { (group, groupRows) ->
            item(key = "group_${group.name}", contentType = "metric_group") {
                val sectionTitle = if (group.label.equals(metricKicker, ignoreCase = true)) {
                    "${group.label} metrics"
                } else {
                    group.label
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    CoreText(sectionTitle, role = GooseType.TabularSmall, color = tokens.contentSecondary)
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                        Column(Modifier.fillMaxWidth()) {
                            groupRows.forEach { r ->
                                val signal = when (r.metric.group) {
                                    GooseMetricGroup.RECOVERY -> Signal.Recovery
                                    GooseMetricGroup.SLEEP -> Signal.Sleep
                                    else -> Signal.Strain
                                }
                                val sparkDomainLo = r.sparkValues.filterNotNull().filter { it.isFinite() }.minOrNull() ?: 0.0
                                val sparkDomainHi = (r.sparkValues.filterNotNull().filter { it.isFinite() }.maxOrNull() ?: 1.0)
                                    .coerceAtLeast(sparkDomainLo + 1.0)
                                GooseRow(
                                    model = RowSpec(
                                        mode = RowSpec.Mode.Standard,
                                        title = r.metric.shortLabel,
                                        subtitle = r.value,
                                        action = Action("metric_${r.metric.name}", r.metric.shortLabel),
                                    ),
                                    leading = {},
                                    trailing = {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (r.sparkValues.isNotEmpty()) {
                                                GooseMeter(
                                                    model = MeterSpec(
                                                        mode = MeterSpec.Mode.Spark,
                                                        samples = r.sparkValues,
                                                        domain = sparkDomainLo..sparkDomainHi,
                                                        signal = signal,
                                                        spoken = "${r.metric.shortLabel} sparkline",
                                                    ),
                                                    modifier = Modifier.width(56.dp).testTag(GOOSE_SPARKLINE_TAG),
                                                )
                                            }
                                            GooseOrb(
                                                OrbSpec(
                                                    OrbSpec.Kind.Navigation,
                                                    "›",
                                                    Action("open_${r.metric.name}", "Open ${r.metric.shortLabel}"),
                                                ),
                                            ) { r.onOpen() }
                                        }
                                    },
                                ) { if (r.onChart) r.onOpen() else onSelectMetric(r.metric) }
                            }
                        }
                    }
                }
            }
        }

        if (more.isNotEmpty()) {
            item(key = "more", contentType = "metric_group") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    CoreText("More", role = GooseType.TabularSmall, color = tokens.contentSecondary)
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                        Column(Modifier.fillMaxWidth()) {
                            more.forEach { m ->
                                GooseRow(
                                    model = RowSpec(
                                        mode = RowSpec.Mode.Standard,
                                        title = m.title,
                                        subtitle = m.subtitle,
                                        accessory = m.trailing?.let { RowSpec.Accessory.Value(it) } ?: RowSpec.Accessory.Chevron,
                                        action = Action("more_${m.title}", m.title),
                                    ),
                                    leading = {},
                                    trailing = {},
                                ) { m.onClick() }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The Trends tab: the metric explorer, or the Health Monitor pushed from its row. */
@Composable
fun GooseTrendsHealthScreen(
    selectedDate: LocalDate,
    segment: TrendsSegment,
    onSelectSegment: (TrendsSegment) -> Unit,
    viewModel: AppViewModel,
    trendsListState: LazyListState = rememberLazyListState(),
    healthListState: LazyListState = rememberLazyListState(),
    onOpenJournal: () -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit = {},
    onOpenBodyLoadPkOverlay: () -> Unit = {},
    onOpenStrapHub: () -> Unit = {},
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    onJumpToDay: (LocalDate) -> Unit = {},
    onOpenDoseMark: (ChartDoseMarkTarget) -> Unit = {},
    onOpenHealthspan: () -> Unit = {},
    initialWindow: SpacetimeTrendWindow = SpacetimeTrendWindow.D90,
    onOpenMetricWindow: ((GooseMetricKey, SpacetimeTrendWindow) -> Unit)? = null,
    onOpenDeltas: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val bg = if (segment == TrendsSegment.HealthMonitor) tokens.surfaceInstrument else tokens.surfaceCanvas
    Box(Modifier.fillMaxSize().background(bg)) {
        when (segment) {
            TrendsSegment.Trends -> TrendsExplorer(
                selectedDate = selectedDate,
                viewModel = viewModel,
                listState = trendsListState,
                initialWindow = initialWindow,
                onOpenHealthMonitor = { onSelectSegment(TrendsSegment.HealthMonitor) },
                onOpenJournal = onOpenJournal,
                onOpenBloodworkVault = onOpenBloodworkVault,
                onOpenMetric = onOpenMetric,
                onOpenMetricWindow = onOpenMetricWindow,
                onOpenHealthspan = onOpenHealthspan,
                onOpenDeltas = onOpenDeltas,
                onLevels = onOpenBodyLoadPkOverlay,
            )
            TrendsSegment.HealthMonitor -> {
                // The tab's top bar already sits under the status bar: the header must not add that gap again.
                Box(Modifier.consumeWindowInsets(WindowInsets.statusBars)) {
                    HealthScreen(
                        selectedDate = selectedDate,
                        viewModel = viewModel,
                        listState = healthListState,
                        onBack = { onSelectSegment(TrendsSegment.Trends) },
                        onOpenMetric = onOpenMetric,
                        onOpenLiveHrStress = onOpenLiveHrStress,
                        onOpenEcg = onOpenEcg,
                        onOpenBackupExport = onOpenBackupExport,
                        onOpenBloodworkVault = onOpenBloodworkVault,
                        onOpenBodyLoadPkOverlay = onOpenBodyLoadPkOverlay,
                        onOpenStrapHub = onOpenStrapHub,
                    )
                }
            }
        }
    }
}
