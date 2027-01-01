package com.noop.ui.strain

import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreHeartZones
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.components.GooseShown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** What the Strain page says about a day, on the numbers of the sample person's ride of Sat 19 December. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class StrainDayTest {
    private val perth = ZoneId.of("Australia/Perth")
    private val saturday = LocalDate.of(2026, 12, 19)

    private fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(perth).toEpochSecond()

    private fun ride(energy: Double? = 320.0, peak: Int? = 162, source: String = "whoop") = WorkoutRow(
        deviceId = "strap", startTs = at(saturday, 17), endTs = at(saturday, 17, 40), sport = "Cycling", source = source, energyKcal = energy, maxHr = peak,
    )

    private fun row(json: String) = CoreRead.parseDay("""{"day":"$saturday"$json}""")

    @Test
    fun aSessionAfterMidnightBelongsToTheEveningBefore() {
        assertEquals(saturday, strainDayOf(at(saturday.plusDays(1), 1, 30), perth))
        assertEquals(saturday.plusDays(1), strainDayOf(at(saturday.plusDays(1), 4), perth))
    }

    @Test
    fun aDayWithNoStrainIsADashWithItsReasonAndNeverZero() {
        val day = StrainDay(saturday, row = row(""))
        assertNull(day.strain)
        assertEquals(GooseShown.Missing(GooseMissing.NotEnoughHeartRate), StrainWords.strain(day, isPaired = true))
        val still = StrainDay(saturday, row = row(""","effort":0.0"""))
        assertEquals("0.0 of 21", (StrainWords.strain(still, isPaired = true) as GooseShown.Value).readout.text)
    }

    @Test
    fun anImportedStrainHasNoLineThroughTheDay() {
        assertFalse(StrainWords.hasLine(StrainDay(saturday, row = row(""","effort":68.6,"effortSource":"imported""""))))
        assertTrue(StrainWords.hasLine(StrainDay(saturday, row = row(""","effort":68.6,"effortSource":"strap""""))))
    }

    @Test
    fun aSumOfSessionsSaysHowManyItRestsOnAndWhetherItIsAnEstimate() {
        val known = GooseSession(ride(), CoreRead.WorkoutEnergy(320.0, withoutHeartRate = false))
        val worked = GooseSession(ride(energy = null, source = "manual"), CoreRead.WorkoutEnergy(100.0, withoutHeartRate = true))
        val without = GooseSession(ride(energy = null, source = "manual"), null)
        assertEquals(GooseSessionSum(320.0, 1, isImported = true), GooseSessionSum.energy(listOf(known, without)))
        assertEquals(GooseSessionSum(420.0, 2, isEstimated = true), GooseSessionSum.energy(listOf(known, worked)))
        assertNull(GooseSessionSum.energy(listOf(without)))
        assertEquals(40.0, GooseSessionSum.minutes(listOf(known))!!.value, 0.0)
    }

    @Test
    fun theZonesOfTheRideAddUpToItsLengthWithZoneFiveFirst() {
        val limits = listOf(95 to 113, 114 to 132, 133 to 151, 152 to 170, 171 to 190).mapIndexed { index, (first, last) ->
            CoreHeartZones.Zone(index + 1, first.toDouble(), last + 1.0, 0.0, 0.0, first, last)
        }
        val rows = GooseZoneRow.all(listOf(30, 270, 600, 960, 540, 0), CoreHeartZones.Zones(limits, restingHr = 0.0, maxHr = 190.0))
        assertEquals(listOf(5, 4, 3, 2, 1, 0), rows.map { it.number })
        assertEquals(listOf("0 of 40 min", "9 of 40 min", "16 of 40 min", "10 of 40 min", "5 of 40 min", "under 1 of 40 min"), rows.map { it.time.text })
        assertEquals(listOf("171 bpm and over", "152 to 170 bpm", "133 to 151 bpm", "114 to 132 bpm", "95 to 113 bpm", "Below 95 bpm"), rows.map { it.beats })
        assertTrue(GooseZoneRow.all(emptyList(), null).isEmpty())
    }
}
