package com.noop.data

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.core.CoreRead
import com.noop.ui.twin.assemblePondUnlockInputsPure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The Pond's live strain series is on WHOOP's 0–21 Strain. The core's Effort series is the stored 0–100 Effort;
 * [GooseStoreGateway.pondStrainSeries] converts it once, and the Pond's rest rule
 * (`ActivityUnlockLedger.MAX_REST_HONORED_STRAIN = 8.0`) compares on 0–21.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PondStrainSeriesTest {

    private val date = LocalDate.of(2026, 12, 10)
    private val zone = ZoneOffset.UTC

    @Test
    fun `the stored Effort series reaches the Pond on the 0 to 21 scale`() {
        val stored = listOf(
            CoreRead.Point(date.minusDays(2).toString(), 30.0),
            CoreRead.Point(date.minusDays(1).toString(), 60.0, stepSource = "strap"),
            CoreRead.Point(date.toString(), 100.0),
        )
        val shown = GooseStoreGateway.pondStrainSeries(stored)
        assertEquals(stored.map { it.day }, shown.map { it.day })
        assertEquals(6.3, shown[0].value, 1e-9)
        assertEquals(12.6, shown[1].value, 1e-9)
        assertEquals(21.0, shown[2].value, 1e-9)
        assertEquals("strap", shown[1].stepSource)
        assertEquals(emptyList<CoreRead.Point>(), GooseStoreGateway.pondStrainSeries(emptyList()))
    }

    @Test
    fun `a low Charge day at Effort 30 is an honoured rest day and at Effort 60 is not`() {
        assertEquals(1, honouredRestDays(storedEffort = 30.0))
        assertEquals(0, honouredRestDays(storedEffort = 60.0))
    }

    @Test
    fun `five light low Charge days of six are honoured on real data`() {
        // Five low-Charge days at Effort 25 (strain 5.25) and one at Effort 70 (14.7): five honoured, one not.
        val days = (1L..6L).map { date.minusDays(it).toString() }
        val charge = days.map { CoreRead.Point(it, 30.0) }
        val effort = days.mapIndexed { i, d -> CoreRead.Point(d, if (i == 0) 70.0 else 25.0) }
        val inputs = assemblePondUnlockInputsPure(
            store = InMemoryBiohackStore(),
            selectedDate = date,
            workouts = emptyList(),
            sleepPoints = emptyList(),
            chargePoints = charge,
            effortPoints = GooseStoreGateway.pondStrainSeries(effort),
            zone = zone,
        )
        assertEquals(5, inputs.ledger.honoredRestDays)
    }

    private fun honouredRestDays(storedEffort: Double): Int {
        val day = date.minusDays(1).toString()
        val inputs = assemblePondUnlockInputsPure(
            store = InMemoryBiohackStore(),
            selectedDate = date,
            workouts = emptyList(),
            sleepPoints = emptyList(),
            chargePoints = listOf(CoreRead.Point(day, 28.0)),
            effortPoints = GooseStoreGateway.pondStrainSeries(listOf(CoreRead.Point(day, storedEffort))),
            zone = zone,
        )
        return inputs.ledger.honoredRestDays
    }
}
