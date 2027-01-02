package com.noop.ui.biohack

import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.domain.logicalDayNow
import com.noop.ui.presenter.GooseActiveFocus
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalPresenter
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * DOSES-053: dose detail loads the dose that was tapped. Edit and Delete act on the loaded dose, so a highlighted
 * compound must never swap in another one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class DoseDetailTappedDoseTest {
    private lateinit var app: NoopApplication
    private val router = GooseRouter()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as NoopApplication
        GooseActiveFocus.bind(router)
    }

    @After fun tearDown() {
        GooseActiveFocus.unbind(router)
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) admission.exitSampleMode()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    @Test
    fun theTappedDoseOpensWhileAnotherCompoundIsHighlighted() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.systemDefault()
        val day = logicalDayNow(zone)
        admission.enterSampleMode(day)
        fun log(id: String, name: String, hour: Int) = requireNotNull(
            admission.logSampleDose(id, name, 100.0, day.atTime(hour, 0).atZone(zone).toEpochSecond()),
        ).id
        val tapped = log("l_theanine", "L-Theanine", 9)
        log("caffeine", "Caffeine", 10)
        GooseActiveFocus.focusCompound("caffeine", GooseDoor.Journal)
        assertEquals("caffeine", GooseActiveFocus.state.value.focusedCompoundId)

        val detail = JournalPresenter.loadDoseDetail(app, tapped, day, zone, revision = 0)
        assertEquals(tapped, detail.snapshot?.dose?.id)
        assertEquals("l_theanine", detail.snapshot?.compound?.id)
    }
}
