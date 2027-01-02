package com.noop.ui.goose

import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.GooseChartRange
import com.noop.domain.logicalDayNow
import com.noop.ui.AppViewModel
import com.noop.ui.ArrivalTestApplication
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseRoot
import com.noop.ui.GooseShellEntry
import com.noop.ui.presenter.GooseActiveFocus
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise the shell's actual history bindings, including the distinction between stepping and visiting a row. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = ArrivalTestApplication::class, qualifiers = "en-rUS-w411dp-h857dp")
class MetricHistoryNavigationTest {
    init { Snapshot.sendApplyNotifications() }

    private val ui = createAndroidComposeRule<ComponentActivity>()
    private var sandbox: GooseSampleSandbox? = null
    private val session = object : ExternalResource() {
        override fun after() {
            runBlocking { sandbox?.exit() }
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(session).around(ui)

    private val router get() = checkNotNull(GooseActiveFocus.activeRouter)
    private val today by lazy { logicalDayNow() }
    private val page get() = ui.onNodeWithTag("screen.metricHistory")

    private fun open(anchor: LocalDate, parent: GooseRoute? = null): StateRestorationTester {
        val vm = ViewModelProvider(ui.activity)[AppViewModel::class.java]
        sandbox = vm.sampleSandbox
        runBlocking { vm.sampleSandbox.enter(today) }
        val bus = GooseDeepLinkBus(SavedStateHandle())
        val restoration = StateRestorationTester(ui)
        restoration.setContent { GooseRoot(vm, bus, entry = GooseShellEntry(sampleActive = true)) }
        ui.runOnIdle {
            if (parent != null) router.push(parent)
            router.push(GooseRoute.Health)
            router.push(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, anchor.toEpochDay()))
        }
        page.assertIsDisplayed()
        return restoration
    }

    private fun header(label: String) = ui.onNode(
        hasContentDescription(label) and hasAnyAncestor(hasTestTag("screen.metricHistory"))
    )

    private fun chooseWeek() {
        page.performScrollToNode(hasText("7 days"))
        ui.onNodeWithText("7 days").performClick().assertIsSelected()
    }

    @Test fun previousFollowsBackThroughHealthToToday() {
        open(today)
        val yesterday = today.minusDays(1)
        chooseWeek()
        page.performScrollToIndex(0)
        header("Previous day").performClick()
        ui.runOnIdle {
            assertEquals(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D7, yesterday.toEpochDay()), router.topRoute)
        }
        header("Back").performClick()
        ui.runOnIdle {
            assertEquals(GooseRoute.Health, router.topRoute)
            assertEquals(yesterday, router.pageDate(router.topEntry?.first))
            ui.activity.onBackPressedDispatcher.onBackPressed()
        }
        ui.runOnIdle {
            assertTrue(router.stack.isEmpty())
            assertEquals(GooseDoor.Today, router.door)
            assertEquals(yesterday, router.selectedDate)
        }
    }

    @Test fun nextFromRestoredHistoryChangesTheChoiceButPreservesAnchoredAncestors() {
        val anchor = today.minusDays(4)
        val recovery = GooseRoute.RecoveryDetail(anchorEpochDay = anchor.toEpochDay())
        val restoration = open(anchor, recovery)
        chooseWeek()
        restoration.emulateSavedInstanceStateRestore()
        page.performScrollToIndex(0)
        ui.runOnIdle {
            assertEquals(today, router.selectedDate)
            assertEquals(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D7, anchor.toEpochDay()), router.topRoute)
        }
        header("Next day").performClick()
        ui.runOnIdle {
            assertEquals(anchor.plusDays(1), router.selectedDate)
            assertEquals(anchor.plusDays(1), router.pageDate(router.topEntry?.first))
        }
        header("Back").performClick()
        ui.runOnIdle {
            assertEquals(listOf(recovery, GooseRoute.Health), router.stack.map { it.second })
            assertEquals(anchor, router.pageDate(router.topEntry?.first))
            assertEquals(anchor.plusDays(1), router.selectedDate)
        }
    }

    @Test fun datedReadingVisitsDayClockWithoutReplacingTheChoiceOrHistory() {
        val anchor = today.minusDays(3)
        open(anchor)
        // The sandbox is seeded through today, even when the history ends earlier.
        val fixture = checkNotNull(sandbox).fixture(today)
        val reading = checkNotNull(fixture.dayFor(anchor.minusDays(1)))
        val visit = reading.date
        val date = GooseFormatter.shortDate(visit, today)
        val value = GooseMetricKey.Hrv.formatValue(reading.hrv)
        val inHistory = hasAnyAncestor(hasTestTag("screen.metricHistory"))
        val ready = inHistory and hasText("30 recorded")
        val failed = inHistory and (hasContentDescription("Retry") or hasText("No reading"))
        ui.waitUntil(10_000) { ui.onAllNodes(ready or failed).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(ready).assertExists("Expected 30 measured HRV days through $anchor. ${page.printToString()}")
        val history = ui.runOnIdle { router.stack.toList() }
        // Highest and Lowest can repeat a date and value. Only a reading carries its source.
        page.performScrollToKey(visit.toEpochDay())
        val row = inHistory and hasClickAction() and hasText(date) and
            hasText("Sample data", substring = true) and hasText(value, substring = true)
        ui.onNode(row).assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(GooseRoute.DayTimeline(visit.toEpochDay()), router.topRoute)
            assertEquals(history, router.stack.dropLast(1))
            assertEquals(today, router.selectedDate)
        }
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        page.assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(history, router.stack.toList())
            assertEquals(today, router.selectedDate)
            assertEquals(anchor, router.pageDate(router.topEntry?.first))
        }
    }
}
