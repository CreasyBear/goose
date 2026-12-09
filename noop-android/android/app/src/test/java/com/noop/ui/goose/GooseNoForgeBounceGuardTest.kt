package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseDrilldownRouter
import com.noop.ui.GooseNavEvent
import com.noop.ui.JournalCohortView
import com.noop.ui.NativeGooseDestination
import com.noop.ui.SleepChartViewMode
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/**
 * Static & behavioral regression guard (`C15`, `C16`):
 * - `C15`: Pure native drilldown route reducer preserves context & back history with zero Forge/Classic/Utility escape.
 * - `C16`: Lexical string-literal scanner enforces ZERO instruction crutches, excuses, preachy prose, or storage disclaimers.
 */
class GooseNoForgeBounceGuardTest {

    private fun locateGooseDir(): File {
        val candidateDirs = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        val gooseDir = candidateDirs.firstOrNull { it.isDirectory }
        assertNotNull("Unable to locate com/noop/ui/goose directory", gooseDir)
        return gooseDir!!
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
        val gooseDir = locateGooseDir()
        val forbiddenTokens = listOf(
            "ForgeTheme",
            "ForgeChargeBreakdown",
            "ForgeTodayTimeline",
            "ForgeDashboards",
            "HostedClassicSubpage",
            "ScoringGuideScreen",
            "com.noop.ui.forge",
            "switchToLegacyForge",
        )

        val violations = mutableListOf<String>()
        gooseDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val text = file.readText(Charsets.UTF_8)
                text.lines().forEachIndexed { idx, line ->
                    forbiddenTokens.forEach { token ->
                        if (line.contains(token)) {
                            violations += "${file.name}:${idx + 1} contains forbidden bounce token '$token': ${line.trim()}"
                        }
                    }
                }
                violations += scanStringLiteralsForBannedCopy(file.name, text)
            }

        assertTrue(
            "Core-6 Forge/Classic bounce or banned copy violations found:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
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
        var stack = listOf<GooseDrilldownRoute>()
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D14)))
        stack = GooseDrilldownRouter.navigate(
            stack,
            GooseNavEvent.UpdateTop { r -> (r as GooseDrilldownRoute.RecoveryDetail).copy(range = GooseChartRange.D90) },
        )
        val hrvMetric = GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.ALL, nov24)
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(hrvMetric))
        // Bucket zoom + shadow toggle updates the MetricHistory stack entry in place
        stack = GooseDrilldownRouter.navigate(
            stack,
            GooseNavEvent.UpdateTop { r ->
                (r as GooseDrilldownRoute.MetricHistory).copy(
                    range = GooseChartRange.Y1,
                    anchorEpochDay = jun15,
                    showShadow = true,
                )
            },
        )
        val timelineRoute = GooseDrilldownRoute.DayTimeline(nov20, "heartRate")
        val sleepRoute = GooseDrilldownRoute.SleepNight(nov20, mode = SleepChartViewMode.TRACKS)
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(timelineRoute))
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(sleepRoute))
        assertEquals(4, stack.size)

        // Duplicate top push is idempotent; different metric/range is distinct
        assertEquals(4, GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(sleepRoute)).size)
        val diffRange = hrvMetric.copy(range = GooseChartRange.D30)
        assertEquals(5, GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(diffRange)).size)

        // Back pops cleanly through exact preserved context (including bucket-zoomed anchor & Recovery 90D)
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Pop)
        assertEquals(timelineRoute, stack.last())
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Pop)
        assertEquals(
            GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.Y1, jun15, showShadow = true),
            stack.last(),
        )
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Pop)
        assertEquals(GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D90), stack.last())

        // JournalEvidence + RecoveryDetail preserve full payload through serialize/restore and Pop
        val journalRoute = GooseDrilldownRoute.JournalEvidence(
            canonical = "alcohol",
            outcome = "HRV (ms)",
            cohort = JournalCohortView.TIMELINE,
        )
        val withJournal = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(journalRoute))
        val serialized = GooseDrilldownRouter.serializeStack(withJournal)
        val restored = GooseDrilldownRouter.deserializeStack(serialized)
        assertEquals(withJournal, restored)
        assertEquals(
            GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D90),
            GooseDrilldownRouter.navigate(restored, GooseNavEvent.Pop).last(),
        )

        // Exhaustive native resolution for every MetricKey & deep-dive route
        for (m in GooseMetricKey.entries) {
            val dest = GooseDrilldownRouter.resolveNativeDestination(GooseDrilldownRoute.MetricHistory(m, GooseChartRange.D30, nov24))
            assertEquals(NativeGooseDestination.METRIC_DRILLDOWN, dest)
        }
        assertEquals(NativeGooseDestination.RECOVERY_DETAIL, GooseDrilldownRouter.resolveNativeDestination(GooseDrilldownRoute.RecoveryDetail()))
        assertEquals(NativeGooseDestination.SLEEP_DETAIL, GooseDrilldownRouter.resolveNativeDestination(sleepRoute))
        assertEquals(NativeGooseDestination.DAY_TIMELINE, GooseDrilldownRouter.resolveNativeDestination(timelineRoute))
        assertEquals(NativeGooseDestination.JOURNAL_IMPACT_DETAIL, GooseDrilldownRouter.resolveNativeDestination(journalRoute))

        // Production GooseDrilldownRouter source contains zero Utility/Forge escape AND is wired directly into GooseRoot
        val gooseDir = locateGooseDir()
        val routerFile = File(gooseDir.parentFile, "GooseDrilldownRouter.kt")
        assertTrue(scanDeepDiveDispatchForEscape(routerFile.readText(Charsets.UTF_8)).isEmpty())
        val rootText = File(gooseDir.parentFile, "GooseRoot.kt").readText(Charsets.UTF_8)
        assertTrue("GooseRoot must use production GooseDrilldownRouter", rootText.contains("GooseDrilldownRouter."))
        assertTrue("GooseRoot must use production GooseDrilldownRoute", rootText.contains("GooseDrilldownRoute."))
        assertTrue("GooseRoot must preserve per-entry state via rememberSaveableStateHolder", rootText.contains("rememberSaveableStateHolder"))

        // Mutated dispatch routing SleepNight through Utility is rejected
        val mutatedDispatch = """
            when (route) {
                is GooseDrilldownRoute.SleepNight -> GooseRoute.Utility(SmartAlarm)
            }
        """.trimIndent()
        assertFalse(scanDeepDiveDispatchForEscape(mutatedDispatch).isEmpty())
    }

    @Test
    fun c15_sleepNightTracksModePersistsAcrossMetricDrilldownAndBackNavigation() {
        // Residual P2 #9: SleepNight(STAGES) -> select TRACKS -> drill into HRV -> Back -> restores TRACKS
        val nov20 = LocalDate.of(2026, 11, 20).toEpochDay()
        var stack = listOf<GooseDrilldownRoute>()
        stack = GooseDrilldownRouter.navigate(
            stack,
            GooseNavEvent.Push(GooseDrilldownRoute.SleepNight(nov20, mode = SleepChartViewMode.STAGES)),
        )
        stack = GooseDrilldownRouter.navigate(
            stack,
            GooseNavEvent.UpdateTop { r ->
                (r as GooseDrilldownRoute.SleepNight).copy(mode = SleepChartViewMode.TRACKS)
            },
        )
        assertEquals(
            GooseDrilldownRoute.SleepNight(nov20, mode = SleepChartViewMode.TRACKS),
            stack.last(),
        )

        // Drill into HRV metric history from SleepNight
        val hrv = GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, nov20)
        stack = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(hrv))
        assertEquals(2, stack.size)

        // Round-trip through route serialization (rotation / process recreation) and pop Back
        val restored = GooseDrilldownRouter.deserializeStack(GooseDrilldownRouter.serializeStack(stack))
        assertEquals(stack, restored)
        val afterBack = GooseDrilldownRouter.navigate(restored, GooseNavEvent.Pop)
        assertEquals(1, afterBack.size)
        val sleepTop = afterBack.last() as GooseDrilldownRoute.SleepNight
        assertEquals(nov20, sleepTop.epochDay)
        assertEquals(SleepChartViewMode.TRACKS, sleepTop.mode)

        // Verify live GooseRoot & GooseSleepScrubber wiring (never ignored / plain remember)
        val gooseDir = locateGooseDir()
        val rootText = File(gooseDir.parentFile, "GooseRoot.kt").readText(Charsets.UTF_8)
        assertTrue("GooseRoot must wire target.mode into GooseSleepScreen", rootText.contains("initialViewMode = target.mode"))
        assertTrue("GooseRoot must update SleepNight.mode on toggle", rootText.contains("(prev as? GooseDrilldownRoute.SleepNight)?.copy(mode = newMode)"))
        val scrubberText = File(requireNotNull(gooseDir.parentFile), "sleep/SleepNightPage.kt").readText(Charsets.UTF_8)
        assertTrue("SleepNightPage must use rememberSaveable for viewMode", scrubberText.contains("rememberSaveable"))
        assertTrue("SleepNightPage must invoke onViewModeChanged", scrubberText.contains("onViewModeChanged("))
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
