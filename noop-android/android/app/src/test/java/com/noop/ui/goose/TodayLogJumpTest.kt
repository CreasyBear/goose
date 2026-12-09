package com.noop.ui.goose


import com.noop.ui.today.GooseTodayScreen
import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ui.AppViewModel
import com.noop.ui.ShadowEmptyCoreDb
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** The whole Today screen, scrolled to its due dose; Log must not move the list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [ShadowEmptyCoreDb::class], qualifiers = "en-rUS-w360dp-h480dp-mdpi")
class TodayLogJumpTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    @Test fun logOnADueDoseKeepsTheScrollPosition() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        val today = com.noop.ui.logicalDayNow()
        val biohackStore = com.noop.biohack.BiohackStoreProvider.get(host)
        biohackStore.upsertSchedule(
            com.noop.biohack.pk.DoseSchedule(
                id = "sched_stream", compoundId = "creatine_monohydrate",
                startEpochSec = today.minusDays(14).atTime(6, 0).atZone(java.time.ZoneId.systemDefault()).toEpochSecond(),
                active = true,
                steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.G), 24.0, 365, "5 g daily")),
                route = com.noop.biohack.pk.Route.ORAL,
            ),
        )
        biohackStore.upsertSchedule(
            com.noop.biohack.pk.DoseSchedule(
                id = "sched_t", compoundId = "tirzepatide_sc",
                startEpochSec = today.minusDays(14).atTime(8, 0).atZone(java.time.ZoneId.systemDefault()).toEpochSecond(),
                active = true,
                steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.MG), 168.0, 56, "5 mg weekly")),
                route = com.noop.biohack.pk.Route.SUBCUTANEOUS,
            ),
        )
        lateinit var state: androidx.compose.foundation.lazy.LazyListState
        ui.setContent {
            GooseTheme {
                state = rememberLazyListState()
                GooseTodayScreen(
                    selectedDate = today, viewModel = vm, listState = state,
                    onOpenSleep = {}, onOpenRecovery = {}, onOpenStrain = {}, onOpenTimeline = {}, onOpenTelemetryGrid = {},
                    onOpenJournal = {}, onOpenHealthMonitor = {}, onOpenLiveWorkout = {}, onStartActivity = {}, onOpenStrapHub = {},
                )
            }
        }
        // Wait for the async snapshot load (signaled when the Hero pending stream item renders) before scrolling.
        val loadDeadline = System.currentTimeMillis() + 15_000L
        while (
            ui.onAllNodesWithText("Creatine", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty() &&
            System.currentTimeMillis() < loadDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ui.waitForIdle()
            Thread.sleep(20)
        }
        // Scroll down so the due row is on screen, then log it from its own Log button.
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Tirzepatide", substring = true, ignoreCase = true))
        ui.waitForIdle()
        val before = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        assertTrue("scrolled", before.first > 0 || before.second > 0)
        val dueRow = ui.onAllNodesWithText("Tirzepatide", substring = true, ignoreCase = true).onFirst().fetchSemanticsNode().boundsInRoot
        val log = ui.onAllNodesWithText("Log").fetchSemanticsNodes()
            .indexOfFirst { it.boundsInRoot.top <= dueRow.bottom && it.boundsInRoot.bottom >= dueRow.top }
        assertTrue("Log button in the due row", log >= 0)
        ui.onAllNodesWithText("Log")[log].performClick()
        // Wait for DB write & UI reload without calling performScrollToNode/waitUntil re-entrantly against IO resumes.
        val reloadDeadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < reloadDeadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ui.waitForIdle()
            val rowBounds = ui.onAllNodesWithText("Tirzepatide", substring = true, ignoreCase = true).onFirst().fetchSemanticsNode().boundsInRoot
            val hasRowLog = ui.onAllNodesWithText("Log").fetchSemanticsNodes()
                .any { it.boundsInRoot.top <= rowBounds.bottom && it.boundsInRoot.bottom >= rowBounds.top }
            if (!hasRowLog) break
            Thread.sleep(20)
        }
        val finalRowBounds = ui.onAllNodesWithText("Tirzepatide", substring = true, ignoreCase = true).onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Due row replaced after logging",
            ui.onAllNodesWithText("Log").fetchSemanticsNodes()
                .none { it.boundsInRoot.top <= finalRowBounds.bottom && it.boundsInRoot.bottom >= finalRowBounds.top },
        )
        ui.mainClock.advanceTimeBy(3_000)
        assertEquals(before, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset)
    }
}
