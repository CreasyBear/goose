package com.noop.ui.designsystem.components

import androidx.compose.ui.unit.IntSize
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import java.io.File
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The twin of `GoosePlotsOverDaysTests.swift`. Recovery of the sample person around Sun 29 Nov 2026, when the strap was off. */
class GoosePlotsOverDaysTest {
    private val off = LocalDate.of(2026, 11, 29)

    private fun samplePerson(): JSONObject {
        var dir = File("").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/sample-person.json").isFile) dir = dir.parentFile
        return JSONObject(File(dir, "spec/sample-person.json").readText())
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    /** One measurement of each night, by the morning it ended on. */
    private fun nights(sample: JSONObject, name: String): Map<LocalDate, Double> =
        (sample.getJSONArray("earlierDays").objects() + sample.getJSONArray("nights").objects())
            .filter { !it.isNull(name) }
            .associate { LocalDate.parse(it.getString("date")) to it.getDouble(name) }

    /** Recovery since 16 Dec, as the page draws it: 21 days, a flat average for each side, and Sun 6 Dec not worn. */
    @Test
    fun aStepHasOneFlatLineForEachSide() {
        val sample = samplePerson()
        val scores = nights(sample, "recovery")
        val change = LocalDate.of(2026, 12, 16)
        val days = (-14L..6L).map { offset ->
            val day = change.plusDays(offset)
            val score = scores[day]
            if (score == null) {
                GooseTrendDay(GoosePlotPosition.Day(day), GooseShown.Missing(GooseMissing.NotWorn), 0.0)
            } else {
                GooseTrendDay(GoosePlotPosition.Day(day), GooseShown.Value(GooseFormatter.percent(score)), score)
            }
        }
        val low = days.take(14).mapNotNull { it.reading }.average()
        val high = days.takeLast(7).mapNotNull { it.reading }.average()
        val expected = sample.getJSONObject("expected").getJSONObject("recoverySince16Dec")
        assertEquals("${expected.getInt("fourteenBefore")}%", GooseFormatter.percent(low).text)
        assertEquals("${expected.getInt("sevenNights")}%", GooseFormatter.percent(high).text)
        assertEquals("+${expected.getInt("step")}", GooseFormatter.change(from = low, to = high, unit = null).text)

        val average = days.mapIndexed { index, day -> day.at to if (index < 14) low else high }.toMap()
        val places = GooseTrendLines.places(days)
        assertEquals(20, GooseTrendLines.have(places, aroundDose = false))
        val runs = GooseTrendLines.runs(places, average, startsAnew = setOf(GoosePlotPosition.Day(change)))
        assertEquals(listOf(4, 9, 7), runs.map { it.size })
        assertEquals(listOf(List(4) { low }, List(9) { low }, List(7) { high }), runs.map { run -> run.map { it.second } })
    }

    /** HRV around the six semaglutide doses. Two of their first nights were not worn, so night 0 has four readings. */
    @Test
    fun nightsAroundADoseCountEachNightByItself() {
        val sample = samplePerson()
        val hrv = nights(sample, "hrvMs")
        val doses = sample.getJSONArray("doses").objects().filter { it.getString("compound") == "semaglutide_sc" }
            .map { LocalDate.parse(it.getString("at").take(10)) }
        assertEquals(6, doses.size)
        val days = doses.flatMap { dose ->
            (-3..3).map { night ->
                // The first night after a dose ends on the next morning.
                val ms = hrv[dose.plusDays(night + 1L)]
                val shown = if (ms == null) GooseShown.Missing(GooseMissing.NoNights) else GooseShown.Value(GooseFormatter.hrv(ms))
                GooseTrendDay(GoosePlotPosition.Night(night), shown, ms ?: 0.0)
            }
        }
        val places = GooseTrendLines.places(days)
        assertEquals(listOf(6, 6, 6, 4, 6, 6, 5), places.map { it.readings })
        assertEquals(6, GooseTrendLines.have(places, aroundDose = true))
        val average = days.filter { it.reading != null }.groupBy({ it.at }, { it.value }).mapValues { it.value.average() }
        // 83, 76, 80 and 82 on the first nights.
        assertEquals(80.25, average.getValue(GoosePlotPosition.Night(0)), 0.0)
        assertEquals((-3..3).map { average[GoosePlotPosition.Night(it)] }, GooseTrendLines.runs(places, average, least = 3).first().map { it.second })
        assertEquals(listOf(7), GooseTrendLines.runs(places, average, least = 3).map { it.size })
        assertEquals(listOf(3, 3), GooseTrendLines.runs(places, average, least = 5).map { it.size })
    }

    @Test
    fun aNightWithNoReadingIsNeverJoinedAcross() {
        fun scored(offset: Long, score: Double) =
            GooseTrendDay(GoosePlotPosition.Day(off.plusDays(offset)), GooseShown.Value(GooseFormatter.percent(score)), score)
        // A number left beside the reason must not bring the night back, nor may an average for that day.
        val unworn = GooseTrendDay(GoosePlotPosition.Day(off), GooseShown.Missing(GooseMissing.NotWorn), 64.0)
        val days = listOf(scored(-2, 66.0), scored(-1, 68.0), unworn, scored(1, 69.0), scored(2, 62.0))
        val average = days.associate { it.at to 64.0 }

        fun runs(days: List<GooseTrendDay>, startsAnew: Set<GoosePlotPosition> = emptySet()) =
            GooseTrendLines.runs(GooseTrendLines.places(days), average, startsAnew).map { run -> run.map { it.first } }
        val before = listOf(GoosePlotPosition.Day(off.minusDays(2)), GoosePlotPosition.Day(off.minusDays(1)))
        val after = listOf(GoosePlotPosition.Day(off.plusDays(1)), GoosePlotPosition.Day(off.plusDays(2)))
        assertEquals(listOf(before, after), runs(days))
        // The same when the night is left out of the list.
        assertEquals(listOf(before, after), runs(days - unworn))
        // A step ends the line before the day of the change.
        assertEquals(listOf(before, listOf(after[0]), listOf(after[1])), runs(days, startsAnew = setOf(after[1])))
    }

    @Test
    fun severalReadingsOnOneDayAreOneNight() {
        val days = listOf(0L, 0L, 0L, 0L, 1L, 1L, 1L).map { offset ->
            GooseTrendDay(GoosePlotPosition.Day(off.plusDays(offset)), GooseShown.Value(GooseFormatter.hrv(78.0)), 78.0)
        }
        assertEquals(2, GooseTrendLines.have(GooseTrendLines.places(days), aroundDose = false))
    }

    @Test
    fun aNightAroundADoseNeedsItsOwnReadings() {
        val days = listOf(-1, -1, -1, 0, 0, 1, 1, 1).map { night ->
            GooseTrendDay(GoosePlotPosition.Night(night), GooseShown.Value(GooseFormatter.hrv(78.0)), 78.0)
        }
        val average = days.associate { it.at to 78.0 }
        // Night 0 has two dose nights, so the line breaks there.
        assertEquals(
            listOf(listOf(GoosePlotPosition.Night(-1)), listOf(GoosePlotPosition.Night(1))),
            GooseTrendLines.runs(GooseTrendLines.places(days), average, least = 3).map { run -> run.map { it.first } },
        )
    }

    @Test
    fun aNightWithNoReadingIsNeverDrawnAsAValue() {
        assertEquals(GooseNightColumn.None, GooseNightColumn.of(GooseNight(off, GooseShown.Missing(GooseMissing.NotWorn), 0.64)))
        assertEquals(GooseNightColumn.Unscored, GooseNightColumn.of(GooseNight(off, GooseShown.Missing(GooseMissing.Settling), 0.64)))
    }

    @Test
    fun aSecondValueThatIsMissingOnEveryDayIsStillCompared() {
        val eaten = List(7) { GooseNight(off.plusDays(it.toLong()), GooseShown.Value(GooseFormatter.energy(1_170.0)), 0.5) }
        assertTrue(isPairedPlot(eaten, names = "Eaten" to "Burned", besideColour = null))
        assertFalse(isPairedPlot(eaten, names = null, besideColour = null))
    }

    /** The lines are places from the top of the plot down. A number stands on its line, or all of them stand in the key. */
    @Test
    fun theNumbersOfAPlotFitTogetherOrNotAtAll() {
        fun doFit(vararg lines: Float, high: Int = 16, wide: Int = 28, most: Float = Float.POSITIVE_INFINITY) =
            guideNumbersFit(lines.toList(), lines.map { IntSize(wide, high) }, most)
        assertTrue(doFit(120f, 40f))
        assertTrue(doFit(100f, 83f))
        // Less than one line of text apart.
        assertFalse(doFit(60f, 49f))
        assertFalse(doFit(49f, 60f))
        assertFalse(doFit(188f, 180f))
        // Larger text needs more, and the highest line has to leave room for its number.
        assertFalse(doFit(100f, 83f, high = 24))
        assertTrue(doFit(16f))
        assertFalse(doFit(16f, high = 24))
        // "Need 8h 40m" beside columns: a quarter of 375 is enough for it, and a quarter of 300 is not.
        assertTrue(doFit(99f, wide = 78, most = 375f / 4f))
        assertFalse(doFit(99f, wide = 78, most = 300f / 4f))
    }

    @Test
    fun aColumnAndItsNumberAreNeverUnderTheNamesOfTheLines() {
        for (width in listOf(320f, 375f, 430f)) {
            for (days in listOf(7L, 14L, 30L, 90L)) {
                val name = width / 4f
                val layout = GooseNightLayout(off, off.plusDays(days - 1), width, guideRoom = name, scale = 1f, isPaired = false)
                // The number over a column is about 28 wide.
                val half = maxOf(layout.chosenWidth, if (days == 7L) 28f else 0f) / 2f
                assertTrue(layout.x(layout.last) + half <= width - 20f - name - 8f + 0.01f)
            }
        }
    }

    @Test
    fun aHeartRateLineStopsAtAGapAndAtALongSilence() {
        val beats = listOf(0L, 120L, 240L, 360L, 480L, 2_000L).map { GooseBeat(it, 53.0) }
        val gap = GooseNightGap(130L, 230L, GooseMissing.NotWorn)
        assertEquals(
            listOf(listOf(0L, 120L), listOf(240L, 360L, 480L), listOf(2_000L)),
            GooseNightLines.runs(beats, listOf(gap), 0L, 3_000L).map { run -> run.map { it.at } },
        )
    }

    @Test
    fun aDayAfterTheLatestCannotBeChosen() {
        val today = LocalDate.of(2026, 12, 22)
        assertNull(GooseMonthGrid.choice(today.plusDays(1), today))
        assertEquals(today, GooseMonthGrid.choice(today, today))
    }
}
