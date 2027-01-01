package com.noop.ui.goose

import org.junit.Before
import org.junit.After
import com.noop.biohack.FakeCoreBiohackSeam
import java.util.TimeZone
import java.time.Instant
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.createDoseEventForSpec
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreGoose
import org.json.JSONArray
import org.json.JSONObject
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollToIndexAction
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/**
 * Journal, Doses, as the screen draws it: the dose of the day, the way back, a day that could not be read, and the clock.
 *
 * The clock and the zone are both pinned. This test used to read the host's: it logged a dose "an hour ago" and asked
 * for the clearance row, which is empty for a dose that has not been on board long enough — so it failed every morning
 * until about 10:00 local and passed every afternoon (Gate 1, the disclosed wall-clock flake). Pinned at 15:00 UTC on a
 * fixed date it gives the same answer at any hour, in any zone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class SubstancesDayPageTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val hostZone = TimeZone.getDefault()

    /** 2026-03-10T15:00Z, which is 15:00 in the pinned zone: mid-afternoon, well inside the biological day. */
    private val pinnedNow: Instant = Instant.parse("2026-03-10T15:00:00Z")

    /**
     * Today's Core answer for the day (`goose.todayCore`), as the native core would give it: 41.6 mg of caffeine on board
     * at the 23:00 bedtime. The headline prints this number, the one Today's dial prints; every other op has no answer.
     */
    private fun todayCoreAnswer(): String = JSONObject()
        .put("dayIso", "2026-03-10")
        .put("windowStartEpochSec", Instant.parse("2026-03-10T04:00:00Z").epochSecond)
        .put("windowEndEpochSec", Instant.parse("2026-03-11T04:00:00Z").epochSecond)
        .put("nowEpochSec", pinnedNow.epochSecond)
        .put("bedtimeEpochSec", Instant.parse("2026-03-10T23:00:00Z").epochSecond)
        .put("channels", JSONArray())
        .put("milestones", JSONArray())
        .put("caffeineActiveNowMg", 80.0)
        .put("caffeineAtBedtimeMg", 41.6)
        .put("momentumStreakDays", 0).put("momentumMetToday", false).put("momentumMetLast7", 0)
        .put("dueCheckIns", JSONArray())
        .put("twinLevel", 1).put("twinLifetimeXp", 0L).put("twinUnlockedGearMask", 0L)
        .put("landmarkTiers", JSONArray())
        .toString()

    @Before fun pinTheClockAndTheZone() {
        com.noop.biohack.FakeCoreBiohackSeam.install()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        sessionClock.pin(pinnedNow)
        CoreGoose.callSeam = { op, _ -> if (op == CoreGoose.TODAY_CORE) todayCoreAnswer() else null }
    }

    @After fun restoreTheClockAndTheZone() {
        CoreGoose.callSeam = null
        com.noop.core.CoreBiohack.callSeam = null
        TimeZone.setDefault(hostZone)
    }

    /**
     * The Core's `biohack.snapshot24h` answer for the one caffeine dose: a river over the day (95 mg an hour before the
     * pinned instant, decaying with caffeine's five-hour half-life) and its level now. The Doses day draws its curves
     * from this river; with no Core in the host JVM the page has no curve at all, so the chart card could not open on a
     * `7 d` plot (gate 2's triage: `Today` was selected). Every other `biohack.*` op has no answer.
     */
    private fun snapshot24hAnswer(doseAt: Long): String {
        val start = Instant.parse("2026-03-10T04:00:00Z").epochSecond
        val end = start + 86_400L
        val n = 97
        fun level(t: Long) = if (t < doseAt) 0f else (95.0 * Math.pow(0.5, (t - doseAt) / 18_000.0)).toFloat()
        val central = FloatArray(n) { level(start + it * (end - start) / (n - 1)) }
        val samples = com.noop.core.Float32Base64.encode(central)
        return JSONObject()
            .put("riverStartEpochSec", start).put("riverEndEpochSec", end).put("sampleCount", n)
            .put("nowEpochSec", pinnedNow.epochSecond).put("onBoardMassTotalMg", level(pinnedNow.epochSecond).toDouble())
            .put("rivers", JSONArray().put(JSONObject()
                .put("compoundId", ClinicalCatalog.CAFFEINE.id).put("slot", 0).put("peakCanonical", central.max().toDouble())
                .put("centralSamples", samples).put("totalSamples", samples)))
            .put("onBoard", JSONArray().put(JSONObject()
                .put("compoundId", ClinicalCatalog.CAFFEINE.id).put("displayUnitLabel", "mg")
                .put("activeNowCanonical", level(pinnedNow.epochSecond).toDouble())))
            .put("forecasts", JSONArray()).put("overlaps", JSONArray()).put("dueCheckIns", JSONArray())
            .toString()
    }

    /** One dose of caffeine an hour before the pinned instant, in the store and in the core's answer. */
    private fun logCaffeine(id: String, mg: Double) {
        val dose = createDoseEventForSpec(
            id = id, spec = ClinicalCatalog.CAFFEINE, quantity = DoseQuantity(mg, DoseUnit.MG), takenAtEpochSec = pinnedNow.epochSecond - 3_600,
        )
        BiohackStoreProvider.openOrShut(ApplicationProvider.getApplicationContext<Application>()).logDose(dose)
        com.noop.core.CoreBiohack.callSeam = { op, args ->
            if (op == com.noop.core.CoreBiohack.SNAPSHOT_24H) snapshot24hAnswer(dose.takenAtEpochSec) else FakeCoreBiohackSeam.dispatch(op, args)
        }
    }

    private fun waitForTheDay() = compose.waitUntil(15_000) {
        compose.onAllNodesWithTag("doses.bodyResponse").fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodes(hasText("Nothing is on board.")).fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodes(hasText("Try again")).fetchSemanticsNodes().isNotEmpty()
    }

    /** DOSES-052, 053: the dose of the day is listed with its amount and its time, and a tap opens that dose. */
    @Test fun theDayListsItsDoseAndATapOpensIt() {
        val today = sessionClock.capture(ZoneId.systemDefault()).logicalDay
        assertEquals(LocalDate.of(2026, 3, 10), today)
        logCaffeine("day-caffeine", 95.0)
        var opened: Pair<String, Long>? = null
        compose.setContent {
            GooseTheme { SubstancesScreen(selectedDate = today, asTab = true, onBack = {}, onOpenDoseDetail = { id, day -> opened = id to day }) }
        }
        waitForTheDay()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Taken"))
        compose.onNodeWithTag("doses.taken.day-caffeine").performClick()
        assertEquals("day-caffeine" to today.toEpochDay(), opened)
    }

    /** Journal's tab has no way back. The same page over another one has. */
    @Test fun onlyAPushedPageHasAWayBack() {
        val today = sessionClock.capture(ZoneId.systemDefault()).logicalDay
        var asTab by mutableStateOf(true)
        compose.setContent { GooseTheme { SubstancesScreen(selectedDate = today, asTab = asTab, onBack = {}) } }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Back").assertCountEquals(0)
        asTab = false
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Back").assertCountEquals(1)
    }

    /** DOSES-051: a day that could not be read is never an empty one. */
    @Test fun aDayThatCannotBeReadSaysSo() {
        val today = sessionClock.capture(ZoneId.systemDefault()).logicalDay
        CoreGoose.callSeam = { _, _ -> null }
        com.noop.core.CoreBiohack.callSeam = { op, args ->
            if (op == com.noop.core.CoreBiohack.SNAPSHOT_24H) error("no answer") else FakeCoreBiohackSeam.dispatch(op, args)
        }
        compose.setContent { GooseTheme { SubstancesScreen(selectedDate = today, asTab = true, onBack = {}) } }
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Try again")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("No doses today")).assertCountEquals(0)
        compose.onAllNodes(hasText("Nothing is on board.")).assertCountEquals(0)
    }

    /** DOSES-095: 14:00 in the pinned zone, whatever the phone's clock is set to. */
    @Test fun withThePhoneOnTwelveHourDosesClocksStay24Hour() {
        val today = sessionClock.capture(ZoneId.systemDefault()).logicalDay
        val app = ApplicationProvider.getApplicationContext<Application>()
        android.provider.Settings.System.putString(app.contentResolver, android.provider.Settings.System.TIME_12_24, "12")
        assertEquals("the phone is on the 12-hour clock", false, android.text.format.DateFormat.is24HourFormat(app))
        logCaffeine("clock-caffeine", 70.0)
        compose.setContent { GooseTheme { SubstancesScreen(selectedDate = today, asTab = true, onBack = {}) } }
        waitForTheDay()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Taken"))
        assertTrue("the row's time reads 14:00", compose.onAllNodes(hasText("14:00", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodes(hasText("2:00\u00A0PM", substring = true), useUnmergedTree = true).assertCountEquals(0)
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
