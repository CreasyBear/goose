package com.noop.ui.goose

import android.annotation.SuppressLint
import androidx.compose.ui.test.hasTestTag
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.GooseNoticeBoard
import com.noop.ui.presenter.TodayUiModel
import com.noop.ui.today.GooseDueChoices
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.TodayDueLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import com.noop.ui.rememberTodayScreenSlots
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.rememberTodayPresenter
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** The whole of Today, scrolled under its due card. A dose that is taken there, in Journal or in a notice must not move the page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w360dp-h480dp-mdpi")
class TodayLogJumpTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()
    @get:Rule val viewModels = com.noop.ui.ViewModelStoreRule()

    // Lint cannot resolve app types from unit-test sources, so it reads this remember as returning Unit (a false positive).
    @SuppressLint("RememberReturnType")
    @Test fun logOnADueDoseKeepsTheScrollPosition() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        val store = viewModels.newStore()
        val vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        val today = com.noop.domain.logicalDayNow()
        com.noop.biohack.FakeCoreBiohackSeam.install()
        val biohackStore = com.noop.biohack.BiohackStoreProvider.openOrShut(host)
        biohackStore.upsertSchedule(
            com.noop.biohack.pk.DoseSchedule(
                id = "sched_stream", compoundId = "creatine_monohydrate",
                startEpochSec = today.minusDays(14).atTime(4, 0).atZone(java.time.ZoneId.systemDefault()).toEpochSecond(),
                active = true,
                steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.G), 24.0, 365, "5 g daily")),
                route = com.noop.biohack.pk.Route.ORAL,
            ),
        )
        biohackStore.upsertSchedule(
            com.noop.biohack.pk.DoseSchedule(
                id = "sched_t", compoundId = "tirzepatide_sc",
                startEpochSec = today.minusDays(14).atTime(4, 10).atZone(java.time.ZoneId.systemDefault()).toEpochSecond(),
                active = true,
                steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.MG), 168.0, 56, "5 mg weekly")),
                route = com.noop.biohack.pk.Route.SUBCUTANEOUS,
            ),
        )
        lateinit var state: androidx.compose.foundation.lazy.LazyListState
        var model: TodayUiModel? = null
        val choices = GooseDueChoices(host, CoroutineScope(Dispatchers.Unconfined), GooseNoticeBoard()) {
            com.noop.data.TrendsAndPhysiologyStore.noteDataChanged()
        }
        ui.setContent {
            GooseTheme {
                state = rememberLazyListState()
                val router = androidx.compose.runtime.remember { GooseRouter() }
                val (shown, onEvent) = rememberTodayPresenter(
                    selectedDate = today, today = today, viewModel = vm, isSample = false, router = router, choices = choices,
                    push = {}, openDoses = {}, openFood = {}, openConcierge = {},
                )
                model = shown
                GooseTodayScreen(model = shown, listState = state, onEvent = onEvent, slots = rememberTodayScreenSlots(vm), choices = choices)
            }
        }
        fun due() = TodayDueLayout.due(model?.snapshot?.pendingSchedules.orEmpty(), emptyMap(), model?.nowEpochSec ?: 0L, choices.settled)
        fun pumpUntil(what: String, done: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 15_000L
            while (!done()) {
                assertTrue(what, System.currentTimeMillis() < deadline)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                ui.waitForIdle()
                Thread.sleep(20)
            }
        }
        pumpUntil("both doses are due") { due().size == 2 }
        ui.onNode(hasTestTag("today.due")).assertExists()

        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("today.vital.sleep"))
        ui.waitForIdle()
        val before = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        assertTrue("scrolled", before.first > 0 || before.second > 0)
        ui.runOnIdle { choices.take(due(), java.time.ZoneId.systemDefault()) }
        // The write, then the day is read again without them.
        pumpUntil("both are stored") { biohackStore.listAllDoses().size == 2 }
        pumpUntil("the day was read again") { model?.snapshot?.pendingSchedules.orEmpty().isEmpty() }
        ui.waitForIdle()
        assertEquals(before, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset)
        ui.onNode(hasTestTag("today.due")).assertDoesNotExist()
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
