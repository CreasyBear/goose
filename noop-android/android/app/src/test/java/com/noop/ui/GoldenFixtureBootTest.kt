package com.noop.ui

import com.noop.data.GoldenFixtureBoot
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.noop.data.GoldenFixtureLoader
import com.noop.data.GoldenSnapshot
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.biohack.DOOR2_MODE_TAG
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.today.TODAY_DOOR1_FIXTURE_TAG
import com.noop.ui.today.TodayDialModel
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayLevels
import com.noop.ui.today.TodayDialSources
import com.noop.ui.trends.DOOR3_FIXTURE_TAG
import com.noop.ui.trends.DOOR3_INSTRUMENT_TAG
import com.noop.ui.trends.TrendsHistory
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.ui.trends.ExposurePhysiologyModel
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Intent
import androidx.activity.ComponentActivity
import com.noop.TestBleApplication
import com.noop.prefs.NoopPrefs
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Render each fixture, then compare the fixture process startup guards with live repository construction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoldenFixtureBootTest {
    @get:Rule val compose = createComposeRule()

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun load(id: String): GoldenSnapshot =
        GoldenFixtureLoader.decodeFile(File(repoRoot(), "spec/golden-snapshots/$id.json").absolutePath)

    private fun assertMeasuredRecovery(snapshot: GoldenSnapshot) {
        assertEquals(71.0, checkNotNull(snapshot.today.metrics.recoveryPct), 0.0)
        compose.onNode(hasContentDescription("Recovery, 71%", substring = true), useUnmergedTree = true).assertExists()
    }

    @Test
    fun everyFixtureRendersItsOwnNumbers() {
        // One composition, swapped through all six: `setContent` may only be called once per test. The Today door is
        // the page itself, over the fixture's own day.
        val shown = mutableStateOf(load(GoldenFixtureLoader.fixtureIds.first()))
        compose.setContent { GooseTheme { GoldenFixtureAppHost(shown.value) } }
        for (id in GoldenFixtureLoader.fixtureIds) {
            val snapshot = load(id)
            compose.runOnUiThread { shown.value = snapshot }
            compose.waitForIdle()
            compose.onNodeWithTag(TODAY_DOOR1_FIXTURE_TAG).assertIsDisplayed()
            compose.onNodeWithText("No strap paired", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("today.dial").assertExists()
            // The file's own numbers: its recovery and its sleep.
            snapshot.today.metrics.recoveryPct?.let {
                compose.onNode(hasContentDescription("Recovery, ${GooseFormatter.percent(it).spoken}", substring = true), useUnmergedTree = true).assertExists()
            }
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("today.vital.sleep"))
            val slept = GooseFormatter.duration(snapshot.today.metrics.sleepMinutes!!).spoken
            compose.onNodeWithTag("today.vital.sleep").assert(hasContentDescription("Sleep, $slept", substring = true))
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        }
    }

    @Test
    fun anUnmeasuredNumberRendersAsADashAndNeverAsZero() {
        // Fixture 04 is the uncalibrated wearer: Recovery, HRV, resting HR and SpO2 are all null in the contract.
        val snapshot = load("04_uncalibrated_night2_baseline")
        assertNull(snapshot.today.metrics.recoveryPct)
        assertNull(snapshot.today.metrics.spo2Pct)
        val shown = mutableStateOf(snapshot)
        compose.setContent { GooseTheme { GoldenFixtureAppHost(shown.value) } }
        // The dial says what it is waiting for, and never `0%`.
        val waits = hasContentDescription(GooseMissing.TooFewNights(1, 4).text, substring = true)
        compose.onNode(hasContentDescription("Recovery, ", substring = true) and waits, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("0 %").assertCountEquals(0)
        compose.onAllNodesWithText("0%").assertCountEquals(0)
        compose.onAllNodesWithText("0 ms").assertCountEquals(0)
        // ...and the negative control: fixture 00 measured Recovery, so the dial says the number itself.
        compose.runOnUiThread { shown.value = load("00_zero_compounds") }
        compose.waitForIdle()
        assertMeasuredRecovery(shown.value)
        compose.onAllNodes(waits, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    @Config(application = android.app.Application::class)
    fun theBootPathTouchesNoStoreNoRadioAndNoNetwork() {
        val base = RuntimeEnvironment.getApplication()
        NoopPrefs.of(base).edit().clear().commit()
        val networkRequests = mutableListOf<URI>()
        val previousProxy = ProxySelector.getDefault()
        val previousProcess = GoldenFixtureBoot.processNameOverride
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    networkRequests += uri
                    throw IOException("Network disabled during GoldenFixtureBootTest: $uri")
                }
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                    if (uri != null) networkRequests += uri
                }
            },
        )
        try {
            // 1. Positive: boot and render bundled fixture inside the isolated fixture process with store/radio/network spies.
            val fixtureApp = Instrumentation.newApplication(GoldenFixtureProcessApplication::class.java, base)
                as GoldenFixtureProcessApplication
            try {
                assertTrue(fixtureApp.isGoldenFixtureProcess)
                fixtureApp.onCreate()
                val snapshot = load("00_zero_compounds")
                compose.setContent { GooseTheme { GoldenFixtureAppHost(snapshot) } }
                compose.waitForIdle()

                assertMeasuredRecovery(snapshot)
                compose.onNodeWithTag(TODAY_DOOR1_FIXTURE_TAG).assertIsDisplayed()
                compose.onNodeWithText("No strap paired", useUnmergedTree = true).assertExists()

                assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { fixtureApp.repository }
                assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { fixtureApp.ble }
                assertFalse("Fixture boot must never construct live WhoopRepository", fixtureApp.isRepositoryBuilt())
                assertFalse("Fixture boot must never construct a Bluetooth client", fixtureApp.isBleInitialized())
                assertFalse("Fixture boot must never run live startup", fixtureApp.fullStartupRan)
                assertFalse(
                    "Fixture boot must never initiate Bluetooth discovery",
                    BluetoothAdapter.getDefaultAdapter()?.isDiscovering == true,
                )
                assertTrue("Fixture boot must open zero network connections", networkRequests.isEmpty())
                assertTrue("Fixture boot must write zero live preferences", NoopPrefs.of(base).all.isEmpty())
            } finally {
                fixtureApp.onTerminate()
            }

            // 2. Negative control: start a regular live application path with the same store spy and observe live-store construction.
            GoldenFixtureBoot.processNameOverride = base.packageName
            val liveApp = Instrumentation.newApplication(TestBleApplication::class.java, base) as TestBleApplication
            try {
                assertFalse(GoldenFixtureBoot.isFixtureProcess())
                val liveRepo = liveApp.repository
                assertTrue("Regular live application path must build live repository", liveApp.isRepositoryBuilt())
                assertEquals("my-whoop", com.noop.data.WhoopRepository.WHOOP_SOURCE.also { checkNotNull(liveRepo) })
            } finally {
                liveApp.onTerminate()
            }
        } finally {
            GoldenFixtureBoot.processNameOverride = previousProcess
            ProxySelector.setDefault(previousProxy)
        }
    }

    /**
     * Gate 1 R3 P0-2: the fixture door is its own process, declared in the debug manifest only, and the main activity
     * has no fixture branch at all, so a normal launch can never become a fixture one (nor the reverse).
     */
    @Test
    fun theFixtureDoorIsItsOwnDebugOnlyProcessAndMainActivityHasNone() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        val pm = ctx.packageManager

        val fixtureActivityInfo = pm.getActivityInfo(ComponentName(ctx, GoldenFixtureActivity::class.java), 0)
        val mainActivityInfo = pm.getActivityInfo(ComponentName(ctx, MainActivity::class.java), 0)
        assertTrue(
            "GoldenFixtureActivity must declare isolated ${GoldenFixtureBoot.PROCESS_SUFFIX} process",
            fixtureActivityInfo.processName.endsWith(GoldenFixtureBoot.PROCESS_SUFFIX),
        )
        assertEquals("MainActivity must run in the main application process", ctx.packageName, mainActivityInfo.processName)
        assertNotEquals(fixtureActivityInfo.processName, mainActivityInfo.processName)

        val fixturePath = File(repoRoot(), "spec/golden-snapshots/05_late_night_0215_log.json").absolutePath
        val fixtureIntent = Intent().putExtra(GoldenFixtureLoader.INTENT_EXTRA, fixturePath)

        try {
            // Positive: in the debug fixture process, the fixture request resolves and loads sample data.
            GoldenFixtureBoot.processNameOverride = fixtureActivityInfo.processName
            assertTrue(GoldenFixtureBoot.isFixtureProcess())
            val hostActivity = Robolectric.buildActivity(ComponentActivity::class.java, fixtureIntent).get()
            val loaded = GoldenFixtureBoot.requested(hostActivity, fixtureIntent)
            assertEquals("05_late_night_0215_log", loaded?.fixtureId)

            // Negative control: deliver that exact same fixture launch request to the normal host process.
            // It cannot switch process mode, load fixture snapshots, request OS permissions, or write persistent prefs.
            GoldenFixtureBoot.processNameOverride = mainActivityInfo.processName
            assertFalse(GoldenFixtureBoot.isFixtureProcess())
            val normalActivity = Robolectric.buildActivity(ComponentActivity::class.java, fixtureIntent).get()
            assertNull("Normal host process must refuse fixture requests", GoldenFixtureBoot.requested(normalActivity, fixtureIntent))
            assertNull("Normal host process must request zero OS permissions", shadowOf(normalActivity).lastRequestedPermission)
            assertTrue("Normal host process must leave scratch preferences clean", NoopPrefs.of(ctx).all.isEmpty())
        } finally {
            GoldenFixtureBoot.processNameOverride = null
        }
    }

    @Test
    fun onlyTheFixtureProcessNameIsAFixtureProcess() {
        assertNull(GoldenFixtureLoader.requestedFixture(null))
        assertFalse(GoldenFixtureBoot.isFixtureProcess())
        assertTrue(GoldenFixtureBoot.isFixtureProcessName("io.github.creasybear.goose.demo.debug:golden_fixture"))
        // Negative controls: the main process, another named process and no name at all.
        assertFalse(GoldenFixtureBoot.isFixtureProcessName("io.github.creasybear.goose.demo.debug"))
        assertFalse(GoldenFixtureBoot.isFixtureProcessName("io.github.creasybear.goose.demo.debug:remote"))
        assertFalse(GoldenFixtureBoot.isFixtureProcessName(null))
        try {
            GoldenFixtureBoot.processNameOverride = "io.github.creasybear.goose.demo.debug:golden_fixture"
            assertTrue(GoldenFixtureBoot.isFixtureProcess())
        } finally {
            GoldenFixtureBoot.processNameOverride = null
        }
        assertFalse(GoldenFixtureBoot.isFixtureProcess())
        assertEquals(7, GoldenFixtureLoader.fixtureIds.size)
    }

    /** Every fixture mounts behind each of the four doors of the real dock, switched by tapping the dock itself. */
    @Test
    fun everyFixtureMountsAcrossAllFourDoors() {
        // The dock's own door, never a control of the same name inside a door: the Doses chart's `Today | 7 d` switch
        // also reads `Today` and is clickable. A dock missing a door still fails (no node to click).
        val insideADoor = GooseDoor.entries.map { hasTestTag(goldenFixtureDoorTag(it)) }.reduce { a, b -> a or b }
        fun dock(label: String) = hasText(label) and hasClickAction() and !hasAnyAncestor(insideADoor)
        val shown = mutableStateOf(load(GoldenFixtureLoader.fixtureIds.first()))
        compose.setContent { GooseTheme { GoldenFixtureAppHost(shown.value) } }
        for (id in GoldenFixtureLoader.fixtureIds) {
            val snapshot = load(id)
            compose.runOnUiThread { shown.value = snapshot }
            compose.waitForIdle()
            compose.onNodeWithTag(GOLDEN_FIXTURE_HOST_TAG).assertExists()
            for (door in GooseDoor.entries) {
                compose.onNode(dock(door.label)).performClick()
                compose.waitForIdle()
                compose.onNodeWithTag(goldenFixtureDoorTag(door)).assertExists()
                for (other in GooseDoor.entries.filter { it != door }) {
                    compose.onAllNodesWithTag(goldenFixtureDoorTag(other)).assertCountEquals(0)
                }
            }
            // Each door shows this fixture's own facts.
            compose.onNode(dock("More")).performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Fixture $id").assertExists()
            for (row in GOLDEN_FIXTURE_MORE_ROWS) compose.onNodeWithText(row).assertExists()
            compose.onNode(dock("Trends")).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(DOOR3_FIXTURE_TAG).assertExists()
            compose.onNodeWithTag(DOOR3_INSTRUMENT_TAG).assertExists()
            compose.onAllNodesWithText(snapshot.calibration.progressDescriptor).fetchSemanticsNodes().isNotEmpty().let(::assertTrue)
            compose.onNode(dock("Journal")).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(DOOR2_MODE_TAG).assertExists()
            compose.onNode(dock("Today")).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(TODAY_DOOR1_FIXTURE_TAG).assertExists()
            compose.onNodeWithTag("today.dial").assertExists()
        }
    }

    /** Door 3's exposure ribbon over a fixture is the engine's own overlays, each in its compound's colour. */
    @Test
    fun theTrendsDoorDrawsTheSnapshotsOverlaysInTheirCompoundsColours() {
        for (id in GoldenFixtureLoader.fixtureIds) {
            val snapshot = load(id)
            val history = TrendsHistory.fromGolden(snapshot)
            for (days in ExposurePhysiologyModel.windows) {
                val model = ExposurePhysiologyModel.fromGolden(snapshot.trends, days, history.compounds, history.calibration.isCalibrated)
                assertEquals(id, snapshot.trends.overlays.filter { it.days == days }.map { it.compoundId }.distinct().size, model.exposure.size)
                model.exposureLane(emptySet(), com.noop.ui.designsystem.GooseDarkTokens)?.series.orEmpty().forEach {
                    assertEquals("$id/$days ${it.id}", GooseCompoundColors.forCompound(it.id, com.noop.ui.designsystem.GooseDarkTokens), it.colorOverride)
                }
            }
        }
        val twelve = TrendsHistory.fromGolden(load("01_twelve_simultaneous_multi_route")).compounds
        assertTrue("fixture 01 lists at least twelve compounds", twelve.size >= 12)
    }

    /** The Today door mounts Door 1's polar dial for all six fixtures, its marks inside the face it draws. */
    @Test
    fun everyFixtureMountsTheProductDialOverItsOwnWindow() {
        val shown = mutableStateOf(load(GoldenFixtureLoader.fixtureIds.first()))
        compose.setContent { GooseTheme { GoldenFixtureAppHost(shown.value) } }
        for (id in GoldenFixtureLoader.fixtureIds) {
            val snapshot = load(id)
            compose.runOnUiThread { shown.value = snapshot }
            compose.waitForIdle()
            compose.onNodeWithTag("today.dial").assertExists()
            val base = TodayGolden.core(snapshot)
            assertEquals(id, snapshot.today.streamWindowStartEpochSec..snapshot.today.streamWindowEndEpochSec, base.core.windowStartEpochSec..base.core.windowEndEpochSec)
            val marks = TodayDialModel.doses(base.core, TodayLevels(base), emptyList(), ZoneId.of(snapshot.timeZoneId))
            assertEquals(id, snapshot.today.doseMarks.map { it.takenAtEpochSec }, marks.map { it.at })
        }
    }
}
