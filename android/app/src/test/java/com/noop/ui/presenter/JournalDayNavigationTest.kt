package com.noop.ui.presenter

import android.app.Application
import androidx.compose.runtime.saveable.SaverScope
import com.noop.domain.logicalDayNow
import com.noop.ui.decodeExternalRoute
import com.noop.ui.dockDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class JournalDayNavigationTest {
    @Test
    fun foodLinksRequireARealDateWhenSupplied() {
        val undated = "food_energy\u001fLOG"
        assertEquals(GooseDockDestination.journal(JournalSegment.Food), decodeExternalRoute(undated)?.dockDestination())
        for (child in FoodChild.entries) {
            val prefix = "food_energy\u001f${child.name}\u001f"
            val dated = GooseRoute.FoodEnergy(LogicalDay("2028-02-29"), child)
            assertEquals(dated, decodeExternalRoute(prefix + "2028-02-29"))
            assertEquals(prefix + "2028-02-29", encodeRoute(dated))
            for (badDay in listOf("extra", "", "2026-02-29", "2026-13-01", "2026-02-01\u001fextra")) {
                assertNull(decodeExternalRoute(prefix + badDay))
            }
        }
    }

    @Test
    fun savedSegmentDaysCannotOverrideTheSelectionOnCaptureOrBack() {
        val today = logicalDayNow()
        val selected = today.minusDays(2)
        val router = GooseRouter(initialDoor = GooseDoor.Journal, initialEpochDay = today.toEpochDay())
        // A prior visit to each segment reported a different day.
        router.journalActiveDays = JournalActiveDays(doses = today.toEpochDay(), food = today.minusDays(1).toEpochDay())
        router.selectDate(selected)
        router.selectJournalSegment(JournalSegment.Food)
        router.push(GooseRoute.FoodEnergy(LogicalDay(selected.toString()), FoodChild.ENERGY))
        val saver = GooseRouter.saver { emptyList() }
        val scope = object : SaverScope { override fun canBeSaved(value: Any) = true }
        val restored = checkNotNull(saver.restore(checkNotNull(with(saver) { scope.save(router) })))
        assertTrue(restored.topRoute is GooseRoute.FoodEnergy)
        assertTrue(restored.handleBack())
        assertEquals(JournalSegment.Food, restored.journalSegment)
        assertEquals(selected, restored.selectedDate)
        assertEquals(selected.toEpochDay(), restored.dockEpochDay)
        restored.openDockCapture()
        assertEquals(GooseModal.Capture(CaptureMode.Food, selected.toEpochDay()), restored.modal)
        assertTrue(restored.handleBack())
        assertNull(restored.modal)
        restored.selectJournalSegment(JournalSegment.Doses)
        restored.openDockCapture()
        assertEquals(GooseModal.Capture(CaptureMode.Dose, selected.toEpochDay()), restored.modal)
        assertTrue(restored.handleBack())
        restored.selectDate(today)
        restored.selectJournalSegment(JournalSegment.Food)
        restored.openDockCapture()
        assertEquals(GooseModal.Capture(CaptureMode.Food, today.toEpochDay()), restored.modal)
    }
}
