package com.noop.ui.goose

import com.noop.ui.biohack.*

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import java.time.Duration
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class SavedDoseCalendarActivity : ComponentActivity() {
    internal lateinit var calendar: MutableState<PkCalendarNavState>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val visit = rememberPkCalendarNavState(LocalDate.of(2026, 10, 25))
            SideEffect { calendar = visit }
            Text(visit.value.selectedDay.toString())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoseCalendarRecreationTest {
    @Test fun calendarDetailBackRestoresOrigin() {
        val controller = Robolectric.buildActivity(SavedDoseCalendarActivity::class.java).setup()
        val december = LocalDate.of(2026, 12, 3)
        val loop = shadowOf(Looper.getMainLooper())
        try {
            for (filter in listOf(null, emptySet(), setOf("caffeine"))) {
                loop.idleFor(Duration.ofMillis(100))
                val expected = PkCalendarNavState(YearMonth.from(december), december, filter)
                controller.get().calendar.value = expected
                loop.idleFor(Duration.ofMillis(100))
                controller.recreate()
                loop.idleFor(Duration.ofMillis(100))
                assertEquals(expected, controller.get().calendar.value)
            }
        } finally {
            controller.pause().stop().destroy()
            // Send pending global snapshot notifications and drain the main looper before Robolectric resets it:
            // a stranded AndroidUiDispatcher dispatch wedges Compose for later tests in this sandbox (D48-2).
            Snapshot.sendApplyNotifications()
            loop.idle()
        }
    }
}
