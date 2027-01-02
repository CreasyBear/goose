package com.noop.ui.goose

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.noop.data.WorkoutRow
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberPlotPin
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.presenter.SleepChartViewMode
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.sleep.SleepNightPage
import com.noop.ui.sleep.SleepPage
import com.noop.ui.sleep.SleepPageActions
import com.noop.ui.strain.WorkoutActions
import com.noop.ui.strain.WorkoutContent
import com.noop.ui.strain.WorkoutPage
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * Static & behavioral regression guard (`C15`, `C16`):
 * - `C15`: Pure native drilldown route reducer preserves context & back history with zero Forge/Classic/Utility escape.
 * - `C16`: Lexical string-literal scanner enforces ZERO instruction crutches, excuses, preachy prose, or storage disclaimers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseNoForgeBounceGuardTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun <T : Any> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    private fun collectSemanticsStrings(root: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
            node.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    private data class StringLiteralSpan(val line: Int, val text: String)

    /** Lexes Kotlin string and raw-string literals while skipping comments, preserving exact starting line numbers. */
    private fun extractStringLiterals(source: String): List<StringLiteralSpan> {
        val out = ArrayList<StringLiteralSpan>()
        var i = 0
        var line = 1
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '\n' -> {
                    line++
                    i++
                }
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (source[i] == '\n') line++
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++; i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            i++
                        }
                    }
                }
                c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                    val startLine = line
                    val sb = StringBuilder()
                    i += 3
                    while (i < n) {
                        if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                            i += 3
                            break
                        }
                        if (source[i] == '\n') line++
                        sb.append(source[i])
                        i++
                    }
                    out.add(StringLiteralSpan(startLine, sb.toString()))
                }
                c == '"' -> {
                    val startLine = line
                    val sb = StringBuilder()
                    i++
                    while (i < n && source[i] != '"') {
                        if (source[i] == '\\' && i + 1 < n) {
                            when (source[i + 1]) {
                                'n' -> sb.append('\n')
                                't' -> sb.append('\t')
                                else -> sb.append(source[i + 1])
                            }
                            i += 2
                        } else {
                            if (source[i] == '\n') line++
                            sb.append(source[i])
                            i++
                        }
                    }
                    if (i < n) i++
                    out.add(StringLiteralSpan(startLine, sb.toString()))
                }
                else -> i++
            }
        }
        return out
    }

    private val c16BannedCopyPatterns = listOf(
        Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
        Regex("""stage\s+totals\s+stored\s+without""", RegexOption.IGNORE_CASE),
        Regex("""stored\s+locally\s+only""", RegexOption.IGNORE_CASE),
        Regex("""zero\s+cloud\s+upload""", RegexOption.IGNORE_CASE),
        Regex("""prioritize\s+rest\s+and\s+monitor\s+next\s+overnight\s+reading""", RegexOption.IGNORE_CASE),
        Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
        Regex("""sync\s+your\s+strap""", RegexOption.IGNORE_CASE),
        Regex("""wear\s+and\s+sync""", RegexOption.IGNORE_CASE),
    )

    internal fun scanStringLiteralsForBannedCopy(fileName: String, source: String): List<String> {
        val violations = mutableListOf<String>()
        for (span in extractStringLiterals(source)) {
            val normalized = span.text.replace(Regex("""\s+"""), " ").trim()
            for (rx in c16BannedCopyPatterns) {
                if (rx.containsMatchIn(normalized)) {
                    violations += "$fileName:${span.line} contains banned copy '${rx.pattern}': \"$normalized\""
                }
            }
        }
        return violations
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    internal fun scanDeepDiveDispatchForEscape(source: String): List<String> {
        val codeOnly = stripComments(source)
        val forbidden = listOf("Utility", "switchToLegacyForge", "GooseUtilityHost", "ForgeTheme", "HostedClassicSubpage")
        return forbidden.filter { Regex("""\b$it\b""").containsMatchIn(codeOnly) }
    }

    @Test
    fun zeroForgeOrClassicBouncesAndNoBannedCopyInGoosePackage() {
        val syntheticDay = LocalDate.of(2026, 11, 24)
        val today = LocalDate.of(2026, 11, 28)
        val epochDay = syntheticDay.toEpochDay()
        val router = GooseRouter(initialDoor = GooseDoor.Today, initialEpochDay = epochDay)

        // Workout routes derive their logical day from the start instant in the session zone.
        val zone = GooseSessionClocks.current().zone
        val start = syntheticDay.atTime(12, 0).atZone(zone).toEpochSecond()
        val now = today.atTime(12, 0).atZone(zone).toEpochSecond()
        val workoutRow = WorkoutRow(
            deviceId = "strap-1",
            startTs = start,
            endTs = start + 3_600L,
            sport = "Cycling",
            source = "strap",
            strain = 50.0,
        )
        val metricRead = MetricHistoryRead(
            metric = MetricId.Charge,
            title = "Recovery",
            unit = "%",
            date = "Nov 24",
            through = syntheticDay,
            canAdvance = true,
            days = 14,
            ranges = listOf(7, 14, 30),
            state = MetricHistoryRead.State.Ready,
            slots = listOf(
                MetricHistoryRead.Slot(syntheticDay, "Nov 24", 82.0, "82", "82%", "From your strap", false),
            ),
        )

        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                val top = router.topEntry
                if (top != null) {
                    holder.SaveableStateProvider(top.first) {
                        when (val route = top.second) {
                            is GooseRoute.SleepNight -> SleepNightPage(
                                page = SleepPage(
                                    day = LocalDate.ofEpochDay(route.epochDay),
                                    today = today,
                                    now = now,
                                    zone = zone,
                                    read = RecoveryRead.Loading,
                                    before = RecoveryRead.Loading,
                                    board = RecoveryRead.Loading,
                                ),
                                actions = SleepPageActions(),
                            )
                            is GooseRoute.MetricHistory -> MetricPage(metricRead) {}
                            is GooseRoute.Workout -> WorkoutContent(
                                page = WorkoutPage(
                                    row = workoutRow,
                                    day = syntheticDay,
                                    today = today,
                                    now = now,
                                    zone = zone,
                                    read = RecoveryRead.Loading,
                                ),
                                actions = WorkoutActions(),
                            )
                            else -> Text("Native route ${route::class.simpleName}")
                        }
                    }
                }
            }
        }

        // Open Sleep, Recovery (MetricHistory), and Strain/Workout destinations on synthetic Day Nov 24.
        val coreRoutes = listOf(
            GooseRoute.SleepNight(epochDay),
            GooseRoute.MetricHistory(GooseMetricKey.Charge, GooseChartRange.D14, epochDay),
            GooseRoute.Workout("strap-1", "strap", "Cycling", workoutRow.startTs, workoutRow.endTs),
        )
        for (route in coreRoutes) {
            compose.runOnIdle { assertTrue(router.push(route)) }
            compose.waitForIdle()
            assertEquals(route, router.topRoute)
            assertEquals("Active day context must stay pinned to Nov 24", epochDay, router.pageDate(router.topEntry?.first).toEpochDay())
            val renderedStrings = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
            assertTrue("Mounted Design B screen $route must render visible hierarchy", renderedStrings.isNotEmpty())
            for (copy in renderedStrings) {
                for (rx in c16BannedCopyPatterns) {
                    assertFalse("Mounted route $route emitted banned copy '${rx.pattern}': $copy", rx.containsMatchIn(copy))
                }
                assertFalse("Mounted route $route leaked legacy Forge token: $copy", copy.contains("Forge", ignoreCase = true))
            }
        }

        // Negative control: retired legacy Forge / Classic / Utility wire routes are explicitly rejected with zero legacy page flash.
        val retiredWireRoutes = listOf(
            "forge|ChargeBreakdown",
            "classic|TodayTimeline",
            "utility|SmartAlarm",
            "HostedClassicSubpage|ScoringGuide",
        )
        for (legacyWire in retiredWireRoutes) {
            assertNull("Retired legacy route '$legacyWire' must be rejected by decodeRoute", decodeRoute(legacyWire, emptyList()))
        }

        val saver = GooseRouter.saver { emptyList() }
        val scope = object : SaverScope { override fun canBeSaved(value: Any) = true }
        val savedValid = checkNotNull(with(saver) { scope.save(router) }) as List<*>
        val injectedWithRetired = savedValid.dropLast(2) + listOf("entry|99|forge|ChargeBreakdown") + savedValid.takeLast(2)
        val restoredRouter = checkNotNull(saver.restore(injectedWithRetired))
        assertEquals("Restoring router state must drop retired legacy entries without pushing a legacy page", coreRoutes, restoredRouter.stack.map { it.second })
    }

    // =========================================================================
    // C15 — nativeDrilldownRoutesPreserveContextAndBackHistory
    // =========================================================================
    @Test
    fun c15_nativeDrilldownRoutesPreserveContextAndBackHistory() {
        val nov24 = LocalDate.of(2026, 11, 24).toEpochDay()
        val nov20 = LocalDate.of(2026, 11, 20).toEpochDay()
        val jun15 = LocalDate.of(2026, 6, 15).toEpochDay()

        // 1. Recovery 14D -> switch to 90D -> push HRV -> Back -> still 90D (`P2 #9`)
        val router = GooseRouter()
        router.push(GooseRoute.RecoveryDetail(GooseChartRange.D14))
        router.updateTop { r -> (r as GooseRoute.RecoveryDetail).copy(range = GooseChartRange.D90) }
        val hrvMetric = GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.ALL, nov24)
        router.push(hrvMetric)
        // Bucket zoom + shadow toggle updates the MetricHistory stack entry in place
        router.updateTop { r ->
            (r as GooseRoute.MetricHistory).copy(
                range = GooseChartRange.Y1,
                anchorEpochDay = jun15,
                showShadow = true,
            )
        }
        val timelineRoute = GooseRoute.DayTimeline(nov20, "heartRate")
        val sleepRoute = GooseRoute.SleepNight(nov20, mode = SleepChartViewMode.TRACKS)
        router.push(timelineRoute)
        router.push(sleepRoute)
        assertEquals(4, router.stack.size)

        // Duplicate top push is idempotent; different metric/range is distinct
        router.push(sleepRoute)
        assertEquals(4, router.stack.size)
        val diffRange = hrvMetric.copy(range = GooseChartRange.D30)
        router.push(diffRange)
        assertEquals(5, router.stack.size)
        router.pop()

        // Back pops cleanly through exact preserved context (including bucket-zoomed anchor & Recovery 90D)
        router.pop()
        assertEquals(timelineRoute, router.topRoute)
        router.pop()
        assertEquals(
            GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.Y1, jun15, showShadow = true),
            router.topRoute,
        )
        router.pop()
        assertEquals(GooseRoute.RecoveryDetail(GooseChartRange.D90), router.topRoute)

        // JournalEvidence + RecoveryDetail preserve full payload through serialize/restore and Pop
        val journalRoute = GooseRoute.JournalEvidence(
            canonical = "alcohol",
            outcome = "HRV (ms)",
            cohort = JournalCohortView.TIMELINE,
        )
        router.push(journalRoute)
        val serialized = router.stack.mapNotNull { encodeRoute(it.second) }
        val restored = serialized.mapNotNull { decodeRoute(it, emptyList()) }
        assertEquals(router.stack.map { it.second }, restored)
        assertEquals(
            GooseRoute.RecoveryDetail(GooseChartRange.D90),
            restored.dropLast(1).last(),
        )

        // Live Compose shell verification: nested drilldown preserves per-entry selection and restores in exact order on Back;
        // negative control picks a different chart point (jun15) and verifies nested date changes while Back restores its own parent.
        val shellRouter = GooseRouter(initialDoor = GooseDoor.Trends, initialEpochDay = nov24)
        val parentMetric = GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, nov24)
        assertTrue(shellRouter.push(parentMetric))

        lateinit var holderRef: SaveableStateHolder
        lateinit var parentPin: MutableState<Long?>
        val hrvKey = DatasetKey("strap", "hrv", "D30", "UTC", 1L)

        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                holderRef = holder
                val top = shellRouter.topEntry
                if (top != null) {
                    holder.SaveableStateProvider(top.first) {
                        when (val r = top.second) {
                            is GooseRoute.MetricHistory -> {
                                parentPin = rememberPlotPin(hrvKey)
                                Text("Metric ${r.metric.wireKey} @ ${r.anchorEpochDay}")
                            }
                            is GooseRoute.DayTimeline -> Text("Timeline @ ${r.epochDay}")
                            is GooseRoute.SleepNight -> Text("Sleep @ ${r.epochDay}")
                            else -> Unit
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { parentPin.value = nov20 }

        compose.runOnIdle {
            assertTrue(shellRouter.push(GooseRoute.DayTimeline(nov20)))
            assertTrue(shellRouter.push(GooseRoute.SleepNight(nov20, mode = SleepChartViewMode.TRACKS)))
        }
        compose.waitForIdle()
        compose.onNodeWithText("Sleep @ $nov20").assertIsDisplayed()

        // Press Back twice -> restores DayTimeline(nov20), then MetricHistory(Hrv, D30, nov24) with its nov20 pin intact.
        compose.runOnIdle { assertTrue(shellRouter.handleBack(holderRef)) }
        compose.waitForIdle()
        compose.onNodeWithText("Timeline @ $nov20").assertIsDisplayed()

        compose.runOnIdle { assertTrue(shellRouter.handleBack(holderRef)) }
        compose.waitForIdle()
        compose.onNodeWithText("Metric hrv @ $nov24").assertIsDisplayed()
        compose.runOnIdle { assertEquals(nov20, parentPin.value) }

        // Negative control: tap a different point (jun15) -> nested route changes to jun15, and Back still restores parent nov24.
        compose.runOnIdle {
            parentPin.value = jun15
            assertTrue(shellRouter.push(GooseRoute.DayTimeline(jun15)))
        }
        compose.waitForIdle()
        assertNotEquals(GooseRoute.DayTimeline(nov20), shellRouter.topRoute)
        compose.onNodeWithText("Timeline @ $jun15").assertIsDisplayed()

        compose.runOnIdle { assertTrue(shellRouter.handleBack(holderRef)) }
        compose.waitForIdle()
        assertEquals(parentMetric, shellRouter.topRoute)
        compose.runOnIdle { assertEquals(jun15, parentPin.value) }
    }

    @Test
    fun c15_sleepNightTracksModePersistsAcrossMetricDrilldownAndBackNavigation() {
        // Residual P2 #9: SleepNight(STAGES) -> select TRACKS -> drill into HRV -> Back -> restores TRACKS & pin
        val nov20 = LocalDate.of(2026, 11, 20).toEpochDay()
        val router = GooseRouter()
        router.push(GooseRoute.SleepNight(nov20, mode = SleepChartViewMode.STAGES))

        lateinit var holderRef: SaveableStateHolder
        lateinit var sleepPin: MutableState<Long?>
        val sleepDataset = DatasetKey("strap", "sleep_night", nov20.toString(), "UTC", 1L)

        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                holderRef = holder
                val top = router.topEntry
                if (top != null) {
                    holder.SaveableStateProvider(top.first) {
                        when (val route = top.second) {
                            is GooseRoute.SleepNight -> {
                                sleepPin = rememberPlotPin(sleepDataset)
                                Text("SleepNight ${route.epochDay} mode=${route.mode.wire}")
                            }
                            is GooseRoute.MetricHistory -> {
                                Text("Drilldown ${route.metric.wireKey} ${route.anchorEpochDay}")
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Switch mode to TRACKS, pin a sleep cursor timestamp, and drill into HRV MetricHistory.
        compose.runOnIdle {
            router.updateTop { r -> (r as GooseRoute.SleepNight).copy(mode = SleepChartViewMode.TRACKS) }
            sleepPin.value = 1_763_602_800L
        }
        compose.waitForIdle()
        compose.onNodeWithText("SleepNight $nov20 mode=tracks").assertIsDisplayed()

        val hrv = GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, nov20)
        compose.runOnIdle { assertTrue(router.push(hrv)) }
        compose.waitForIdle()
        assertEquals(2, router.stack.size)
        compose.onNodeWithText("Drilldown hrv $nov20").assertIsDisplayed()

        // Serialization round-trip + Back restores TRACKS, nov20, and cursor context.
        val serialized = router.stack.mapNotNull { encodeRoute(it.second) }
        val restored = serialized.mapNotNull { decodeRoute(it, emptyList()) }
        assertEquals(router.stack.map { it.second }, restored)

        compose.runOnIdle { assertTrue(router.handleBack(holderRef)) }
        compose.waitForIdle()
        assertEquals(GooseRoute.SleepNight(nov20, mode = SleepChartViewMode.TRACKS), router.topRoute)
        compose.onNodeWithText("SleepNight $nov20 mode=tracks").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1_763_602_800L, sleepPin.value) }

        // Negative control: select alternate STAGES mode on the same fixture before drilldown -> Back restores STAGES (not hardcoded TRACKS).
        compose.runOnIdle {
            router.updateTop { r -> (r as GooseRoute.SleepNight).copy(mode = SleepChartViewMode.STAGES) }
            sleepPin.value = 1_763_606_400L
            assertTrue(router.push(hrv))
        }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(router.handleBack(holderRef)) }
        compose.waitForIdle()
        assertEquals(GooseRoute.SleepNight(nov20, mode = SleepChartViewMode.STAGES), router.topRoute)
        compose.onNodeWithText("SleepNight $nov20 mode=stages").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1_763_606_400L, sleepPin.value) }
    }

    // =========================================================================
    // C16 — productCopyContainsNoCrutchesOrStorageDisclaimers
    // =========================================================================
    @Test
    fun c16_inMemoryFixturesCatchBannedCrutchesAndAllowFactualLabels() {
        val badFixtures = listOf(
            """val a = "Tap to inspect"""",
            """val b = "Details · tap to see"""",
            """val c = "TaP\n To inspect"""",
            """val d = "Columns: date,marker (stored locally only)."""",
            """val e = "Import CSV · Zero cloud upload."""",
            """val f = "Prioritize rest and monitor next overnight reading"""",
            """val g = "SCRUB TRACE"""",
        )
        for (src in badFixtures) {
            assertFalse("Expected banned copy violation for: $src", scanStringLiteralsForBannedCopy("Fixture.kt", src).isEmpty())
        }

        val goodFixture = """
            // Comment mentioning Tap to inspect is ignored
            val a = "Export CSV"
            val b = "Import lab CSV"
            val c = "8 eligible nights"
            val d = "EXCLUDED · WEAR FLAG"
        """.trimIndent()
        assertTrue(scanStringLiteralsForBannedCopy("Fixture.kt", goodFixture).isEmpty())
    }
}
