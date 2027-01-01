package com.noop.ui.recovery

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.core.ReadResult
import com.noop.corebridge.VitalsAdapter
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.ui.HealthMonitorRead
import com.noop.ui.MonitorPage
import com.noop.ui.MonitorPageIntent
import com.noop.ui.VitalLine
import com.noop.ui.VitalTrack
import com.noop.ui.VitalsScaffold
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.rememberVitalsSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.ui.device.BackupDoorRow
import com.noop.ui.recovery.VitalBandsBridge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.AppViewModel
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.RespRateSource
import com.noop.ui.VitalDirection
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseVitalRangeBullet
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.goosePressable
import com.noop.ui.qualifyRespiratoryVital
import com.noop.ui.today.GooseMetricKind
import com.noop.ui.today.SourceMergeResult
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate

/** Health monitor on Core-14: five vital deviation rails, 7d bentos, deviation sheet, and cardiac links. */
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
    listState: LazyListState = rememberLazyListState(),
    onOpenStress: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val source = rememberVitalsSource()
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val temp = if (source.canUseHardware) UnitPrefs.temperature(context) else TemperatureUnit.CELSIUS
    var attempt by remember { mutableIntStateOf(0) }
    key(selectedDate, source, revision, temp, attempt) {
        var read by remember { mutableStateOf<HealthMonitorRead?>(null) }
        var loading by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) {
            try {
                if (source.canRead) {
                    if (!source.sample) TrendsAndPhysiologyStore.openCoreRead(context)
                    read = withContext(Dispatchers.IO) {
                        TrendsAndPhysiologyStore.withReaderScope {
                            monitorRead(selectedDate, source, temp, onOpenStress != null)
                        }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                read = null
            } finally {
                loading = false
            }
        }
        VitalsScaffold("Health monitor", onBack, listState) {
            val answer = read
            if (answer == null) {
                GooseState(StateSpec(kind = StateSpec.Kind.StatusBanner,
                    message = when {
                        loading -> "Reading measurements…"
                        !source.canRead -> "No measurements in this session."
                        else -> "Measurements could not be read."
                    },
                    action = if (!loading && source.canRead) Action("monitor_retry", "Try again") else null,
                    status = StateSpec.Status.Warning)) { attempt++ }
            } else {
                MonitorPage(answer) { intent ->
                    when (intent) {
                        is MonitorPageIntent.Metric -> onOpenMetric(GooseMetricKey.valueOf(intent.key), GooseChartRange.D30)
                        MonitorPageIntent.Link.Stress -> onOpenStress?.invoke()
                        MonitorPageIntent.Link.Live -> onOpenLiveHrStress()
                        MonitorPageIntent.Link.Ecg -> onOpenEcg()
                        MonitorPageIntent.Link.Blood -> onOpenBloodworkVault()
                        MonitorPageIntent.Link.Levels -> onOpenBodyLoadPkOverlay()
                        MonitorPageIntent.Link.Strap -> if (source.canUseHardware && !GooseSampleSandbox.isSampleActive(context)) onOpenStrapHub()
                        MonitorPageIntent.Link.Backup -> if (source.canUseHardware && !GooseSampleSandbox.isSampleActive(context)) onOpenBackupExport()
                    }
                }
            }
        }
    }
}

/** The oxygen resolver can pick an import even on a night recorded by a strap. */
internal fun monitorOxygenSource(day: CoreRead.Day?): String? {
    val percent = day?.spo2 ?: return null
    if (!percent.isFinite() || percent <= 0 || percent > 100) return null
    return when (day.spo2Source) {
        "my-whoop" -> "WHOOP"
        "health-connect" -> "Health Connect"
        "apple-health" -> "Apple Health"
        else -> null
    }
}

private fun monitorRead(
    date: LocalDate,
    source: VitalsAdapter.Source,
    temp: TemperatureUnit,
    stressLink: Boolean,
): HealthMonitorRead? {
    val result = CoreRead.dayResult(date.toString())
    if (result is ReadResult.Failed) return null
    val vitals = MonitorVitals(date, result.valueOrNull(), CoreUsualRange.forDay(date.toString())?.byKey.orEmpty(), temp)
    return vitals.page(source, stressLink)
}

internal fun MonitorVitals.page(source: VitalsAdapter.Source, stressLink: Boolean): HealthMonitorRead {
    val lines = items.map { item ->
        val metric = item.metric
        val reading = item.reading
        val range = item.range
        val evaluated = item.evaluation
        val value = evaluated.value
        val low = evaluated.lowerEdge
        val high = evaluated.upperEdge
        val judged = evaluated.direction != VitalDirection.NO_DATA
        val detail = buildList {
            when {
                value == null -> add(reading?.missing?.replace('_', ' ') ?: "Not measured")
                range is CoreUsualRange.Range.TooFew -> add("${range.nights} of ${range.needed} nights")
                !judged || low == null || high == null -> add("Range unavailable")
                else -> {
                    add(if (evaluated.direction == VitalDirection.FAVORABLE) "Better than usual" else evaluated.deviationText ?: "In range")
                    val kind = if (range is CoreUsualRange.Range.General) "Expected" else "Usual"
                    add("$kind ${metric.formatValue(low, temp = temp)} to ${metric.formatValue(high, temp = temp)}")
                }
            }
            if (metric == GooseMetricKey.SpO2) monitorOxygenSource(day)?.let { add(it) }
            reading?.source?.let { add(when (it) { "strap" -> "Strap"; "imported" -> "Imported"; else -> "Other device" }) }
            reading?.minutes?.let { add("$it min") }
        }.joinToString(" · ")
        val bullet = if (judged && high != null && low != null && high > low) VitalBandsBridge.buildBulletBounds(metric, evaluated, value) else null
        val track = bullet?.valueFraction?.let { VitalTrack(bullet.bandStartFraction, bullet.bandEndFraction, it) }
        VitalLine(item.name, metric.formatValue(value, temp = temp), detail, metric.name, track)
    }
    return HealthMonitorRead((if (source.sample) "Sample · " else "") + date, lines, source.sample, count, stressLink)
}

@Composable
internal fun HealthScreenContent(
    selectedDate: LocalDate,
    model: HealthMonitorUiModel,
    bullets: Map<String, VitalBandsBridge.VitalBulletBounds?>,
    hasRawSpo2: Boolean,
    radarController: DeviationRadarController,
    listState: LazyListState,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenStrapHub: () -> Unit,
    strapLabel: String? = null,
    gap: ScoreGap = ScoreGap(),
    liveMonitor: @Composable () -> Unit,
    captureEntry: @Composable () -> Unit,
    bodyLoad: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val radarModel = radarController.model

    var historyRange by rememberSaveable { mutableStateOf(GooseChartRange.D30) }
    var drawerOpen by rememberSaveable(selectedDate.toEpochDay()) { mutableStateOf(false) }

    val spo2State = model.spo2HonestyState.state
    val scoredVitals = remember(model.vitals, spo2State) {
        model.vitals.filter { v ->
            v.direction != VitalDirection.NO_DATA && (v.key != "spo2" || VitalBandsBridge.allowSpo2Plot(
                isEstimate = v.isEstimate,
                isNoData = false,
                state = spo2State,
            ))
        }
    }
    val insideCount = remember(scoredVitals) {
        scoredVitals.count { it.direction.inRangeOrBetter }
    }
    val baselineNights = model.warmingUpBaselineNights

    val heroStatusColor = when {
        radarModel.restModeActive -> tokens.signalStrain
        model.outOfRangeCount > 0 -> tokens.signalWarning
        scoredVitals.isNotEmpty() -> tokens.signalRecoveryHigh
        else -> tokens.contentSecondary
    }
    val heroSignal = when {
        radarModel.restModeActive -> Signal.Strain
        model.outOfRangeCount > 0 -> Signal.Warning
        scoredVitals.isNotEmpty() -> Signal.Recovery
        else -> Signal.Neutral
    }
    val heroStatusText = when {
        radarModel.restModeActive -> "Rest mode"
        baselineNights != null -> "Warming up $baselineNights/14"
        scoredVitals.isEmpty() -> gap.reason?.text ?: "No data"
        model.outOfRangeCount > 0 -> "${model.outOfRangeCount} outside usual"
        else -> "In range"
    }
    val readoutValue = if (scoredVitals.isEmpty()) "—" else "$insideCount/${scoredVitals.size}"
    val readoutSpoken = if (scoredVitals.isEmpty()) {
        "No scored overnight vitals"
    } else {
        "$insideCount of ${scoredVitals.size} vitals in range"
    }

    val railModels = remember(model, bullets, hasRawSpo2, radarController.tempUnit, tokens, historyRange) {
        buildVitalDeviationModels(
            model = model,
            bullets = bullets,
            hasRawSpo2 = hasRawSpo2,
            temp = radarController.tempUnit,
            tokens = tokens,
            onOpenVital = { metric -> onOpenMetric(metric, historyRange) },
        )
    }

    val calibrationLabel = if (baselineNights != null) {
        "Warm-up · $baselineNights/14 nights"
    } else {
        "Personal · ±1σ / ±2σ"
    }
    val spo2SourceTag = when (spo2State) {
        Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT -> "SpO₂ · Health Connect"
        Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY -> "SpO₂ · imported"
        Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED -> "SpO₂ · calibrated"
        Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF -> "SpO₂ · off"
        else -> "SpO₂ · population"
    }

    val radarSignal = when (radarModel.statusTier) {
        GooseDeviationRadarMath.StatusTier.ALL_IN_RANGE -> Signal.Recovery
        GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED -> Signal.Warning
        GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH ->
            if (radarModel.shiftedCount >= 2 || radarModel.feverFlagged) Signal.Danger else Signal.Warning
        GooseDeviationRadarMath.StatusTier.PROTECTIVE_REST_ACTIVE -> Signal.Strain
    }

    val distanceSamples = remember(radarModel.trajectory7d) {
        radarModel.trajectory7d.map { it.distance }
    }
    val distanceLo = remember(distanceSamples) { distanceSamples.minOrNull() ?: 0.0 }
    val distanceHi = remember(distanceSamples, distanceLo) { (distanceSamples.maxOrNull() ?: 1.0).coerceAtLeast(distanceLo + 1.0) }

    val outsideSamples = remember(radarModel.trajectory7d) {
        radarModel.trajectory7d.takeLast(7).map { it.deviatingFeatures.toDouble() }
    }
    val outsideHi = remember(radarModel.measuredCount) { radarModel.measuredCount.coerceAtLeast(1).toDouble() }

    val sections: List<@Composable ColumnScope.() -> Unit> = listOf(
        { liveMonitor() },
        {
            CoreText("Cardiac tools", size = 14, weight = FontWeight.SemiBold)
            captureEntry()
            GooseRow(
                RowSpec(RowSpec.Mode.Standard, EcgHonestyContract.CHANNEL, "Waveform & beat intervals", accessory = RowSpec.Accessory.Value("Strips"), action = Action("health_ecg", EcgHonestyContract.CHANNEL)),
                {},
                {},
            ) { onOpenEcg() }
            GooseRow(
                RowSpec(RowSpec.Mode.Standard, "Live HR & Stress Monitor", "Real-time BPM, R-R intervals, stress curve & breathwork", accessory = RowSpec.Accessory.Chevron, action = Action("health_live", "Live HR")),
                {},
                {},
            ) { onOpenLiveHrStress() }
            GooseRow(
                RowSpec(RowSpec.Mode.Standard, "Bloodwork Biomarker Vault", "Blood test results next to your last 14 days of strap data", accessory = RowSpec.Accessory.Chevron, action = Action("health_vault", "Bloodwork vault")),
                {},
                {},
            ) { onOpenBloodworkVault() }
            GooseRow(
                RowSpec(RowSpec.Mode.Standard, "Strap hub", "Sensor link, sync backlog & battery", accessory = RowSpec.Accessory.Chevron, action = Action("health_strap", "Strap hub")),
                {},
                {},
            ) { onOpenStrapHub() }
        },
        { bodyLoad() },
        {
            CoreText("Export", size = 14, weight = FontWeight.SemiBold)
            BackupDoorRow("Export Local Biometric Data", "Offline archive & CSV export", onOpenBackupExport)
        },
    )

    Box(Modifier.fillMaxSize()) {
        GooseScreen(
            mode = ScreenMode.Instrument,
            listState = listState,
            modifier = Modifier.testTag("health_scaffold"),
        ) {
            item(key = "health_top_bar") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    GooseBar(
                        mode = BarMode.Top(back = Action("health_back", "Back")),
                        title = Core14Type.Title("Health monitor", formatGrammarDay(selectedDate), sizeSp = 22),
                        leading = {},
                        trailing = {},
                    ) { event ->
                        if (event.command == Event.Command.Pop) onBack()
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoreText(
                            strapLabel.orEmpty(),
                            size = 12,
                            color = tokens.contentSecondary,
                            mono = true,
                        )
                        GoosePill(
                            PillSpec(
                                kind = PillSpec.Kind.Chip,
                                singleLine = true,
                                actions = listOf(
                                    Action(
                                        "health_drawer",
                                        when {
                                            radarModel.restModeActive -> "Rest mode"
                                            radarModel.taggedSickToday -> "Sick tag"
                                            else -> "Deviation settings"
                                        },
                                    ),
                                ),
                            ),
                        ) { drawerOpen = true }
                    }
                    ScoreGapNotice(gap, Modifier)
                }
            }

            item(key = "health_hero") {
                GooseSurface(
                    tier = Tier.Instrument,
                    wash = Wash.Hero(heroSignal),
                    cornerMark = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        CoreText("Vitals in range", size = 14, weight = FontWeight.SemiBold, color = tokens.contentPrimary)
                        CoreText("${historyRange.label.lowercase()} history · $heroStatusText", size = 13, color = heroStatusColor)
                        GooseNumeral(
                            value = readoutValue,
                            unit = null,
                            type = Core14Type.Focal(48),
                            spoken = readoutSpoken,
                        )
                        CoreText("$calibrationLabel · $spo2SourceTag", size = 12, color = tokens.contentSecondary)
                        railModels.forEach { rail ->
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(GooseSpacing.Zero),
                            ) {
                                GooseRow(
                                    model = RowSpec(
                                        mode = RowSpec.Mode.Compact,
                                        title = rail.label,
                                        subtitle = rail.range,
                                        accessory = RowSpec.Accessory.Value(rail.value),
                                        action = Action("health_vital_${rail.label}", rail.label),
                                    ),
                                    leading = {},
                                    trailing = {},
                                    modifier = Modifier,
                                    horizontalPadding = 0.dp,
                                ) { rail.onClick() }
                                GooseVitalRangeBullet(
                                    bandStartFraction = rail.bandStartFraction,
                                    bandEndFraction = rail.bandEndFraction,
                                    valueFraction = rail.valueFraction,
                                    signal = rail.signal,
                                    minLabel = rail.axisMinLabel.orEmpty(),
                                    maxLabel = rail.axisMaxLabel.orEmpty(),
                                    spoken = "${rail.label} ${rail.value}",
                                    centerFraction = rail.centerFraction,
                                    centerLabel = rail.centerLabel,
                                    isPopulation = rail.population,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "health_bentos") {
                GooseBentoPair(
                    first = {
                        GooseSurface(
                            tier = Tier.Slab,
                            wash = Wash.Active(radarSignal),
                            cornerMark = false,
                            modifier = Modifier.fillMaxWidth().testTag("health_tile_deviation").goosePressable { drawerOpen = true },
                        ) {
                            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                CoreText("Deviation", size = 13, color = tokens.contentSecondary)
                                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    GooseNumeral(
                                        value = if (radarModel.trajectory7d.isNotEmpty()) "${radarModel.trajectory7d.size} days" else "—",
                                        unit = null,
                                        type = Core14Type.Dense(22),
                                        spoken = radarModel.trajectoryHeadline,
                                    )
                                    CoreText("Multivariate distance", role = GooseType.Caption, color = tokens.contentSecondary)
                                }
                                if (distanceSamples.size >= 2) {
                                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S4)) {
                                            GooseMeter(MeterSpec(MeterSpec.Mode.Spark, distanceSamples, distanceLo..distanceHi, radarSignal, "Deviation distance"))
                                        }
                                    }
                                }
                            }
                        }
                    },
                    second = {
                        // Derive Outside range denominator directly from the live scored vitals list so hero `5/5` and card never contradict.
                        val outsideTotal = if (scoredVitals.isNotEmpty()) scoredVitals.size else radarModel.measuredCount
                        val outsideCount = if (scoredVitals.isNotEmpty()) model.outOfRangeCount else radarModel.shiftedCount
                        val flaggedNights = radarModel.trajectory7d.count { it.deviatingFeatures > 0 }
                        val outSignal = if (outsideCount > 0) Signal.Warning else Signal.Recovery
                        GooseSurface(
                            tier = Tier.Slab,
                            wash = Wash.Active(outSignal),
                            cornerMark = false,
                            modifier = Modifier.fillMaxWidth().testTag("health_tile_outside").goosePressable { drawerOpen = true },
                        ) {
                            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                CoreText("Outside range", size = 13, color = tokens.contentSecondary)
                                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    GooseNumeral(
                                        value = if (outsideTotal > 0) "$outsideCount of $outsideTotal" else "—",
                                        unit = null,
                                        type = Core14Type.Dense(22),
                                        spoken = if (outsideTotal > 0) "$outsideCount of $outsideTotal vitals outside range" else vitalsRangeSummary(radarModel),
                                    )
                                    CoreText(
                                        text = if (radarModel.trajectory7d.isNotEmpty()) "Last 7 nights: $flaggedNights flagged" else "Last 7 nights",
                                        role = GooseType.Caption.copy(fontFeatureSettings = "tnum"),
                                        color = tokens.contentSecondary,
                                    )
                                }
                                if (outsideSamples.isNotEmpty()) {
                                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S4)) {
                                            GooseMeter(MeterSpec(MeterSpec.Mode.Led, outsideSamples, 0.0..outsideHi, outSignal, "Vitals outside range", pips = outsideSamples.size.coerceIn(1, 7)))
                                        }
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                )
            }

            sections.forEachIndexed { idx, section ->
                item(key = "health_section_$idx") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        ) {
                            section()
                        }
                    }
                }
            }
        }

        if (drawerOpen) {
            GooseSheet(
                model = SheetSpec(
                    kind = SheetSpec.Kind.Drawer,
                    sessionId = "health_deviation_drawer",
                    stackKeys = listOf("deviation_settings"),
                    dirty = false,
                    keyboardInset = GooseSpacing.Zero,
                    canCommit = true,
                    titles = mapOf("deviation_settings" to Core14Type.Title("Deviation settings", formatGrammarDay(selectedDate))),
                    closeLabel = "Close drawer",
                ),
                pane = {
                    HealthDeviationDrawerBody(
                        modifier = Modifier.fillMaxWidth(),
                        controller = radarController,
                        historyRange = historyRange,
                        onRangeChanged = { historyRange = it },
                        onOpenMetric = { metric ->
                            drawerOpen = false
                            onOpenMetric(metric, historyRange)
                        },
                        onOpenStrapHub = {
                            drawerOpen = false
                            onOpenStrapHub()
                        },
                    )
                },
                footer = {},
            ) { event ->
                if (event.command == Event.Command.Dismiss || event.command == Event.Command.Pop) {
                    drawerOpen = false
                }
            }
        }
    }
}

/** Collects 1 Hz HR in a leaf so the 5 vital rails never recompose every second. */
@Composable
private fun HealthLiveCardiacSlabContent(
    viewModel: AppViewModel,
    onOpenLiveHrStress: () -> Unit,
) {
    val bpm by viewModel.liveBpm.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()
    LiveCardiacMonitorContent(
        liveHr = bpm,
        isStreaming = live.streamingLiveHR && bpm != null,
        onOpenLiveHrStress = onOpenLiveHrStress,
    )
}

@Composable
private fun HealthDeviationDrawerBody(
    modifier: Modifier,
    controller: DeviationRadarController,
    historyRange: GooseChartRange,
    onRangeChanged: (GooseChartRange) -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val model = controller.model
    Column(
        modifier = modifier
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        CoreText("History window", size = 14, weight = FontWeight.SemiBold)
        GoosePill(
            model = PillSpec(
                kind = PillSpec.Kind.Segmented,
                actions = listOf(GooseChartRange.D14, GooseChartRange.D30).map { Action(it.name, it.label) },
                selectedId = historyRange.name,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) { event ->
            val picked = (event.command as? Event.Command.Select)?.optionId
            listOf(GooseChartRange.D14, GooseChartRange.D30).firstOrNull { it.name == picked }?.let(onRangeChanged)
        }

        CoreText("Deviation controls", size = 14, weight = FontWeight.SemiBold, modifier = Modifier.padding(top = GooseSpacing.S8))
        CoreText(vitalsRangeSummary(model), size = 13, color = tokens.contentSecondary)
        if (model.trajectoryHeadline.isNotBlank()) {
            CoreText(model.trajectoryHeadline, size = 12, color = tokens.contentTertiary)
        }
        if (controller.isToday) {
            GooseRow(
                RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = "Rest mode",
                    subtitle = if (controller.restFailed) "Couldn’t update Rest mode" else "Protects today's recovery targets when vitals are strained",
                    accessory = RowSpec.Accessory.Switch(
                        model.restModeActive,
                        Action("dev_rest_mode", "Rest mode", enabled = !controller.savingRestMode, selected = model.restModeActive),
                    ),
                ),
                {},
                {},
            ) { if (!controller.savingRestMode) controller.onToggleRestMode() }
        }
        GooseRow(
            RowSpec(
                mode = RowSpec.Mode.Standard,
                title = sickToggleLabel(model.taggedSickToday, controller.isToday),
                subtitle = controller.sickNote ?: "Flags illness context for deviation scoring",
                accessory = RowSpec.Accessory.Switch(
                    model.taggedSickToday,
                    Action("dev_sick_tag", "Sick tag", selected = model.taggedSickToday),
                ),
            ),
            {},
            {},
        ) { controller.onToggleSickTag() }

        CoreText("Metric history", size = 14, weight = FontWeight.SemiBold, modifier = Modifier.padding(top = GooseSpacing.S8))
        model.lanes.forEach { lane ->
            GooseRow(
                RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = lane.label,
                    subtitle = listOfNotNull(lane.deltaText, lane.provenanceBadge).joinToString(" · "),
                    accessory = RowSpec.Accessory.Value(lane.currentText),
                    action = Action("dev_metric_${lane.metricKey.name}", lane.label),
                ),
                modifier = Modifier,
                leading = {},
                trailing = {},
                subtitleColor = if (lane.isOutsideBand) tokens.signalWarning else tokens.coreMeta,
            ) { onOpenMetric(lane.metricKey) }
        }
        if (model.measuredCount == 0) {
            GooseRow(
                RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = "Strap hub",
                    subtitle = "Awaiting overnight baseline nights",
                    accessory = RowSpec.Accessory.Chevron,
                    action = Action("dev_strap_hub", "Strap hub"),
                ),
                {},
                {},
            ) { onOpenStrapHub() }
        }
    }
}

/**
 * The model with its respiratory rate titled by the source the per-metric merge actually took it from on the
 * reading's own day: the strap's R-R estimate, Health Connect, Apple Health or an import. Without a merge record the
 * row's own source label stands.
 */
internal fun sourceLabelledHealthModel(model: HealthMonitorUiModel, mergedSources: SourceMergeResult): HealthMonitorUiModel =
    model.copy(
        vitals = model.vitals.map { vital ->
            val source = vital.readingDay
                ?.let { mergedSources.headline(it, GooseMetricKind.RESP_RATE) }
                ?.let { RespRateSource.of(it.provenance.source) }
            qualifyRespiratoryVital(vital, source)
        },
    )

/**
 * Whether the Blood O₂ row may carry the "Estimated" source tag. The row prints an uncalibrated strap estimate as a
 * dash, and a dash has no source, so the tag shows only beside a number.
 */
internal fun spo2EstimateTagVisible(model: HealthMonitorUiModel, hasRawSpo2: Boolean): Boolean {
    if (!hasRawSpo2) return false
    val vital = model.vitals.firstOrNull { it.key == "spo2" } ?: return false
    return resolveHealthMonitorVitalDisplay(vital, model.spo2Caption, model.spo2HonestyState.state).valueText != "—"
}

@Composable
internal fun LiveCardiacMonitorContent(liveHr: Int?, isStreaming: Boolean, onOpenLiveHrStress: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        CoreText("Live cardiac monitor", size = 14, weight = FontWeight.SemiBold)
        GooseRow(
            model = RowSpec(
                mode = RowSpec.Mode.StatColumns,
                columns = listOf(
                    RowSpec.Stat("Live heart rate", liveHr?.let { "$it bpm" } ?: "— bpm"),
                    RowSpec.Stat("Stream", if (isStreaming) "Streaming" else "Idle"),
                ),
            ),
            leading = {},
            trailing = {},
            modifier = Modifier.goosePressable(onClick = onOpenLiveHrStress),
        ) {}
        GoosePill(
            PillSpec(PillSpec.Kind.Glass, listOf(Action("live_cardiac_stream", "Open live stream"))),
        ) { onOpenLiveHrStress() }
    }
}
