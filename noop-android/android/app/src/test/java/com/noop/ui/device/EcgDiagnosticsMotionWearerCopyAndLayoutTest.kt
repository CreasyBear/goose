package com.noop.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.TestBleApplication
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.ble.PuffinExperiment
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.MgWaveIndexStore
import com.noop.domain.GooseSessionClocks
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgExportFormatter
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.ImuStage
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.BluetoothControl
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.pow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Focused regression suite for Gate 2 Release Blockers #8 and #9:
 * - Row 55 `200%` font-scale ECG detail layout (non-crushed scale line, unclipped bpm, visible waveform trace).
 * - Row 55 shared wearer-facing ECG recording description reused across list, detail, speech, and delete confirmation,
 *   keeping raw hardware/protocol codes strictly inside explicit CSV/PDF diagnostic exports.
 * - Row 57 plain wearer copy across Advanced Bluetooth switches/confirmations and Motion recordings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "en-rUS-w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EcgDiagnosticsMotionWearerCopyAndLayoutTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val sessionClock = com.noop.domain.SessionClockRule()
    @get:Rule val compose = createComposeRule()

    private val previousTimeZone: TimeZone = TimeZone.getDefault()
    private val previousLocale: Locale = Locale.getDefault()

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Locale.setDefault(Locale.US)
        sessionClock.pin(Instant.parse("2026-12-30T12:00:00Z"))
        FakeCoreBiohackSeam.install()
    }

    @After
    fun tearDown() {
        FakeCoreBiohackSeam.uninstall()
        TimeZone.setDefault(previousTimeZone)
        Locale.setDefault(previousLocale)
    }

    private fun <T : Any> SemanticsConfiguration.getOrNull(key: SemanticsPropertyKey<T>): T? =
        if (contains(key)) get(key) else null

    private fun collectAllVisibleAndSpokenStrings(): List<String> {
        val collected = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { collected += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { collected += it }
            node.children.forEach(::walk)
        }
        compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::walk)
        return collected
    }

    private fun syntheticEcgSamples(seconds: Int = 30, hz: Int = 100): List<Int> = List(seconds * hz) { idx ->
        val phase = idx % 97
        val qrs = (900.0 * exp(-((phase - 20.0) / 2.2).pow(2.0))).toInt()
        qrs - 80
    }

    private fun seededReading(
        id: String = "ecg-strip-1",
        startTs: Long = Instant.parse("2026-12-30T09:00:00Z").epochSecond,
        seconds: Int = 30,
        averageHr: Int? = 62,
        resultCode: Int = 1,
    ) = CoreEcg.Reading(
        id = id,
        startTs = startTs,
        category = "recorded",
        title = "30 s Lead I strip",
        tone = "neutral",
        averageHr = averageHr,
        variability = 42,
        seconds = seconds,
        wrist = "Left",
        resultCode = resultCode,
        quality = 96,
        missingSegments = 0,
        interruptions = 0,
        status = "complete",
        unreadable = emptyList(),
    )

    @Test
    fun ecgViewerAt200PercentFontScaleStacksCleanlyWithoutCrushingScaleClippingBpmOrPushingTraceOffScreen() {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val reading = seededReading()
        val samples = syntheticEcgSamples()
        val archive = ClaspEcgArchive(
            context = app,
            index = MgWaveIndexStore(app),
            openCore = {},
            readDetail = { id -> if (id == reading.id) CoreEcg.Detail(reading, samples, analysis = null) else null },
        )

        var baseDensity = 1f
        compose.setContent {
            val current = LocalDensity.current
            baseDensity = current.density
            CompositionLocalProvider(LocalDensity provides Density(density = current.density, fontScale = 2.0f)) {
                GooseTheme {
                    GooseEcgViewerScreen(
                        reading = reading,
                        archive = archive,
                        onBack = {},
                        onDelete = {},
                    )
                }
            }
        }
        compose.waitUntil(5_000L) { compose.onAllNodesWithTag("ecg_strip").fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()

        val rootBounds = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val scaleBounds = compose.onNodeWithTag("ecg_hero_scale", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val bpmBounds = compose.onNodeWithTag("ecg_hero_bpm", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val plotBounds = compose.onNodeWithTag("ecg_hero_plot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        val scaleWidthDp = (scaleBounds.width / baseDensity).dp
        val scaleHeightDp = (scaleBounds.height / baseDensity).dp
        val bpmWidthDp = (bpmBounds.width / baseDensity).dp
        val bpmHeightDp = (bpmBounds.height / baseDensity).dp
        val plotHeightDp = (plotBounds.height / baseDensity).dp

        // Scale line ("0.0–4.0 s · 25 mm/s · 1×") must have whole-word width (not a 54px / 1504px vertical stack).
        assertTrue("200% scale line width must exceed 180dp (was $scaleWidthDp)", scaleWidthDp > 180.dp)
        assertTrue("200% scale line height must stay compact (< 110dp, was $scaleHeightDp)", scaleHeightDp < 110.dp)

        // Focal BPM numeral ("62 bpm") must be unclipped and keep number + unit together inside the viewport.
        assertTrue("200% bpm width must hold value and unit (> 90dp, was $bpmWidthDp)", bpmWidthDp > 90.dp)
        assertTrue("200% bpm height must be unclipped (>= 48dp, was $bpmHeightDp)", bpmHeightDp >= 48.dp)
        assertTrue("200% bpm top must be inside viewport (${bpmBounds.top})", bpmBounds.top >= 0f)
        assertTrue(
            "200% bpm bottom (${bpmBounds.bottom}) must not clip at viewport bottom (${rootBounds.bottom})",
            bpmBounds.bottom <= rootBounds.bottom,
        )

        // ECG waveform trace must retain its full >=160dp height and remain visible above the fold at 200%.
        assertTrue("200% ECG plot height must be >= 160dp (was $plotHeightDp)", plotHeightDp >= 160.dp)
        assertTrue(
            "200% ECG plot (${plotBounds.top}..${plotBounds.bottom}) must appear inside viewport (${rootBounds.bottom})",
            plotBounds.top < rootBounds.bottom && plotBounds.bottom <= rootBounds.bottom,
        )

        // Open Controls & export drawer and verify zero raw hardware/protocol strings on UI while CSV export keeps them.
        compose.onNodeWithText("Controls and export").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(EcgHonestyContract.UNCALIBRATED_SIGNAL_NOTE).assertIsDisplayed()

        val uiStrings = collectAllVisibleAndSpokenStrings()
        val bannedUiTokens = listOf("ON-STRAP RESULT", "CODE 1", "VAR (RAW)", "Labrador", "R17", "CLASP ECG · 1 CH")
        for (banned in bannedUiTokens) {
            assertTrue(
                "ECG viewer UI/speech must not expose '$banned': ${uiStrings.filter { it.contains(banned, ignoreCase = true) }}",
                uiStrings.none { it.contains(banned, ignoreCase = true) },
            )
        }
        assertTrue(uiStrings.none { Regex("\\bHW\\b").containsMatchIn(it) })

        // Explicit diagnostic CSV export still preserves raw honesty identifiers.
        val csv = EcgExportFormatter.csv(EcgBuffer(100, EcgHonestyContract.R17_RATE, listOf(10, null, -12)))
        assertTrue(csv.contains("VAR (RAW)"))
        assertEquals("ON-STRAP RESULT · HW · CODE 1", EcgHonestyContract.result(1))
    }

    @Test
    fun ecgArchiveListDetailSpeechAndDeleteConfirmationReuseOneSharedWearerDescription() {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val vmStore = ViewModelStore()
        try {
            val vm = ViewModelProvider(vmStore, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]

            val reading = seededReading(resultCode = 1, seconds = 30, averageHr = 62)
            val whenTaken = GooseDateFormats().dayTime(
                Instant.ofEpochSecond(reading.startTs),
                GooseSessionClocks.current().zone,
            )
            val expectedDescription = EcgHonestyContract.wearerRecordingDescription(
                whenTaken = whenTaken,
                seconds = reading.seconds,
                averageHr = reading.averageHr,
            )
            assertTrue(expectedDescription.contains("30 s"))
            assertTrue(expectedDescription.contains("62 bpm"))
            assertTrue(expectedDescription.contains("Recorded on strap"))
            assertFalse(expectedDescription.contains("CODE", ignoreCase = true))

            compose.setContent {
                GooseTheme {
                    ECGArchiveRoute(
                        viewModel = vm,
                        onBack = {},
                        initialReadings = listOf(reading),
                    )
                }
            }
            compose.waitForIdle()

            // 1. Archive list row displays & speaks the shared wearer description, and Delete action speaks it without codes.
            compose.onNodeWithText(expectedDescription).assertIsDisplayed()
            val listStrings = collectAllVisibleAndSpokenStrings()
            assertTrue("Delete action must speak shared wearer description", listStrings.contains("Delete $expectedDescription"))
            for (banned in listOf("ON-STRAP RESULT", "CODE 1", "Code 1", "VAR (RAW)")) {
                assertTrue("Archive list must not expose '$banned'", listStrings.none { it.contains(banned) })
            }
            assertTrue(listStrings.none { Regex("\\bHW\\b").containsMatchIn(it) })

            // 2. Delete confirmation reuses the exact same wearer description.
            compose.onNodeWithText("Delete strip").performClick()
            compose.waitForIdle()
            val deleteModalStrings = collectAllVisibleAndSpokenStrings()
            assertTrue(
                "Delete modal must reuse shared wearer description",
                deleteModalStrings.any { it.startsWith("$expectedDescription.") },
            )
            assertTrue(deleteModalStrings.none { it.contains("CODE 1", ignoreCase = true) || it.contains("ON-STRAP RESULT") })
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun advancedBluetoothControlsAndConfirmationsUsePlainWearerWordsWithZeroProtocolJargon() {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val vmStore = ViewModelStore()
        try {
            val vm = ViewModelProvider(vmStore, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]

            val prefs = PuffinExperiment.from(app)
            NoopPrefs.setStrapSettingWritesEnabled(app, false)
            prefs.isDeepDataEnabled = true
            prefs.ecgRawData = true
            vm.ble.assembly.projection._state.value = vm.ble.state.value.copy(
                connected = true,
                bonded = true,
                encryptedBond = true,
                whoop5Detected = true,
                worn = true,
            )

            // Every control's shared explanation must cover effect, persistence (strap vs phone), cost, and turn-off path.
            for (control in BluetoothControl.entries) {
                val detail = advancedBluetoothControlDetail(control)
                assertTrue("$control detail must name strap or phone persistence: $detail",
                    detail.contains("on the strap", ignoreCase = true) || detail.contains("this phone", ignoreCase = true))
                assertTrue("$control detail must explain how to turn off: $detail",
                    detail.contains("off", ignoreCase = true))
            }

            var capturedConfirm: GateConfirm? = null
            compose.setContent {
                val session = rememberDiagnosticsSession(vm.ble)
                GooseTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        BluetoothControls(viewModel = vm, session = session) { confirm ->
                            capturedConfirm = confirm
                        }
                    }
                }
            }
            compose.waitForIdle()

            val bluetoothStrings = collectAllVisibleAndSpokenStrings()
            val bannedBluetoothPatterns = listOf(
                Regex("\\b(77|119|120|140)\\b"),
                Regex("\\bR22\\b", RegexOption.IGNORE_CASE),
                Regex("\\bMG\\b"),
                Regex("5/MG"),
                Regex("raw-data gate", RegexOption.IGNORE_CASE),
                Regex("ECG gate", RegexOption.IGNORE_CASE),
                Regex("LE 2M PHY", RegexOption.IGNORE_CASE),
                Regex("0x180D", RegexOption.IGNORE_CASE),
                Regex("Probe advertising", RegexOption.IGNORE_CASE),
                Regex("Sends the hello", RegexOption.IGNORE_CASE),
            )
            for (pattern in bannedBluetoothPatterns) {
                val offending = bluetoothStrings.filter { pattern.containsMatchIn(it) }
                assertEquals("Advanced Bluetooth must expose zero protocol tokens matching $pattern", emptyList<String>(), offending)
            }

            // Tapping an off switch opens confirmation reusing the exact same plain wearer detail.
            compose.onNodeWithText("Change strap settings").performClick()
            compose.waitForIdle()
            val confirm = checkNotNull(capturedConfirm)
            assertEquals("Change strap settings", confirm.title)
            assertEquals(advancedBluetoothControlDetail(BluetoothControl.Writes), confirm.body)
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun motionScreenUsesMotionRecordingsWithZeroSealedSessionsOrImuJargon() {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val vmStore = ViewModelStore()
        try {
            val vm = ViewModelProvider(vmStore, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]

            for (stage in ImuStage.entries) {
                val label = wearerImuStageLabel(stage)
                assertFalse("Stage label must not say Sealed: $label", label.contains("sealed", ignoreCase = true))
            }

            compose.setContent {
                GooseTheme {
                    GooseImuSessionContent(ble = vm.ble, dismiss = {})
                }
            }
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithText(MOTION_RECORDINGS_EMPTY).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()

            compose.onNodeWithText(MOTION_RECORDINGS_TITLE).assertIsDisplayed()
            compose.onNodeWithText(MOTION_RECORDINGS_EMPTY).assertIsDisplayed()

            val motionStrings = collectAllVisibleAndSpokenStrings()
            assertTrue(
                "Motion screen must not contain 'sealed sessions': $motionStrings",
                motionStrings.none { it.contains("sealed", ignoreCase = true) },
            )
            assertTrue(
                "Motion screen must not contain 'IMU': $motionStrings",
                motionStrings.none { Regex("\\bIMU\\b", RegexOption.IGNORE_CASE).containsMatchIn(it) },
            )
        } finally {
            vmStore.clear()
        }
    }
}
