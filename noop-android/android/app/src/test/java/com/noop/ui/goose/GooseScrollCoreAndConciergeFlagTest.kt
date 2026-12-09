package com.noop.ui.goose


import com.noop.ui.GooseLogic
import android.content.Context
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.time.LocalDate

/**
 * Behavioral & structural regression guard for RC-H8 Lane 1 (`rc-h8-1`):
 * - Concierge Composer on Today is gated behind default-OFF `NoopPrefs.KEY_CONCIERGE_COMPOSER`.
 * - All 5 P0 scroll-stutter fixes stay locked in place (Compose Strong Skipping, `GooseRoot`
 *   `derivedStateOf` leaf top bar, non-`composed` `ModifierNodeElement` `goosePressable`,
 *   leaf-scoped BLE collection + `graphicsLayer` pulse dot, and `LazyColumn` virtualization with
 *   stable `key`/`contentType` across Today, Sleep, Trends, Health Monitor, and ECG).
 */
@RunWith(RobolectricTestRunner::class)
class GooseScrollCoreAndConciergeFlagTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        NoopPrefs.of(ctx()).edit().clear().commit()
    }

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/java/com/noop/ui/goose").isDirectory }) {
            "Unable to locate android/app directory"
        }
    }

    private fun gooseFile(name: String): String =
        File(locateAppDir(), "src/main/java/com/noop/ui/goose/$name").readText(Charsets.UTF_8)

    private fun uiFile(relPath: String): String =
        File(locateAppDir(), "src/main/java/com/noop/ui/$relPath").readText(Charsets.UTF_8)

    private fun stripComments(source: String): String {
        val blockStripped = source.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        return blockStripped.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    @Test
    fun conciergeComposerFlagDefaultsOffAndTogglesReactively() = runBlocking {
        val c = ctx()
        assertEquals("goose.conciergeComposerEnabled", NoopPrefs.KEY_CONCIERGE_COMPOSER)
        assertFalse("Concierge Composer must default OFF on fresh install", NoopPrefs.conciergeComposerEnabled(c))
        assertFalse("Flow must emit false by default", NoopPrefs.conciergeComposerEnabledFlow(c).first())

        NoopPrefs.setConciergeComposerEnabled(c, true)
        assertTrue(NoopPrefs.conciergeComposerEnabled(c))
        assertTrue(NoopPrefs.conciergeComposerEnabledFlow(c).first())

        NoopPrefs.setConciergeComposerEnabled(c, false)
        assertFalse(NoopPrefs.conciergeComposerEnabled(c))
        assertFalse(NoopPrefs.conciergeComposerEnabledFlow(c).first())
    }

    @Test
    fun todayGatesConciergeComposerBehindFeatureFlagAndLabProvidesDefaultOffToggle() {
        val todaySrc = stripComments(uiFile("today/TodayScreen.kt"))
        assertTrue(
            "GooseTodayScreen must collect conciergeComposerEnabledFlow",
            todaySrc.contains("NoopPrefs.conciergeComposerEnabledFlow(context)"),
        )
        assertTrue(
            "GooseTodayScreen must gate GooseConciergeComposerSection behind if (conciergeComposerEnabled)",
            todaySrc.contains("if (conciergeComposerEnabled)"),
        )

        val uiDir = File(locateAppDir(), "src/main/java/com/noop/ui")
        val labSrc = stripComments(File(uiDir, "device/DiagnosticsSystem.kt").readText(Charsets.UTF_8))
        assertTrue(
            "DiagnosticsSystem must wire NoopPrefs.conciergeComposerEnabled",
            labSrc.contains("NoopPrefs.conciergeComposerEnabled(context)"),
        )
        assertTrue(
            "DiagnosticsSystem must wire NoopPrefs.setConciergeComposerEnabled",
            labSrc.contains("NoopPrefs.setConciergeComposerEnabled(context, it)"),
        )
    }

    @Test
    fun p0ScrollFixesStayEnforcedAcrossCompilerShellPrimitivesAndCoreScreens() {
        // P0-5: Compose Strong Skipping enabled in app/build.gradle.kts
        val gradleSrc = File(locateAppDir(), "build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "app/build.gradle.kts must enable Compose Strong Skipping",
            gradleSrc.contains("strongSkipping=true"),
        )

        // P0-1: GooseRoot uses derivedStateOf leaf top bar + LazyListState + memoized bottom scrim
        val rootSrc = stripComments(uiFile("GooseRoot.kt"))
        assertFalse("GooseRoot must not read activeTabScroll.value directly", rootSrc.contains("activeTabScroll.value"))
        assertTrue("GooseRoot must wrap divider state in derivedStateOf", rootSrc.contains("derivedStateOf"))
        assertTrue("GooseRoot must isolate top bar in GooseTabTopBar", rootSrc.contains("private fun GooseTabTopBar("))
        assertTrue("GooseRoot must hoist rememberLazyListState", rootSrc.contains("rememberLazyListState()"))

        // P0-3: GooseComponents removes Modifier.composed and uses ModifierNodeElement + drawWithCache
        val compSrc = stripComments(gooseFile("GooseComponents.kt"))
        val motionSrc = stripComments(uiFile("designsystem/Motion.kt"))
        assertFalse("GooseComponents must not use deprecated Modifier.composed", compSrc.contains("import androidx.compose.ui.composed"))
        assertFalse("GooseComponents must not call composed {", compSrc.contains("= composed {"))
        assertTrue("GooseComponents or Motion.kt must implement GoosePressScaleElement", compSrc.contains("GoosePressScaleElement") || motionSrc.contains("GoosePressScaleElement"))
        assertTrue("GooseComponents must use drawWithCache", compSrc.contains("drawWithCache"))
        assertFalse("GooseComponents must eliminate IntrinsicSize double-measure", compSrc.contains("IntrinsicSize."))

        // P0-2 & P0-4: Today, Sleep, and Trends/Health/ECG use LazyColumn with keys + contentTypes and isolated BLE leaves
        val todaySrc = stripComments(uiFile("today/TodayScreen.kt"))
        assertTrue("GooseTodayScreen must use LazyColumn", todaySrc.contains("LazyColumn("))
        assertFalse("GooseTodayScreen must not use verticalScroll", todaySrc.contains(".verticalScroll("))
        assertTrue("GooseTodayScreen must isolate TodayBehavioralBannerItem", todaySrc.contains("private fun TodayBehavioralBannerItem("))
        assertTrue("GooseTodayScreen must isolate TodayActiveWorkoutItem", todaySrc.contains("private fun TodayActiveWorkoutItem("))
        assertTrue("GooseTodayScreen must specify contentType on LazyColumn items", todaySrc.contains("contentType ="))
        val sleepSrc = listOf(
            "sleep/SleepNightScreen.kt",
            "sleep/SleepNightPage.kt",
            "sleep/SleepNapsPage.kt",
            "sleep/SleepSource.kt",
        ).joinToString("\n") { stripComments(uiFile(it)) }
        assertTrue("Sleep pages must use GoosePageShell (LazyColumn)", sleepSrc.contains("GoosePageShell("))
        assertFalse("GooseSleepScreen must not use verticalScroll", sleepSrc.contains(".verticalScroll("))
        assertFalse("GooseSleepScreen must eliminate IntrinsicSize double-measure", sleepSrc.contains("IntrinsicSize."))
        assertTrue("SleepNightPage must preserve Last night / Hours asleep major header", sleepSrc.contains("\"Hours asleep\"") && sleepSrc.contains("\"Last night\""))
        assertFalse("GooseSleepScreen must not duplicate StageProportionRibbon above stage meters", sleepSrc.contains("StageProportionRibbon("))
        val sleepScrubberSrc = stripComments(uiFile("designsystem/HypnogramTelemetry.kt"))
        assertTrue("GooseHypnogram must use drawWithCache for static hypnogram & nadir stamp", sleepScrubberSrc.contains("drawWithCache"))
        val stressChartSrc = stripComments(File(locateAppDir(), "src/main/java/com/noop/ui/recovery/StressDaySeries.kt").readText(Charsets.UTF_8))
        val chartPrimSrc = stripComments(gooseFile("GooseChartPrimitives.kt"))
        assertTrue("Shared chart primitives must use drawWithCache for 120fps static geometry", chartPrimSrc.contains("drawWithCache"))
        assertFalse("StressDaySeries must not allocate Canvas on scrub frames", stressChartSrc.contains("Canvas("))
        val breatheSrc = stripComments(File(locateAppDir(), "src/main/java/com/noop/ui/recovery/BreatheScreen.kt").readText(Charsets.UTF_8))
        assertFalse("BreatheScreen must use lifecycle-aware collectAsStateWithLifecycle", breatheSrc.contains(".collectAsState("))
        assertTrue("BreatheScreen must gate realtime HR and pacer ticks on Lifecycle.State.STARTED", breatheSrc.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(
            "SleepNapsPage naps LazyColumn key must be stable",
            sleepSrc.contains("key = { \"nap_\${it.startTs}_\${it.endTs}\" }"),
        )
        assertTrue(
            "SleepNapsPage napCandidates LazyColumn key must be stable",
            sleepSrc.contains("key = { \"nap_cand_\${it.id}\" }"),
        )
        assertTrue(
            "GooseSleepTelemetryDrawer must preserve expanded state across LazyColumn recycling via rememberSaveable",
            sleepSrc.contains("rememberSaveable(provenance.day)"),
        )

        val uiDir = File(locateAppDir(), "src/main/java/com/noop/ui")
        val trendsExplorerSrc = stripComments(File(uiDir, "trends/TrendsExplorerScreen.kt").readText(Charsets.UTF_8))
        val healthMonitorSrc = stripComments(File(uiDir, "trends/HealthMonitorScreen.kt").readText(Charsets.UTF_8))
        val ecgArchiveSrc = stripComments(File(uiDir, "device/EcgArchiveScreen.kt").readText(Charsets.UTF_8))
        assertTrue("TrendsExplorerScreen must use GoosePageShell (LazyColumn)", trendsExplorerSrc.contains("GoosePageShell("))
        assertFalse("TrendsExplorerScreen must not use verticalScroll", trendsExplorerSrc.contains(".verticalScroll("))
        assertTrue("HealthMonitorScreen must isolate LiveCardiacMonitorHost", healthMonitorSrc.contains("private fun LiveCardiacMonitorHost("))
        assertFalse("EcgArchiveScreen must not allocate DateFormat.getDateTimeInstance", ecgArchiveSrc.contains("DateFormat.getDateTimeInstance"))
        assertTrue("TrendsExplorerScreen metric rows are the shared record row", trendsExplorerSrc.contains("title = r.metric.shortLabel"))
    }

    @Test
    fun cachedEditorialDateAndSectionFormattersPreserveExactOutput() {
        val today = LocalDate.of(2026, 11, 24)
        assertEquals("Tuesday, Nov 24", GooseLogic.formatEditorialDate(today, today))
        assertEquals("Yesterday · Nov 23", GooseLogic.formatEditorialDate(today.minusDays(1), today))
        assertEquals("Sun, Nov 22", GooseLogic.formatEditorialDate(today.minusDays(2), today))

        assertEquals("TODAY", GooseLogic.formatDaySectionTitle(today, today))
        assertEquals("YESTERDAY", GooseLogic.formatDaySectionTitle(today.minusDays(1), today))
        assertEquals("NOV 22", GooseLogic.formatDaySectionTitle(today.minusDays(2), today))
    }
}
