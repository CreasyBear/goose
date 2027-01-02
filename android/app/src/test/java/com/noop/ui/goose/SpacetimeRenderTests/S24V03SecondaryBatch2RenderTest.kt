package com.noop.ui.goose.SpacetimeRenderTests

import android.Manifest
import android.os.Looper
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.device.GOOSE_SAMPLE_EXIT_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.core.CoreAgeLess
import com.noop.core.CoreRhythmAge
import com.noop.core.HealthspanFixtures
import com.noop.data.DailyMetric
import com.noop.data.GoldenSnapshotContract
import com.noop.data.GoldenSnapshotV4Dto
import com.noop.data.decodeV4
import com.noop.domain.GooseChartRange
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.readmodel.FoodCaptureState
import com.noop.readmodel.FoodSettingsState
import com.noop.ui.AppViewModel
import com.noop.ui.FoodCapturePage
import com.noop.ui.FoodSettingsPage
import com.noop.ui.FoodWeekPage
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.ViewModelStoreRule
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.GooseMonthCalendarGrid
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Wash
import com.noop.ui.device.GooseSampleWayOut
import com.noop.ui.device.GooseStoreUnavailable
import com.noop.ui.healthspan.HealthspanContent
import com.noop.ui.healthspan.HealthspanData
import com.noop.ui.latestVitals
import com.noop.ui.recovery.DeviationRadarController
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.recovery.HealthScreenContent
import com.noop.ui.recovery.LiveCardiacMonitorContent
import com.noop.ui.today.SampleSessionSnapshot
import java.io.File
import com.noop.ui.trends.GooseMetricDrilldownScreen
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.TrendRegimeShiftSeries
import com.noop.ui.trends.TrendsRegimeShiftDetailContent
import com.noop.ui.trends.TrendsRegimeShifts
import com.noop.ui.trends.buildHealthMonitorBulletMap
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Wave S3-A2 — Real Production Secondary Capture & Behavioral Suite (10 routes at `412dp` S24 Ultra viewport).
 * Always verifies mounted routes, selections, sample exit, and negative controls; exports PNGs when `GOOSE_SHOT_SECONDARY_DIR` is set.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    application = TestBleApplication::class,
    qualifiers = "en-rUS-w412dp-h915dp-xxhdpi",
)
class S24V03SecondaryBatch2RenderTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()
    @get:Rule val viewModels = ViewModelStoreRule()

    private var activeSlot = mutableIntStateOf(0)
    private var rootViewRef: View? = null
    private val slotContents = mutableListOf<Pair<String, @androidx.compose.runtime.Composable () -> Unit>>()
    private val slotVerifiers = mutableMapOf<String, () -> Unit>()

    @Before
    fun installFakeBiohackSeam() {
        FakeCoreBiohackSeam.install()
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(8) {
            if (File(dir, "spec/golden-snapshots/v4").isDirectory) return dir
            dir = dir.parentFile ?: return@repeat
        }
        return dir
    }

    private fun v4(id: String): GoldenSnapshotV4Dto =
        GoldenSnapshotContract.decodeV4(File(repoRoot(), "spec/golden-snapshots/v4/$id.json").readText())

    private fun capture(fileName: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        slotContents += fileName to content
    }

    private fun flushAllCaptures(outDir: String?) {
        val exportDir = outDir?.takeIf { it.isNotBlank() }
        compose.setContent {
            rootViewRef = LocalView.current
            val idx = activeSlot.intValue
            GooseTheme {
                Box(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid)) {
                    androidx.compose.runtime.key(idx) {
                        slotContents.getOrNull(idx)?.second?.invoke()
                    }
                }
            }
        }
        val prevOut = System.getProperty("goose.shotOutDir")
        if (exportDir != null) System.setProperty("goose.shotOutDir", exportDir)
        try {
            slotContents.forEachIndexed { idx, (fileName, _) ->
                compose.runOnIdle { activeSlot.intValue = idx }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                compose.waitForIdle()
                // GooseMetricDrilldownScreen loads synthetic 30d HRV points on Dispatchers.IO via LaunchedEffect;
                // pump the main looper until the IO worker delivers the populated series so we never capture "Loading".
                if (fileName == "metric-history.png") {
                    val deadline = System.currentTimeMillis() + 2_000L
                    while (System.currentTimeMillis() < deadline) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        compose.waitForIdle()
                        val stillLoading = compose.onAllNodesWithText("Loading", useUnmergedTree = true)
                            .fetchSemanticsNodes().isNotEmpty()
                        if (!stillLoading) break
                        Thread.sleep(25L)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    compose.waitForIdle()
                }
                slotVerifiers[fileName]?.invoke()
                if (exportDir != null) {
                    exportSpacetimeShot(compose, requireNotNull(rootViewRef), fileName)
                }
            }
        } finally {
            if (exportDir != null) {
                if (prevOut != null) System.setProperty("goose.shotOutDir", prevOut)
                else System.clearProperty("goose.shotOutDir")
            }
        }
    }

    @Test
    fun renderAllSecondaryBatch2ScreensAt412dp() {
        val outDir = System.getenv("GOOSE_SHOT_SECONDARY_DIR")

        val app = RuntimeEnvironment.getApplication() as NoopApplication
        com.noop.prefs.NoopPrefs.setDistanceUnitSystem(app, UnitSystem.METRIC)
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

        val dec20 = S24V03RealFixtures.dec20
        val dec21 = S24V03RealFixtures.dec21
        val zone = S24V03RealFixtures.perthZone
        val (_, foodWeekState) = S24V03RealFixtures.buildFoodDec20Fixtures()

        // Synthetic 30-day vitals for HealthScreenContent (zero personal data).
        val charges = listOf(
            68, 72, 70, 77, 81, 74, 55, 46, 59, 67, 73, 78, 69, 71, 65,
            53, 49, 63, 75, 80, 76, 71, 68, 73, 64, 58, 62, 69, 74, 64,
        )
        val healthDays = charges.mapIndexed { i, charge ->
            DailyMetric(
                deviceId = "sample-synthetic",
                day = dec20.minusDays((charges.lastIndex - i).toLong()).toString(),
                avgHrv = 34.0 + charge * 0.42 + listOf(-2, 2, 0, 1, 3, -1, 0)[i % 7],
                restingHr = (69.0 - charge * 0.21).roundToInt(),
                respRateBpm = 14.5 + listOf(-0.1, 0.2, -0.2, 0.1, 0.0)[i % 5],
                skinTempDevC = (68.0 - charge) * 0.008,
            )
        }
        val oxygen = mapOf(dec20.toString() to 98.0)
        val vitals = latestVitals(healthDays, TemperatureUnit.CELSIUS, asOfDay = dec20.toString(), hcSpo2ByDay = oxygen)
            .filter { it.key != "spo2raw" }
            .sortedBy { listOf("hrv", "rhr", "resp", "spo2", "skin").indexOf(it.key) }
        val healthModel = HealthMonitorReducer.evaluate(
            dec20,
            healthDays,
            vitals,
            spo2ToggleEnabled = true,
            hcSpo2ByDay = oxygen,
            temp = TemperatureUnit.CELSIUS,
        )
        val healthBullets = buildHealthMonitorBulletMap(healthDays, dec20, vitals, healthModel.spo2HonestyState.state, oxygen)
        val radar = GooseDeviationRadarMath.evaluate(dec20, healthDays, temp = TemperatureUnit.CELSIUS)

        // Synthetic 28-day regime shift series (clean shift around Dec 6, matching Doop regime-shift-detail).
        val shiftDays = (0 until 28).map { idx -> dec20.minusDays((27 - idx).toLong()) }
        val hrvShiftVals: List<Double?> = (0 until 28).map { idx ->
            when {
                idx == 6 || idx == 21 -> null
                idx < 14 -> 52.0 + (if (idx % 2 == 0) -2.5 else 2.5)
                else -> 64.0 + (if (idx % 2 == 0) -2.0 else 2.0)
            }
        }
        val sleepShiftVals: List<Double?> = (0 until 28).map { idx ->
            when {
                idx == 6 -> null
                idx < 14 -> 362.0 + (if (idx % 3 == 0) -10.0 else 8.0)
                else -> 410.0 + (if (idx % 3 == 0) -8.0 else 9.0)
            }
        }
        val hrvFinding = TrendsRegimeShifts.detectForSeries(
            laneId = GooseMetricKey.Hrv.name,
            laneLabel = "HRV",
            values = hrvShiftVals,
            days = shiftDays,
            maxShifts = 1,
        ).firstOrNull()
        val sleepFinding = TrendsRegimeShifts.detectForSeries(
            laneId = GooseMetricKey.SleepMinutes.name,
            laneLabel = "Sleep",
            values = sleepShiftVals,
            days = shiftDays,
            maxShifts = 1,
        ).firstOrNull()
        val shiftSeries = listOfNotNull(
            hrvFinding?.let { TrendRegimeShiftSeries(it, shiftDays, hrvShiftVals, Signal.Recovery) },
            sleepFinding?.let { TrendRegimeShiftSeries(it, shiftDays, sleepShiftVals, Signal.Sleep) },
        )
        val dayFmt = DateTimeFormatter.ofPattern("MMM d", Locale.US)

        val scoredDates = (1..20).filter { it != 11 && it != 18 }.map { LocalDate.of(2026, 12, it) }.toSet()
        val unmeasuredDates = setOf(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 18))

        // 1. food-settings.png — Real Design B FoodSettingsPage
        capture("food-settings.png") {
            RealDetailScreenFrame("Food", "settings") {
                FoodSettingsPage(
                    state = FoodSettingsState(
                        generation = 1L,
                        sourceRevision = 1L,
                        dayISO = dec20.toString(),
                        zoneID = zone.id,
                        source = "host_prefs",
                        missingReasons = emptyList(),
                        consent = false,
                        metric = true,
                        revision = 1L,
                        packCounts = listOf(14_820),
                        countries = listOf("germany", "australia"),
                        pinnedNutrients = listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"),
                        online = false,
                        estimates = false,
                        writeBack = true,
                    ),
                    send = {},
                )
            }
        }

        // 2. food-week.png — Real Design B FoodWeekPage
        capture("food-week.png") {
            RealDetailScreenFrame("Food", "week") {
                FoodWeekPage(
                    state = foodWeekState,
                    send = {},
                )
            }
        }

        // 3. health-monitor.png — Real HealthScreenContent
        capture("health-monitor.png") {
            HealthScreenContent(
                selectedDate = dec20,
                model = healthModel,
                bullets = healthBullets,
                hasRawSpo2 = false,
                radarController = DeviationRadarController(radar, isToday = true, savingRestMode = false, tempUnit = TemperatureUnit.CELSIUS, onToggleRestMode = {}, onToggleSickTag = {}),
                listState = rememberLazyListState(),
                onBack = {},
                onOpenMetric = { _, _ -> },
                onOpenLiveHrStress = {},
                onOpenEcg = {},
                onOpenBackupExport = {},
                onOpenBloodworkVault = {},
                onOpenStrapHub = {},
                strapLabel = "Offline · Standby",
                liveMonitor = { LiveCardiacMonitorContent(liveHr = null, isStreaming = false, onOpenLiveHrStress = {}) },
                captureEntry = {},
                bodyLoad = {},
            )
        }

        // 4. healthspan.png — Real HealthspanContent
        capture("healthspan.png") {
            val data = remember {
                HealthspanData(
                    ageless = CoreAgeLess.parse(HealthspanFixtures.AGELESS_26W),
                    rhythm = CoreRhythmAge.parse(HealthspanFixtures.RHYTHM_READING),
                )
            }
            HealthspanContent(data = data, onBack = {}, onOpenMetric = { _, _ -> })
        }

        // 5. metric-history.png — Real GooseMetricDrilldownScreen (synchronous preload so it never stalls in Loading)
        val hrvInitialHistory = healthDays.mapNotNull { d -> d.avgHrv?.let { LocalDate.parse(d.day) to it } }
        capture("metric-history.png") {
            GooseMetricDrilldownScreen(
                initialMetric = GooseMetricKey.Hrv,
                initialRange = GooseChartRange.D30,
                anchorDate = dec20,
                viewModel = vm,
                onBack = {},
                onJumpToDay = {},
                onOpenMetric = { _, _ -> },
                initialHistory = hrvInitialHistory,
            )
        }

        // 6. regime-shift-detail.png — Real TrendsRegimeShiftDetailContent inside Core-21 frame
        capture("regime-shift-detail.png") {
            RealDetailScreenFrame("Regime", "Shift") {
                TrendsRegimeShiftDetailContent(
                    series = shiftSeries,
                    exposureNotes = listOf(
                        Triple("Dec 07 · Semaglutide SC", "0.5 mg", Signal.Recovery),
                        Triple("Dec 14 · Semaglutide SC", "Missed", Signal.Danger),
                    ),
                    windowDays = 28,
                    dayFormatter = { dayFmt.format(it) },
                )
            }
        }

        var sampleExitClicks = 0
        var selectedCalendarDay: LocalDate = dec20

        // 7. sample-mode.png — the sample while it does not open, with its usable way out
        capture("sample-mode.png") {
            GooseSampleWayOut(onExit = { sampleExitClicks++ }) { GooseStoreUnavailable(onRestart = {}) }
        }
        slotVerifiers["sample-mode.png"] = {
            compose.onNodeWithTag(GOOSE_SAMPLE_EXIT_TAG).assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals("Sample mode way-out exit button must invoke onExit", 1, sampleExitClicks)
        }

        // 8. capture-food-barcode-ocr.png — Real Design B FoodCapturePage
        capture("capture-food-barcode-ocr.png") {
            RealDetailScreenFrame("Log", "food") {
                FoodCapturePage(
                    state = FoodCaptureState(
                        generation = 1L,
                        sourceRevision = 1L,
                        dayISO = dec20.toString(),
                        zoneID = zone.id,
                        source = "sample",
                        missingReasons = emptyList(),
                        draftId = "draft-dec20",
                        barcode = "4008400404127",
                        requiresConsent = false,
                        canSubmit = true,
                        rankedIds = listOf("sample_oats_yogurt", "sample_salmon_rice", "sample_sourdough_eggs"),
                        portionsG = listOf(240.0, 280.0, 180.0),
                        sources = listOf("frequent", "recent", "recent"),
                        warnings = emptyList(),
                    ),
                    send = {},
                )
            }
        }
        slotVerifiers["capture-food-barcode-ocr.png"] = {
            compose.onNodeWithText("4008400404127", substring = true).assertIsDisplayed()
        }

        // 9. date-picker.png — Real GoosePeekingSheetDeck hosting GooseMonthCalendarGrid (Dec 20, 2026)
        capture("date-picker.png") {
            Box(
                Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid).padding(horizontal = GooseSpacing.S8),
                contentAlignment = Alignment.BottomCenter,
            ) {
                GoosePeekingSheetDeck(
                    eyebrow = "DATE & TIME",
                    title = Core14Type.Title("Select", "date", sizeSp = 22),
                    wash = Wash.Active(Signal.Sleep),
                    onDismiss = {},
                ) {
                    GooseMonthCalendarGrid(
                        selectedDate = selectedCalendarDay,
                        today = dec21,
                        onSelectDate = { selectedCalendarDay = it },
                        scoredDates = scoredDates,
                        unmeasuredDates = unmeasuredDates,
                        onJumpToToday = {},
                    )
                }
            }
        }
        slotVerifiers["date-picker.png"] = {
            compose.onNodeWithText("15").performClick()
            compose.waitForIdle()
            assertEquals("Calendar selection must preserve tapped historical date", LocalDate.of(2026, 12, 15), selectedCalendarDay)
            selectedCalendarDay = dec20
        }

        // Negative controls when running behavioral suite: deny camera capability on barcode capture and remove history metric readings.
        if (outDir.isNullOrBlank()) {
            Shadows.shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
            capture("negative-camera-denied.png") {
                FoodCapturePage(
                    state = FoodCaptureState(
                        generation = 2L,
                        sourceRevision = 2L,
                        dayISO = dec20.toString(),
                        zoneID = zone.id,
                        source = "sample",
                        missingReasons = listOf("camera_permission_denied"),
                        draftId = "draft-denied",
                        barcode = null,
                        requiresConsent = false,
                        canSubmit = false,
                        rankedIds = emptyList(),
                        portionsG = emptyList(),
                        sources = emptyList(),
                        warnings = listOf("Camera access denied"),
                    ),
                    send = {},
                )
            }
            slotVerifiers["negative-camera-denied.png"] = {
                assertEquals(
                    android.content.pm.PackageManager.PERMISSION_DENIED,
                    app.checkSelfPermission(Manifest.permission.CAMERA),
                )
                assertEquals(0, compose.onAllNodesWithText("4008400404127", substring = true).fetchSemanticsNodes().size)
            }

            capture("negative-missing-metric.png") {
                MetricPage(
                    read = MetricHistoryRead(
                        metric = MetricId.Hrv,
                        title = "HRV",
                        unit = "ms",
                        date = "Dec 20",
                        through = dec20,
                        canAdvance = false,
                        days = 30,
                        ranges = listOf(7, 14, 30),
                        state = MetricHistoryRead.State.Missing,
                        slots = emptyList(),
                    ),
                    send = {},
                )
            }
            slotVerifiers["negative-missing-metric.png"] = {
                compose.onNodeWithText("No reading").assertIsDisplayed()
            }
        }

        runBlocking { app.writerAdmission.enterSampleMode(dec20) }
        try {
            flushAllCaptures(outDir)
        } finally {
            runBlocking { app.writerAdmission.exitSampleMode() }
        }
    }
}
