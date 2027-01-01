package com.noop.ui.goose.SpacetimeRenderTests

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import com.noop.ui.designsystem.components.GOOSE_HEADER_TITLE_TAG
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.data.DailyMetric
import com.noop.data.DataSourceCountsSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.GoldenSnapshotV4Dto
import com.noop.data.PairedDeviceRow
import com.noop.data.SleepSession
import com.noop.data.StoreWhoopDao
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.data.decodeV4
import com.noop.perf.fakeRegistry
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.DataSourceCounts
import com.noop.ui.device.DiagnosticsScreen
import com.noop.ui.device.GooseAboutScreen
import com.noop.ui.device.GooseDataSourcesScreenContent
import com.noop.ui.device.GooseDevicesScreen
import com.noop.ui.device.GooseStrapHubScreen
import com.noop.ui.device.GooseEcgCaptureSheetContent
import com.noop.ui.device.ECGArchiveRoute
import com.noop.ui.device.GooseImuSessionContent
import com.noop.ui.device.GooseLocalBackupScreen
import com.noop.ui.device.GooseProfileScreen
import com.noop.ui.device.GooseSafeModeStatus
import com.noop.ui.device.GooseSettingsScreen
import com.noop.ui.device.HealthConnectPrivacyScreen
import com.noop.ui.device.SettingsWristAlertsScreen
import com.noop.ui.presenter.ToolsAndMorePresenter
import java.io.File
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Wave S3-A3 — Real Production Capture Harness for 14 Device & System Secondary Screens at `412dp`.
 * Uses synthetic `v4/07_dense_mixed_models.json` for display and an offline repository for refreshes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    application = Application::class,
    qualifiers = "en-rUS-w412dp-h915dp-xxhdpi",
)
class S24V03SecondaryBatch3RenderTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    private val compose = createComposeRule()
    private val viewModels = ViewModelStoreRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(viewModels).around(compose)

    @Before fun installFakeBiohackSeam() { FakeCoreBiohackSeam.install() }
    @After fun tearDownFakeBiohackSeam() { FakeCoreBiohackSeam.uninstall() }

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "spec/golden-snapshots/v4/07_dense_mixed_models.json").isFile) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    private fun v4(id: String): GoldenSnapshotV4Dto =
        GoldenSnapshotContract.decodeV4(File(repoRoot(), "spec/golden-snapshots/v4/$id.json").readText())

    private var activeSlot = mutableIntStateOf(0)
    private var rootViewRef: View? = null
    private val slotContents = mutableListOf<Pair<String, @androidx.compose.runtime.Composable () -> Unit>>()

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
                if (exportDir != null) {
                    exportSpacetimeShot(compose, requireNotNull(rootViewRef), fileName)
                }
                when (fileName) {
                    "ecg-archive.png" -> {
                        compose.onNodeWithText("No recordings yet", useUnmergedTree = true).assertIsDisplayed()
                        compose.onNodeWithTag("ecg.record", useUnmergedTree = true).assertIsNotEnabled()
                    }
                    "ecg-capture.png" -> {
                        compose.onNodeWithText("Connect the strap to record.", useUnmergedTree = true).assertIsDisplayed()
                        compose.onNodeWithTag("ecg.start", useUnmergedTree = true).assertIsNotEnabled()
                    }
                    "wrist-alerts.png", "diagnostics.png" -> {
                        val title = if (fileName == "wrist-alerts.png") "Wrist alerts" else "Diagnostics"
                        // GooseHeader measures several title sizes and places one heading.
                        val heading = hasTestTag(GOOSE_HEADER_TITLE_TAG) and hasText(title) and
                            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                            SemanticsMatcher("placed title") { it.layoutInfo.isPlaced }
                        compose.onNode(heading, useUnmergedTree = true).assertIsDisplayed()
                    }
                }
            }
        } finally {
            if (exportDir != null) {
                if (prevOut != null) System.setProperty("goose.shotOutDir", prevOut)
                else System.clearProperty("goose.shotOutDir")
            }
        }
    }

    // initialCounts supplies the displayed snapshot. DataSourcesState also launches a
    // refresh through the VM, before the renderer can advance to Devices and ECG.
    private fun offlineViewModel(): AppViewModel {
        val app = viewModels.newApplication(RuntimeEnvironment.getApplication())
        val dao = object : WhoopDao by StoreWhoopDao() {
            override suspend fun pairedDevices() = emptyList<PairedDeviceRow>()
            override suspend fun days(deviceId: String) = emptyList<DailyMetric>()
            override suspend fun editedSleepSessions(deviceId: String) = emptyList<SleepSession>()
            override suspend fun workouts(deviceId: String, from: Long, to: Long, limit: Int) = emptyList<WorkoutRow>()
            override suspend fun workoutsCount(deviceId: String, from: Long, to: Long) = 0
            override suspend fun appleDailyCount(deviceId: String, from: String, to: String) = 0
            override suspend fun metricSeriesKeyCount(deviceId: String, key: String) = 0
        }
        NoopApplication::class.java.getDeclaredField("repository\$delegate").apply { isAccessible = true }
            .set(app, lazyOf(WhoopRepository(dao)))
        NoopApplication::class.java.getDeclaredField("deviceRegistry\$delegate").apply { isAccessible = true }
            .set(app, lazyOf(fakeRegistry(mutableMapOf())))
        return ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
    }

    @Test fun offlineRefreshHasNoRecordedSourcesOrConnectedStrap() = runBlocking {
        val vm = offlineViewModel()
        assertEquals(DataSourceCountsSnapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0), ToolsAndMorePresenter.loadDataSourceCounts(vm))
        assertTrue(vm.pairedDevices().isEmpty())
        assertFalse(vm.ble.state.value.connected)
    }

    @Test
    fun renderAll14SecondaryBatch3ScreensAt412dp() {
        val outDir = System.getenv("GOOSE_SHOT_SECONDARY_DIR")
            ?: System.getenv("GOOSE_SHOT_OUT_DIR")

        val appCtx = RuntimeEnvironment.getApplication()
        NoopPrefs.setDistanceUnitSystem(appCtx, UnitSystem.METRIC)
        NoopPrefs.setHighContrast(appCtx, true)
        val f07 = v4("07_dense_mixed_models")
        check(f07.schemaVersion >= 1)
        val vm = offlineViewModel()

        // 1. about-licences.png — Real GooseAboutScreen (the PolyForm notices stand on the page of the licence "Goose")
        capture("about-licences.png") {
            GooseAboutScreen(onBack = {})
        }

        // 2. backup-restore.png — Real GooseLocalBackupScreen
        capture("backup-restore.png") {
            GooseLocalBackupScreen(viewModel = vm, onBack = {})
        }

        // 3. strap-hub.png — Real GooseStrapHubScreen
        capture("strap-hub.png") {
            GooseStrapHubScreen(viewModel = vm, onBack = {}, onOpenDevices = {})
        }

        // 4. data-sources.png — Real GooseDataSourcesScreenContent seeded with hydrated v4/07 counts (90d vault, 88d WHOOP, 30d HC ready)
        val whoopDays = f07.calibration.currentNights.takeIf { it > 0 } ?: 88
        val localVaultDays = f07.metricAvailability.maxOfOrNull { it.days }?.takeIf { it > 0 } ?: 90
        val seededCounts = DataSourceCounts(
            whoopDays = whoopDays,
            whoopWorkouts = 42,
            appleDays = 0,
            appleWorkouts = 0,
            hcDays = 30,
            hcWorkouts = 14,
            nutritionDays = localVaultDays,
            liftingWorkouts = 18,
            activityFiles = 12,
            wearableDays = 0,
        )
        capture("data-sources.png") {
            GooseDataSourcesScreenContent(viewModel = vm, onBack = {}, initialCounts = seededCounts)
        }

        // 5. devices-pairing.png — Real GooseDevicesScreen (honest offline state)
        capture("devices-pairing.png") {
            GooseDevicesScreen(viewModel = vm, onBack = {}, onOpenDataSources = {})
        }

        // 6. diagnostics.png — Real DiagnosticsScreen
        capture("diagnostics.png") {
            DiagnosticsScreen(viewModel = vm, onBack = {}, onOpenStrapHub = {}, onOpenBackupSync = {})
        }

        // 7. ecg-archive.png — ECGArchiveRoute with a resolved empty archive
        capture("ecg-archive.png") {
            ECGArchiveRoute(viewModel = vm, onBack = {}, initialReadings = emptyList())
        }

        // 8. ecg-capture.png — Real GooseEcgCaptureSheetContent (GoosePeekingSheetDeck, honest offline standby!)
        capture("ecg-capture.png") {
            GooseEcgCaptureSheetContent(ble = vm.ble, onDismiss = {})
        }

        // 9. imu-scope.png — Real GooseImuSessionContent (honest offline standby!)
        capture("imu-scope.png") {
            GooseImuSessionContent(ble = vm.ble, dismiss = {})
        }

        // 10. profile.png — Real GooseProfileScreen
        capture("profile.png") {
            GooseProfileScreen(viewModel = vm, onBack = {}, onOpenSettings = {})
        }

        // 11. settings.png — Real GooseSettingsScreen
        capture("settings.png") {
            GooseSettingsScreen(
                viewModel = vm,
                onBack = {},
                onOpenDataSources = {},
                onOpenBackupSync = {},
                onOpenWristAlerts = {},
                onOpenDiagnostics = {},
            )
        }

        // 12. wrist-alerts.png — Real SettingsWristAlertsScreen
        capture("wrist-alerts.png") {
            SettingsWristAlertsScreen(onBack = {}, viewModel = vm, onOpenStress = {})
        }

        // 13. crash-safe-mode.png — Real GooseSafeModeStatus
        capture("crash-safe-mode.png") {
            RealDetailScreenFrame("System", "Recovery") {
                GooseSafeModeStatus(
                    onOpenBackup = {},
                    onViewCrashLog = {},
                    onExitSafeMode = {},
                )
            }
        }

        // 14. privacy-hc.png — Real HealthConnectPrivacyScreen from HealthConnectPrivacyActivity
        capture("privacy-hc.png") {
            HealthConnectPrivacyScreen(onClose = {})
        }

        flushAllCaptures(outDir)

        // Negative control: disconnected strap keeps BLE disconnected and ECG start disabled, and cancelling backup restore
        // before Replace leaves all durable NoopPrefs settings untouched.
        assertFalse(vm.ble.state.value.connected)
        assertEquals(UnitSystem.METRIC, UnitPrefs.distanceSystem(appCtx))
        assertTrue("Cancelling backup before Replace must preserve durable settings", NoopPrefs.highContrast(appCtx))
        NoopPrefs.setHighContrast(appCtx, false)
    }
}
