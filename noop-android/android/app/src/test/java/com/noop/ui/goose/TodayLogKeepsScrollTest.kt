package com.noop.ui.goose


import com.noop.ui.biohack.GoosePkActivityRowModel
import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.biohack.PkPendingScheduleItem
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.noop.ui.today.renderTodayDayActivities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class TodayLogKeepsScrollTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    private val due = PkPendingScheduleItem(
        "s", "slot", "tirzepatide", "Tirzepatide",
        com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.entries.first { it.symbol == "mg" }),
        300, 0, "", true, com.noop.biohack.pk.Route.SUBCUTANEOUS,
        com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE, 120.0,
    )
    private fun dose(id: String, at: Long) = GoosePkActivityRowModel(id, "caffeine", at, "Coffee · 80 mg", "", "")

    @Test fun loggingADueDoseDoesNotMoveTheList() {
        val doses = mutableStateOf(listOf(dose("caf", 900)))
        val pending = mutableStateOf(listOf(due))
        lateinit var state: androidx.compose.foundation.lazy.LazyListState
        ui.mainClock.autoAdvance = false
        ui.setContent {
            GooseTheme {
                state = rememberLazyListState()
                LazyColumn(Modifier.fillMaxSize(), state = state) {
                    repeat(6) { i -> item(key = "pad$i") { Box(Modifier.fillMaxWidth().height(160.dp)) } }
                    renderTodayDayActivities(
                        isToday = true, dayWorkouts = emptyList(), todayPkActivities = doses.value,
                        pendingSchedules = pending.value, sleepMinutes = 480.0, onStartActivity = {}, onAddPastActivity = {},
                        onOpenWorkout = {}, onOpenDose = {}, onConfirmScheduleItem = {}, onConfirmScheduleStack = {},
                    )
                    repeat(8) { i -> item(key = "tail$i") { Box(Modifier.fillMaxWidth().height(160.dp)) } }
                }
            }
        }
        ui.mainClock.advanceTimeBy(100)
        ui.runOnIdle { kotlinx.coroutines.runBlocking { state.scrollToItem(8, 20) } }
        ui.mainClock.advanceTimeBy(100)
        val before = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        // Log: the due row leaves, a logged row arrives in time order (before the 900 s coffee).
        ui.runOnIdle { Snapshot.withMutableSnapshot { pending.value = emptyList(); doses.value = listOf(dose("tz", 300), dose("caf", 900)) } }
        ui.mainClock.advanceTimeBy(1_500)
        assertEquals(before, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset)
        ui.mainClock.autoAdvance = true
    }
}
